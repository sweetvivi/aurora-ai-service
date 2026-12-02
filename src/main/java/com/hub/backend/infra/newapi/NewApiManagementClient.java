package com.hub.backend.infra.newapi;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hub.backend.common.config.properties.NewApiProperties;
import com.hub.backend.common.exception.LlmInvocationException;
import com.hub.backend.common.exception.ServiceUnavailableException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Client for New API endpoints used by one authenticated user or by the anonymous catalogue.
 *
 * <p>It intentionally has no global management-token path. Models and prices come from
 * {@code /api/pricing}, anonymously or — when the plaza requires a login — with the optional
 * read-only sync account; PAT and relay operations use only credentials owned by the current
 * user.</p>
 */
@Component
public class NewApiManagementClient {

    private static final Logger log = LoggerFactory.getLogger(NewApiManagementClient.class);

    private static final String CONTENT_TYPE = "application/json";
    private static final String PRICING_PATH = "/api/pricing";

    /**
     * 用 relay key 列模型的路径。走中继的 OpenAI 兼容入口，必须带 {@code /v1}：
     * 少了它会命中前端的兜底页面（HTTP 200 + HTML），看起来「成功」却拿不到任何模型。
     */
    private static final String MODELS_PATH = "/v1/models";
    private static final String PASSWORD_V2_LABEL = "password-v2";
    private static final int AES_KEY_BYTES = 32;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int MAX_ERROR_LENGTH = 256;
    private static final BigDecimal ONE_MILLION = BigDecimal.valueOf(1_000_000L);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

    private final NewApiProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final SecureRandom secureRandom = new SecureRandom();

    /**
     * Last answer of {@code GET /api/status} about email verification.
     *
     * <p>Registration and sign in both need it, so it is cached for a minute: an upstream setting
     * cannot change faster than that anyway, and an unreachable upstream must not turn every sign
     * in into an extra timeout. A failed refresh keeps the previous value rather than flipping the
     * site to "no email required".</p>
     */
    private volatile boolean emailVerificationEnabled;
    private volatile Instant emailVerificationCheckedAt = Instant.EPOCH;
    private static final Duration EMAIL_VERIFICATION_CACHE_TTL = Duration.ofMinutes(1);

    /** 目录同步账号的会话槽位。 */
    public static final String SCOPE_CATALOG = "catalog";

    /** 管理员账号的会话槽位（注销账号释放用户名时用）。 */
    public static final String SCOPE_ADMIN = "admin";

    /** 某个用户账号的会话槽位。 */
    public static String userScope(long userId) {
        return "user:" + userId;
    }

    /** 提前多少秒就把会话换掉，避免「刚好在请求途中过期」。 */
    private static final long SESSION_EXPIRY_MARGIN_SECONDS = 60L;

    /** 上游没给 {@code access_expires_at} 时的保守有效期。 */
    private static final long UNKNOWN_SESSION_TTL_SECONDS = 600L;

    /** 登录失败后的退避上限（分钟）。站点上的会话要人工清，撞得再勤也进不去。 */
    private static final long MAX_SIGN_IN_BACKOFF_MINUTES = 30L;

    /**
     * 「另一个副本可能还活着」的判定窗口。
     *
     * <p>多副本部署时，同一条 Java-http-client 会话可能正被别的实例使用；按「最近活跃」跳过它，
     * 才不会出现两实例互相删会话、又各自重登的登录风暴。</p>
     */
    private static final long PEER_SESSION_GRACE_SECONDS = 600L;

    /**
     * 会话槽位表：<b>本类是全项目唯一创建上游登录会话的地方</b>。
     *
     * <p>键是 scope（{@code catalog} / {@code admin} / {@code user:<id>}），值是该账号当前复用的
     * 会话。所有调用方——目录同步、管理员删号、普通用户建 PAT——都走 {@link #session}，
     * 于是"缓存、换新前回收、失败退避、登录后清遗留"这四条策略只写一遍。</p>
     *
     * <p>为什么必须集中：站点的登录会话有硬上限（{@code AUTH_SESSION_LIMIT}，实测 50）且不会
     * 自动回收。历史上一共有三处各自 {@code login(...)} 且不登出，实测把一个测试账号 3 天
     * 从 4 个会话涨到 50 个，最后连后台都进不去。</p>
     *
     * <p>锁的粒度是<b>每个 scope 一把</b>，不是整个类：不同用户的登录互不阻塞
     * （一次登录要几百毫秒到数秒，全局锁会把并发请求串起来）。</p>
     */
    private final java.util.concurrent.ConcurrentHashMap<String, SessionSlot> sessions =
            new java.util.concurrent.ConcurrentHashMap<>();

    @Autowired
    public NewApiManagementClient(NewApiProperties properties, ObjectMapper objectMapper) {
        this(properties, objectMapper, HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .build());
    }

