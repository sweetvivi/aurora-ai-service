package com.hub.backend.modules.model;

import com.hub.backend.common.config.properties.NewApiProperties;
import com.hub.backend.common.exception.ServiceUnavailableException;
import com.hub.backend.infra.newapi.NewApiManagementClient;
import com.hub.backend.infra.newapi.NewApiModelPlaza;
import com.hub.backend.modules.model.entity.LlmModelEntity;
import com.hub.backend.modules.model.entity.LlmModelFallbackGroupEntity;
import com.hub.backend.modules.model.entity.LlmModelFallbackMemberEntity;
import com.hub.backend.modules.model.entity.LlmModelGroupEntity;
import com.hub.backend.modules.model.entity.NewApiGroupEntity;
import com.hub.backend.modules.model.provider.LlmProviderEntity;
import com.hub.backend.modules.model.provider.LlmProviderRepository;
import com.hub.backend.modules.model.repository.LlmModelFallbackGroupRepository;
import com.hub.backend.modules.model.repository.LlmModelFallbackMemberRepository;
import com.hub.backend.modules.model.repository.LlmModelGroupRepository;
import com.hub.backend.modules.model.repository.LlmModelRepository;
import com.hub.backend.modules.model.repository.NewApiGroupRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@SpringBootTest(properties = {
        "app.new-api.group=default",
        "app.new-api.base-url=https://new-api.example",
        "app.new-api.catalog-sync-on-startup=false"
})
@Transactional
class NewApiCatalogSyncServiceTest {

    private static final String PUBLIC_PROVIDER_KEY = "newapi-public-model-plaza";
    private static final String PUBLIC_GROUP_KEY = "newapi-public-model-plaza";

    @Autowired
    private NewApiCatalogSyncService syncService;

    @Autowired
    private NewApiProperties newApiProperties;

    @Autowired
    private LlmProviderRepository providerRepository;

    @Autowired
    private LlmModelRepository modelRepository;

    @Autowired
    private LlmModelGroupRepository groupRepository;

    @Autowired
    private NewApiGroupRepository relayGroupRepository;

    @Autowired
    private LlmModelFallbackGroupRepository fallbackGroupRepository;

    @Autowired
    private LlmModelFallbackMemberRepository fallbackMemberRepository;

    @Autowired
    private ModelFallbackCatalogService fallbackCatalog;

    @MockitoBean
    private NewApiManagementClient newApi;

    @MockitoBean
    private CatalogGroupKeyService groupKeyService;

    /**
     * {@code @MockitoBean} 的桩在同一测试类的用例之间是共享的：前一个用例 stub 过的
     * {@code fetchModelIdsForKey(...) -> List.of()} 会残留到下一个用例，把「没有模型」的
     * 场景污染成别的用例的默认答案。每个用例开始前清一次。
     */
    @org.junit.jupiter.api.BeforeEach
    void resetStubs() {
        org.mockito.Mockito.reset(newApi, groupKeyService);
        // reset 会把 boolean 方法清成 false，而「探测是否启用」依赖它；默认按「已配置」重置，
        // 需要匿名路径的用例自己再 stub 成 false。
        when(groupKeyService.canProbe()).thenReturn(true);
        // 模型清单现在只来自分组 key 的 /v1/models。默认让每个分组「能看到广场为它声明的
        // 所有模型」，这样「只关心类型/价格/去重」的用例不用逐条 stub 探测。
        // 需要模拟「看不到」或「空列表」的用例再覆盖 fetchModelIdsForKey。
        when(groupKeyService.keysByGroup(anyList())).thenAnswer(invocation -> {
            List<String> groups = invocation.getArgument(0);
            Map<String, String> keys = new java.util.LinkedHashMap<>();
            for (String group : groups) {
                keys.put(group, "sk-" + group);
            }
            return keys;
        });
        when(newApi.fetchModelIdsForKey(anyString())).thenAnswer(invocation -> {
            String key = invocation.getArgument(0);
            String group = key.startsWith("sk-") ? key.substring(3) : key;
            NewApiModelPlaza plaza = plazaStub();
            if (plaza == null) {
                return List.of();
            }
            return declaredModelsOf(plaza, group);
        });
        // 分组名来自广场；没有广场数据时用本地已登记的分组兜底。
        when(groupKeyService.knownGroups()).thenAnswer(invocation -> {
            NewApiModelPlaza plaza = plazaStub();
            if (plaza == null) {
                return List.of();
            }
            return plaza.groups().stream()
                    .map(NewApiModelPlaza.Group::name)
                    .toList();
        });
    }

    /**
     * 该用例通过 {@code fetchModelPlaza} 声明的广场数据；未 stub 时为 null。
     *
     * <p>不加缓存：Mockito 的链式桩本身就会按调用次数推进，缓存会把「第二轮的空广场」
     * 提前固化下来，让测试行为难以推理。断言里用 {@code atLeastOnce} 容忍多次调用。</p>
     */
    private NewApiModelPlaza plazaStub() {
        try {
            return newApi.fetchModelPlaza();
        } catch (RuntimeException failure) {
            return null;
        }
    }

