package com.hub.backend.modules.model;

import com.hub.backend.modules.model.entity.LlmModelEntity;
import com.hub.backend.modules.model.entity.NewApiGroupEntity;
import com.hub.backend.modules.model.repository.LlmModelRepository;
import com.hub.backend.modules.model.repository.NewApiGroupRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 分组路由的三条规则：默认分组优先、目录里不可用的分组被跳过、没有分组信息时不猜。
 */
@SpringBootTest(properties = {
        "app.new-api.group=default",
        "app.new-api.base-url=https://new-api.example",
        "app.new-api.catalog-sync-on-startup=false"
})
@Transactional
class ModelGroupRouterTest {

    @MockitoBean
    private NewApiCatalogSyncService catalogSyncService;

    @Autowired
    private ModelGroupRouter router;

    @Autowired
    private LlmModelRepository models;

    @Autowired
    private NewApiGroupRepository groups;

    @Test
    void prefersTheConfiguredGroupWhenTheModelIsAvailableThere() {
        useGroup("default", true);
        useGroup("vip", true);
        LlmModelEntity model = model("gpt-5", "vip,default");

        assertEquals(List.of("default", "vip"), router.candidateGroups(model.getId(), "default"));
        assertEquals("default", router.preferredGroup(model.getId(), "default"));
    }

    @Test
    void fallsBackToTheModelsOwnGroupWhenTheDefaultDoesNotServeIt() {
        useGroup("default", true);
        useGroup("图片生成", true);
        LlmModelEntity model = model("gpt-image-2", "图片生成");

        assertEquals(List.of("图片生成"), router.candidateGroups(model.getId(), "default"));
        assertEquals("图片生成", router.preferredGroup(model.getId(), "default"));
    }

    @Test
    void skipsGroupsTheCatalogueMarkedUnusable() {
        useGroup("default", true);
        useGroup("vip", false);
        useGroup("kimi", true);
        LlmModelEntity model = model("kimi-k2.5", "vip,kimi");

        assertEquals(List.of("kimi"), router.candidateGroups(model.getId(), "default"));
    }

    @Test
    void keepsTheDeclaredOrderWhenTheCatalogueHasNoGroupsYet() {
        // 分组表还没同步：不能凭一份空表把模型判死，按模型自述的顺序交给上游。
        LlmModelEntity model = model("glm-5.3", "default,vip");

        assertEquals(List.of("default", "vip"), router.candidateGroups(model.getId(), "default"));
    }

    @Test
    void returnsNoGroupForAModelWithoutGroupsOrForAMissingId() {
        LlmModelEntity model = model("legacy-model", null);

        assertTrue(router.candidateGroups(model.getId(), "default").isEmpty());
        assertNull(router.preferredGroup(model.getId(), "default"));
        assertTrue(router.candidateGroups(null, "default").isEmpty());
        assertTrue(router.candidateGroups(-1L, "default").isEmpty());
    }

    @Test
    void borrowsGroupsFromASiblingRowWithTheSameModelKey() {
        // 历史手工建的行不会有 upstream_groups；同步行才有。目录里选中老行时不能直接掉到 default。
        useGroup("default", true);
        useGroup("图片生成", true);
        LlmModelEntity legacy = model("gpt-image-2", null);
        LlmModelEntity oldLocalRow = legacy;
        oldLocalRow.setSource(LlmModelEntity.SOURCE_LOCAL);
        oldLocalRow.setExternalId("local-gpt-image-2");
        models.saveAndFlush(oldLocalRow);
        model("gpt-image-2", "图片生成");

        assertEquals(List.of("图片生成"), router.candidateGroups(legacy.getId(), "default"));
        assertEquals("图片生成", router.preferredGroup(legacy.getId(), "default"));
    }

    @Test
    void ignoresTheReservedAutoNameAsAPreference() {
        useGroup("default", true);
        useGroup("vip", true);
        LlmModelEntity model = model("gpt-5", "default,vip");

        assertEquals("default", router.preferredGroup(model.getId(), "auto"));
    }

    private void useGroup(String key, boolean usable) {
        NewApiGroupEntity group = groups.findByGroupKey(key)
                .orElseGet(() -> new NewApiGroupEntity(
                        key, null, BigDecimal.ONE, LocalDateTime.now()));
        group.refresh(null, BigDecimal.ONE, usable, LocalDateTime.now());
        groups.saveAndFlush(group);
    }

