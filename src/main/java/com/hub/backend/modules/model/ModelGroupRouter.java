package com.hub.backend.modules.model;

import com.hub.backend.modules.model.entity.LlmModelEntity;
import com.hub.backend.modules.model.entity.NewApiGroupEntity;
import com.hub.backend.modules.model.repository.LlmModelRepository;
import com.hub.backend.modules.model.repository.NewApiGroupRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 一个模型该用哪个上游分组。
 *
 * <p>New API 的模型属于若干分组（{@code enable_groups}，同步进
 * {@code llm_models.upstream_groups}）；Relay Token 只能选其中一个分组。这里给出候选顺序，
 * 由凭据层去取对应分组的钥匙。</p>
 *
 * <p>顺序规则：先用配置的默认分组（{@code app.new-api.group}），因为那是历史行为，价格与渠道
 * 都是运营按它验过的；只有当模型不在默认分组里时，才按模型自己声明的顺序往下挑。反过来
 * （优先「第一个」分组）会让原本跑在默认分组上的请求被悄悄改道到别的分组，账单跟着变。</p>
 */
@Service
@Transactional(readOnly = true)
public class ModelGroupRouter {

    private static final Logger log = LoggerFactory.getLogger(ModelGroupRouter.class);

    /** New API 的默认分组名；账号令牌本身就绑在这个组上。 */
    private static final String DEFAULT_GROUP = "default";

    private final LlmModelRepository models;
    private final NewApiGroupRepository groups;

    public ModelGroupRouter(LlmModelRepository models, NewApiGroupRepository groups) {
        this.models = models;
        this.groups = groups;
    }

    /**
     * 该模型的候选分组，按优先级排列。
     *
     * @param modelId   目录行（{@code llm_models.id}）；{@code null} 表示未指定，返回空
     * @param preferred 优先使用的分组名（通常是 {@code app.new-api.group}），可为空
     * @return 候选分组；空表示「没有分组信息，按默认分组走」
     */
    public List<String> candidateGroups(Long modelId, String preferred) {
        if (modelId == null) {
            return List.of();
        }
        LlmModelEntity model = models.findById(modelId).orElse(null);
        if (model == null) {
            return List.of();
        }
        List<String> declared = declaredGroups(model);
        if (declared.isEmpty()) {
            // 同一个对外 key 可能有多行：历史手工建的行（source=LOCAL）永远不会被目录同步
            // 写到 upstream_groups，而同步行才有。目录里被选中的若是那条老行，分组信息就是空的，
            // 于是回落到账号令牌（default 组）——只在别的分组有渠道的模型会拿到
            // 「No available channel for model X under group default」，看起来像模型不可用。
            // 借同 key 其它行的分组，比直接用 default 去撞要准。
            declared = siblingGroups(model.getModelKey());
        }
        if (declared.isEmpty()) {
            return List.of();
        }

        Set<String> usable = usableGroups();
        LinkedHashSet<String> ordered = new LinkedHashSet<>();
        String preferredGroup = normalize(preferred);
        if (preferredGroup != null && declared.contains(preferredGroup)
                && isUsable(preferredGroup, usable)) {
            ordered.add(preferredGroup);
        }
        for (String group : declared) {
            if (isUsable(group, usable)) {
                ordered.add(group);
            }
        }
        if (ordered.isEmpty()) {
            // 目录里一个都不「可用」：可能是 newapi_groups 还没同步过。按模型自述的顺序照用，
            // 让上游去拒绝 —— 这比凭本地一份过期分组表把模型判死要好。
            log.debug("Model {} declares groups {} but none is in the synced catalogue; "
                    + "using the declared order", modelId, declared);
            ordered.addAll(declared);
        }
        return List.copyOf(ordered);
    }

    /** 首选分组；没有分组信息时返回空，调用方回落到 {@code app.new-api.group}。 */
    public String preferredGroup(Long modelId, String preferred) {
        List<String> candidates = candidateGroups(modelId, preferred);
        return candidates.isEmpty() ? null : candidates.get(0);
    }

