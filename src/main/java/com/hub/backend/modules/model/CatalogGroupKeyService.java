package com.hub.backend.modules.model;

import com.hub.backend.common.config.properties.NewApiProperties;
import com.hub.backend.common.exception.ServiceUnavailableException;
import com.hub.backend.infra.newapi.NewApiManagementClient;
import com.hub.backend.modules.gateway.crypto.AesGcmTokenCipher;
import com.hub.backend.modules.model.entity.NewApiCatalogGroupKeyEntity;
import com.hub.backend.modules.model.repository.NewApiCatalogGroupKeyRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 只读同步账号在每个分组下的那把 key（V120）。
 *
 * <p>存在两个原因：</p>
 * <ul>
 *   <li>一把 token 只能属于一个分组，而「该分组此刻能路由哪些模型」必须用该分组的 key 去问
 *       {@code GET /v1/models}；</li>
 *   <li>每轮都新建 key 会吃上游限流、且令牌数量本身有上限，所以建一次、长期保留。</li>
 * </ul>
 *
 * <p>key 建在只读同步账号名下，不用真实用户的 PAT：用户注销、改密、换绑都不该影响目录同步，
 * 同步也不该占用用户自己的令牌名额。所有上游调用都在事务外完成，只有落库进事务。</p>
 */
@Service
public class CatalogGroupKeyService {

    private static final Logger log = LoggerFactory.getLogger(CatalogGroupKeyService.class);

    /** 令牌名前缀。带上分组指纹，同站不同分组不会撞名。 */
    private static final String TOKEN_PREFIX = "hub-catalog";
    private static final int MAX_NAME_LENGTH = 50;
    /** 建完令牌后按名字回查的次数与间隔：新建行不是立刻就出现在搜索结果里。 */
    private static final int TOKEN_LOOKUP_ATTEMPTS = 5;
    private static final long TOKEN_LOOKUP_BACKOFF_MILLIS = 600L;
    /**
     * 两次「新建令牌」之间的最小间隔。
     *
     * <p>站点对建令牌有频控，连刷时接口仍回 {@code success:true} 但行不入库——表现成
     * 「建了但查不到」。一次同步要建几十把，必须节流。设成毫秒，0 表示不节流（测试用）。</p>
     */
    private static final long PROVISION_INTERVAL_MILLIS = 400L;

    private final NewApiManagementClient newApi;
    private final NewApiProperties properties;
    private final NewApiCatalogGroupKeyRepository keys;
    private final AesGcmTokenCipher cipher;

    public CatalogGroupKeyService(NewApiManagementClient newApi,
                                  NewApiProperties properties,
                                  NewApiCatalogGroupKeyRepository keys,
                                  AesGcmTokenCipher cipher) {
        this.newApi = newApi;
        this.properties = properties;
        this.keys = keys;
        this.cipher = cipher;
    }

    /** 只读同步账号是否配置齐全。没配就没法实测分组，调用方应退回纯广场数据。 */
    public boolean isConfigured() {
        return properties.isEnabled()
                && notBlank(properties.getCatalogUsername())
                && notBlank(properties.getCatalogPassword());
    }

    /**
     * 现在能不能真的去探测（有 key 可取，或能登录取建 key）。
     *
     * <p>与 {@link #isConfigured()} 的区别很重要：那个问的是「能不能<b>新建</b> key」，
     * 这个是问「能不能<b>用</b> key」。本地已经存着 key 的时候，即使只读账号的凭据被清掉、
     * 或登录被限流，那 30 多把 key 依然是可用的 —— 它们长期有效，直接拿去拉
     * {@code /v1/models} 就行，完全不需要登录。按 {@code isConfigured} 一票否决的话，
     * 「账号密码没了」会连累「已有 key 也不能用」，同步直接瘫掉。</p>
     */
    public boolean canProbe() {
        if (!properties.isEnabled()) {
            return false;
        }
        return isConfigured() || hasAnyStoredKey();
    }

