package com.hub.backend.modules.support.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record SupportStaffHeartbeatRequest(
        @NotBlank(message = "请填写 staffKey")
        @Size(max = 128)
        String staffKey
) {
}