    /** 广场为某个分组声明的模型名（含显式 enable_groups 与 group 级回落）。 */
    private static List<String> declaredModelsOf(NewApiModelPlaza plaza, String group) {
        java.util.List<String> names = new java.util.ArrayList<>();
        for (NewApiModelPlaza.Group declared : plaza.groups()) {
            for (NewApiModelPlaza.Model model : declared.models()) {
                if (model == null || model.name() == null) {
                    continue;
                }
                boolean belongs = model.enableGroups().contains(group)
                        || (model.enableGroups().isEmpty()
                                && group.equals(declared.name()));
                if (belongs && !names.contains(model.name())) {
                    names.add(model.name());
                }
            }
        }
        return names;
    }

    @Test
    void syncsAnonymousPlazaIntoOnePublicProviderAndGroup() {
        when(newApi.fetchModelPlaza()).thenReturn(plaza(
                group(1L, "default", "openai",
                        model("gpt-5", pricing("0", "0.000002")),
                        model("gpt-image-2", null)),
                group(2L, "media", "xai",
                        model("sora", null),
                        model("whisper", null))));

        var result = syncService.sync();

        LlmProviderEntity provider = publicProvider();
        assertEquals(LlmProviderEntity.SOURCE_NEW_API, provider.getSource());
        assertEquals(PUBLIC_PROVIDER_KEY, provider.getExternalId());
        assertEquals("https://new-api.example", provider.getBaseUrl());
        assertEquals("config:new-api-user-relay", provider.getCredentialRef());
        assertNull(provider.getApiKey());
        assertNull(provider.getCredentialFingerprint());
        assertTrue(provider.isUpstreamAvailable());
        assertEquals(LlmProviderEntity.STATUS_ACTIVE, provider.getStatus());

        LlmModelGroupEntity group = publicGroup();
        assertEquals("New API Public Model Plaza", group.getLabel());
        assertEquals(LlmModelEntity.STATUS_ACTIVE, group.getStatus());

        LlmModelEntity chat = newApiModel("gpt-5");
        assertEquals(provider.getId(), chat.getProviderId());
        assertEquals(group.getId(), chat.getGroupId());
        assertNull(chat.getSiteId());
        assertEquals("gpt-5", chat.getRoute());
        assertEquals(LlmModelEntity.TYPE_CHAT, chat.getModelType());
        assertTrue(chat.isUpstreamAvailable());

        assertEquals(LlmModelEntity.TYPE_IMAGE,
                newApiModel("gpt-image-2").getModelType());
        assertEquals(LlmModelEntity.TYPE_VIDEO, newApiModel("sora").getModelType());
        assertEquals(LlmModelEntity.TYPE_AUDIO, newApiModel("whisper").getModelType());

        // 目录同步只维护模型库：不上架任何版本组，版本组一律由运营手工编排。
        assertTrue(fallbackGroupRepository.findAll().isEmpty());
        assertTrue(fallbackMemberRepository.findAll().isEmpty());

        assertEquals(1, result.providersTotal());
        assertEquals(1, result.providersCreated());
        assertEquals(0, result.providersUpdated());
        assertEquals(4, result.modelsTotal());
        assertEquals(4, result.modelsCreated());
        assertEquals(3, result.pricingUnpriced());

        // 价格接口至少被调用一次（现在它是可选的，失败也不阻断），
        // 模型清单则来自分组 key 的 /v1/models。
        verify(newApi, org.mockito.Mockito.atLeastOnce()).fetchModelPlaza();
        verify(newApi, org.mockito.Mockito.atLeastOnce()).fetchModelIdsForKey(anyString());
    }

    @Test
    void classifiesCommonVideoVendorNamesAsVideo() {
        when(newApi.fetchModelPlaza()).thenReturn(plaza(
                group(1L, "media", "bytedance",
                        model("seedance-2.0", null),
                        model("wan-2.5", null),
                        model("hailuo-02", null),
                        model("runway-gen3", null))));

        syncService.sync();

        assertEquals(LlmModelEntity.TYPE_VIDEO, newApiModel("seedance-2.0").getModelType());
        assertEquals(LlmModelEntity.TYPE_VIDEO, newApiModel("wan-2.5").getModelType());
        assertEquals(LlmModelEntity.TYPE_VIDEO, newApiModel("hailuo-02").getModelType());
        assertEquals(LlmModelEntity.TYPE_VIDEO, newApiModel("runway-gen3").getModelType());
    }

    @Test
    void marksModelsTheGroupKeyCannotSeeAsUnavailable() {
        // 广场说这些模型都在 media 组，但 media 的 key 只列得到 sora：
        // veo3.1 是配置态残留（插件没配 channel mapping），必须标成不可用。
        when(newApi.fetchModelPlaza()).thenReturn(plaza(
                group(1L, "media", "bytedance",
                        modelIn("sora", "media", null),
                        modelIn("veo3.1", "media", null))));
        // 只读账号「已配置」由 mock 的 isConfigured 决定，不去动真实的 properties。
        when(groupKeyService.canProbe()).thenReturn(true);
        org.mockito.Mockito.doReturn(Map.of("media", "sk-media"))
                .when(groupKeyService).keysByGroup(anyList());
        org.mockito.Mockito.doReturn(List.of("sora")).when(newApi).fetchModelIdsForKey("sk-media");

        syncService.sync();

        LlmModelEntity sora = newApiModel("sora");
        assertTrue(sora.isUpstreamAvailable());
        assertEquals(List.of("media"), sora.displayGroupList());

        // 新语义：模型清单只来自分组 key 的 /v1/models。media 的 key 列不到 veo3.1，
        // 说明它这一刻根本不可路由 —— 它不会进入目录，用户也就点不到。
        assertFalse(modelRepository
                        .findBySourceAndExternalId(LlmModelEntity.SOURCE_NEW_API, "veo3.1")
                        .isPresent(),
                "实测不可路由的模型不应出现在目录里");
    }

