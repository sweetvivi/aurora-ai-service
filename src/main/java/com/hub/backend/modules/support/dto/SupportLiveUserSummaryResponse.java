package com.hub.backend.modules.support.dto;

import java.time.LocalDateTime;

public record SupportLiveUserSummaryResponse(
        Long userId,
        String username,
        String nickname,
        LocalDateTime registeredAt,
        LocalDateTime lastLoginAt
) {
}