    private LlmModelEntity model(String key, String upstreamGroups) {
        LlmModelEntity model = new LlmModelEntity(key, key, "test", key);
        model.setSource(LlmModelEntity.SOURCE_NEW_API);
        model.setExternalId(key);
        model.setModelType(LlmModelEntity.TYPE_CHAT);
        model.setStatus(LlmModelEntity.STATUS_ACTIVE);
        model.setUpstreamAvailable(true);
        model.setUpstreamGroups(upstreamGroups);
        return models.saveAndFlush(model);
    }
    /**
     * 遗留行的 {@code upstream_groups='default'} 是迁移占位值，不能拿去路由。
     *
     * <p>实测事故：{@code gpt-image-2.5-flare} 只在「图片生成」组有渠道，但它是拆分前的旧行
     * （{@code external_id} 是纯模型名、{@code display_groups=NULL}、{@code upstream_groups='default'}），
     * 路由照单采信 default，上游回
     * {@code 分组 default 下模型 gpt-image-2.5-flare 无可用渠道} —— 好模型被报成不可用。</p>
     *
     * <p>同 key 的同步行知道真分组，所以要借它。</p>
     */
    @Test
    void ignoresThePlaceholderDefaultOfALegacyRow() {
        useGroup("default", true);
        useGroup("图片生成", true);

        // 同步出来的行：external_id 带 @，display_groups 有实测值。
        LlmModelEntity measured = new LlmModelEntity("gpt-image-2.5-flare", "gpt-image-2.5-flare",
                "test", "gpt-image-2.5-flare");
        measured.setSource(LlmModelEntity.SOURCE_NEW_API);
        measured.setExternalId("gpt-image-2.5-flare@图片生成");
        measured.setModelType(LlmModelEntity.TYPE_IMAGE);
        measured.setStatus(LlmModelEntity.STATUS_ACTIVE);
        measured.setUpstreamAvailable(true);
        measured.setDisplayGroups("图片生成");
        measured.setUpstreamGroups("图片生成");
        models.saveAndFlush(measured);

        // 遗留行：同一个 model_key，但只有占位 default。
        LlmModelEntity legacy = new LlmModelEntity("gpt-image-2.5-flare", "gpt-image-2.5-flare",
                "test", "gpt-image-2.5-flare");
        legacy.setSource(LlmModelEntity.SOURCE_NEW_API);
        legacy.setExternalId("gpt-image-2.5-flare");
        legacy.setModelType(LlmModelEntity.TYPE_IMAGE);
        legacy.setStatus(LlmModelEntity.STATUS_ACTIVE);
        legacy.setUpstreamAvailable(true);
        legacy.setUpstreamGroups("default");
        models.saveAndFlush(legacy);

        assertEquals(List.of("图片生成"), router.candidateGroups(legacy.getId(), "default"),
                "遗留行的 default 是占位值，应借用同 key 同步行的真分组");
    }

    /** 实测过的行以 display_groups 为准，不被 upstream_groups 的并集干扰顺序。 */
    @Test
    void prefersTheMeasuredDisplayGroup() {
        useGroup("default", true);
        useGroup("vip", true);
        LlmModelEntity model = model("probe-x", "vip,default");
        model.setDisplayGroups("vip");
        models.saveAndFlush(model);

        assertEquals(List.of("vip"), router.candidateGroups(model.getId(), "default"));
    }
    /**
     * {@code display_groups} 为空串（测过但没有分组路由到它）时，不能直接回落到 default。
     *
     * <p>空串看着像「实测结论」，其实只说明那次探测没看见它 —— 模型在别的分组里往往还是好的。
     * 直接回落到账号令牌会打出一个必然失败的请求，用户看到「模型不可用」，
     * 而真相是「问错了分组」。应退回 {@code upstream_groups} 里声明过的分组。</p>
     */
    @Test
    void fallsBackToUpstreamGroupsWhenTheMeasuredDisplayIsBlank() {
        useGroup("default", true);
        useGroup("图片生成", true);
        LlmModelEntity model = model("gpt-image-9", "图片生成");
        model.setDisplayGroups("");
        models.saveAndFlush(model);

        assertEquals(List.of("图片生成"), router.candidateGroups(model.getId(), "default"),
                "display_groups 空串不等于没有分组信息，应退回 upstream_groups");
    }
}