    @Test
    void aRoundWithNoModelListsKeepsThePreviousCatalogue() {
        // 站点限流时 /v1/models 会回 200 + 空数组。整轮都没有任何分组结果时，
        // 必须保留上一份快照——否则一次限流就会把整个目录清空
        // （实测踩过：一次限流把 157 个模型全标成不可用）。
        when(newApi.fetchModelPlaza()).thenReturn(plaza(
                group(1L, "media", "bytedance", modelIn("sora", "media", null))));
        org.mockito.Mockito.doReturn(Map.of("media", "sk-media"))
                .when(groupKeyService).keysByGroup(anyList());
        org.mockito.Mockito.doReturn(List.of()).when(newApi).fetchModelIdsForKey("sk-media");

        assertThrows(ServiceUnavailableException.class, () -> syncService.sync(),
                "没有任何分组结果时必须保留旧快照，而不是把目录清空");
    }

    @Test
    void keepsModelsFromGroupsThatWereNotProbedThisRound() {
        // 只有 media 拿到结果，vip 这轮没拿到 key（限流/403）。
        // 模型清单只来自探测，所以 vip 的模型不会因为「这轮没问到」被误删；
        // media 看不到的那个模型则确实不该出现。
        when(newApi.fetchModelPlaza()).thenReturn(plaza(
                group(1L, "media", "bytedance",
                        modelIn("probe-shared-a", "media,vip", null),
                        modelIn("probe-media-only-a", "media,vip", null))));
        org.mockito.Mockito.doReturn(Map.of("media", "sk-media"))
                .when(groupKeyService).keysByGroup(anyList());
        org.mockito.Mockito.doReturn(java.util.List.of("probe-shared-a"))
                .when(newApi).fetchModelIdsForKey(anyString());

        syncService.sync();

        // media 的 key 列得到它 → 进目录，且展示分组只有 media（vip 没实测，不写进展示）。
        LlmModelEntity shared = newApiModel("probe-shared-a");
        assertTrue(shared.isUpstreamAvailable());
        assertEquals(List.of("media"), shared.displayGroupList());

        // media 的 key 列不到它，而 vip 这轮没测 → 没有任何证据说它可用 → 不进目录。
        // 这是「只信实测」的直接结果：宁可少显示，也不把用户导到一个可能失败的模型上。
        assertFalse(modelRepository
                        .findBySourceAndExternalId(LlmModelEntity.SOURCE_NEW_API, "probe-media-only-a")
                        .isPresent());
    }

    /**
     * 只探测到部分分组时，**没被问到的分组里那些已有行不能被降级**。
     *
     * <p>线上真实场景：35 个分组只有 1 个拿到了 key（其余 provision 撞上游登录 429）。
     * 旧实现无条件把所有已有行置 {@code upstream_available=false}，而模型清单只由探测结果
     * 产生 —— 结果是一轮同步把另外 34 个分组的模型整批标红，前台点进去必然失败，
     * 而那些模型在上游完全正常。</p>
     *
     * <p>区分「问过但没有」和「没问到」：前者该降级，后者是未知，保持原判。</p>
     */
    @Test
    void keepsExistingRowsOfGroupsThatWereNotProbed() {
        when(newApi.fetchModelPlaza()).thenReturn(plaza(
                group(1L, "media", "bytedance", modelIn("shared-x", "media,vip", null))));
        when(groupKeyService.canProbe()).thenReturn(true);
        org.mockito.Mockito.doReturn(Map.of("media", "sk-media"))
                .when(groupKeyService).keysByGroup(anyList());
        org.mockito.Mockito.doReturn(List.of("shared-x")).when(newApi).fetchModelIdsForKey("sk-media");

        // 先跑一轮，让 media/shared-x 与 vip/gone-y 都落进目录。
        syncService.sync();
        LlmModelEntity vipRow = new LlmModelEntity("gone-y", "gone-y", "test", "gone-y");
        vipRow.setSource(LlmModelEntity.SOURCE_NEW_API);
        vipRow.setExternalId("gone-y@vip");
        vipRow.setDisplayGroups("vip");
        vipRow.setUpstreamGroups("vip");
        vipRow.setUpstreamAvailable(true);
        vipRow.setStatus(LlmModelEntity.STATUS_ACTIVE);
        modelRepository.saveAndFlush(vipRow);
        assertTrue(vipRow.isUpstreamAvailable(), "前置：这一行在库里原本是可用的");

        // 第二轮：仍然只探 media。vip 这轮没被问到，它的行必须保持可用。
        org.mockito.Mockito.doReturn(java.util.List.of()).when(newApi).fetchModelIdsForKey("sk-media");
        org.mockito.Mockito.doReturn(java.util.List.of("shared-x"))
                .when(newApi).fetchModelIdsForKey("sk-media");
        syncService.sync();

        LlmModelEntity vipAfter = modelRepository.findBySourceAndExternalId(
                        LlmModelEntity.SOURCE_NEW_API, "gone-y@vip")
                .orElseThrow();
        assertTrue(vipAfter.isUpstreamAvailable(),
                "vip 这轮没被探测，不能因为没有「替它作证」就把已正常的模型判成不可用");
    }

