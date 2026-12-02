package com.hub.backend.modules.support;

import java.util.Locale;

/**
 * 坐席在线态（{@code support_staff_presence.presence}）。
 */
public enum SupportStaffPresenceStatus {
    OFFLINE,
    ONLINE,
    BUSY;

    public static SupportStaffPresenceStatus from(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("presence 不能为空");
        }
        try {
            return SupportStaffPresenceStatus.valueOf(raw.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("未知 presence: " + raw, exception);
        }
    }

    public boolean canClaimNew() {
        return this == ONLINE;
    }
}