    /** 本地是否至少存着一把可解密的 key。 */
    private boolean hasAnyStoredKey() {
        for (NewApiCatalogGroupKeyEntity entity : keys.findAllByOrderByGroupKeyAsc()) {
            if (NewApiCatalogGroupKeyEntity.STATUS_ACTIVE.equals(entity.getStatus())
                    && entity.hasKey()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 取全部可用分组的 key（明文），按分组名索引。
     *
     * <p>已存在且状态正常的直接用；缺失或上次失败的现建。单个分组失败只记日志，不影响其它
     * 分组——一个坏分组不该让整轮同步什么都没同步到。</p>
     */
    public Map<String, String> keysByGroup(List<String> groups) {
        // canProbe 而非 isConfigured：已有 key 就必须能用，即使账号凭据被清掉。
        // 真正需要建 key 时会在下面的循环里尝试登录，登录失败只影响缺 key 的那些分组。
        if (!canProbe() || groups == null || groups.isEmpty()) {
            return Map.of();
        }
        Map<String, String> usable = new LinkedHashMap<>();
        // 需要建 key 时才会用到的两样东西：PAT 与「名字 → id」索引。
        String pat = null;
        Map<String, Long> index = null;
        for (String group : groups) {
            if (!notBlank(group)) {
                continue;
            }
            String key = existingKey(group).orElse(null);
            if (key != null) {
                usable.put(group, key);
                continue;
            }
            try {
                if (pat == null) {
                    pat = loginAsCatalogAccount();
                }
                if (index == null) {
                    // 一次拉全量、本地建索引。绝不每个分组各查一次搜索接口：
                    // 该接口在短时间内几十次请求后会直接 429，那时候「新建的令牌查不到」
                    // 会被误判成建失败，白白重试。
                    index = tokenIndex(pat);
                }
                usable.put(group, provision(group, pat, index));
            } catch (RuntimeException failure) {
                recordFailure(group, failure);
                /*
                 * 登录失败就整轮收工。
                 *
                 * 之前的写法是「每个分组各自 try 一次登录」：登录不可用时 pat 一直是 null，
                 * 于是 35 个分组 = 35 次登录尝试，每个都撞同一个 429（实测单次启动里
                 * AUTH_SESSION_ISSUANCE_LIMIT 出现 73 次）。那不叫重试，叫自我放大的限流风暴：
                 * 越失败越登录，越登录越被限流。
                 *
                 * 反过来，只有「登录这一次」失败才需要终止整轮；provision 失败是分组级问题
                 * （名字冲突、上游拒绝），必须继续试下一个分组。所以这里判的是 pat 有没有拿到。
                 */
                if (pat == null) {
                    log.warn("Catalogue sign-in is unavailable; abandoning this round for the "
                            + "remaining {} group(s) instead of retrying sign-in for each",
                            groups.size());
                    break;
                }
            }
        }
        return usable;
    }

    /** 令牌名 → 最新（id 最大）的一把。 */
    private Map<String, Long> tokenIndex(String pat) {
        try {
            return newApi.tokenIdsByName(pat);
        } catch (RuntimeException failure) {
            log.warn("Unable to index existing catalogue tokens: {}", failure.getMessage());
            return new HashMap<>();
        }
    }

    /**
     * 本地已经建过 key 的分组。
     *
     * <p>没有广场数据时这是唯一的分组来源：模型清单现在全靠分组 key 探测得来，
     * 若分组列表也只依赖 {@code /api/pricing}，那价格接口一挂就什么都同步不了。</p>
     */
    public List<String> knownGroups() {
        List<String> groups = new ArrayList<>();
        for (NewApiCatalogGroupKeyEntity entity : keys.findAllByOrderByGroupKeyAsc()) {
            String group = entity.getGroupKey();
            if (group != null && !group.isBlank()) {
                groups.add(group.strip());
            }
        }
        return groups;
    }

    /**
     * 上游已经不认这把 key 了（被手动删除、被站点撤销）：作废本地行并立刻重建一把。
     *
     * <p>为什么要「同轮重建」而不是等下一轮：手动删 key 是运维常干的事，等 5 分钟才能恢复
     * 意味着这段时间里该分组的模型全靠广场的旧判定在撑，用户点到坏模型会失败。作废 + 重建
     * 在同一轮完成，对外表现就是「感知不到」。</p>
     *
     * <p>只能对**明确的认证失败**调用。限流、超时、5xx 说明这把 key 可能还是好的，
     * 拿去重建会在站点限流时疯狂造新令牌，反而把账号搞坏。</p>
     *
     * @return 重建后的 key；重建失败时返回空
     */
    public Optional<String> revokeAndRebuild(String group) {
        if (!isConfigured()) {
            return Optional.empty();
        }
        /*
         * 顺序很关键：**先确认能登录，再作废旧 key**。
         *
         * 反过来的话（先 revoke 再 try）有个致命后果：登录一旦不可用（凭据错、账号被封、
         * 签发被限流），重建必然失败，而旧 key 的密文已经被清空 —— 本来还能用的 key 就这样
         * 被永久毁掉。实测踩过：一次登录失败把 33 个分组的 key 全部清空，目录当场瘫掉。
         *
         * 所以这里先拿 PAT。拿不到就直接返回，旧行原封不动：它顶多还是「被上游拒绝」的状态，
         * 下一轮再来，而不是变成「本地也没有了」。
         */
        String pat;
        Map<String, Long> index;
        try {
            pat = loginAsCatalogAccount();
            index = tokenIndex(pat);
        } catch (RuntimeException failure) {
            /*
             * 登录/建 key 的前提不成立：**什么都不能改**，只记日志和返回空。
             *
             * 特别注意不要走 recordFailure —— 它会把行标成 ERROR（markFailed）。而这次失败
             * 与这把 key 本身无关（是登录不通），改了状态反而让下一轮更难判断，也会掩盖
             * 「上游其实只是抖了一下」的真相。旧行原样留着，下一轮再试。
             */
            log.warn("Cannot rebuild the catalogue key for group '{}' now ({}); "
                    + "leaving the stored key untouched", group, failure.getMessage());
            return Optional.empty();
        }
        // 到这里 PAT 已经拿到，重建有把握了，才允许作废旧行。
        revoke(group, "上游已不认这把 key（可能被手动删除），正在重建");
        try {
            // 上游的行可能还在（只是 key 变了），也可能彻底没了；两种情况都靠 provision 处理。
            return Optional.of(provision(group, pat, index));
        } catch (RuntimeException failure) {
            recordFailure(group, failure);
            return Optional.empty();
        }
    }

    /** 把本地这一行标记成已作废，下一轮必然重建。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void revoke(String group, String reason) {
        keys.findByGroupKey(group).ifPresent(entity -> {
            log.info("Catalogue key for group '{}' is revoked: {}", group, reason);
            entity.markRevoked(reason);
            keys.save(entity);
        });
    }

    /** 读一个已保存的 key；状态不是 ACTIVE 或没有密文时返回空。 */
    Optional<String> existingKey(String group) {
        NewApiCatalogGroupKeyEntity entity = keys.findByGroupKey(group).orElse(null);
        if (entity == null
                || !NewApiCatalogGroupKeyEntity.STATUS_ACTIVE.equals(entity.getStatus())
                || !entity.hasKey()) {
            return Optional.empty();
        }
        try {
            return Optional.of(cipher.decrypt(
                    entity.getKeyCiphertext(), entity.getKeyNonce(), entity.getKeyTag()));
        } catch (RuntimeException failure) {
            // 密文换了密钥（例如 AUTH_JWT_SECRET 改动）就解不开：当作没有，重新建一把。
            log.warn("Stored catalogue key for group '{}' cannot be decrypted; rebuilding", group);
            return Optional.empty();
        }
    }

    /** 记录一次实测结果：拿到多少模型，或失败原因。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordChecked(String group, int modelCount) {
        keys.findByGroupKey(group).ifPresent(entity -> {
            entity.markChecked(modelCount, LocalDateTime.now());
            keys.save(entity);
        });
    }

    /**
     * 取目录同步账号的登录令牌。
     *
     * <p>走 {@link NewApiManagementClient#catalogAccessTokenForProvisioning()} 而不是直接
     * {@code newApi.login(...)}：那条路有会话缓存，并且会在换新令牌前先登出旧的。
     * 直接 login 的后果实测过 —— 每轮同步新建一个会话却不释放，
     * 把上游账号的会话槽位（50 个）攒满，之后所有同步都是 409 AUTH_SESSION_LIMIT，
     * 只能人工去 New API 后台清理。</p>
     */
    private String loginAsCatalogAccount() {
        return newApi.catalogAccessTokenForProvisioning();
    }

    /**
     * 为某个分组建一把 key 并保存。
     *
     * <p>先按名字查一次：上次可能已经建成功、只是没来得及落库（进程被杀），直接复用比再建一把
     * 好——否则同一分组会攒出多把同名令牌。</p>
     *
     * <p>这套站点的 {@code POST /api/token/} 只回 {@code {"success":true}}，不带 id，所以建完
     * 必须按名字回查。新建的行不会在同一瞬间出现在搜索结果里，因此要重试几次；把「建了但查不到」
     * 当成可重试，而不是永久失败——否则一个分组失败一次就再也不会自己好。</p>
     */
    private String provision(String group, String pat, Map<String, Long> index) {
        String name = tokenName(group);
        Long tokenId = index.get(name);
        if (tokenId == null) {
            Long created = newApi.createRelayTokenReturningId(pat, name, group);
            // 这套站点的建令牌接口只回 {"success":true}，没有 id，只能按名字回查。
            tokenId = created != null ? created : awaitTokenId(pat, name, index);
        }
        if (tokenId == null) {
            throw new ServiceUnavailableException(
                    "New API created the catalogue token '" + name + "' for group '" + group
                            + "' but it never appeared in the token list");
        }
        index.put(name, tokenId);
        String key = newApi.revealToken(pat, tokenId);
        AesGcmTokenCipher.EncryptedToken encrypted = cipher.encrypt(key);

        NewApiCatalogGroupKeyEntity entity = keys.findByGroupKey(group)
                .orElseGet(() -> new NewApiCatalogGroupKeyEntity(group, name));
        entity.markActive(tokenId, encrypted.ciphertext(), encrypted.nonce(), encrypted.tag());
        keys.save(entity);
        log.info("Provisioned catalogue key for group '{}' (token {})", group, tokenId);
        return key;
    }

    /**
     * 建完令牌后等它在列表里出现。
     *
     * <p>只有建令牌接口回了 id 才不需要这里；该站点不回，所以必须回查。回查复用同一份索引，
     * 每次刷新整页 —— 单次请求的代价，比每个分组各查一次低得多。</p>
     */
    private Long awaitTokenId(String pat, String name, Map<String, Long> index) {
        for (int attempt = 0; attempt < TOKEN_LOOKUP_ATTEMPTS; attempt += 1) {
            sleepQuietly(TOKEN_LOOKUP_BACKOFF_MILLIS);
            Map<String, Long> refreshed = tokenIndex(pat);
            Long found = refreshed.get(name);
            if (found != null) {
                index.putAll(refreshed);
                return found;
            }
        }
        return null;
    }

    private static void sleepQuietly(long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** 轮询按名字查令牌 id：列表是异步可见的，建完立刻查常常还是空的。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordFailure(String group, RuntimeException failure) {
        String message = failure.getMessage() == null
                ? failure.getClass().getSimpleName()
                : failure.getMessage();
        log.warn("Unable to provision a catalogue key for group '{}': {}", group, message);
        NewApiCatalogGroupKeyEntity entity = keys.findByGroupKey(group)
                .orElseGet(() -> new NewApiCatalogGroupKeyEntity(group, tokenName(group)));
        entity.markFailed(message);
        keys.save(entity);
    }

    private static String tokenName(String group) {
        String suffix = Integer.toHexString(group.hashCode());
        String base = TOKEN_PREFIX + "-" + suffix;
        return base.length() <= MAX_NAME_LENGTH ? base : base.substring(0, MAX_NAME_LENGTH);
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }
}
