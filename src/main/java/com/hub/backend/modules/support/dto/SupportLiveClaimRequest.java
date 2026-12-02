package com.hub.backend.modules.support.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record SupportLiveClaimRequest(
        @NotBlank(message = "请填写 staffKey")
        @Size(max = 128)
        String staffKey,

        @Size(max = 64)
        String displayName
) {
}
