package com.hub.backend.modules.model;

import com.hub.backend.common.config.properties.NewApiProperties;
import com.hub.backend.common.exception.ServiceUnavailableException;
import com.hub.backend.infra.newapi.NewApiHttpException;
import com.hub.backend.infra.newapi.NewApiManagementClient;
import com.hub.backend.infra.newapi.NewApiModelPlaza;
import com.hub.backend.modules.admin.catalog.NewApiCatalogSyncResponse;
import com.hub.backend.modules.model.entity.LlmModelEntity;
import com.hub.backend.modules.model.entity.LlmModelGroupEntity;
import com.hub.backend.modules.model.entity.NewApiGroupEntity;
import com.hub.backend.modules.model.provider.LlmProviderEntity;
import com.hub.backend.modules.model.provider.LlmProviderRepository;
import com.hub.backend.modules.model.repository.LlmModelGroupRepository;
import com.hub.backend.modules.model.repository.LlmModelRepository;
import com.hub.backend.modules.model.repository.NewApiGroupRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.Collections;

/**
 * Mirrors the New API catalogue into the local read model.
 *
 * <p>两个数据源分工：</p>
 * <ul>
 *   <li>{@code GET /api/pricing}（广场）给模型清单与价格。它报的分组是<b>配置态</b>，
 *       渠道没起、插件没配 {@code model_mapping}、模型没定价时照样列出；</li>
 *   <li>只读同步账号在每个分组下的一把 key + {@code GET /v1/models}，给<b>这一刻真能路由</b>
 *       的模型清单（见 {@link CatalogGroupKeyService}）。</li>
 * </ul>
 *
 * <p>价格只能来自广场，{@code /v1/models} 不返回价格。可用性以实测为准：广场说某模型在 A 组，
 * 但 A 组的 key 拉不到它，就不再把它算作可用，也不会把用户路由到那个组去撞失败。</p>
 *
 * <p>失败处理的原则是「不确定就别动」：某个分组的 key 拉取失败时视为未知，该分组下的模型
 * 保持原样，不让一次瞬时故障把整个目录清空。</p>
 *
 * <p>The provider/group keys still read {@code newapi-public-model-plaza} on purpose: they are
 * persisted identifiers, and renaming them would orphan the existing rows.</p>
 */
@Service
public class NewApiCatalogSyncService {

    private static final Logger log = LoggerFactory.getLogger(NewApiCatalogSyncService.class);

    private static final String SOURCE = LlmModelEntity.SOURCE_NEW_API;
    private static final String PROVIDER_KEY = "newapi-public-model-plaza";
    private static final String GROUP_KEY = "newapi-public-model-plaza";
    private static final String PROVIDER_PROTOCOL = "OPENAI_COMPATIBLE";
    private static final String PROVIDER_AUTH_TYPE = "BEARER";
    private static final String PROVIDER_CREDENTIAL_REF = "config:new-api-user-relay";

    private final NewApiManagementClient newApi;
    private final NewApiProperties properties;
    private final LlmProviderRepository providers;
    private final LlmModelRepository models;
    private final LlmModelGroupRepository groups;
    private final NewApiGroupRepository relayGroups;
    private final CatalogGroupKeyService groupKeys;
    private final TransactionTemplate transactions;

