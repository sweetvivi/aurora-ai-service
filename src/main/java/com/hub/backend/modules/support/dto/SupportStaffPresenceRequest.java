package com.hub.backend.modules.support.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 坐席签入 / 签出 / 忙碌。
 */
public record SupportStaffPresenceRequest(
        @NotBlank(message = "请填写 staffKey")
        @Size(max = 128)
        String staffKey,

        @NotBlank(message = "请填写 presence")
        @Size(max = 16)
        String presence,

        @Size(max = 64)
        String displayName,

        @Min(1) @Max(50)
        Integer maxConcurrent
) {
}
