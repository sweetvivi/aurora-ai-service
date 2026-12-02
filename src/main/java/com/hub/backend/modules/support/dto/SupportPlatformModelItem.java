package com.hub.backend.modules.support.dto;

/** 用客服平台 Key 从上游拉到的模型。 */
public record SupportPlatformModelItem(
        String id,
        String ownedBy
) {
}