    public NewApiCatalogSyncService(NewApiManagementClient newApi,
                                    NewApiProperties properties,
                                    LlmProviderRepository providers,
                                    LlmModelRepository models,
                                    LlmModelGroupRepository groups,
                                    NewApiGroupRepository relayGroups,
                                    CatalogGroupKeyService groupKeys,
                                    PlatformTransactionManager transactionManager) {
        this.newApi = newApi;
        this.properties = properties;
        this.providers = providers;
        this.models = models;
        this.groups = groups;
        this.relayGroups = relayGroups;
        this.groupKeys = groupKeys;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    /**
     * Refreshes the public model cache. The network calls complete before the database transaction
     * starts, so an unavailable plaza never changes local state.
     *
     * <p><b>模型清单与可用性只来自分组 key 的 {@code /v1/models}。</b>它给出的是「这一刻该分组
     * 真能路由哪些模型」，比广场的 {@code enable_groups}（配置态，渠道没起/插件没配 mapping
     * 照样列出）准确。</p>
     *
     * <p>{@code /api/pricing} 退化成<b>可选</b>的价格补充：它强制要求登录会话，而这个站点的
     * 登录有严格频率与数量限制（429 AUTH_SESSION_ISSUANCE_LIMIT / 409 AUTH_SESSION_LIMIT），
     * 把它放在同步主链路上会让整个目录跟着一次登录失败停摆。拿不到就不写价格，模型照常同步。</p>
     */
    public synchronized NewApiCatalogSyncResponse sync() {
        // 价格是可选增强：失败只记日志，绝不影响模型同步。
        NewApiModelPlaza plaza = fetchPlazaQuietly();

        // 实测各分组真正能路由的模型 —— 这是模型清单的唯一来源。
        Map<String, Set<String>> liveModelsByGroup = probeGroups(plaza);
        if (liveModelsByGroup.isEmpty()) {
            throw new ServiceUnavailableException(
                    "No catalogue group returned a model list; keeping the last local cache");
        }

        Map<String, PublicModel> publicModels = publicModelsFromProbe(liveModelsByGroup, plaza);
        Instant syncedAt = Instant.now();
        List<NewApiModelPlaza.GroupInfo> availableGroups =
                plaza == null ? List.of() : plaza.availableGroups();
        Map<String, Set<String>> live = liveModelsByGroup;
        NewApiCatalogSyncResponse response = transactions.execute(
                status -> applySnapshot(publicModels, availableGroups, live, syncedAt,
                        plazaGroupHints(plaza)));
        if (response == null) {
            throw new ServiceUnavailableException(
                    "New API public catalogue sync did not complete");
        }
        return response;
    }

    /**
     * 拉价格，失败不抛。
     *
     * <p>没配置只读账号、或登录被限流时都返回 {@code null}：调用方据此跳过价格写入，
     * 其余步骤照常。这样「一次登录失败」不再是「整个目录同步失败」。</p>
     */
    private NewApiModelPlaza fetchPlazaQuietly() {
        try {
            return newApi.fetchModelPlaza();
        } catch (RuntimeException failure) {
            log.warn("New API pricing is unavailable this round ({}); "
                    + "syncing the model list from group keys only", failure.getMessage());
            return null;
        }
    }

    /**
     * 用「分组 → 该分组能路由的模型 id」构建模型清单，**每个分组各占一行**。
     *
     * <p>不按模型名合并是刻意的。同一个模型名在不同分组里是不同的东西：走的是不同的上游渠道，
     * 价格倍率不同，可用性也会各自独立地掉——合并成一行后，「哪个分组的这个模型能用」这个
     * 信息只能塞进一个逗号串，管理端既看不出来也没法按分组筛选。拆开之后每行只归属一个分组，
     * 界面就能按分组呈现，哪个组挂了也一目了然。</p>
     *
     * <p>代价是行数会涨（一个模型出现在 N 个分组就是 N 行）。这些行共享同一个
     * {@code model_key}/{@code route}，路由解析仍按模型名走，所以对请求链路没有影响；
     * 唯一性由 {@code (source, external_id)} 保证，external_id 里带上分组。</p>
     *
     * @return 有序映射：key 是 external_id（{@code 模型名@分组}），value 带模型名与它所属的分组
     */
    private static Map<String, PublicModel> publicModelsFromProbe(
            Map<String, Set<String>> liveModelsByGroup,
            NewApiModelPlaza plaza) {
        Map<String, PublicModel> result = new LinkedHashMap<>();
        // 广场里同名模型的平台与价格，按模型名索引，供探测结果补充。
        Map<String, NewApiModelPlaza.Model> plazaByName = new LinkedHashMap<>();
        if (plaza != null) {
            for (NewApiModelPlaza.Group group : plaza.groups()) {
                for (NewApiModelPlaza.Model model : group.models()) {
                    if (model != null && model.name() != null && !model.name().isBlank()) {
                        plazaByName.putIfAbsent(model.name().strip(), model);
                    }
                }
            }
        }
        // 分组按名字排序，保证每轮同步的插入顺序稳定（sortOrder 才有意义）。
        for (Map.Entry<String, Set<String>> entry
                : new java.util.TreeMap<>(liveModelsByGroup).entrySet()) {
            String group = entry.getKey();
            List<String> modelIds = entry.getValue().stream()
                    .filter(id -> id != null && !id.isBlank())
                    .map(String::strip)
                    .distinct()
                    .sorted()
                    .toList();
            for (String name : modelIds) {
                NewApiModelPlaza.Model plazaModel = plazaByName.get(name);
                PublicModel model = new PublicModel(name);
                model.merge(
                        plazaModel == null ? null : plazaModel.platform(),
                        null,
                        plazaModel == null ? null : plazaModel.pricing(),
                        List.of(group));
                result.put(model.externalId(), model);
            }
        }
        return Collections.unmodifiableMap(result);
    }

    /**
     * 用每个分组的 key 拉 {@code /v1/models}，得到「分组 → 该分组真能路由的模型 id」。
     *
     * <p>这是模型清单与可用性的唯一来源。返回空 Map 表示一个分组都没拿到列表（没配置只读
     * 账号，或该轮所有分组都失败）：此时调用方必须保留上一份快照，而不是把目录清空。</p>
     */
    private Map<String, Set<String>> probeGroups(NewApiModelPlaza plaza) {
        // 用 canProbe 而不是 isConfigured：本地已经存着 key 时，即使只读账号的凭据没了
        // （或登录被限流），那几十把 key 依然可用，直接拉 /v1/models 就够，不需要登录。
        if (!groupKeys.canProbe()) {
            log.debug("Catalogue group probing skipped: no read-only sync account configured "
                    + "and no stored group key");
            return Map.of();
        }
        Set<String> declared = new LinkedHashSet<>();
        // 分组名的来源：广场的 usable_group + 本地已登记的分组。
        if (plaza != null) {
            for (NewApiModelPlaza.GroupInfo info : plaza.availableGroups()) {
                if (info != null && info.name() != null && !info.name().isBlank()) {
                    declared.add(info.name().strip());
                }
            }
            for (NewApiModelPlaza.Group group : plaza.groups()) {
                for (NewApiModelPlaza.Model model : group.models()) {
                    if (model != null) {
                        model.enableGroups().forEach(g -> {
                            if (g != null && !g.isBlank()) {
                                declared.add(g.strip());
                            }
                        });
                    }
                }
            }
        }
        groupKeys.knownGroups().forEach(g -> declared.add(g));
        if (declared.isEmpty()) {
            return Map.of();
        }

        List<String> groups = List.copyOf(declared);
        Map<String, String> keysByGroup = groupKeys.keysByGroup(groups);
        Map<String, Set<String>> live = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : keysByGroup.entrySet()) {
            String group = entry.getKey();
            try {
                Set<String> ids = new LinkedHashSet<>(newApi.fetchModelIdsForKey(entry.getValue()));
                if (ids.isEmpty()) {
                    // 空列表当成「这次没问到」，不能当成「该分组一个模型都没有」。
                    // /v1/models 在站点限流时会回 200 + 空数组，把空集写进快照会导致
                    // 整组模型被误判不可用（实测踩过：一次限流把 157 个模型全标下线）。
                    log.warn("Catalogue group '{}' returned no models; treating it as unknown "
                            + "for this round", group);
                    continue;
                }
                live.put(group, ids);
                groupKeys.recordChecked(group, ids.size());
            } catch (RuntimeException failure) {
                // 单个分组失败 = 该分组状态未知；不写进 live，快照里就保持原判定。
                log.warn("Unable to list models for catalogue group '{}': {}",
                        group, failure.getMessage());
                Set<String> recovered = rebuildIfRevoked(group, failure);
                if (recovered != null && !recovered.isEmpty()) {
                    live.put(group, recovered);
                } else {
                    groupKeys.recordFailure(group, failure);
                }
            }
        }
        if (live.isEmpty()) {
            log.warn("Catalogue group probing produced no results; keeping the plaza's own "
                    + "group attribution for this round");
            return Map.of();
        }
        // 只实测了部分分组时，其余分组保持广场判定：把它们排除在外会让那些分组的模型
        // 因为「没人替它作证」而被判不可用。
        return live;
    }