    /**
     * 新拉到的模型不能被判成「上游下线」，下一轮没探到它的分组时更不能。
     *
     * <p>这条锁的是两个时序陷阱：</p>
     * <ul>
     *   <li>新建行必须先被置 {@code upstream_available=true}（它就是从探测结果里来的）；</li>
     *   <li>下一轮若该分组没拿到 key（限流/权限），不能因为它「没人作证」就翻成不可用 ——
     *       那正是「刚同步上来就变红」的观感来源。</li>
     * </ul>
     */
    @Test
    void aFreshlyDiscoveredModelStaysAvailableWhenItsGroupIsNotProbedNextRound() {
        when(newApi.fetchModelPlaza()).thenReturn(plaza(
                group(1L, "图片生成", "openai", modelIn("fresh-image-x", "图片生成", null))));
        when(groupKeyService.canProbe()).thenReturn(true);
        org.mockito.Mockito.doReturn(Map.of("图片生成", "sk-image"))
                .when(groupKeyService).keysByGroup(anyList());
        org.mockito.Mockito.doReturn(java.util.List.of("fresh-image-x"))
                .when(newApi).fetchModelIdsForKey("sk-image");

        syncService.sync();

        LlmModelEntity created = newApiModelIn("fresh-image-x", "图片生成");
        assertTrue(created.isUpstreamAvailable(), "刚从探测结果里建出来的行必须就是可用的");
        assertEquals(List.of("图片生成"), created.displayGroupList());

        // 第二轮：只剩另一个分组有 key，图片生成这轮完全没被问到。
        when(newApi.fetchModelPlaza()).thenReturn(plaza(
                group(2L, "other", "openai", modelIn("some-other", "other", null))));
        org.mockito.Mockito.doReturn(Map.of("other", "sk-other"))
                .when(groupKeyService).keysByGroup(anyList());
        org.mockito.Mockito.doReturn(java.util.List.of("some-other"))
                .when(newApi).fetchModelIdsForKey("sk-other");

        syncService.sync();

        LlmModelEntity after = newApiModelIn("fresh-image-x", "图片生成");
        assertTrue(after.isUpstreamAvailable(),
                "这轮没问过图片生成，不能把上一轮刚确认可用的模型翻成不可用");
    }

    /**
     * 「图片生成」组的图片模型：拉下来的那一轮可用，下一轮拿不到该组 key 时也不能翻成下线。
     *
     * <p>这是用户实际看到的现象 —— 刚在 gpt-image 组同步出来的模型，下一轮就显示「已下线」。
     * 完整时序是：</p>
     * <ol>
     *   <li>图片生成组拿到了 key，探测返回 gpt-image-2；</li>
     *   <li>旧版遗留行（external_id 是纯模型名）被认领，改写成本组那一行，置为可用；</li>
     *   <li>下一轮该组 key 没拿到（限流/会话满），旧实现把整批没有「替它作证」的行判死。</li>
     * </ol>
     */
    @Test
    void anImageModelFromTheImageGroupIsNotFlushedOfflineWhenThatGroupIsUnprobed() {
        // 先放一行旧格式的遗留行，模拟升级前的状态。
        LlmModelEntity legacy = new LlmModelEntity("gpt-image-2", "gpt-image-2", "openai", "gpt-image-2");
        legacy.setSource(LlmModelEntity.SOURCE_NEW_API);
        legacy.setExternalId("gpt-image-2");
        legacy.setModelType(LlmModelEntity.TYPE_IMAGE);
        legacy.setStatus(LlmModelEntity.STATUS_ACTIVE);
        legacy.setUpstreamAvailable(true);
        legacy.setUpstreamGroups("default");
        modelRepository.saveAndFlush(legacy);

        when(newApi.fetchModelPlaza()).thenReturn(plaza(
                group(1L, "图片生成", "openai", modelIn("gpt-image-2", "图片生成", null))));
        when(groupKeyService.canProbe()).thenReturn(true);
        org.mockito.Mockito.doReturn(Map.of("图片生成", "sk-image"))
                .when(groupKeyService).keysByGroup(anyList());
        org.mockito.Mockito.doReturn(java.util.List.of("gpt-image-2"))
                .when(newApi).fetchModelIdsForKey("sk-image");

        syncService.sync();

        // 遗留行被认领：同一行（不是新增一行），归属改成本组，且可用。
        LlmModelEntity claimed = newApiModelIn("gpt-image-2", "图片生成");
        assertTrue(claimed.isUpstreamAvailable(), "刚从图片生成组拉到的模型必须可用");
        assertEquals(List.of("图片生成"), claimed.displayGroupList());

        // 第二轮：图片生成组没拿到 key（会话满/限流），这轮只探另一个组。
        // 广场里仍然声明着图片生成组的模型，这正是不该被降级的场景。
        when(newApi.fetchModelPlaza()).thenReturn(plaza(
                group(1L, "图片生成", "openai", modelIn("gpt-image-2", "图片生成", null)),
                group(2L, "other", "openai", modelIn("some-chat-model", "other", null))));
        org.mockito.Mockito.doReturn(Map.of("other", "sk-other"))
                .when(groupKeyService).keysByGroup(anyList());
        org.mockito.Mockito.doReturn(java.util.List.of("some-chat-model"))
                .when(newApi).fetchModelIdsForKey("sk-other");

        syncService.sync();

        LlmModelEntity after = newApiModelIn("gpt-image-2", "图片生成");
        assertTrue(after.isUpstreamAvailable(),
                "图片生成组这轮没被问到，不能把刚拉下来的模型标成已下线");
    }

