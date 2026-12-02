package com.hub.backend.modules.admin.model;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDateTime;

/**
 * 版本组里的一个模型，以及它此刻能不能用。
 *
 * <p><b>不含价格。</b>价格只存在于 New API 的 {@code /api/pricing}，而它强制要求登录会话——
 * 那个站点的登录有严格的频率与数量限制（429 签发限制 / 409 会话上限），把「打开一个管理页」
 * 变成「消耗一个登录配额」并不划算；而且价格在这里的唯一用途也只是排序，{@code priority}
 * 已经足够，运维自己排的顺序比按单价猜更可控。</p>
 */
@Schema(name = "AdminModelFallbackMember",
        description = "版本组中的具体模型及当前可执行状态；顺序由 priority 决定")
public record AdminModelFallbackMemberResponse(
        Long id,
        Long modelId,
        String modelKey,
        String modelName,
        String modelType,
        String company,
        String route,
        Long siteId,
        String status,
        boolean upstreamAvailable,
        int priority,
        boolean enabled,
        boolean eligible,
        String ineligibleReason,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
}
