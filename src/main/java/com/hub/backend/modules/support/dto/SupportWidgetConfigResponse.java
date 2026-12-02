package com.hub.backend.modules.support.dto;

import java.util.List;

public record SupportWidgetConfigResponse(
        boolean enabled,
        boolean online,
        String onlineMode,
        String homeTitle,
        String welcomeTitle,
        String welcomeDescription,
        String brandName,
        String brandColor,
        String agentSn,
        String chatPrologue,
        String agentName,
        String agentIconUrl,
        List<SupportFaqItemResponse> faqs,
        /** 挂件底部快捷 FAQ 展示条数；0 表示不展示。 */
        int quickChipLimit,
        /** 是否启用人工通道。 */
        boolean humanEnabled,
        /** 当前是否在人工营业时段（可进排队；不含坐席是否签入）。 */
        boolean humanAvailable,
        /** 当前用户人工状态；未登录或无会话时为 AI_ACTIVE。 */
        String humanStatus,
        /** 非营业时下次可服务时间（ISO-8601）；营业中为 null。 */
        String nextOpenAt,
        Integer queuePosition,
        String humanOfflineMessage,
        String statusMessage
) {
}
