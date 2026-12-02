package com.hub.backend.modules.support.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record SupportLiveMessageRequest(
        @NotBlank(message = "请填写消息内容")
        @Size(max = 4000, message = "消息过长")
        String content,

        /** 坐席发消息时必填；用户侧忽略。 */
        @Size(max = 128)
        String staffKey
) {
}
