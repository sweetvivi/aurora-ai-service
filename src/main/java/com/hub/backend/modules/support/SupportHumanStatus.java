package com.hub.backend.modules.support;

import java.util.Locale;

/**
 * 客服会话人工状态（挂在 {@code support_live_sessions.human_status}）。
 */
public enum SupportHumanStatus {
    AI_ACTIVE,
    QUEUED,
    LIVE,
    OFFLINE_PENDING,
    CLOSED;

    public static SupportHumanStatus from(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("human_status 不能为空");
        }
        try {
            return SupportHumanStatus.valueOf(raw.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("未知 human_status: " + raw, exception);
        }
    }

    public boolean allowsAiReply() {
        return this == AI_ACTIVE;
    }

    public boolean isOpenHuman() {
        return this == QUEUED || this == LIVE || this == OFFLINE_PENDING;
    }
}
