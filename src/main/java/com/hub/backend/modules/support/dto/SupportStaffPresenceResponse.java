package com.hub.backend.modules.support.dto;

import java.time.LocalDateTime;

public record SupportStaffPresenceResponse(
        Long id,
        Long siteId,
        String staffKey,
        String displayName,
        String presence,
        int maxConcurrent,
        long currentLiveCount,
        LocalDateTime lastSeenAt,
        LocalDateTime signedInAt,
        LocalDateTime updatedAt
) {
}
