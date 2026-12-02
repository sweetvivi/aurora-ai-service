package com.hub.backend.modules.support.dto;

import jakarta.validation.constraints.Size;

/**
 * 拉取客服上游模型列表。未传的字段回落到已保存配置。
 * 用于「填了新 Key 尚未保存」时先试拉。
 */
public record SupportPlatformModelsRequest(
        @Size(max = 512) String platformBaseUrl,
        @Size(max = 2048) String platformApiKey
) {
}