    /**
     * key 被上游判定为无效时，同轮内作废并重建，然后重试一次。
     *
     * <p>只对 <b>401/403</b> 这么做。手动删 token 是运维常规操作，返回的正是
     * {@code 401 Invalid token}（已实测），可精确识别。限流（429）、超时、5xx 一律不动：
     * 那些情况下这把 key 可能仍然是好的，拿去重建只会在限流期间疯狂造新令牌。</p>
     *
     * @return 重建后拉到的模型 id；不是「key 失效」或重建失败时返回 {@code null}
     */
    private Set<String> rebuildIfRevoked(String group, RuntimeException failure) {
        if (!(failure instanceof NewApiHttpException rejected) || !rejected.isAuthenticationFailure()) {
            return null;
        }
        log.warn("Catalogue key for group '{}' was rejected by upstream (HTTP {}); "
                        + "revoking and rebuilding it now",
                group, rejected.statusCode());
        Optional<String> rebuilt = groupKeys.revokeAndRebuild(group);
        if (rebuilt.isEmpty()) {
            log.warn("Unable to rebuild the catalogue key for group '{}'; "
                    + "keeping the plaza attribution for this round", group);
            return null;
        }
        try {
            Set<String> ids = new LinkedHashSet<>(newApi.fetchModelIdsForKey(rebuilt.get()));
            if (ids.isEmpty()) {
                log.warn("Rebuilt catalogue key for group '{}' still returns no models", group);
                return Set.of();
            }
            groupKeys.recordChecked(group, ids.size());
            log.info("Catalogue key for group '{}' rebuilt and verified ({} models)",
                    group, ids.size());
            return ids;
        } catch (RuntimeException retryFailure) {
            log.warn("Rebuilt catalogue key for group '{}' could not be used: {}",
                    group, retryFailure.getMessage());
            return Set.of();
        }
    }

