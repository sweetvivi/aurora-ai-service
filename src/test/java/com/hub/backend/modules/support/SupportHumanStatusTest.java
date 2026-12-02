package com.hub.backend.modules.support;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SupportHumanStatusTest {

    @Test
    void from_parsesCaseInsensitive() {
        assertEquals(SupportHumanStatus.QUEUED, SupportHumanStatus.from("queued"));
        assertEquals(SupportHumanStatus.LIVE, SupportHumanStatus.from(" LIVE "));
        assertEquals(SupportHumanStatus.OFFLINE_PENDING, SupportHumanStatus.from("OFFLINE_PENDING"));
    }

    @Test
    void from_rejectsUnknown() {
        assertThrows(IllegalArgumentException.class, () -> SupportHumanStatus.from("WAITING"));
        assertThrows(IllegalArgumentException.class, () -> SupportHumanStatus.from(""));
    }

    @Test
    void allowsAiReply_onlyWhenAiActive() {
        assertTrue(SupportHumanStatus.AI_ACTIVE.allowsAiReply());
        assertFalse(SupportHumanStatus.QUEUED.allowsAiReply());
        assertFalse(SupportHumanStatus.LIVE.allowsAiReply());
        assertFalse(SupportHumanStatus.OFFLINE_PENDING.allowsAiReply());
        assertFalse(SupportHumanStatus.CLOSED.allowsAiReply());
    }

    @Test
    void isOpenHuman_coversActiveHumanPaths() {
        assertTrue(SupportHumanStatus.QUEUED.isOpenHuman());
        assertTrue(SupportHumanStatus.LIVE.isOpenHuman());
        assertTrue(SupportHumanStatus.OFFLINE_PENDING.isOpenHuman());
        assertFalse(SupportHumanStatus.AI_ACTIVE.isOpenHuman());
        assertFalse(SupportHumanStatus.CLOSED.isOpenHuman());
    }

    @Test
    void presence_canClaimOnlyWhenOnline() {
        assertTrue(SupportStaffPresenceStatus.ONLINE.canClaimNew());
        assertFalse(SupportStaffPresenceStatus.BUSY.canClaimNew());
        assertFalse(SupportStaffPresenceStatus.OFFLINE.canClaimNew());
    }

    @Test
    void visibility_internalHiddenFromUser() {
        assertTrue(SupportMessageVisibility.PUBLIC.visibleToUser());
        assertFalse(SupportMessageVisibility.INTERNAL.visibleToUser());
        assertEquals(SupportMessageVisibility.PUBLIC, SupportMessageVisibility.from(null));
    }
}