    @Test
    void keepsThePreviousCatalogueWhenNoGroupKeyIsAvailable() {
        // 一把分组 key 都没有（未配置只读账号 / 全部开通失败）：不能把所有模型判成不可用，
        // 更不能把目录清空 —— 直接放弃这一轮，保留上一份快照。
        when(newApi.fetchModelPlaza()).thenReturn(plaza(
                group(1L, "media", "xai", modelIn("sora", "media", null))));
        org.mockito.Mockito.doReturn(Map.of()).when(groupKeyService).keysByGroup(anyList());

        assertThrows(ServiceUnavailableException.class, () -> syncService.sync());

        verify(newApi, never()).fetchModelIdsForKey(anyString());
    }

    @Test
    void seedsDefaultMaxReferenceImagesForVideoModelsWithoutOverwritingOperatorCaps() {
        when(newApi.fetchModelPlaza()).thenReturn(plaza(
                group(1L, "media", "xai",
                        model("grok-imagine-video-1.5", null),
                        model("grok-imagine-video", null),
                        model("sora", null))));

        syncService.sync();

        assertTrue(newApiModel("grok-imagine-video-1.5").getCapabilitiesJson()
                .contains("\"maxReferenceImages\":14"));
        assertTrue(newApiModel("grok-imagine-video").getCapabilitiesJson()
                .contains("\"maxReferenceImages\":7"));
        assertTrue(newApiModel("sora").getCapabilitiesJson()
                .contains("\"maxReferenceImages\":4"));

        LlmModelEntity edited = newApiModel("sora");
        edited.setCapabilitiesJson(
                "{\"modes\":[\"text2video\"],\"maxReferenceImages\":2,\"audio\":false}");
        modelRepository.saveAndFlush(edited);

        syncService.sync();

        assertEquals(
                "{\"modes\":[\"text2video\"],\"maxReferenceImages\":2,\"audio\":false}",
                newApiModel("sora").getCapabilitiesJson(),
                "operator-edited video capabilities must survive a refresh");
    }

    @Test
    void appliesConfiguredModelTypeOverridesAndPreservesOperatorTypeOnRefresh() {
        when(newApi.fetchModelPlaza()).thenReturn(plaza(
                group(1L, "media", "vendor",
                        model("odd-vendor-clip", null),
                        model("mislabelled-chat", null))));

        newApiProperties.setModelTypeOverrides(Map.of("odd-vendor-clip", "VIDEO"));
        try {
            syncService.sync();
            assertEquals(LlmModelEntity.TYPE_VIDEO, newApiModel("odd-vendor-clip").getModelType());
            assertEquals(LlmModelEntity.TYPE_CHAT, newApiModel("mislabelled-chat").getModelType());

            LlmModelEntity fixed = newApiModel("mislabelled-chat");
            fixed.setModelType(LlmModelEntity.TYPE_VIDEO);
            modelRepository.saveAndFlush(fixed);

            syncService.sync();

            assertEquals(LlmModelEntity.TYPE_VIDEO, newApiModel("odd-vendor-clip").getModelType());
            assertEquals(LlmModelEntity.TYPE_VIDEO, newApiModel("mislabelled-chat").getModelType(),
                    "operator-corrected type must survive a refresh without an override");
        } finally {
            newApiProperties.setModelTypeOverrides(Map.of());
        }
    }

    @Test
    void preservesOperatorOwnedFieldsAcrossAnonymousRefreshes() {
        LlmModelEntity existing = new LlmModelEntity(
                "gpt-5", "Operator Name", "Operator Company", "legacy-route");
        existing.setSource(LlmModelEntity.SOURCE_NEW_API);
        existing.setExternalId("gpt-5");
        existing.setStatus("DISABLED");
        existing.setDescription("Operator description");
        existing.setIconUrl("https://cdn.example/gpt.png");
        existing.setCapabilitiesJson("{\"vision\":true}");
        existing.setContextWindow(200_000);
        existing.setMaxOutputTokens(50_000);
        existing.setSortOrder(42);
        existing.setUpstreamAvailable(false);
        existing = modelRepository.saveAndFlush(existing);
        Long originalId = existing.getId();

        when(newApi.fetchModelPlaza()).thenReturn(plaza(
                group(1L, "default", "openai", model("gpt-5", pricing("0.000001", null)))));

        syncService.sync();
        syncService.sync();

        LlmModelEntity refreshed = newApiModel("gpt-5");
        assertEquals(originalId, refreshed.getId());
        assertEquals("Operator Name", refreshed.getModelName());
        assertEquals("Operator Company", refreshed.getCompany());
        assertEquals("DISABLED", refreshed.getStatus());
        assertEquals("Operator description", refreshed.getDescription());
        assertEquals("https://cdn.example/gpt.png", refreshed.getIconUrl());
        assertEquals("{\"vision\":true}", refreshed.getCapabilitiesJson());
        assertEquals(200_000, refreshed.getContextWindow());
        assertEquals(50_000, refreshed.getMaxOutputTokens());
        assertEquals(42, refreshed.getSortOrder());
        assertEquals("gpt-5", refreshed.getRoute());
        assertEquals(publicProvider().getId(), refreshed.getProviderId());
        assertEquals(publicGroup().getId(), refreshed.getGroupId());
        assertTrue(refreshed.isUpstreamAvailable());
    }