    private NewApiCatalogSyncResponse applySnapshot(Map<String, PublicModel> publicModels,
                                                    List<NewApiModelPlaza.GroupInfo> availableGroups,
                                                    Map<String, Set<String>> liveModelsByGroup,
                                                    Instant syncedAt,
                                                    Map<String, String> plazaGroupHints) {
        LlmModelGroupEntity group = ensurePublicGroup();
        int relayGroupsSynced = syncRelayGroups(availableGroups, syncedAt);
        List<LlmProviderEntity> existingProviders =
                providers.findBySourceOrderByPriorityDescWeightDescExternalIdAsc(SOURCE);
        boolean providerExisted = existingProviders.stream()
                .anyMatch(provider -> PROVIDER_KEY.equals(provider.getProviderKey()));
        LlmProviderEntity publicProvider = ensurePublicProvider();

        int providersUnavailable = 0;
        for (LlmProviderEntity provider : existingProviders) {
            if (PROVIDER_KEY.equals(provider.getProviderKey())) {
                continue;
            }
            provider.setStatus(LlmProviderEntity.STATUS_DISABLED);
            provider.setUpstreamAvailable(false);
            provider.setApiKey(null);
            provider.setCredentialFingerprint(null);
            providersUnavailable++;
        }
        providers.saveAll(existingProviders.stream()
                .filter(provider -> !PROVIDER_KEY.equals(provider.getProviderKey()))
                .toList());

        Set<String> modelTypes = new LinkedHashSet<>();
        List<LlmModelEntity> existingModels = models.findBySource(SOURCE);
        Map<String, LlmModelEntity> existingByExternalId = new LinkedHashMap<>();
        // 旧版本的 external_id 是纯模型名（那时候一个模型一行）；现在是「模型名@分组」。
        // 升级后第一轮同步要把旧行认领过来，否则会「新建 N 行 + 旧行全标不可用」，
        // 运营手工改过的类型/名称/能力就白改了。
        Map<String, LlmModelEntity> legacyByModelKey = new LinkedHashMap<>();
        /*
         * 只有「这一轮真的问过」的分组，才有资格把它的模型判成不可用。
         *
         * 之前这里是无条件 setUpstreamAvailable(false)，而模型清单只由探测结果产生 ——
         * 于是「只有部分分组拿到 key」时，没被探到的分组里那些本来就正常的模型会被
         * 整批标成不可用：实测出现过 35 个分组只有 1 个有 key，一轮同步后 157 个模型
         * 全部变红、前台点进去必然失败，而那些模型在上游好得很。
         *
         * 语义上这也更对：没问到 ≠ 问到了没有。不知道就保持原判，别替上游下结论。
         */
        Set<String> probedGroups = liveModelsByGroup.keySet();
        for (LlmModelEntity model : existingModels) {
            if (coversAnyProbedGroup(model, probedGroups)) {
                model.setUpstreamAvailable(false);
            }
            applyPlazaGroupHint(model, plazaGroupHints);
            if (model.getExternalId() != null && !model.getExternalId().isBlank()) {
                existingByExternalId.putIfAbsent(model.getExternalId(), model);
            }
            if (model.getExternalId() != null
                    && !model.getExternalId().isBlank()
                    && !model.getExternalId().contains("@")
                    && model.getModelKey() != null
                    && !model.getModelKey().isBlank()) {
                legacyByModelKey.putIfAbsent(model.getModelKey(), model);
            }
        }

        int modelsCreated = 0;
        int modelsUpdated = 0;
        int sortOrder = 0;
        for (Map.Entry<String, PublicModel> entry : publicModels.entrySet()) {
            // key 是 external_id（模型名@分组），value 里才有纯模型名。
            String externalId = entry.getKey();
            PublicModel discovered = entry.getValue();
            String modelKey = discovered.name();
            LlmModelEntity model = existingByExternalId.get(externalId);
            if (model == null) {
                // 升级兼容：把旧版「一模型一行」的那行认领过来（只认领一次，认领后
                // external_id 就被改写成本行的「名@组」，不会再被别人抢）。
                model = legacyByModelKey.remove(modelKey);
            }
            boolean created = model == null;
            if (created) {
                model = new LlmModelEntity(
                        modelKey,
                        modelKey,
                        inferredCompany(modelKey),
                        modelKey);
                model.setSource(SOURCE);
                model.setExternalId(externalId);
                model.setStatus(LlmModelEntity.STATUS_ACTIVE);
                model.setSortOrder(sortOrder);
                modelsCreated++;
            } else {
                modelsUpdated++;
            }

            String inferredType = modelType(modelKey, discovered);
            model.setSource(SOURCE);
            model.setExternalId(externalId);
            model.setModelKey(modelKey);
            model.setRoute(modelKey);
            // New rows take the inferred type. Existing rows keep an operator-set type unless a
            // configured override is present — overrides always win so ops can force a fix via yml.
            if (created || properties.modelTypeOverride(modelKey) != null) {
                model.setModelType(inferredType);
            }
            model.setProviderId(publicProvider.getId());
            model.setGroupId(group.getId());
            model.setSiteId(null);
            // 拆分之后每行只归属一个分组，而且这个分组就是实测到它的那个 —— 它必然可用。
            // 上游分组保留整轮探测的并集，方便排查「这个模型一共在哪些组里有」。
            model.setUpstreamAvailable(true);
            model.setUpstreamGroups(allGroupsOf(modelKey, publicModels));
            model.setDisplayGroups(discovered.singleGroup());
            if (model.getModelName() == null || model.getModelName().isBlank()) {
                model.setModelName(modelKey);
            }
            if (model.getCompany() == null || model.getCompany().isBlank()) {
                model.setCompany(inferredCompany(modelKey));
            }
            seedVideoCapabilitiesIfAbsent(model);
            models.save(model);
            modelTypes.add(model.getModelType());
            sortOrder++;
        }

        publicProvider.setCategory(categoryOf(modelTypes));
        providers.save(publicProvider);

        // 本轮没被认领到的行就是「上游不再提供这个（模型, 分组）了」。它们在上面已经被
        // 置为 upstreamAvailable=false，这里只统计数量用于响应与日志，不做删除。
        int missingModels = 0;
        for (LlmModelEntity model : existingModels) {
            String externalId = model.getExternalId();
            if (externalId == null || !publicModels.containsKey(externalId)) {
                // 认领过的旧行已经改写成新 externalId，这里会自然落到 containsKey=true 分支。
                missingModels++;
            }
        }

        int unpriced = (int) publicModels.values().stream()
                .filter(model -> !hasExplicitPrice(model.pricing()))
                .count();
        int providerCreated = providerExisted ? 0 : 1;
        int providerUpdated = providerCreated == 0 ? 1 : 0;

        log.info(
                "New API model plaza synced: {} model(s), {} new, {} missing, {} group(s)",
                publicModels.size(), modelsCreated, missingModels, relayGroupsSynced);
        return new NewApiCatalogSyncResponse(
                SOURCE,
                syncedAt,
                1,
                providerCreated,
                providerUpdated,
                providersUnavailable,
                publicModels.size(),
                modelsCreated,
                modelsUpdated,
                missingModels,
                1,
                0,
                0,
                0,
                publicModels.size(),
                0,
                0,
                0,
                unpriced);
    }

