package com.hub.backend.modules.support.dto;

import jakarta.validation.constraints.Size;

/**
 * 用户一键转人工。
 */
public record SupportLiveRequest(
        Long conversationId,

        @Size(max = 512, message = "页面地址过长")
        String pageUrl,

        /** USER_CLICK / AI_SUGGEST 等；缺省 USER_CLICK。 */
        @Size(max = 64, message = "转人工原因过长")
        String reason
) {
}
