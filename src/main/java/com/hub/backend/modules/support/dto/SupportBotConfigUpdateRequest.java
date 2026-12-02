package com.hub.backend.modules.support.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

public record SupportBotConfigUpdateRequest(
        Boolean enabled,
        @Size(max = 32) String onlineMode,
        @Size(max = 64) String timezone,
        String scheduleJson,
        @Size(max = 255) String welcomeTitle,
        @Size(max = 1024) String welcomeDescription,
        @Size(max = 255) String homeTitle,
        @Size(max = 128) String brandName,
        @Size(max = 32) String brandColor,
        /**
         * 上游基地址。{@code null} 表示不改；空字符串表示清除；非空表示覆盖。
         * 例：{@code https://api.example.com/v1}
         */
        @Size(max = 512) String platformBaseUrl,
        /**
         * 平台 API Key。{@code null} 表示不改；空字符串表示清除；非空表示覆盖写入。
         * 响应永不回显原文。
         */
        @Size(max = 2048) String platformApiKey,
        /**
         * 平台模型 id（来自上游 /models）。{@code null} 不改；空串清除；非空覆盖。
         * 客服只认此字段，不回退站点默认模型。
         */
        @Size(max = 128) String platformModelKey,
        @Size(max = 255) String agentName,
        @Size(max = 1024) String agentIconUrl,
        String systemPrompt,
        String chatPrologue,
        Boolean humanEnabled,
        @Size(max = 64) String humanTimezone,
        String humanScheduleJson,
        @Size(max = 1024) String humanOfflineMessage,
        @Size(max = 1024) String humanBusyMessage,
        @Min(1) @Max(50) Integer humanMaxConcurrentDefault,
        Boolean reopenToAiOnClose,
        Boolean queueEtaEnabled,
        /** 快捷 FAQ 条数；null 不改；范围 0–20 */
        @Min(0) @Max(20) Integer quickChipLimit
) {
}