    private LlmProviderEntity ensurePublicProvider() {
        LlmProviderEntity provider = providers.findByProviderKey(PROVIDER_KEY)
                .or(() -> providers.findBySourceAndExternalId(SOURCE, PROVIDER_KEY))
                .orElseGet(() -> new LlmProviderEntity(
                        PROVIDER_KEY,
                        "New API Public Model Plaza",
                        PROVIDER_PROTOCOL,
                        properties.resolvedBaseUrl(),
                        null,
                        null,
                        PROVIDER_AUTH_TYPE,
                        PROVIDER_CREDENTIAL_REF,
                        LlmProviderEntity.STATUS_ACTIVE,
                        0));
        provider.setSource(SOURCE);
        provider.setExternalId(PROVIDER_KEY);
        provider.setProviderKey(PROVIDER_KEY);
        provider.setName("New API Public Model Plaza");
        provider.setProtocol(PROVIDER_PROTOCOL);
        provider.setBaseUrl(properties.resolvedBaseUrl());
        provider.setEndpointPath(null);
        provider.setImagesPath(null);
        provider.setApiVersion(null);
        provider.setAuthType(PROVIDER_AUTH_TYPE);
        provider.setCredentialRef(PROVIDER_CREDENTIAL_REF);
        provider.setApiKey(null);
        provider.setCredentialFingerprint(null);
        provider.setMetadataJson(null);
        provider.setProviderGroup(null);
        provider.setPriority(0);
        provider.setWeight(0);
        provider.setSortOrder(0);
        provider.setStatus(LlmProviderEntity.STATUS_ACTIVE);
        provider.setUpstreamAvailable(true);
        return providers.save(provider);
    }

