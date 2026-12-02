package com.hub.backend.modules.support.dto;

import java.time.LocalDateTime;

/**
 * 用户侧人工会话摘要。
 */
public record SupportLiveSessionResponse(
        Long sessionId,
        Long conversationId,
        String humanStatus,
        String assigneeDisplayName,
        Integer queuePosition,
        String nextOpenAt,
        String statusMessage,
        String pageUrl,
        String handoffReason,
        LocalDateTime queuedAt,
        LocalDateTime offlineAt,
        LocalDateTime claimedAt,
        LocalDateTime updatedAt
) {
}
