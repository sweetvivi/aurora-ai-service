package com.hub.backend.modules.support.dto;

import java.time.LocalDateTime;
import java.util.List;

public record SupportLiveSessionAdminResponse(
        Long sessionId,
        Long conversationId,
        Long siteId,
        String humanStatus,
        String assigneeStaffKey,
        String assigneeDisplayName,
        String handoffReason,
        String pageUrl,
        int queuePriority,
        int version,
        LocalDateTime queuedAt,
        LocalDateTime offlineAt,
        LocalDateTime claimedAt,
        LocalDateTime closedAt,
        LocalDateTime lastUserMessageAt,
        LocalDateTime lastAgentMessageAt,
        LocalDateTime createdAt,
        LocalDateTime updatedAt,
        SupportLiveUserSummaryResponse user,
        List<SupportLiveMessageResponse> messages
) {
}