    @Test
    void marksMissingModelsUnavailableWithoutDeletingTheirLocalRows() {
        // 第一轮：default 的 key 能列出两个模型。
        when(newApi.fetchModelPlaza())
                .thenReturn(plaza(group(1L, "default", "openai",
                        model("kept-model", pricing("0.000001", null)),
                        model("removed-model", pricing("0.000002", null)))))
                .thenReturn(plaza(group(1L, "default", "openai",
                        model("kept-model", pricing("0.000001", null)))));
        // 第一轮列出两个模型，第二轮只剩 kept-model。
        // 每次调用都重置广场缓存，让后续的 verify/断言看到「本轮」的广场。
        org.mockito.Mockito.doAnswer(invocation -> {
                return List.of("kept-model", "removed-model");
        }).doAnswer(invocation -> {
                return List.of("kept-model");
        }).when(newApi).fetchModelIdsForKey(anyString());

        syncService.sync();
        Long removedId = newApiModel("removed-model").getId();

        var result = syncService.sync();

        LlmModelEntity removed = modelRepository.findById(removedId).orElseThrow();
        assertFalse(removed.isUpstreamAvailable());
        assertTrue(newApiModel("kept-model").isUpstreamAvailable());
        assertEquals(1, result.modelsUnavailable());
        assertEquals(1, result.modelsUpdated());
    }

    @Test
    void neverPublishesVersionGroupsForSyncedModels() {
        when(newApi.fetchModelPlaza()).thenReturn(plaza(
                group(1L, "default", "openai",
                        model("gpt-5", pricing("0.000001", null)),
                        model("gpt-image-2", null)),
                group(2L, "media", "xai",
                        model("sora", null))));

        syncService.sync();
        syncService.sync();

        assertEquals(3, modelRepository.findBySource(LlmModelEntity.SOURCE_NEW_API).size());
        assertTrue(fallbackGroupRepository.findAll().isEmpty());
        assertTrue(fallbackMemberRepository.findAll().isEmpty());
        assertTrue(fallbackCatalog.visibleGroups(null, null).isEmpty());
    }

    @Test
    void disablesLegacyChannelProvidersAndClearsTheirCredentials() {
        LlmProviderEntity legacy = new LlmProviderEntity(
                "newapi-channel-101",
                "Legacy New API Channel",
                "OPENAI_COMPATIBLE",
                "https://upstream.example/v1",
                null,
                null,
                "BEARER",
                "config:new-api-management",
                LlmProviderEntity.STATUS_ACTIVE,
                0);
        legacy.setSource(LlmProviderEntity.SOURCE_NEW_API);
        legacy.setExternalId("101");
        legacy.setApiKey("legacy-management-secret");
        legacy.setCredentialFingerprint("legacy-fingerprint");
        legacy = providerRepository.saveAndFlush(legacy);

        when(newApi.fetchModelPlaza()).thenReturn(plaza(
                group(1L, "default", "openai", model("gpt-5", pricing("0.000001", null)))));

        var result = syncService.sync();

        LlmProviderEntity disabled = providerRepository.findById(legacy.getId()).orElseThrow();
        assertEquals(LlmProviderEntity.STATUS_DISABLED, disabled.getStatus());
        assertFalse(disabled.isUpstreamAvailable());
        assertNull(disabled.getApiKey());
        assertNull(disabled.getCredentialFingerprint());
        assertTrue(providerRepository.findByProviderKey(PUBLIC_PROVIDER_KEY).isPresent());
        assertEquals(1, result.providersUnavailable());
        assertEquals(1, result.providersCreated());
    }

    @Test
    void emptyOrFailedAnonymousSnapshotsLeaveTheCurrentCatalogueUntouched() {
        // 第一轮正常同步出一份目录。
        when(newApi.fetchModelPlaza()).thenReturn(plaza(
                group(1L, "default", "openai", model("gpt-5", pricing("0.000001", null)))));
        syncService.sync();

        long providersBefore = providerRepository.count();
        long modelsBefore = modelRepository.count();
        Long modelId = newApiModel("gpt-5").getId();

        // 之后整站不可用：价格接口报错、分组一把都拿不到 key。
        // 这种情况下必须保留上一份目录，绝不能把它清空。
        org.mockito.Mockito.reset(newApi, groupKeyService);
        when(groupKeyService.canProbe()).thenReturn(true);
        when(newApi.fetchModelPlaza())
                .thenThrow(new ServiceUnavailableException("plaza unavailable"));
        when(groupKeyService.knownGroups()).thenReturn(List.of("default"));
        when(groupKeyService.keysByGroup(anyList())).thenReturn(Map.of());

        assertThrows(ServiceUnavailableException.class, syncService::sync);
        assertSnapshotUnchanged(providersBefore, modelsBefore, modelId);
    }

