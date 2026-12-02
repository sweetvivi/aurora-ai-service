package com.hub.backend.modules.support.dto;

import java.time.LocalDateTime;

public record SupportLiveMessageResponse(
        Long id,
        String role,
        String content,
        String visibility,
        String staffKey,
        String staffDisplayName,
        int sequenceNo,
        LocalDateTime createdAt
) {
}
