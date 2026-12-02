package com.hub.backend.modules.support.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 转接人工会话。{@code toStaffKey} 为空则退回排队供他人抢单。
 */
public record SupportLiveTransferRequest(
        @NotBlank(message = "请填写 staffKey")
        @Size(max = 128)
        String staffKey,

        @Size(max = 128)
        String toStaffKey,

        @Size(max = 64)
        String toDisplayName
) {
}