    /**
     * 同 key 其它行声明的分组。
     *
     * <p>优先取「上游可用且在售」的那行，其次任意一行；都没有分组信息时返回空。</p>
     */
    /**
     * 这一行模型自述的分组，按可信度排序。
     *
     * <p><b>实测优先。</b>{@code display_groups} 是探测出来的结论，直接用；
     * 只有它还是 {@code null}（这一轮没测到）时才退回 {@code upstream_groups}。</p>
     *
     * <p><b>遗留行的 {@code default} 不可信。</b>拆分之前的旧行（{@code external_id} 是纯模型名）
     * 被早期迁移统一填了 {@code upstream_groups='default'}，那是占位值、不是事实。
     * 直接采信它的后果实测过：{@code gpt-image-2.5-flare} 明明只在「图片生成」组有渠道，
     * 却被路由到 {@code default}，上游回
     * {@code 分组 default 下模型 ... 无可用渠道}，对一个好模型报「不可用」。
     * 所以这种「只有一个 default」的遗留行要先问同 key 的其它行 —— 同步过的行才知道真分组。</p>
     */
    private List<String> declaredGroups(LlmModelEntity model) {
        String display = model.getDisplayGroups();
        if (display != null && !display.isBlank()) {
            return model.displayGroupList();
        }
        /*
         * display_groups 为 NULL（这一轮没测到）或空串（测过但没有分组路由到它）时，
         * 都不能直接当成「没有分组信息」然后回落到账号令牌（default 组）。
         *
         * 空串这一种尤其坑：它看起来是「实测结论」，实际只说明那次探测没看见它，
         * 模型在别的分组里往往还是好的。回落到 default 会打出一个必然失败的请求，
         * 用户看到的是「模型不可用」，而真相是「问错了分组」。
         * 这里退回 upstream_groups，至少还能试到声明过的那个分组。
         */
        List<String> upstream = model.upstreamGroupList();
        boolean placeholderDefault = upstream.size() == 1
                && DEFAULT_GROUP.equals(upstream.get(0));
        if (placeholderDefault) {
            List<String> sibling = siblingGroups(model.getModelKey());
            if (!sibling.isEmpty()) {
                return sibling;
            }
        }
        return upstream;
    }

    private List<String> siblingGroups(String modelKey) {
        if (modelKey == null || modelKey.isBlank()) {
            return List.of();
        }
        List<LlmModelEntity> siblings = models.findByModelKeyOrderByIdAsc(modelKey);
        for (LlmModelEntity sibling : siblings) {
            if (!sibling.isUpstreamAvailable()) {
                continue;
            }
            List<String> groups = sibling.upstreamGroupList();
            if (!groups.isEmpty()) {
                return groups;
            }
        }
        for (LlmModelEntity sibling : siblings) {
            List<String> groups = sibling.upstreamGroupList();
            if (!groups.isEmpty()) {
                return groups;
            }
        }
        return List.of();
    }

    private Set<String> usableGroups() {
        List<NewApiGroupEntity> usable = groups.findByUsableTrueOrderByRatioAscGroupKeyAsc();
        if (usable.isEmpty()) {
            return Set.of();
        }
        List<String> names = new ArrayList<>(usable.size());
        for (NewApiGroupEntity group : usable) {
            names.add(group.getGroupKey());
        }
        return Set.copyOf(names);
    }

    /** 分组表还没同步时不拦：{@code usable} 为空表示「不知道」，不是「都不可用」。 */
    private static boolean isUsable(String group, Set<String> usable) {
        return usable.isEmpty() || usable.contains(group);
    }

    private static String normalize(String group) {
        if (group == null || group.isBlank()) {
            return null;
        }
        String trimmed = group.strip();
        if ("auto".equals(trimmed.toLowerCase(Locale.ROOT))) {
            return null;
        }
        return trimmed;
    }
}