    /**
     * 同一个模型出现在几个分组，就落几行 —— 不再按模型名合并。
     *
     * <p>合并成一行的话，「哪个分组的这个模型能用」只能塞进一个逗号串，管理端既看不出来
     * 也没法按分组筛选；拆开之后每行只归属一个分组，某个组挂了也一目了然。</p>
     */
    @Test
    void keepsOneRowPerGroupForTheSameModel() {
        when(newApi.fetchModelPlaza()).thenReturn(plaza(
                group(1L, "default", "openai", model("shared-model", pricing("0.000002", null))),
                group(2L, "discount", "azure", model("shared-model", pricing("0.000001", null)))));

        var result = syncService.sync();

        List<LlmModelEntity> rows = modelRepository.findBySource(LlmModelEntity.SOURCE_NEW_API)
                .stream()
                .filter(model -> "shared-model".equals(model.getModelKey()))
                .sorted(java.util.Comparator.comparing(LlmModelEntity::getExternalId))
                .toList();

        assertEquals(2, rows.size(), "两个分组应各占一行");
        assertEquals(2, result.modelsTotal());
        assertEquals(2, result.modelsCreated());

        // external_id 带上分组，保证 (source, external_id) 唯一。
        assertEquals("shared-model@default", rows.get(0).getExternalId());
        assertEquals("shared-model@discount", rows.get(1).getExternalId());

        // 每行只归属自己那个分组，而且都是实测到的，所以可用。
        assertEquals(List.of("default"), rows.get(0).displayGroupList());
        assertEquals(List.of("discount"), rows.get(1).displayGroupList());
        assertTrue(rows.get(0).isUpstreamAvailable());
        assertTrue(rows.get(1).isUpstreamAvailable());

        // 路由字段仍是纯模型名：请求链路按模型名解析，不受拆行影响。
        assertEquals("shared-model", rows.get(0).getRoute());
        assertEquals("shared-model", rows.get(1).getRoute());

        // upstream_groups 保留「这个模型一共在哪些组」，便于排查。
        assertEquals(List.of("default", "discount"), rows.get(0).upstreamGroupList());
    }

    @Test
    void leavesOperatorCuratedGroupsUntouched() {
        LlmModelEntity curated = new LlmModelEntity(
                "gpt-5", "GPT-5", "OpenAI", "gpt-5");
        curated.setSource(LlmModelEntity.SOURCE_NEW_API);
        curated.setExternalId("gpt-5");
        curated.setStatus(LlmModelEntity.STATUS_ACTIVE);
        curated.setUpstreamAvailable(true);
        curated = modelRepository.saveAndFlush(curated);

        LlmModelFallbackGroupEntity operatorGroup = fallbackGroupRepository.saveAndFlush(
                new LlmModelFallbackGroupEntity(
                        null, "gpt-5-version", "GPT-5 版本组", LlmModelEntity.TYPE_CHAT));
        fallbackMemberRepository.saveAndFlush(new LlmModelFallbackMemberEntity(
                operatorGroup.getId(), curated.getId(), 0));

        when(newApi.fetchModelPlaza()).thenReturn(plaza(
                group(1L, "default", "openai", model("gpt-5", pricing("0.000001", null)))));

        syncService.sync();

        assertEquals(1, fallbackGroupRepository.findAll().size());
        LlmModelFallbackGroupEntity kept = fallbackGroupRepository
                .findBySiteIdIsNullAndGroupKey("gpt-5-version")
                .orElseThrow();
        assertEquals(operatorGroup.getId(), kept.getId());
        assertEquals(operatorGroup.getDisplayName(), kept.getDisplayName());
    }

    @Test
    void preservesTheVideoDownloadOriginAndKeyAcrossRefreshes() {
        // The whole point of the dedicated column: api_key is cleared by design on every refresh,
        // so a download credential stored there would silently fall back to the relay key within
        // one sync interval — which is why it used to live in an environment variable.
        LlmProviderEntity seeded = new LlmProviderEntity(
                PUBLIC_PROVIDER_KEY,
                "New API Public Model Plaza",
                "OPENAI_COMPATIBLE",
                "https://new-api.example",
                null,
                null,
                "BEARER",
                "config:new-api-user-relay",
                LlmProviderEntity.STATUS_ACTIVE,
                0);
        seeded.setSource(LlmProviderEntity.SOURCE_NEW_API);
        seeded.setExternalId(PUBLIC_PROVIDER_KEY);
        seeded.setApiKey("sk-must-be-cleared");
        seeded.setVideoDownloadBaseUrl("https://api.example.com");
        seeded.setVideoDownloadApiKey("sk-demo-relay-video");
        providerRepository.saveAndFlush(seeded);

        when(newApi.fetchModelPlaza()).thenReturn(plaza(
                group(1L, "default", "openai", model("gpt-5", pricing("0.000001", null)))));

        syncService.sync();
        syncService.sync();

        LlmProviderEntity refreshed = publicProvider();
        assertNull(refreshed.getApiKey(), "the synced upstream key is operator-free by design");
        assertEquals("https://api.example.com", refreshed.getVideoDownloadBaseUrl());
        assertEquals("sk-demo-relay-video", refreshed.getVideoDownloadApiKey(),
                "the download key must survive the sync that clears api_key");
    }

    @Test
    void recordsTheGroupsAModelIsServedInAndTheSelectableGroups() {
        when(newApi.fetchModelPlaza()).thenReturn(catalogueWithGroups(
                List.of(new NewApiModelPlaza.GroupInfo("default", "Default group", BigDecimal.ONE),
                        new NewApiModelPlaza.GroupInfo("vip", "VIP group", new BigDecimal("2")))));

        syncService.sync();

        // enable_groups arrives untrimmed even though the caller is in `default`, so one read is
        // enough to know every group a model can be relayed through.
        assertEquals("default,vip", newApiModel("gpt-5").getUpstreamGroups());
        assertEquals("default", newApiModel("gpt-image-2").getUpstreamGroups());

        assertEquals(2, relayGroupRepository.count());
        NewApiGroupEntity vip = relayGroupRepository.findByGroupKey("vip").orElseThrow();
        assertEquals("VIP group", vip.getLabel());
        assertEquals(0, new BigDecimal("2").compareTo(vip.getRatio()));
        assertTrue(vip.isUsable());
    }