    private LlmModelGroupEntity ensurePublicGroup() {
        return groups.findFirstBySiteIdIsNullAndGroupKeyOrderByIdAsc(GROUP_KEY)
                .map(group -> {
                    group.setLabel("New API Public Model Plaza");
                    group.setCompany("New API");
                    group.setStatus(LlmModelEntity.STATUS_ACTIVE);
                    return groups.save(group);
                })
                .orElseGet(() -> groups.save(new LlmModelGroupEntity(
                        null,
                        GROUP_KEY,
                        "New API Public Model Plaza",
                        "New API")));
    }

    /**
     * Mirrors the plaza's selectable groups into {@code newapi_groups}.
     *
     * <p>A group that disappears from the snapshot is only flagged unusable: tokens already
     * carrying its name keep working until New API refuses them, and deleting the row would lose
     * the label and ratio needed to explain an existing token.</p>
     *
     * @return number of groups the snapshot published
     */
    private int syncRelayGroups(List<NewApiModelPlaza.GroupInfo> availableGroups,
                                Instant syncedAt) {
        if (availableGroups.isEmpty()) {
            return 0;
        }
        LocalDateTime at = LocalDateTime.ofInstant(syncedAt, ZoneId.systemDefault());
        Set<String> seen = new LinkedHashSet<>();
        for (NewApiModelPlaza.GroupInfo group : availableGroups) {
            if (group == null || group.name() == null || group.name().isBlank()) {
                continue;
            }
            String key = group.name().strip();
            seen.add(key);
            NewApiGroupEntity entity = relayGroups.findByGroupKey(key)
                    .orElseGet(() -> new NewApiGroupEntity(key, group.label(), group.ratio(), at));
            entity.refresh(group.label(), group.ratio(), true, at);
            relayGroups.save(entity);
        }
        for (NewApiGroupEntity entity : relayGroups.findAllByOrderByRatioAscGroupKeyAsc()) {
            if (entity.isUsable() && !seen.contains(entity.getGroupKey())) {
                entity.refresh(entity.getLabel(), entity.getRatio(), false, at);
                relayGroups.save(entity);
            }
        }
        return seen.size();
    }

    /**
     * 某个模型名在<b>本轮所有行</b>里出现过的分组（去重、有序）。
     *
     * <p>拆成每分组一行之后，「这个模型一共在哪些组可用」不再能从单行读出来，所以要横向汇总
     * 一遍。它只用于排查/展示提示，不参与可用性判定。</p>
     */
    private static String allGroupsOf(String modelKey, Map<String, PublicModel> publicModels) {
        Set<String> groups = new LinkedHashSet<>();
        for (PublicModel model : publicModels.values()) {
            if (modelKey.equals(model.name())) {
                groups.addAll(model.groups);
            }
        }
        return groups.isEmpty() ? null : String.join(",", groups);
    }

    /**
     * 广场里「模型名 → 它声明所在的分组」，逗号串形式，供补全从未实测过的行。
     */
    private static Map<String, String> plazaGroupHints(NewApiModelPlaza plaza) {
        if (plaza == null) {
            return Map.of();
        }
        Map<String, java.util.LinkedHashSet<String>> byName = new LinkedHashMap<>();
        for (NewApiModelPlaza.Group group : plaza.groups()) {
            for (NewApiModelPlaza.Model model : group.models()) {
                if (model == null || model.name() == null || model.name().isBlank()) {
                    continue;
                }
                java.util.LinkedHashSet<String> groups =
                        byName.computeIfAbsent(model.name().strip(), key -> new java.util.LinkedHashSet<>());
                for (String each : model.enableGroups()) {
                    if (each != null && !each.isBlank()) {
                        groups.add(each.strip());
                    }
                }
            }
        }
        Map<String, String> hints = new LinkedHashMap<>();
        byName.forEach((name, groups) -> {
            if (!groups.isEmpty()) {
                hints.put(name, String.join(",", groups));
            }
        });
        return hints;
    }

    /**
     * 给「从没实测过」的行补上分组声明，不然路由只能拿它的占位值去猜。
     *
     * <p>为什么要这一步：探测只覆盖拿得到 key 的分组。拿不到 key 的那几十个分组里，
     * 模型行会一直是 {@code display_groups = NULL} + 早期迁移写的 {@code upstream_groups='default'}。
     * 路由采信那个 default，就会把「图片生成」组的模型发到 default 组，上游直接回
     * {@code 分组 default 下模型 ... 无可用渠道} —— 一个好模型被报成不可用。</p>
     *
     * <p>只在一行<b>从未实测</b>（{@code display_groups} 为 null）时补，实测过的行一律不碰：
     * 实测是事实，广场的 {@code enable_groups} 只是配置声明，拿它覆盖事实就是把
     * 「配置态当可用性」这个已经修过的问题请回来。</p>
     */
    private static void applyPlazaGroupHint(LlmModelEntity model, Map<String, String> hints) {
        if (model.getDisplayGroups() != null || hints == null || hints.isEmpty()) {
            return;
        }
        String key = model.getModelKey();
        if (key == null || key.isBlank()) {
            return;
        }
        String hint = hints.get(key);
        if (hint == null || hint.isBlank()) {
            return;
        }
        // 已有非占位的分组声明就不动它。
        List<String> current = model.upstreamGroupList();
        boolean placeholder = current.isEmpty()
                || (current.size() == 1 && "default".equals(current.get(0)));
        if (placeholder) {
            model.setUpstreamGroups(hint);
        }
    }

