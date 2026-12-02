package com.hub.backend.modules.support.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record SupportLiveCloseRequest(
        @NotBlank(message = "请填写 staffKey")
        @Size(max = 128)
        String staffKey,

        /** null=跟随站点配置 reopen_to_ai_on_close。 */
        Boolean reopenToAi,

        @Size(max = 255)
        String resolution
) {
}