    @Test
    void flagsAGroupThatLeavesThePlazaWithoutDeletingIt() {
        when(newApi.fetchModelPlaza())
                .thenReturn(catalogueWithGroups(
                        List.of(new NewApiModelPlaza.GroupInfo("default", "Default group", BigDecimal.ONE),
                                new NewApiModelPlaza.GroupInfo("vip", "VIP group", BigDecimal.ONE))))
                .thenReturn(new NewApiModelPlaza(
                        "Public catalogue",
                        List.of(group(1L, "default", "openai", model("gpt-5", pricing("0", "0.000002")))),
                        List.of(new NewApiModelPlaza.GroupInfo(
                                "default", "Default group", BigDecimal.ONE))));

        syncService.sync();
        syncService.sync();

        // The row stays: an existing token may still carry the name, and its label/ratio are what
        // explains that token on the console.
        NewApiGroupEntity vip = relayGroupRepository.findByGroupKey("vip").orElseThrow();
        assertFalse(vip.isUsable());
        assertTrue(relayGroupRepository.findByGroupKey("default").orElseThrow().isUsable());
    }

    private NewApiModelPlaza catalogueWithGroups(List<NewApiModelPlaza.GroupInfo> availableGroups) {
        return new NewApiModelPlaza(
                "Public catalogue",
                List.of(group(1L, "default", "openai",
                        new NewApiModelPlaza.Model(
                                "gpt-5", "openai", pricing("0", "0.000002"),
                                List.of("default", "vip")),
                        new NewApiModelPlaza.Model(
                                "gpt-image-2", "openai", null, List.of("default")))),
                availableGroups);
    }

    private void assertSnapshotUnchanged(long providersBefore,
                                         long modelsBefore,
                                         Long modelId) {
        assertEquals(providersBefore, providerRepository.count());
        assertEquals(modelsBefore, modelRepository.count());
        LlmModelEntity model = modelRepository.findById(modelId).orElseThrow();
        assertTrue(model.isUpstreamAvailable());
        assertEquals(PUBLIC_PROVIDER_KEY, publicProvider().getProviderKey());
    }

    /**
     * 按模型名取目录里的第一行。
     *
     * <p>同步现在「每个分组各占一行」，external_id 是 {@code 模型名@分组}。测试关心的是
     * 「这个模型有没有进目录、类型对不对」，所以按 model_key 取第一行即可；
     * 需要精确到某一行时用 {@link #newApiModelIn(String, String)}。</p>
     */
    private LlmModelEntity newApiModel(String modelKey) {
        return modelRepository.findBySource(LlmModelEntity.SOURCE_NEW_API).stream()
                .filter(model -> modelKey.equals(model.getModelKey()))
                .findFirst()
                .orElseThrow(() -> new java.util.NoSuchElementException(
                        "no catalogue row for model " + modelKey));
    }

    /** 精确到「模型 + 分组」那一行。 */
    private LlmModelEntity newApiModelIn(String modelKey, String group) {
        return modelRepository.findBySourceAndExternalId(
                        LlmModelEntity.SOURCE_NEW_API, modelKey + "@" + group)
                .orElseThrow(() -> new java.util.NoSuchElementException(
                        "no catalogue row for " + modelKey + "@" + group));
    }

    private LlmProviderEntity publicProvider() {
        return providerRepository.findByProviderKey(PUBLIC_PROVIDER_KEY).orElseThrow();
    }

    private LlmModelGroupEntity publicGroup() {
        return groupRepository
                .findFirstBySiteIdIsNullAndGroupKeyOrderByIdAsc(PUBLIC_GROUP_KEY)
                .orElseThrow();
    }

    private static NewApiModelPlaza plaza(NewApiModelPlaza.Group... groups) {
        return new NewApiModelPlaza("Public catalogue", List.of(groups));
    }

    private static NewApiModelPlaza.Group group(
            Long id,
            String name,
            String platform,
            NewApiModelPlaza.Model... models) {
        return new NewApiModelPlaza.Group(id, name, platform, List.of(models));
    }

    private static NewApiModelPlaza.Model model(
            String name,
            NewApiModelPlaza.Pricing pricing) {
        return new NewApiModelPlaza.Model(name, "openai", pricing);
    }

    /**
     * 声明 {@code enable_groups} 的模型。
     *
     * <p>不带分组时 {@code PublicModel.merge} 会回落到 group 的 platform，而那是厂商标识
     * （openai / bytedance），不是分组名；要测分组相关逻辑必须显式给。</p>
     */
    private static NewApiModelPlaza.Model modelIn(
            String name,
            String groups,
            NewApiModelPlaza.Pricing pricing) {
        // 逗号分隔多组：enable_groups 是数组，不是「一个含逗号的组名」。
        List<String> list = groups == null || groups.isBlank()
                ? List.of()
                : java.util.Arrays.stream(groups.split(","))
                        .map(String::strip)
                        .filter(g -> !g.isEmpty())
                        .toList();
        return new NewApiModelPlaza.Model(name, "openai", pricing, list);
    }

    private static NewApiModelPlaza.Pricing pricing(String input, String output) {
        return new NewApiModelPlaza.Pricing(
                "token",
                decimal(input),
                decimal(output),
                null,
                null,
                null,
                null,
                null,
                null,
                List.of());
    }

    private static BigDecimal decimal(String value) {
        return value == null ? null : new BigDecimal(value);
    }
}
