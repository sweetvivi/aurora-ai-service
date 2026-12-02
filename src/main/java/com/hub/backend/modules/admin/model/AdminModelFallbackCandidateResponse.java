package com.hub.backend.modules.admin.model;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

/**
 * 可加入版本组的模型；不限制必须属于同一系列。
 *
 * <p><b>不含价格。</b>价格只在 New API 的 {@code /api/pricing} 里，而那个接口强制要求登录
 * 会话；该站点的登录有严格的频率与数量限制，让「打开管理页挑模型」变成「消耗登录配额」
 * 不划算。挑模型真正需要的分组信息（{@code upstreamGroups}）来自目录同步的实测结果。</p>
 */
@Schema(name = "AdminModelFallbackCandidate",
        description = "可加入版本组的模型；不限制必须属于同一系列。分组来自目录同步实测")
public record AdminModelFallbackCandidateResponse(
        Long modelId,
        String modelKey,
        String modelName,
        String modelType,
        String company,
        String route,
        Long siteId,
        boolean global,
        /**
         * 上游（New API）实测可用这个模型的分组，按同步时的顺序。
         *
         * <p>分组决定价格倍率，运营挑模型时靠它判断「同名模型是不是走了贵分组」。
         * 空列表表示没有任何分组能路由到它。</p>
         */
        List<String> upstreamGroups,
        boolean thinking,
        boolean supportsVision,
        boolean supportsTools
) {
    public AdminModelFallbackCandidateResponse {
        upstreamGroups = upstreamGroups == null ? List.of() : List.copyOf(upstreamGroups);
    }
}
