package com.hub.backend.modules.support.dto;

import java.time.LocalDateTime;

public record SupportLiveInboxItemResponse(
        Long sessionId,
        Long conversationId,
        Long userId,
        String username,
        String nickname,
        String humanStatus,
        String assigneeStaffKey,
        String assigneeDisplayName,
        String handoffReason,
        String pageUrl,
        int queuePriority,
        LocalDateTime queuedAt,
        LocalDateTime offlineAt,
        LocalDateTime claimedAt,
        LocalDateTime closedAt,
        LocalDateTime lastUserMessageAt,
        LocalDateTime lastAgentMessageAt,
        LocalDateTime updatedAt
) {
}
