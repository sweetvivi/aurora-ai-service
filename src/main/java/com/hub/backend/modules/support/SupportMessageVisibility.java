package com.hub.backend.modules.support;

import java.util.Locale;

/**
 * 客服消息可见性（{@code agent_chat_messages.visibility}）。
 */
public enum SupportMessageVisibility {
    PUBLIC,
    INTERNAL;

    public static SupportMessageVisibility from(String raw) {
        if (raw == null || raw.isBlank()) {
            return PUBLIC;
        }
        try {
            return SupportMessageVisibility.valueOf(raw.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("未知 visibility: " + raw, exception);
        }
    }

    public boolean visibleToUser() {
        return this == PUBLIC;
    }
}
