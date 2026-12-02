package com.hub.backend.modules.support.dto;

public record SupportBotConfigResponse(
        Long id,
        Long siteId,
        String agentSn,
        Long agentId,
        boolean enabled,
        String onlineMode,
        String timezone,
        String scheduleJson,
        String welcomeTitle,
        String welcomeDescription,
        String homeTitle,
        String brandName,
        String brandColor,
        /** 客服上游基地址；可明文回显 */
        String platformBaseUrl,
        /** 是否已配置平台 API Key；密钥原文永不回显 */
        boolean platformApiKeySet,
        /** 用平台 Key 拉取后手选的上游模型 id；不走站点默认模型 */
        String platformModelKey,
        String systemPrompt,
        String chatPrologue,
        String agentName,
        String agentIconUrl,
        boolean humanEnabled,
        String humanTimezone,
        String humanScheduleJson,
        String humanOfflineMessage,
        String humanBusyMessage,
        int humanMaxConcurrentDefault,
        boolean reopenToAiOnClose,
        boolean queueEtaEnabled,
        /** 挂件底部快捷 FAQ 条数；0 表示不展示 */
        int quickChipLimit
) {
}