    /**
     * 这一行模型是否属于「本轮真的探测过」的分组。
     *
     * <p>拆分之后每行只归属一个分组，读 {@code display_groups} 就够。旧版遗留行没有
     * {@code display_groups}（或为空），退回去读 {@code upstream_groups} —— 那里记的是
     * 它一共在哪些组出现过，用来判断「至少有一个组被问过」。</p>
     *
     * <p>两个都为空时返回 {@code false}：这种行连自己属于哪个组都不知道，
     * 无从判断该不该降级，保持原状比乱猜安全。</p>
     */
    private static boolean coversAnyProbedGroup(LlmModelEntity model, Set<String> probedGroups) {
        if (probedGroups == null || probedGroups.isEmpty()) {
            return false;
        }
        return containsAnyGroup(model.getDisplayGroups(), probedGroups)
                || containsAnyGroup(model.getUpstreamGroups(), probedGroups);
    }

    private static boolean containsAnyGroup(String groups, Set<String> probedGroups) {
        if (groups == null || groups.isBlank()) {
            return false;
        }
        for (String group : groups.split(",")) {
            String name = group.strip();
            if (!name.isEmpty() && probedGroups.contains(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Fills blank {@code capabilities_json} for VIDEO models so the admin list already shows a
     * default「最多参考图」after sync. Operator-edited JSON is left untouched.
     */
    private static void seedVideoCapabilitiesIfAbsent(LlmModelEntity model) {
        if (!LlmModelEntity.TYPE_VIDEO.equals(model.getModelType())) {
            return;
        }
        String existing = model.getCapabilitiesJson();
        if (existing != null && !existing.isBlank()) {
            return;
        }
        model.setCapabilitiesJson(VideoCapabilityDefaults.capabilitiesJson(model.getModelKey()));
    }

    /**
     * Resolves the catalogue type for one plaza model.
     *
     * <p>Configured overrides win first so names without reliable keywords (or false-positive
     * heuristics) can be pinned. Keyword heuristics cover common vendor tokens; anything else
     * defaults to chat.</p>
     */
    private String modelType(String modelKey, PublicModel model) {
        String override = properties.modelTypeOverride(modelKey);
        if (override != null) {
            return normalizeModelType(override);
        }
        String hint = ((model.platform() == null ? "" : model.platform())
                + " "
                + model.name()).toLowerCase(Locale.ROOT);
        NewApiModelPlaza.Pricing pricing = model.pricing();
        if ((pricing != null && (pricing.imageInputPrice() != null
                || pricing.imageOutputPrice() != null))
                || containsAny(hint, "image", "dall-e", "flux", "midjourney", "stable-diffusion")) {
            return LlmModelEntity.TYPE_IMAGE;
        }
        if (containsAny(hint,
                "video", "sora", "veo", "kling",
                "seedance", "wan", "hailuo", "runway", "luma", "minimax", "vidu", "pika")) {
            return LlmModelEntity.TYPE_VIDEO;
        }
        if (containsAny(hint, "audio", "tts", "whisper", "speech", "transcription")) {
            return LlmModelEntity.TYPE_AUDIO;
        }
        return LlmModelEntity.TYPE_CHAT;
    }

    private static String normalizeModelType(String type) {
        String normalised = type == null ? "" : type.strip().toUpperCase(Locale.ROOT);
        return switch (normalised) {
            case LlmModelEntity.TYPE_CHAT,
                 LlmModelEntity.TYPE_IMAGE,
                 LlmModelEntity.TYPE_VIDEO,
                 LlmModelEntity.TYPE_AUDIO -> normalised;
            default -> LlmModelEntity.TYPE_CHAT;
        };
    }

    private static boolean containsAny(String value, String... candidates) {
        for (String candidate : candidates) {
            if (value.contains(candidate)) {
                return true;
            }
        }
        return false;
    }

    private static String categoryOf(Set<String> modelTypes) {
        if (modelTypes.contains(LlmModelEntity.TYPE_CHAT)) {
            return LlmProviderEntity.CATEGORY_CHAT;
        }
        if (modelTypes.contains(LlmModelEntity.TYPE_IMAGE)) {
            return LlmProviderEntity.CATEGORY_IMAGE;
        }
        if (modelTypes.contains(LlmModelEntity.TYPE_VIDEO)) {
            return LlmProviderEntity.CATEGORY_VIDEO;
        }
        if (modelTypes.contains(LlmModelEntity.TYPE_AUDIO)) {
            return LlmProviderEntity.CATEGORY_AUDIO;
        }
        return LlmProviderEntity.CATEGORY_OTHER;
    }

    private static boolean hasExplicitPrice(NewApiModelPlaza.Pricing pricing) {
        if (pricing == null) {
            return false;
        }
        if (anyNonNull(
                pricing.inputPrice(),
                pricing.outputPrice(),
                pricing.cacheWritePrice(),
                pricing.cacheWrite1hPrice(),
                pricing.cacheReadPrice(),
                pricing.imageInputPrice(),
                pricing.imageOutputPrice(),
                pricing.perRequestPrice())) {
            return true;
        }
        return pricing.intervals().stream().anyMatch(interval -> interval != null
                && anyNonNull(
                interval.inputPrice(),
                interval.outputPrice(),
                interval.cacheWritePrice(),
                interval.cacheWrite1hPrice(),
                interval.cacheReadPrice(),
                interval.perRequestPrice()));
    }

    private static boolean anyNonNull(BigDecimal... values) {
        for (BigDecimal value : values) {
            if (value != null) {
                return true;
            }
        }
        return false;
    }

    private static String inferredCompany(String modelName) {
        String name = modelName == null ? "" : modelName.toLowerCase(Locale.ROOT);
        if (name.startsWith("gpt-") || name.startsWith("o1") || name.startsWith("o3")
                || name.startsWith("dall-e")) {
            return "OpenAI";
        }
        if (name.startsWith("claude")) {
            return "Anthropic";
        }
        if (name.startsWith("gemini")) {
            return "Google";
        }
        if (name.startsWith("deepseek")) {
            return "DeepSeek";
        }
        if (name.startsWith("qwen")) {
            return "Qwen";
        }
        if (name.startsWith("grok")) {
            return "xAI";
        }
        if (name.startsWith("glm")) {
            return "Zhipu AI";
        }
        if (name.startsWith("kimi")) {
            return "Moonshot AI";
        }
        int slash = modelName == null ? -1 : modelName.indexOf('/');
        return slash > 0 ? modelName.substring(0, slash) : null;
    }

    private static final class PublicModel {

        private final String name;
        private String platform;
        private NewApiModelPlaza.Pricing pricing;
        private final Set<String> groups = new LinkedHashSet<>();

        private PublicModel(String name) {
            this.name = name;
        }

        void merge(String modelPlatform,
                   String groupPlatform,
                   NewApiModelPlaza.Pricing discoveredPricing,
                   List<String> enableGroups) {
            if (platform == null || platform.isBlank()) {
                platform = modelPlatform != null && !modelPlatform.isBlank()
                        ? modelPlatform
                        : groupPlatform;
            }
            if (pricing == null && discoveredPricing != null) {
                pricing = discoveredPricing;
            }
            if (enableGroups != null) {
                for (String group : enableGroups) {
                    if (group != null && !group.isBlank()) {
                        groups.add(group.strip());
                    }
                }
            }
            if (groups.isEmpty() && groupPlatform != null && !groupPlatform.isBlank()) {
                groups.add(groupPlatform.strip());
            }
        }

        /** Comma separated relay groups, matching {@code llm_models.upstream_groups}. */
        String groupsCsv() {
            return groups.isEmpty() ? null : String.join(",", groups);
        }

        /**
         * 这一行的稳定标识：{@code 模型名@分组}。
         *
         * <p>拆成「每分组一行」之后，光靠模型名已经不能唯一确定一行了 —— 同名模型在五个分组
         * 里就是五行。{@link LlmModelEntity} 的唯一键是 {@code (source, external_id)}，
         * 所以分组必须进到 external_id 里。分组取列表第一个：这一行只有一个分组。</p>
         *
         * <p>{@code model_key} 与 {@code route} 仍然是纯模型名，路由解析不受影响。</p>
         */
        String externalId() {
            String group = groups.isEmpty() ? "" : groups.iterator().next();
            return group.isEmpty() ? name : name + "@" + group;
        }

        /** 这一行唯一归属的分组；没有分组时为 {@code null}。 */
        String singleGroup() {
            return groups.isEmpty() ? null : groups.iterator().next();
        }

        String name() {
            return name;
        }

        String platform() {
            return platform;
        }

        NewApiModelPlaza.Pricing pricing() {
            return pricing;
        }
    }
}