    NewApiManagementClient(NewApiProperties properties,
                           ObjectMapper objectMapper,
                           HttpClient httpClient) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.httpClient = httpClient;
    }

    public NewApiLoginSession login(String username, String password) {
        JsonNode response;
        try {
            response = send(
                    "POST",
                    "/api/user/login",
                    loginBody(username, password),
                    null,
                    null,
                    properties.getLoginTimeout());
        } catch (NewApiRejectedException rejected) {
            // 200 + success:false 的业务拒绝：没有状态码，按认证失败（401）上报，
            // 但业务码要带进消息里——调用方要靠它区分「登录太频繁」和「会话数满」。
            throw new NewApiHttpException(401, rejected.getMessage());
        }
        JsonNode data = data(response, "New API login");
        String accessToken = text(data, "access_token");
        if (accessToken == null || accessToken.isBlank()) {
            throw new LlmInvocationException(
                    "New API login response did not contain an access token");
        }
        JsonNode user = data.get("user");
        if (user == null || !user.isObject()) {
            throw new LlmInvocationException("New API login response did not contain a user");
        }
        String responseUsername = text(user, "username");
        if (username.equals(responseUsername)) {
            return new NewApiLoginSession(
                    requiredLong(user, "id", "New API login user"),
                    responseUsername,
                    accessToken,
                    expiresAtEpochSecond(data),
                    sessionId(data));
        }
        throw new LlmInvocationException("New API login returned a different user");
    }

    /**
     * {@code session.sid}：本次登录创建的会话标识。
     *
     * <p>拿到它是为了**以后能把这个会话删掉**：站点的 {@code GET /api/user/logout} 对普通账号
     * 一律 403 {@code AUTH_INSUFFICIENT_PRIVILEGE}，唯一能真正释放槽位的是
     * {@code DELETE /api/user/sessions/{sid}}（实测 200 + {@code revoked_sid}）。</p>
     */
    private static String sessionId(JsonNode data) {
        JsonNode session = data.get("session");
        if (session == null || !session.isObject()) {
            return null;
        }
        String sid = text(session, "sid");
        return sid == null || sid.isBlank() ? null : sid;
    }

    /** {@code access_expires_at}（秒）；站点没给就返回 0，调用方按「不知道」处理。 */
    private static long expiresAtEpochSecond(JsonNode data) {
        JsonNode expires = data.get("access_expires_at");
        if (expires == null || !expires.canConvertToLong()) {
            return 0L;
        }
        long value = expires.asLong();
        return value > 0 ? value : 0L;
    }

    /**
     * Creates a user through New API's public registration endpoint.
     *
     * <p>This is the one write that does not need an administrator: the same endpoint the New API
     * sign-up page posts to. It answers {@code {"success": true}} and no user id, so a caller that
     * needs the stable id has to sign in afterwards. A refusal arrives as HTTP 200 with
     * {@code success: false}, which is why {@link NewApiRegistrationException} exists.</p>
     */
    /**
     * Registers without an email address, for deployments that do not verify email.
     *
     * <p>Kept as a named overload rather than an optional argument so the call site states whether
     * it has an address to forward.</p>
     */
    public void registerUser(String username, String password) {
        registerUser(username, password, null, null);
    }

    public void registerUser(String username, String password, String email, String verificationCode) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("username", username);
        body.put("password", password);
        /*
         * New API writes users.email only when its own email verification is on, and refuses the
         * registration without an address and a code in that case. Both fields are therefore
         * forwarded verbatim: the code belongs to the upstream in-memory map, so it can neither be
         * minted nor checked here.
         */
        if (email != null && !email.isBlank()) {
            body.put("email", email);
        }
        if (verificationCode != null && !verificationCode.isBlank()) {
            body.put("verification_code", verificationCode);
        }
        try {
            send("POST", "/api/user/register", body, null, null, properties.getLoginTimeout());
        } catch (NewApiRejectedException | NewApiHttpException refused) {
            // Both carry the upstream sentence; whether it is a 200 body or a 4xx envelope, the
            // reason words ("already exists", "verification code") are what classify the refusal.
            throw NewApiRegistrationException.fromMessage(refused.getMessage());
        } catch (LlmInvocationException failure) {
            // An unparseable or unexpected body is a failure, never a taken name.
            throw new NewApiRegistrationException(
                    NewApiRegistrationException.Kind.FAILED, failure.getMessage());
        }
    }

    /**
     * Asks New API to mail a sign-up verification code to {@code email}.
     *
     * <p>This is the only mail this site can trigger, and it is anonymous by design: the endpoint
     * the New API sign-up page uses, so open registration, the per-address mail limit and the
     * Turnstile gate upstream all apply unchanged. It refuses addresses that already belong to an
     * account, which is why an existing user cannot be sent a code here.</p>
     *
     * @throws NewApiRejectedException when the address is taken or the request is refused
     */
    public void sendEmailVerification(String email) {
        String path = "/api/verification?email="
                + URLEncoder.encode(email, StandardCharsets.UTF_8);
        send("GET", path, null, null, null, properties.getLoginTimeout());
    }

    /**
     * Whether the upstream deployment currently requires an email code to register.
     *
     * <p>Read from the anonymous {@code GET /api/status}, the same flag the New API sign-up page
     * reads, so this site does not need an operator to keep two switches in step. Cached for a
     * minute; an unreachable upstream keeps the previous answer.</p>
     */
    public boolean isEmailVerificationEnabled() {
        Instant now = Instant.now();
        if (Duration.between(emailVerificationCheckedAt, now).compareTo(EMAIL_VERIFICATION_CACHE_TTL) < 0) {
            return emailVerificationEnabled;
        }
        synchronized (this) {
            now = Instant.now();
            if (Duration.between(emailVerificationCheckedAt, now)
                    .compareTo(EMAIL_VERIFICATION_CACHE_TTL) < 0) {
                return emailVerificationEnabled;
            }
            try {
                JsonNode response = send(
                        "GET", "/api/status", null, null, null, properties.getLoginTimeout());
                JsonNode data = response.get("data");
                emailVerificationEnabled = data != null
                        && data.path("email_verification").asBoolean(false);
            } catch (RuntimeException failure) {
                log.warn("Unable to read New API email verification setting: {}",
                        failure.toString());
            } finally {
                emailVerificationCheckedAt = now;
            }
            return emailVerificationEnabled;
        }
    }

    public List<NewApiAccessToken> listAccessTokens(String loginAccessToken) {
        JsonNode response = send(
                "GET",
                "/api/user/access_tokens",
                null,
                loginAccessToken,
                null,
                properties.getUserAccessTokenTimeout());
        JsonNode data = data(response, "New API access token list");
        JsonNode rawItems = data.get("items");
        if (rawItems == null || !rawItems.isArray()) {
            throw new LlmInvocationException(
                    "New API access token list response did not contain items");
        }
        List<NewApiAccessToken> tokens = new ArrayList<>();
        for (JsonNode item : rawItems) {
            String name = text(item, "name");
            if (name != null) {
                tokens.add(new NewApiAccessToken(
                        requiredLong(item, "id", "New API access token"),
                        name));
            }
        }
        return List.copyOf(tokens);
    }

    public NewApiAccessTokenCredential createAccessToken(String loginAccessToken,
                                                         String password,
                                                         String name,
                                                         List<String> scopes) {
        ObjectNode context = objectMapper.createObjectNode();
        ArrayNode scopeArray = context.putArray("scopes");
        scopes.forEach(scopeArray::add);
        context.put("expires_at", 0);

        String proof = verify(
                loginAccessToken,
                password,
                "access_token.generate",
                context);

        ObjectNode body = objectMapper.createObjectNode();
        body.put("name", name);
        ArrayNode bodyScopes = body.putArray("scopes");
        scopes.forEach(bodyScopes::add);
        body.put("expires_at", 0);
        JsonNode response = send(
                "POST",
                "/api/user/access_tokens",
                body,
                loginAccessToken,
                proof,
                properties.getUserAccessTokenTimeout());
        JsonNode data = data(response, "New API access token creation");
        String token = text(data, "token");
        JsonNode item = data.get("item");
        if (token == null || token.isBlank() || item == null || !item.isObject()) {
            throw new LlmInvocationException(
                    "New API access token creation response was incomplete");
        }
        return new NewApiAccessTokenCredential(
                requiredLong(item, "id", "New API access token"),
                token);
    }

    public void updateAccessToken(String loginAccessToken,
                                  String password,
                                  long accessTokenId,
                                  String name,
                                  List<String> scopes) {
        ObjectNode context = objectMapper.createObjectNode();
        context.put("token_id", accessTokenId);
        ArrayNode scopeArray = context.putArray("scopes");
        scopes.forEach(scopeArray::add);

        String proof = verify(
                loginAccessToken,
                password,
                "access_token.update",
                context);

        ObjectNode body = objectMapper.createObjectNode();
        body.put("name", name);
        ArrayNode bodyScopes = body.putArray("scopes");
        scopes.forEach(bodyScopes::add);
        send(
                "PATCH",
                "/api/user/access_tokens/" + accessTokenId,
                body,
                loginAccessToken,
                proof,
                properties.getUserAccessTokenTimeout());
    }

    public void deleteAccessToken(String loginAccessToken, String password, long accessTokenId) {
        ObjectNode context = objectMapper.createObjectNode();
        context.put("token_id", accessTokenId);
        String proof = verify(
                loginAccessToken,
                password,
                "access_token.revoke",
                context);
        send(
                "DELETE",
                "/api/user/access_tokens/" + accessTokenId,
                null,
                loginAccessToken,
                proof,
                properties.getUserAccessTokenTimeout());
    }

    /**
     * Deletes the signed-in New API account itself, using only that user's own credentials.
     *
     * <p>New API guards account deletion with a step-up proof, so a password verification has to be
     * consumed first: {@code DELETE /api/user/self} answers {@code SECURITY_PROOF_REQUIRED} without
     * the {@code X-Security-Proof} header. The same password then opens the login session, which
     * means the caller needs the plaintext password, not a hash.</p>
     *
     * <p>New API marks the row deleted and revokes every session and access token. The row itself
     * stays, and with it the username: registering that name again is refused with "Username
     * already exists or has been deleted". {@link #hardDeleteUser(long)} is what actually frees it.
     * Two refusals are worth naming: the super administrator cannot delete itself, and an account
     * whose last credential is a third-party binding has no password method to verify with.</p>
     *
     * @param loginAccessToken dashboard access token from {@link #login(String, String)}
     * @param password          plaintext password of that same account, used for the proof
     * @throws NewApiHttpException when New API refuses (for example a root account, or no verifier)
     */
    public void deleteUser(String loginAccessToken, String password) {
        String proof = verify(loginAccessToken, password, "account.delete", null);
        send(
                "DELETE",
                "/api/user/self",
                null,
                loginAccessToken,
                proof,
                properties.getUserAccessTokenTimeout());
    }

    /**
     * Removes a New API user row permanently, releasing its username.
     *
     * <p>Only an administrator can do this, and only through {@code DELETE /api/user/{id}}, which
     * runs {@code HardDeleteUserById}: the row disappears, so the unique index no longer holds the
     * name and a later registration can take it. The endpoint also demands a step-up proof bound to
     * this exact target — the context is part of the signed proof, so a proof for one account
     * cannot be replayed against another.</p>
     *
     * <p>Configuration decides whether this runs at all: without
     * {@link NewApiProperties#hasAdminCredentials()} the caller keeps the soft-deleted row and the
     * username stays reserved. A 404 means the row is already gone, which is the outcome the caller
     * wants.</p>
     *
     * @param newapiUserId id of the New API user to remove
     * @throws NewApiHttpException when the administrator cannot sign in, or New API refuses
     */
    public void hardDeleteUser(long newapiUserId) {
        if (!properties.hasAdminCredentials()) {
            throw new IllegalStateException(
                    "No New API administrator is configured, so a username cannot be freed");
        }
        String adminPassword = properties.getAdminPassword();
        String adminToken = adminAccessToken();
        ObjectNode context = objectMapper.createObjectNode();
        context.put("user_id", newapiUserId);
        String proof = verify(adminToken, adminPassword, "admin.user.delete", context);
        try {
            send(
                    "DELETE",
                    "/api/user/" + newapiUserId,
                    null,
                    adminToken,
                    proof,
                    properties.getUserAccessTokenTimeout());
        } catch (NewApiHttpException missing) {
            if (missing.statusCode() != 404) {
                throw missing;
            }
        } catch (NewApiRejectedException tombstone) {
            /*
             * New API answers "no such row" with HTTP 200 and success=false, so the 404 branch
             * above never fires for it. What reaches here is a tombstone left by a previous
             * self-deletion: the account is already unusable, so there is nothing left to delete.
             * The row itself survives and keeps the username reserved — no endpoint here can
             * release it — so this is reported as done upstream rather than retried forever.
             */
            if (!isMissingRow(tombstone)) {
                throw tombstone;
            }
            log.info("New API user {} was already removed upstream; the deleted row may still "
                    + "hold its username", newapiUserId);
        }
    }

    /**
     * Whether the refusal means "that row is not there", as opposed to a permission or validation
     * error. Matched on GORM's own sentence because New API returns it inside a 200 body, where
     * there is no status code to read.
     */
    private static boolean isMissingRow(RuntimeException failure) {
        String message = failure.getMessage();
        return message != null
                && message.toLowerCase(Locale.ROOT).contains("record not found");
    }

    public Optional<NewApiToken> findExactToken(String pat,
                                                String name,
                                                long expectedUserId) {
        JsonNode response = send(
                "GET",
                "/api/token/search?keyword=%s&p=1&page_size=100".formatted(queryValue(name)),
                null,
                pat,
                null,
                properties.getTokenManagementTimeout());
        List<NewApiToken> matches = new ArrayList<>();
        for (JsonNode item : items(response, "New API token search")) {
            String itemName = text(item, "name");
            long itemUserId = requiredLong(item, "user_id", "New API token");
            if (name.equals(itemName) && itemUserId == expectedUserId) {
                matches.add(new NewApiToken(
                        requiredLong(item, "id", "New API token"),
                        itemUserId,
                        itemName,
                        booleanValue(item, "allow_user_quota_query", false)));
            }
        }
        return exactlyOneToken(matches, "New API relay token '" + name + "'");
    }

    /**
     * 一次拉回全部令牌，建一份「名字 → 最新 id」的索引。
     *
     * <p>存在的原因完全是频控：{@code /api/token/search} 在短时间内几十次请求后会直接
     * {@code 429}，而目录同步一次要为几十个分组建 key、每建一把都得回查 id。逐个查必然撞墙，
     * 而且撞墙时的「查不到」会被误判成「没建成」。拉一页（该站点上限远小于 100）再本地匹配，
     * 请求数与分组数无关。</p>
     *
     * <p>同名多把时取 id 最大的一把：那是最近建的那个，也最可能是有效的。</p>
     */
    public Map<String, Long> tokenIdsByName(String pat) {
        JsonNode response = send(
                "GET",
                "/api/token/search?keyword=&p=1&page_size=100",
                null,
                pat,
                null,
                properties.getTokenManagementTimeout());
        Map<String, Long> byName = new HashMap<>();
        for (JsonNode item : items(response, "New API token search")) {
            String name = text(item, "name");
            if (name == null || name.isBlank()) {
                continue;
            }
            long id = requiredLong(item, "id", "New API token");
            byName.merge(name, id, Math::max);
        }
        return byName;
    }

    /**
     * 按令牌名查 id。
     *
     * <p>刻意用「拉一页全量再本地精确匹配」，不用 {@code keyword=}: 实测 api.demo-relay.online
     * 的 {@code keyword} 是等值匹配，传前缀（如 {@code hub-catalog}）返回 0 条，而传完整名字
     * 才有结果；一旦名字构造规则变了或大小写不同，就永远查不到自己刚建的令牌。全量列表
     * 一页够用（该站点上限远小于 100），本地过滤在任何实现上都稳定。</p>
     *
     * @return 同名令牌里 id 最小的那把；没有则 {@code null}
     */
    public Long findTokenIdByName(String pat, String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        return tokenIdsByName(pat).get(name);
    }

    public void validateAccessToken(String pat) {
        JsonNode response = send(
                "GET",
                "/api/token/?p=1&page_size=1",
                null,
                pat,
                null,
                properties.getTokenManagementTimeout());
        items(response, "New API access token validation");
    }

    /**
     * 当前用户在 New API 上可选的分组名。
     *
     * <p>{@code GET /api/user/self/groups} 需要用户身份，所以要用 PAT 而不是 relay key。
     * 返回值是「分组名 → 描述/倍率」的对象，这里只取键。</p>
     *
     * <p>建分组令牌前问一次这个，是为了把「账号根本无权使用该分组」提前变成一句能看懂的
     * 503，而不是建出一把调用时才 403 的令牌 —— rc.47 的 {@code POST /api/token/}
     * 不校验非 auto 分组的可见性。</p>
     */
    public List<String> fetchUserGroupNames(String pat) {
        JsonNode response = send(
                "GET",
                "/api/user/self/groups",
                null,
                pat,
                null,
                properties.getTokenManagementTimeout());
        JsonNode data = data(response, "New API user groups");
        if (!data.isObject()) {
            throw new LlmInvocationException("New API user groups response was not an object");
        }
        List<String> groups = new ArrayList<>();
        data.fieldNames().forEachRemaining(name -> {
            if (name != null && !name.isBlank()) {
                groups.add(name.strip());
            }
        });
        return groups;
    }

    public void createRelayToken(String pat, String name) {
        createRelayToken(pat, name, resolvedGroup());
    }

    /**
     * Creates a relay token bound to one explicit New API group.
     *
     * <p>Group is a single-valued column on the token, so reaching a model that only exists in
     * another group means having a token for that group. {@code group} must be the real group name
     * from {@code enable_groups} — the reserved value {@code auto} is rejected at request time by
     * some deployments (see {@code docs/new-api-billing.md} 5.1.1).</p>
     */
    public void createRelayToken(String pat, String name, String group) {
        createRelayTokenReturningId(pat, name, group);
    }

    /**
     * 建一把分组 relay token 并返回它的 id。
     *
     * <p>目录同步需要这个 id 才能取回 key（{@code POST /api/token/{id}/key}）并长期保存，
     * 所以单独给一个返回值版本；原来的 {@code void} 签名保留给只关心「建好了没」的调用方。</p>
     *
     * @return 新令牌在上游的 id；站点没回 id 时返回 {@code null}
     */
    public Long createRelayTokenReturningId(String pat, String name, String group) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("name", name);
        body.put("unlimited_quota", true);
        body.put("allow_user_quota_query", true);
        body.put("expired_time", -1);
        body.put("group", group == null || group.isBlank() ? resolvedGroup() : group.strip());
        JsonNode response = send(
                "POST",
                "/api/token/",
                body,
                pat,
                null,
                properties.getTokenManagementTimeout());
        JsonNode data = response.path("data");
        if (data.isObject() && data.hasNonNull("id")) {
            return data.get("id").asLong();
        }
        // 部分部署只回 {"success":true}，没有 id：交给调用方按名字再查一次。
        return null;
    }

    public void updateRelayToken(String pat, long tokenId, String name) {
        updateRelayToken(pat, tokenId, name, resolvedGroup());
    }

    public void updateRelayToken(String pat, long tokenId, String name, String group) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("id", tokenId);
        body.put("name", name);
        body.put("unlimited_quota", true);
        body.put("allow_user_quota_query", true);
        body.put("expired_time", -1);
        body.put("group", group == null || group.isBlank() ? resolvedGroup() : group.strip());
        send(
                "PUT",
                "/api/token/",
                body,
                pat,
                null,
                properties.getTokenManagementTimeout());
    }

    public void deleteRelayToken(String pat, long tokenId) {
        send(
                "DELETE",
                "/api/token/" + tokenId,
                null,
                pat,
                null,
                properties.getTokenManagementTimeout());
    }

    /**
     * 用一把 relay key 列出它所属分组**此刻真的能路由**的模型 id。
     *
     * <p>这是「可用性」的唯一可靠来源。广场 {@code /api/pricing} 给的是配置态分组
     * ({@code enable_groups})，渠道没起、插件没配 {@code model_mapping}、模型没定价时
     * 照样列出来；只有拿该分组的 key 去问 {@code GET /v1/models}，才知道上游这一刻认哪些。</p>
     *
     * @param relayKey 该分组的 relay token（不是 PAT）
     * @return 模型 id 列表，保持上游顺序
     */
    public List<String> fetchModelIdsForKey(String relayKey) {
        JsonNode response = send(
                "GET",
                MODELS_PATH,
                null,
                relayKey,
                null,
                properties.getCatalogTimeout());
        JsonNode data = response.path("data");
        if (!data.isArray()) {
            throw new LlmInvocationException("New API model list response did not contain data");
        }
        List<String> ids = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode item : data) {
            String id = text(item, "id");
            if (id != null && !id.isBlank() && seen.add(id.strip())) {
                ids.add(id.strip());
            }
        }
        return ids;
    }

    public String revealToken(String pat, long tokenId) {        JsonNode response = send(
                "POST",
                "/api/token/%d/key".formatted(tokenId),
                null,
                pat,
                null,
                properties.getTokenManagementTimeout());
        String key = text(data(response, "New API token reveal"), "key");
        if (key == null || key.isBlank()) {
            throw new LlmInvocationException(
                    "New API token reveal response did not contain a key");
        }
        return key;
    }

    public NewApiTokenUsage fetchUsage(String relayKey) {
        try {
            JsonNode response = send(
                    "GET",
                    "/api/usage/token/",
                    null,
                    relayKey,
                    null,
                    properties.getUsageTimeout());
            JsonNode data = data(response, "New API token usage");

            JsonNode userQuota = data.get("user_quota");
            if (userQuota == null || !userQuota.isObject()) {
                throw new ServiceUnavailableException(
                        "New API usage response did not contain user_quota");
            }
            long userTotalAvailable = strictNonNegativeLong(
                    userQuota, "total_available", "New API user quota");
            long userTotalUsed = strictNonNegativeLong(
                    userQuota, "total_used", "New API user quota");
            requireSafeSum(userTotalUsed, userTotalAvailable);

            JsonNode modelLimits = data.get("model_limits");
            boolean unlimitedQuota = booleanValue(data, "unlimited_quota", false);
            return new NewApiTokenUsage(
                    text(data, "name"),
                    tokenUsageQuota(data, "total_granted", unlimitedQuota),
                    strictNonNegativeLong(data, "total_used", "New API token usage"),
                    tokenUsageQuota(data, "total_available", unlimitedQuota),
                    unlimitedQuota,
                    modelLimits == null || modelLimits.isNull()
                            ? objectMapper.createObjectNode()
                            : modelLimits,
                    booleanValue(data, "model_limits_enabled", false),
                    strictNonNegativeLong(data, "expires_at", "New API token usage"),
                    userTotalUsed,
                    userTotalAvailable);
        } catch (ServiceUnavailableException exception) {
            throw exception;
        } catch (NewApiHttpException rejected) {
            // 认证失败必须原样抛出：调用方要靠 401/403 判断「这把 relay key 已经不存在了」
            // （用户自己在 New API 后台删了 Token），从而作废并重建。包成通用的
            // 「usage service is unavailable」会让那个分支永远进不去，用户一直卡在 401。
            if (rejected.isAuthenticationFailure()) {
                throw rejected;
            }
            throw new ServiceUnavailableException("New API usage service is unavailable");
        } catch (RuntimeException exception) {
            throw new ServiceUnavailableException("New API usage service is unavailable");
        }
    }

    /**
     * Reads the caller's own log page.
     *
     * <p>No {@code type} filter is sent on purpose. New API settles a failed async task (video,
     * task relay) by refunding the pre-charged quota and writing a <em>refund</em> row
     * ({@code type=6}); asking only for {@code type=2} silently hid those rows, so a user whose
     * generation failed saw the charge but never the refund. The page therefore carries every
     * kind, and the caller labels them (see {@code TokenConsumptionLogResponse.Item.type}).
     * Pagination stays exact because the filtering happens nowhere else.</p>
     */
    public NewApiConsumptionLogPage fetchConsumptionLogs(String pat, int page, int pageSize) {
        try {
            JsonNode response = send(
                    "GET",
                    "/api/log/self?p=%d&page_size=%d".formatted(page, pageSize),
                    null,
                    pat,
                    null,
                    properties.getUsageTimeout());
            JsonNode data = data(response, "New API consumption logs");
            int responsePage = positiveInt(data, "page", "New API consumption logs");
            int responsePageSize = positiveInt(
                    data, "page_size", "New API consumption logs");
            if (responsePage != page || responsePageSize != pageSize) {
                throw new LlmInvocationException(
                        "New API consumption logs returned unexpected pagination");
            }
            long total = nonNegativeLong(
                    data, "total", "New API consumption logs");
            JsonNode rawItems = data.get("items");
            if (rawItems == null || !rawItems.isArray()) {
                throw new LlmInvocationException(
                        "New API consumption logs response did not contain items");
            }

            List<NewApiConsumptionLog> result = new ArrayList<>();
            for (JsonNode item : rawItems) {
                result.add(consumptionLog(item));
            }
            return new NewApiConsumptionLogPage(
                    responsePage, responsePageSize, total, List.copyOf(result));
        } catch (ServiceUnavailableException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            throw new ServiceUnavailableException(
                    "New API consumption log service is unavailable");
        }
    }

    public long redeemRedemption(String loginAccessToken, String key) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("key", key);
        JsonNode response = send(
                "POST",
                "/api/user/topup",
                body,
                loginAccessToken,
                null,
                properties.getTokenManagementTimeout());
        JsonNode data = data(response, "New API redemption");
        if (!data.isIntegralNumber()) {
            throw new LlmInvocationException(
                    "New API redemption response did not contain a quota");
        }
        BigInteger quota = data.bigIntegerValue();
        if (quota.signum() <= 0 || quota.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0) {
            throw new LlmInvocationException(
                    "New API redemption response contained an invalid quota");
        }
        return quota.longValueExact();
    }

    /**
     * Reads New API's pricing catalogue ({@code GET /api/pricing}).
     *
     * <p>Anonymous by default. When {@link NewApiProperties#hasCatalogCredentials()} is set the
     * request carries {@code Authorization: Bearer <session token>} of that account, which is what
     * a deployment needs once the {@code pricing} header-nav module is switched to
     * {@code requireAuth} — New API then answers 401 to callers without a session.</p>
     *
     * <p>New API filters the plaza by the caller's usable groups, so the response — and therefore
     * the synced local catalogue — covers the groups that account can use; it is not a global
     * model list.</p>
     *
     * <p>Newer New API builds publish {@code /api/v1/model-plaza} with a per-tier table, but the
     * gateway this deployment talks to (v1.0.0-rc.45) has no such route. {@code /api/models/public}
     * is not a public endpoint either: it matches {@code /api/models/:id} and needs admin auth.
     * {@code /api/pricing} is the only catalogue it exposes, so its flat model list is
     * folded into the same {@link NewApiModelPlaza} shape the rest of the module already consumes.
     * New API quota units are converted to USD here:</p>
     *
     * <ul>
     *   <li>{@code quota_type = 0}: USD/token = {@code model_ratio × group_ratio / quotaPerUnit};</li>
     *   <li>{@code quota_type = 1}: USD/request = {@code model_price × group_ratio};</li>
     *   <li>{@code billing_mode} present (tier expressions): the endpoint publishes the expression
     *       instead of a tier table, and its coefficients already are USD per million tokens, so the
     *       price is read from the expression itself ({@link BillingExprPrices}). Deriving it from
     *       {@code model_ratio} instead would print a confidently wrong number for image models.</li>
     * </ul>
     */
    public NewApiModelPlaza fetchModelPlaza() {
        JsonNode response = pricingResponse();
        if (response == null || !response.isObject()) {
            throw new LlmInvocationException(
                    "New API pricing response was not a JSON object");
        }
        JsonNode items = response.get("data");
        if (items == null || !items.isArray()) {
            throw new LlmInvocationException(
                    "New API pricing response did not contain a model list");
        }
        Map<String, BigDecimal> groupRatios = groupRatios(response.get("group_ratio"));

        Map<String, String> groupLabels = groupLabels(response.get("usable_group"));

        Map<String, List<NewApiModelPlaza.Model>> modelsByGroup = new LinkedHashMap<>();
        for (JsonNode item : items) {
            if (item == null || !item.isObject()) {
                continue;
            }
            String name = text(item, "model_name");
            if (name == null || name.isBlank()) {
                continue;
            }
            String platform = firstText(item.get("supported_endpoint_types"));
            // This array is the model's own enable_groups, not the caller's view of it: New API
            // drops whole rows the caller cannot reach, but leaves every group name in place.
            List<String> groups = textValues(item.get("enable_groups"));
            if (groups.isEmpty()) {
                groups = List.of("default");
            }
            for (String group : groups) {
                BigDecimal groupRatio = groupRatios.getOrDefault(group, BigDecimal.ONE);
                modelsByGroup
                        .computeIfAbsent(group, ignored -> new ArrayList<>())
                        .add(new NewApiModelPlaza.Model(
                                name.strip(),
                                platform,
                                pricingFor(item, groupRatio),
                                groups));
            }
        }

        if (modelsByGroup.isEmpty()) {
            throw new LlmInvocationException(
                    "New API pricing response published no models");
        }

        List<NewApiModelPlaza.Group> groups = new ArrayList<>();
        modelsByGroup.forEach((name, models) -> groups.add(
                new NewApiModelPlaza.Group(null, name, null, models)));
        return new NewApiModelPlaza(
                "New API public pricing catalogue",
                groups,
                availableGroups(groupLabels, groupRatios));
    }

    /**
     * Fetches {@code /api/pricing}, signing in when the plaza is not public.
     *
     * <p>The retry exists because a cached session token dies silently: New API revokes it when the
     * account's sessions are pruned, its password changes, or the site caps concurrent sessions.
     * One fresh sign-in is enough to tell "stale token" apart from "the account lost access", and
     * retrying more would only burn sign-in attempts against the upstream limiter.</p>
     */
    private JsonNode pricingResponse() {
        if (!properties.hasCatalogCredentials()) {
            return send("GET", PRICING_PATH, null, null, null, properties.getCatalogTimeout());
        }
        try {
            return send(
                    "GET",
                    PRICING_PATH,
                    null,
                    catalogAccessToken(),
                    null,
                    properties.getCatalogTimeout());
        } catch (NewApiHttpException rejected) {
            if (!rejected.isAuthenticationFailure()) {
                throw rejected;
            }
            log.info("New API rejected the catalogue session; signing in again");
            /*
             * 必须先释放再重登。被拒的那个会话如果只是丢掉引用，它在站点上依然占着槽位，
             * 而每次重登又新建一个 —— 槽位攒满后触发 409 AUTH_SESSION_LIMIT，
             * 登录失败 → 退避 → 重试，自锁在这个循环里。
             * 释放走 releaseSession，内部是 DELETE /api/user/sessions/{sid}。
             */
            releaseSession(SCOPE_CATALOG);
            return send(
                    "GET",
                    PRICING_PATH,
                    null,
                    catalogAccessToken(),
                    null,
                    properties.getCatalogTimeout());
        }
    }

    /** Cached session token of the catalogue account, signing in on first use or after a rejection. */
    /**
     * 目录同步用的登录令牌，带缓存、换新前登出旧的、失败退避。
     *
     * <p>给「为某个分组建令牌」这类管理调用复用。<b>不要在外面直接 {@code login()}</b>：
     * 那样每调用一次就新建一个上游会话，而且不登出旧的 —— 站点的会话数有上限
     * （{@code AUTH_SESSION_LIMIT}，实测 50），攒满之后所有同步全线 409，
     * 而且只能人工去后台清理。</p>
     *
     * <p>实测过这个坑：目录同步每 5 分钟一轮，轮轮都直接 login，把账号的会话槽位耗尽了，
     * 表现是「明明配了账号却永远登不上」。走这条方法之后，一轮同步最多复用一个会话。</p>
     */
    public String catalogAccessTokenForProvisioning() {
        if (!properties.hasCatalogCredentials()) {
            throw new ServiceUnavailableException(
                    "目录同步账号未配置（NEW_API_CATALOG_USERNAME / NEW_API_CATALOG_PASSWORD），"
                            + "无法为分组创建令牌");
        }
        return catalogAccessToken();
    }

    /**
     * 一个账号的会话槽位。可变状态集中在这里，策略只写一遍。
     */
    private static final class SessionSlot {
        private NewApiLoginSession session;
        private long expiresAtEpochSecond;
        private int failures;
        private long blockedUntilMillis;
        private String lastError;

        boolean usable(long nowSeconds) {
            return session != null
                    && session.accessToken() != null
                    && !session.accessToken().isBlank()
                    && (expiresAtEpochSecond <= 0
                            || nowSeconds < expiresAtEpochSecond - SESSION_EXPIRY_MARGIN_SECONDS);
        }
    }

    /**
     * 取（或创建）某个账号的上游登录会话 —— <b>本项目唯一的登录入口</b>。
     *
     * <p>四条策略都在这里，调用方不需要也不应该自己 {@code login(...)}：</p>
     * <ol>
     *   <li><b>复用</b>：未过期的会话绝不重新登录。站点每登录一次就占一个槽位，上限 50。</li>
     *   <li><b>换新前回收</b>：用 {@code DELETE /api/user/sessions/{sid}} 把旧会话删掉，
     *       而不是 {@code /api/user/logout}（普通账号实测一律 403，等于什么都没做）。</li>
     *   <li><b>登录后清遗留</b>：把本服务上一代进程留下的会话删掉 —— 进程重启后 sid 就丢了，
     *       不清就永远回收不了，每重启一次白占一个槽位。</li>
     *   <li><b>失败退避</b>：1/2/4/8/16/30 分钟。目录同步每 5 分钟一轮，不退避就只会
     *       把日志刷满，还会把上游的登录频率限制撞得更死。</li>
     * </ol>
     *
     * @param scope    会话槽位键，见 {@link #SCOPE_CATALOG} / {@link #SCOPE_ADMIN} / {@link #userScope}
     * @param username 上游账号
     * @param password 上游密码
     */
    public NewApiLoginSession session(String scope, String username, String password) {
        String key = scope == null || scope.isBlank() ? "default" : scope.strip();
        SessionSlot slot = sessions.computeIfAbsent(key, ignored -> new SessionSlot());
        // 锁的是槽位，不是整个类：不同账号的登录互不阻塞。
        synchronized (slot) {
            if (slot.usable(nowSeconds())) {
                return slot.session;
            }
            if (System.currentTimeMillis() < slot.blockedUntilMillis) {
                throw new ServiceUnavailableException(
                        "New API sign-in for '" + key + "' is backing off after a failure: "
                                + slot.lastError);
            }
            // 换新之前先把旧会话释放掉 —— 不释放就等于一次调用漏掉一个槽位。
            if (slot.session != null) {
                logout(slot.session.accessToken(), slot.session.sessionId());
                slot.session = null;
                slot.expiresAtEpochSecond = 0L;
            }
            try {
                NewApiLoginSession fresh = login(username, password);
                slot.session = fresh;
                slot.expiresAtEpochSecond = fresh.expiresAtEpochSecond() > 0
                        ? fresh.expiresAtEpochSecond()
                        : nowSeconds() + UNKNOWN_SESSION_TTL_SECONDS;
                slot.failures = 0;
                slot.blockedUntilMillis = 0L;
                slot.lastError = null;
                pruneOwnStaleSessions(fresh.accessToken(), fresh.sessionId());
                return fresh;
            } catch (RuntimeException failure) {
                slot.failures += 1;
                long minutes = Math.min(MAX_SIGN_IN_BACKOFF_MINUTES,
                        1L << Math.min(slot.failures - 1, 5));
                slot.blockedUntilMillis = System.currentTimeMillis() + minutes * 60_000L;
                slot.lastError = describeLoginFailure(failure);
                log.warn("New API sign-in for '{}' failed ({}); next attempt in {} min",
                        key, slot.lastError, minutes);
                throw new ServiceUnavailableException(
                        "New API sign-in for '" + key + "' failed: " + slot.lastError);
            }
        }
    }

    /**
     * 把一次「已经发生的」登录收编进统一槽位。
     *
     * <p>注册与"占名校验"这类流程必须先拿到 {@code userId} 才知道槽位键，所以它们只能先
     * {@code login(...)} 再登记。登记之后，这个账号后续的 {@link #session} 调用会直接复用
     * 同一条会话 —— 否则每次「注册 → 首次登录」都会多出一条谁也不认的会话，只能等下一次
     * 登录时被当作遗留清掉。</p>
     *
     * <p>槽位上已有会话时先把它回收，语义与换新一致。</p>
     */
    public void adoptSession(String scope, NewApiLoginSession session) {
        if (session == null || session.accessToken() == null || session.accessToken().isBlank()) {
            return;
        }
        String key = scope == null || scope.isBlank() ? "default" : scope.strip();
        SessionSlot slot = sessions.computeIfAbsent(key, ignored -> new SessionSlot());
        synchronized (slot) {
            if (slot.session != null
                    && !slot.session.accessToken().equals(session.accessToken())) {
                logout(slot.session.accessToken(), slot.session.sessionId());
            }
            slot.session = session;
            slot.expiresAtEpochSecond = session.expiresAtEpochSecond() > 0
                    ? session.expiresAtEpochSecond()
                    : nowSeconds() + UNKNOWN_SESSION_TTL_SECONDS;
            slot.failures = 0;
            slot.blockedUntilMillis = 0L;
            slot.lastError = null;
        }
    }

    /**
     * 丢掉某个账号的缓存会话并登出它。
     *
     * <p>调用时机是「这个令牌被上游拒绝了」：不释放的话下一次登录会再占一个槽位，
     * 而被拒的那个永远不会回收。</p>
     */
    public void releaseSession(String scope) {
        String key = scope == null || scope.isBlank() ? "default" : scope.strip();
        SessionSlot slot = sessions.get(key);
        if (slot == null) {
            return;
        }
        synchronized (slot) {
            if (slot.session != null) {
                logout(slot.session.accessToken(), slot.session.sessionId());
                slot.session = null;
            }
            slot.expiresAtEpochSecond = 0L;
        }
    }

    /** 目录同步用的会话令牌（缓存）。 */
    private String catalogAccessToken() {
        return session(SCOPE_CATALOG,
                properties.getCatalogUsername(), properties.getCatalogPassword()).accessToken();
    }

    /** 管理员会话令牌（缓存）。 */
    private String adminAccessToken() {
        return session(SCOPE_ADMIN,
                properties.getAdminUsername(), properties.getAdminPassword()).accessToken();
    }

    private static long nowSeconds() {
        return System.currentTimeMillis() / 1000L;
    }

    /** 释放一个不再使用的登录会话；站点不认这个令牌时静默跳过。 */
    /**
     * 释放一个上游登录会话。
     *
     * <p>站点的登录会话有硬上限（{@code AUTH_SESSION_LIMIT}，实测 50）。每登录一次就占一个槽位，
     * 而<b>槽位不会因为不用就自动释放</b> —— 攒满之后这个账号连官方后台都进不去，
     * 只能人工去清理。所以「用完就释放」不是礼节，是必须。</p>
     *
     * <p><b>普通账号不能走 {@code /api/user/logout}</b>：该接口实测一律 403
     * {@code AUTH_INSUFFICIENT_PRIVILEGE}，看起来「成功失败都静默」其实一次都没释放过。
     * 真正有效的是 {@code DELETE /api/user/sessions/{sid}}（实测 200 + {@code revoked_sid}），
     * 所以这里优先按 sid 删，拿不到 sid 才退回 logout。</p>
     */
    public void logout(String accessToken, String sessionId) {
        if (sessionId != null && !sessionId.isBlank()) {
            try {
                send("DELETE", "/api/user/sessions/" + sessionId.strip(), null, accessToken,
                        null, properties.getCatalogTimeout());
                return;
            } catch (RuntimeException ignored) {
                // 落到下面的 logout 再试一次：不同版本对这两个接口的权限要求不一样。
            }
        }
        logoutQuietly(accessToken);
    }

    /** 兼容没有 sid 的调用方；释放能力取决于该部署是否允许 logout。 */
    public void logout(String accessToken) {
        logoutQuietly(accessToken);
    }

    /**
     * 清掉本服务自己在上一代进程里留下的会话。
     *
     * <p>进程内只记得「当前这一个」会话的 sid；容器一重启，旧会话的 sid 就丢了 ——
     * 于是每重启一次就白占一个槽位，攒到上限后连登录都会被 409 拒掉。
     * 这里在登录成功后列一次会话，把**不是当前这个、且客户端标识确实是本服务**的旧会话删掉。</p>
     *
     * <p>只认 {@code Java-http-client} 开头的 User-Agent：运维用浏览器登录同一个账号时
     * UA 是浏览器，不会被误踢。失败一律静默 —— 这是自愈，不是主流程。</p>
     *
     * <p>目录账号与普通用户账号都调这里。两者是同一类问题：进程内的 sid 随重启丢失，
     * 旧会话就再也回收不了，只能靠下一次登录时顺手清掉。</p>
     */
    public void pruneOwnStaleSessions(String token, String keepSid) {
        if (token == null || token.isBlank()) {
            return;
        }
        try {
            JsonNode response = send("GET", "/api/user/sessions", null, token, null,
                    properties.getCatalogTimeout());
            JsonNode items = response.path("data");
            if (!items.isArray()) {
                return;
            }
            int removed = 0;
            for (JsonNode item : items) {
                String sid = text(item, "sid");
                String agent = text(item, "user_agent");
                if (sid == null || sid.isBlank() || sid.equals(keepSid)) {
                    continue;
                }
                if (item.path("current").asBoolean(false)) {
                    continue;
                }
                if (agent == null || !agent.startsWith("Java-http-client")) {
                    // 不是本服务建的会话（例如运维用浏览器登录这个账号），不要动。
                    continue;
                }
                // 多副本安全阀：另一个实例的会话同样是 Java-http-client，但它还活着。
                // 用「最近活跃」判断——刚活跃过就当成活的副本，别踢它，否则两家会互踢成登录风暴
                // （站点还限登录频率，一互踢就双双 429）。
                long lastActive = item.path("last_active_at").asLong(0L);
                if (lastActive > 0 && nowSeconds() - lastActive < PEER_SESSION_GRACE_SECONDS) {
                    continue;
                }
                logout(token, sid);
                removed++;
            }
            if (removed > 0) {
                log.info("Released {} stale New API catalogue session(s) left by earlier runs",
                        removed);
            }
        } catch (RuntimeException ignored) {
            // 列表接口不可用就跳过：少清一次只是多占一个槽位，不该影响同步。
        }
    }

    private void logoutQuietly(String accessToken) {
        if (accessToken == null || accessToken.isBlank()) {
            return;
        }
        try {
            send("GET", "/api/user/logout", null, accessToken, null,
                    properties.getCatalogTimeout());
        } catch (RuntimeException ignored) {
            // 会话已经过期或被踢掉，本来也占不到槽位了。
        }
    }

    /**
     * 把登录失败翻译成能照做的原因。
     *
     * <p>这个站点有两种完全不同的「登录进不去」，处置方式相反，必须分开：</p>
     *
     * <table>
     *   <tr><th>上游返回</th><th>含义</th><th>该怎么办</th></tr>
     *   <tr><td>{@code 429 AUTH_SESSION_ISSUANCE_LIMIT}</td>
     *       <td><b>签发太频繁</b>（短时间内登录次数超限）</td>
     *       <td>等一会儿就好，**不要**去清会话</td></tr>
     *   <tr><td>{@code 409 AUTH_SESSION_LIMIT}</td>
     *       <td>该账号的<b>会话数量</b>真的满了</td>
     *       <td>去后台清理旧会话，或调高上限</td></tr>
     * </table>
     *
     * <p>曾经这里的判断是 {@code message.contains("AUTH_SESSION_LIMIT") || statusCode == 409}：
     * 前缀子串匹配不到 {@code AUTH_SESSION_ISSUANCE_LIMIT}（中间多了 {@code _ISSUANCE}），
     * 于是全靠「任何 409 都算会话上限」兜着。结果运维照着提示清完会话、依然报同样的错——
     * 因为真正的原因是登录频率，跟会话数无关。</p>
     */
    private static String describeLoginFailure(RuntimeException failure) {
        String message = failure.getMessage() == null ? "" : failure.getMessage();
        String businessCode = failure instanceof NewApiRejectedException rejected
                ? rejected.businessCode()
                : null;
        Integer status = failure instanceof NewApiHttpException http ? http.statusCode() : null;

        if (isSessionIssuanceLimit(businessCode, message, status)) {
            return "上游账号的登录请求太频繁（AUTH_SESSION_ISSUANCE_LIMIT），"
                    + "系统会退避后自动重试；这不是会话数满，无需清理会话";
        }
        if (isSessionCountLimit(businessCode, message, status)) {
            return "上游账号的登录会话数已达上限（AUTH_SESSION_LIMIT）。"
                    + "请在 New API 后台清理该账号的旧会话（或调高会话上限）后再同步";
        }
        return message.isBlank() ? failure.getClass().getSimpleName() : message;
    }

    /** 签发频率限制：短时间内登录次数太多，等一会儿就好。 */
    private static boolean isSessionIssuanceLimit(String businessCode, String message,
                                                 Integer status) {
        return contains(businessCode, "AUTH_SESSION_ISSUANCE_LIMIT")
                || contains(message, "AUTH_SESSION_ISSUANCE_LIMIT")
                // 429 只可能是「太快了」，不可能是会话数量满。
                || (status != null && status == 429);
    }

    /** 会话数量限制：真的攒满了，需要人工介入。 */
    private static boolean isSessionCountLimit(String businessCode, String message,
                                              Integer status) {
        if (isSessionIssuanceLimit(businessCode, message, status)) {
            return false;
        }
        return contains(businessCode, "AUTH_SESSION_LIMIT")
                || contains(message, "AUTH_SESSION_LIMIT")
                // 409 保留作兜底，但必须排除签发频率（上面已经拦掉）。
                || (status != null && status == 409);
    }

    private static boolean contains(String haystack, String needle) {
        return haystack != null && haystack.contains(needle);
    }

    /**
     * Reads {@code usable_group} ({@code name: description}) into the selectable-group catalogue.
     *
     * <p>Anonymous callers get the site-wide user-selectable groups, which is exactly the list a
     * relay may pick from. A group missing here is not offered to users even if some model is
     * served in it, so it must not become a routing candidate.</p>
     */
    private static Map<String, String> groupLabels(JsonNode node) {
        Map<String, String> labels = new LinkedHashMap<>();
        if (node == null || !node.isObject()) {
            return labels;
        }
        node.fields().forEachRemaining(entry -> {
            String name = entry.getKey();
            if (name == null || name.isBlank()) {
                return;
            }
            JsonNode value = entry.getValue();
            if (value == null || value.isNull()) {
                labels.put(name, null);
            } else if (value.isTextual()) {
                labels.put(name, value.textValue());
            } else {
                labels.put(name, text(value, "desc"));
            }
        });
        return labels;
    }

    private static List<NewApiModelPlaza.GroupInfo> availableGroups(Map<String, String> labels,
                                                                   Map<String, BigDecimal> ratios) {
        Set<String> names = new LinkedHashSet<>(labels.keySet());
        names.addAll(ratios.keySet());
        List<NewApiModelPlaza.GroupInfo> result = new ArrayList<>(names.size());
        for (String name : names) {
            result.add(new NewApiModelPlaza.GroupInfo(name, labels.get(name), ratios.get(name)));
        }
        return result;
    }

    private static Map<String, BigDecimal> groupRatios(JsonNode node) {
        Map<String, BigDecimal> ratios = new LinkedHashMap<>();
        if (node == null || !node.isObject()) {
            return ratios;
        }
        node.fields().forEachRemaining(entry -> {
            JsonNode value = entry.getValue();
            if (value != null && value.isNumber()) {
                ratios.put(entry.getKey(), value.decimalValue());
            }
        });
        return ratios;
    }

    private static List<String> textValues(JsonNode node) {
        List<String> values = new ArrayList<>();
        if (node == null || !node.isArray()) {
            return values;
        }
        for (JsonNode value : node) {
            if (value != null && value.isTextual() && !value.textValue().isBlank()) {
                values.add(value.textValue().strip());
            }
        }
        return values;
    }

    private static String firstText(JsonNode node) {
        List<String> values = textValues(node);
        return values.isEmpty() ? null : values.get(0);
    }

    /**
     * Converts one {@code /api/pricing} entry into the plaza pricing shape, expressed in USD.
     * Returns {@code null} when New API publishes no usable price for the model.
     */
    private NewApiModelPlaza.Pricing pricingFor(JsonNode item, BigDecimal groupRatio) {
        String billingMode = text(item, "billing_mode");
        if (billingMode != null && !billingMode.isBlank()) {
            return expressionPricing(
                    billingMode.strip(), text(item, "billing_expr"), groupRatio);
        }

        int quotaType = item.path("quota_type").asInt(0);
        if (quotaType == 1) {
            BigDecimal modelPrice = decimalOrNull(item, "model_price");
            if (modelPrice == null || modelPrice.signum() <= 0) {
                return null;
            }
            return new NewApiModelPlaza.Pricing(
                    null,
                    null, null, null, null, null, null, null,
                    modelPrice.multiply(groupRatio),
                    List.of());
        }

        BigDecimal ratio = decimalOrNull(item, "model_ratio");
        if (ratio == null || ratio.signum() <= 0) {
            return null;
        }
        BigDecimal quotaPerUnit = properties.getQuotaPerUnit();
        if (quotaPerUnit == null || quotaPerUnit.signum() <= 0) {
            quotaPerUnit = new BigDecimal("500000");
        }
        BigDecimal inputPrice = ratio
                .multiply(groupRatio)
                .divide(quotaPerUnit, 12, RoundingMode.HALF_UP);
        return new NewApiModelPlaza.Pricing(
                null,
                inputPrice,
                scaledBy(inputPrice, decimalOrNull(item, "completion_ratio")),
                scaledBy(inputPrice, decimalOrNull(item, "create_cache_ratio")),
                null,
                scaledBy(inputPrice, decimalOrNull(item, "cache_ratio")),
                null,
                null,
                null,
                List.of());
    }

    /**
     * Reads a tier expression into the price shape this plaza keeps.
     *
     * <p>New API publishes {@code billing_expr} for dynamically billed models but never publishes the
     * evaluated tier table. The expression is still readable: its coefficients are USD per million
     * tokens, so each one is divided back down to USD per token, which is what the rest of the module
     * expects. Context-length conditions become intervals, and the first (cheapest-context) tier is
     * also reported as the model's headline price. An expression that depends on wall-clock windows or
     * request rules cannot be answered from a catalogue, so it stays unpriced instead of guessed.</p>
     */
    private NewApiModelPlaza.Pricing expressionPricing(
            String billingMode, String expression, BigDecimal groupRatio) {
        List<BillingExprPrices.Tier> tiers = BillingExprPrices.tiers(expression);
        if (tiers.isEmpty()) {
            return new NewApiModelPlaza.Pricing(
                    billingMode, null, null, null, null, null, null, null, null, List.of());
        }
        BillingExprPrices.Coefficients leading = tiers.get(0).coefficients();
        List<NewApiModelPlaza.Interval> intervals = tiers.size() < 2
                ? List.of()
                : tiers.stream().map(tier -> intervalOf(tier, groupRatio)).toList();
        return new NewApiModelPlaza.Pricing(
                billingMode,
                perToken(leading.input(), groupRatio),
                perToken(leading.output(), groupRatio),
                perToken(leading.cacheWrite(), groupRatio),
                perToken(leading.cacheWrite1h(), groupRatio),
                perToken(leading.cacheRead(), groupRatio),
                perToken(leading.imageInput(), groupRatio),
                perToken(leading.imageOutput(), groupRatio),
                perRequest(leading.perRequest(), groupRatio),
                intervals);
    }

    private static NewApiModelPlaza.Interval intervalOf(
            BillingExprPrices.Tier tier, BigDecimal groupRatio) {
        BillingExprPrices.Coefficients coefficients = tier.coefficients();
        return new NewApiModelPlaza.Interval(
                tier.minTokens(),
                tier.maxTokens(),
                perToken(coefficients.input(), groupRatio),
                perToken(coefficients.output(), groupRatio),
                perToken(coefficients.cacheWrite(), groupRatio),
                perToken(coefficients.cacheWrite1h(), groupRatio),
                perToken(coefficients.cacheRead(), groupRatio),
                perRequest(coefficients.perRequest(), groupRatio));
    }

    /** USD per million tokens to USD per token, with the group ratio applied first. */
    private static BigDecimal perToken(BigDecimal usdPerMillion, BigDecimal groupRatio) {
        return usdPerMillion == null
                ? null
                : usdPerMillion.multiply(groupRatio).divide(ONE_MILLION, 12, RoundingMode.HALF_UP);
    }

    private static BigDecimal perRequest(BigDecimal usd, BigDecimal groupRatio) {
        return usd == null ? null : usd.multiply(groupRatio);
    }

    private static BigDecimal scaledBy(BigDecimal price, BigDecimal factor) {
        return factor == null ? null : price.multiply(factor);
    }

    private NewApiConsumptionLog consumptionLog(JsonNode item) {
        // New API keeps the money direction in `type`, not in the sign of `quota`. Anything
        // outside the documented range would be a contract break, so it is rejected rather than
        // silently rendered as a consume row.
        long type = strictNonNegativeLong(item, "type", "New API consumption log");
        if (type < 1 || type > 7) {
            throw new LlmInvocationException(
                    "New API consumption log contained an unexpected type");
        }
        return new NewApiConsumptionLog(
                requiredLong(item, "id", "New API consumption log"),
                (int) type,
                requiredTimestamp(item, "created_at", "New API consumption log"),
                textOrDefault(item, "model_name", ""),
                textOrDefault(item, "token_name", ""),
                strictNonNegativeLong(item, "quota", "New API consumption log"),
                strictNonNegativeLong(
                        item, "prompt_tokens", "New API consumption log"),
                strictNonNegativeLong(
                        item, "completion_tokens", "New API consumption log"),
                strictNonNegativeLong(item, "use_time", "New API consumption log"),
                booleanValue(item, "is_stream", false));
    }

    private ObjectNode loginBody(String username, String password) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("username", username);
        PasswordPayload payload = passwordPayload(password);
        if (payload.encrypted()) {
            body.put("password_encrypted", payload.value());
            body.put("encryption_key_id", payload.keyId());
        } else {
            body.put("password", password);
        }
        return body;
    }

    private String verify(String loginAccessToken,
                          String password,
                          String scope,
                          JsonNode context) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("scope", scope);
        body.put("method", "password");
        PasswordPayload payload = passwordPayload(password);
        if (payload.encrypted()) {
            body.put("password_encrypted", payload.value());
            body.put("encryption_key_id", payload.keyId());
        } else {
            body.put("password", password);
        }
        // Scopes that carry no parameters must arrive with the field absent, not null. New API
        // decodes the context into json.RawMessage: the literal null is a non-empty raw value, so
        // {"context":null} fails the "must be a JSON object" check and the whole call is refused
        // with SECURITY_CONTEXT_INVALID. Account deletion has no context, so this matters there.
        if (context != null && !context.isNull()) {
            body.set("context", context);
        }
        JsonNode response = send(
                "POST",
                "/api/verify",
                body,
                loginAccessToken,
                null,
                properties.getUserAccessTokenTimeout());
        String proof = text(data(response, "New API verification"), "proof_token");
        if (proof == null || proof.isBlank()) {
            throw new LlmInvocationException(
                    "New API verification response did not contain a proof token");
        }
        return proof;
    }

    private PasswordPayload passwordPayload(String password) {
        if (password == null || password.isBlank()) {
            throw new ServiceUnavailableException("New API password is empty");
        }
        JsonNode response = send(
                "GET",
                "/api/user/login/encryption-key",
                null,
                null,
                null,
                properties.getLoginTimeout());
        JsonNode data = data(response, "New API password encryption key");
        boolean enabled = booleanValue(data, "enabled", false);
        if (!enabled) {
            return new PasswordPayload(false, null, password);
        }
        String keyId = text(data, "kid");
        String publicKey = text(data, "public_key");
        if (keyId == null || keyId.isBlank() || publicKey == null || publicKey.isBlank()) {
            throw new LlmInvocationException(
                    "New API password encryption is enabled but its public key is missing");
        }
        return new PasswordPayload(true, keyId, encryptPasswordV2(password, keyId, publicKey));
    }

    private String encryptPasswordV2(String password, String keyId, String publicKeyPem) {
        try {
            PublicKey publicKey = parsePublicKey(publicKeyPem);
            byte[] aesKey = new byte[AES_KEY_BYTES];
            byte[] nonce = new byte[NONCE_BYTES];
            secureRandom.nextBytes(aesKey);
            secureRandom.nextBytes(nonce);

            Cipher rsa = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
            OAEPParameterSpec oaep = new OAEPParameterSpec(
                    "SHA-256",
                    "MGF1",
                    MGF1ParameterSpec.SHA256,
                    new PSource.PSpecified(PASSWORD_V2_LABEL.getBytes(StandardCharsets.UTF_8)));
            rsa.init(Cipher.ENCRYPT_MODE, publicKey, oaep);
            byte[] wrappedKey = rsa.doFinal(aesKey);

            Cipher aes = Cipher.getInstance("AES/GCM/NoPadding");
            aes.init(Cipher.ENCRYPT_MODE,
                    new SecretKeySpec(aesKey, "AES"),
                    new GCMParameterSpec(TAG_BITS, nonce));
            aes.updateAAD((PASSWORD_V2_LABEL + ":" + keyId).getBytes(StandardCharsets.UTF_8));
            byte[] ciphertext = aes.doFinal(password.getBytes(StandardCharsets.UTF_8));

            Base64.Encoder base64 = Base64.getEncoder();
            return "v2.%s.%s.%s".formatted(
                    base64.encodeToString(wrappedKey),
                    base64.encodeToString(nonce),
                    base64.encodeToString(ciphertext));
        } catch (GeneralSecurityException exception) {
            throw new LlmInvocationException(
                    "Unable to encrypt the New API password", exception);
        }
    }

    private static PublicKey parsePublicKey(String pem) throws GeneralSecurityException {
        String normalized = pem
                .replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "")
                .replaceAll("\\s+", "");
        byte[] der = Base64.getDecoder().decode(normalized);
        return KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der));
    }

    private JsonNode send(String method,
                          String path,
                          JsonNode body,
                          String bearerToken,
                          String securityProof,
                          Duration timeout) {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(path))
                .timeout(timeout)
                .header("Accept", CONTENT_TYPE);
        if (bearerToken != null && !bearerToken.isBlank()) {
            request.header("Authorization", "Bearer " + bearerToken);
        }
        if (securityProof != null && !securityProof.isBlank()) {
            request.header("X-Security-Proof", securityProof);
        }
        if (body != null) {
            request.header("Content-Type", CONTENT_TYPE);
            request.method(method, HttpRequest.BodyPublishers.ofString(
                    serialize(body), StandardCharsets.UTF_8));
        } else {
            request.method(method, HttpRequest.BodyPublishers.noBody());
        }

        HttpResponse<String> response;
        try {
            response = httpClient.send(
                    request.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (java.net.http.HttpTimeoutException exception) {
            throw new ServiceUnavailableException("New API request timed out");
        } catch (IOException exception) {
            throw new ServiceUnavailableException("New API is unavailable");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new ServiceUnavailableException("New API request was interrupted");
        }

        JsonNode node = parse(response.body(), path);
        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            throw new NewApiHttpException(
                    status,
                    "New API request failed at %s (HTTP %d)%s"
                            .formatted(pathOnly(path), status, responseMessage(node)));
        }
        requireBusinessSuccess(node, path);
        return node;
    }

    private JsonNode parse(String body, String path) {
        if (body == null || body.isBlank()) {
            return objectMapper.getNodeFactory().nullNode();
        }
        try {
            return objectMapper.readTree(body);
        } catch (JsonProcessingException exception) {
            throw new LlmInvocationException(
                    "New API returned an invalid JSON response at " + pathOnly(path), exception);
        }
    }

    private static void requireBusinessSuccess(JsonNode node, String path) {
        if (node == null || !node.isObject()) {
            return;
        }
        JsonNode success = node.get("success");
        if (success != null && success.isBoolean() && !success.booleanValue()) {
            throw new NewApiRejectedException(
                    "New API rejected the request at " + pathOnly(path)
                            + responseMessage(node),
                    businessCode(node));
        }
        JsonNode code = node.get("code");
        if (code != null && code.isBoolean() && !code.booleanValue()) {
            throw new NewApiRejectedException(
                    "New API rejected the request at " + pathOnly(path)
                            + responseMessage(node),
                    businessCode(node));
        }
    }

    /**
     * 上游业务码：{@code {"code":"AUTH_SESSION_ISSUANCE_LIMIT","success":false}} 里的那个 code。
     *
     * <p>只在 {@code success:false} 时取，避免把正常响应里另有含义的 code 字段读进来。</p>
     */
    private static String businessCode(JsonNode node) {
        JsonNode code = node.get("code");
        if (code == null || !code.isTextual()) {
            return null;
        }
        String value = code.textValue();
        return value == null || value.isBlank() ? null : value.strip();
    }

    /**
     * 把上游错误体的可读信息拼成 {@code ": ..."} 后缀。
     *
     * <p><b>必须带上 {@code code}。</b>这个站点的两种「登录进不去」只在业务码上区分：</p>
     * <ul>
     *   <li>{@code 429 AUTH_SESSION_ISSUANCE_LIMIT} — 登录太频繁，等一会儿就好；</li>
     *   <li>{@code 409 AUTH_SESSION_LIMIT} — 会话数真的满了，要去后台清理。</li>
     * </ul>
     * <p>它们的 {@code message} 分别只是 {@code "Too Many Requests"} 和 {@code "Conflict"}，
     * 光看消息完全分不出是哪一种。之前这里只取 message，导致前者被当成后者，运维照着
     * 「请清理会话」的提示操作完依然报错。</p>
     */
    private static String responseMessage(JsonNode node) {
        if (node == null || !node.isObject()) {
            return "";
        }
        StringBuilder suffix = new StringBuilder();
        JsonNode code = node.get("code");
        if (code != null && code.isTextual() && !code.textValue().isBlank()) {
            suffix.append(" [").append(code.textValue().strip()).append(']');
        }
        JsonNode message = node.get("message");
        if (message != null && message.isTextual() && !message.textValue().isBlank()) {
            String normalized = message.textValue().replaceAll("\\s+", " ").strip();
            if (normalized.length() > MAX_ERROR_LENGTH) {
                normalized = normalized.substring(0, MAX_ERROR_LENGTH);
            }
            suffix.append(": ").append(normalized);
        }
        return suffix.toString();
    }

    private JsonNode data(JsonNode response, String operation) {
        if (response == null || !response.isObject()) {
            throw new LlmInvocationException(operation + " response was not a JSON object");
        }
        JsonNode data = response.get("data");
        if (data == null || data.isNull()) {
            throw new LlmInvocationException(operation + " response did not contain data");
        }
        return data;
    }

    private IteratorLike items(JsonNode response, String operation) {
        JsonNode data = data(response, operation);
        JsonNode items = data.get("items");
        if (items == null || !items.isArray()) {
            throw new LlmInvocationException(operation + " response did not contain items");
        }
        return new IteratorLike(items);
    }

    private static Optional<NewApiToken> exactlyOneToken(
            List<NewApiToken> matches, String description) {
        if (matches.size() > 1) {
            throw new LlmInvocationException(
                    "New API returned more than one exact match for " + description);
        }
        return matches.stream().findFirst();
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value != null && value.isTextual() ? value.textValue() : null;
    }

    private static String textOrDefault(JsonNode node, String field, String fallback) {
        String value = text(node, field);
        return value == null || value.isBlank() ? fallback : value.strip();
    }

    private static boolean booleanValue(JsonNode node, String field, boolean fallback) {
        JsonNode value = node == null ? null : node.get(field);
        if (value == null || value.isNull()) {
            return fallback;
        }
        if (!value.isBoolean()) {
            throw new LlmInvocationException(
                    "New API response field '" + field + "' was not a boolean");
        }
        return value.booleanValue();
    }

    private static long requiredLong(JsonNode node, String field, String description) {
        long value = strictNonNegativeLong(node, field, description);
        if (value <= 0) {
            throw new LlmInvocationException(
                    description + " response field '" + field + "' was not positive");
        }
        return value;
    }

    private static long strictNonNegativeLong(JsonNode node,
                                              String field,
                                              String description) {
        JsonNode value = node == null ? null : node.get(field);
        if (value == null || !value.isIntegralNumber()) {
            throw new ServiceUnavailableException(
                    description + " response field '" + field + "' was missing or invalid");
        }
        BigInteger integer = value.bigIntegerValue();
        if (integer.signum() < 0 || integer.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0) {
            throw new ServiceUnavailableException(
                    description + " response field '" + field + "' was outside the valid range");
        }
        return integer.longValueExact();
    }

    private static long requiredTimestamp(JsonNode node,
                                          String field,
                                          String description) {
        long value = requiredLong(node, field, description);
        try {
            Instant.ofEpochSecond(value);
        } catch (DateTimeException exception) {
            throw new LlmInvocationException(
                    description + " response field '" + field
                            + "' was outside the timestamp range");
        }
        return value;
    }

    private static long tokenUsageQuota(JsonNode node,
                                        String field,
                                        boolean unlimitedQuota) {
        JsonNode value = node == null ? null : node.get(field);
        if (value == null || !value.isIntegralNumber()) {
            throw new ServiceUnavailableException(
                    "New API token usage response field '" + field
                            + "' was missing or invalid");
        }
        BigInteger integer = value.bigIntegerValue();
        if (integer.signum() < 0 || integer.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0) {
            if (unlimitedQuota) {
                return 0L;
            }
            throw new ServiceUnavailableException(
                    "New API token usage response field '" + field
                            + "' was outside the valid range");
        }
        return integer.longValueExact();
    }

    private static long nonNegativeLong(JsonNode node,
                                        String field,
                                        String description) {
        return strictNonNegativeLong(node, field, description);
    }

    private static int positiveInt(JsonNode node,
                                   String field,
                                   String description) {
        long value = requiredLong(node, field, description);
        if (value > Integer.MAX_VALUE) {
            throw new ServiceUnavailableException(
                    description + " response field '" + field
                            + "' was outside the valid range");
        }
        return (int) value;
    }

    private static BigDecimal decimalOrNull(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value != null && value.isNumber() ? value.decimalValue() : null;
    }

    private static Long optionalLong(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isIntegralNumber()) {
            throw new LlmInvocationException(
                    "New API response field '" + field + "' was not an integer");
        }
        BigInteger integer = value.bigIntegerValue();
        if (integer.signum() < 0 || integer.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0) {
            throw new LlmInvocationException(
                    "New API response field '" + field + "' was outside the valid range");
        }
        return integer.longValueExact();
    }

    private static void requireSafeSum(long used, long available) {
        try {
            Math.addExact(used, available);
        } catch (ArithmeticException exception) {
            throw new ServiceUnavailableException(
                    "New API user quota total is outside the valid range");
        }
    }

    private String resolvedGroup() {
        String group = properties.getGroup();
        return group == null || group.isBlank() ? "default" : group.strip();
    }

    private URI uri(String path) {
        String baseUrl = properties.resolvedBaseUrl();
        if (baseUrl.isBlank()) {
            throw new ServiceUnavailableException("New API base URL is not configured");
        }
        return URI.create(baseUrl + path);
    }

    private String serialize(JsonNode body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException exception) {
            throw new LlmInvocationException("Unable to serialize a New API request", exception);
        }
    }

    private static String queryValue(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String pathOnly(String path) {
        int query = path.indexOf('?');
        return query < 0 ? path : path.substring(0, query);
    }

    private record PasswordPayload(boolean encrypted, String keyId, String value) {
    }

    private record IteratorLike(JsonNode array) implements Iterable<JsonNode> {

        @Override
        public java.util.Iterator<JsonNode> iterator() {
            return array.elements();
        }
    }
}
