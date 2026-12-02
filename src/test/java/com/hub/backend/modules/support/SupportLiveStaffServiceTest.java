package com.hub.backend.modules.support;

import com.hub.backend.common.exception.ConflictException;
import com.hub.backend.common.exception.InvalidRequestException;
import com.hub.backend.modules.agent.AgentService;
import com.hub.backend.modules.agent.entity.AgentChatMessageEntity;
import com.hub.backend.modules.agent.repository.AgentChatMessageRepository;
import com.hub.backend.modules.support.dto.SupportLiveClaimRequest;
import com.hub.backend.modules.support.dto.SupportLiveCloseRequest;
import com.hub.backend.modules.support.dto.SupportLiveMessageRequest;
import com.hub.backend.modules.support.dto.SupportLiveSessionAdminResponse;
import com.hub.backend.modules.support.dto.SupportStaffPresenceRequest;
import com.hub.backend.modules.support.dto.SupportStaffPresenceResponse;
import com.hub.backend.modules.support.entity.SupportBotConfigEntity;
import com.hub.backend.modules.support.entity.SupportLiveSessionEntity;
import com.hub.backend.modules.support.entity.SupportStaffPresenceEntity;
import com.hub.backend.modules.support.repository.SupportLiveSessionRepository;
import com.hub.backend.modules.support.repository.SupportStaffPresenceRepository;
import com.hub.backend.modules.user.entity.UserAccountEntity;
import com.hub.backend.modules.user.repository.UserAccountRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.lang.reflect.Field;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SupportLiveStaffServiceTest {

    @Mock
    private SupportBotService botService;
    @Mock
    private SupportLiveSessionRepository liveSessions;
    @Mock
    private SupportStaffPresenceRepository presenceRepo;
    @Mock
    private AgentService agentService;
    @Mock
    private AgentChatMessageRepository messages;
    @Mock
    private UserAccountRepository accounts;
    @Mock
    private SupportLiveEventPublisher events;

    private SupportLiveStaffService service;
    private SupportBotConfigEntity config;

    @BeforeEach
    void setUp() {
        service = new SupportLiveStaffService(
                botService, liveSessions, presenceRepo, agentService, messages, accounts, events);
        config = new SupportBotConfigEntity();
        config.setSiteId(10L);
        config.setHumanEnabled(true);
        config.setHumanMaxConcurrentDefault(3);
        config.setReopenToAiOnClose(true);
        lenient().when(agentService.appendSystemMessage(anyLong(), anyString()))
                .thenAnswer(inv -> stubSystemMessage(inv.getArgument(1)));
    }

    @Test
    void updatePresence_online_savesPresence() {
        when(botService.requireConfig(10L)).thenReturn(config);
        when(presenceRepo.findBySiteIdAndStaffKey(10L, "s1")).thenReturn(Optional.empty());
        when(presenceRepo.saveAndFlush(any())).thenAnswer(inv -> {
            SupportStaffPresenceEntity entity = inv.getArgument(0);
            setId(entity, 1L);
            return entity;
        });
        when(liveSessions.countByAssigneeStaffKeyAndHumanStatus("s1", SupportHumanStatus.LIVE.name()))
                .thenReturn(0L);
        when(botService.isHumanWithinBusinessHours(config)).thenReturn(true);
        when(liveSessions.findBySiteIdAndHumanStatus(10L, SupportHumanStatus.OFFLINE_PENDING.name()))
                .thenReturn(List.of());

        SupportStaffPresenceResponse response = service.updatePresence(
                10L, new SupportStaffPresenceRequest("s1", "ONLINE", "小张", null));

        assertEquals("ONLINE", response.presence());
        assertEquals("小张", response.displayName());
        ArgumentCaptor<SupportStaffPresenceEntity> captor =
                ArgumentCaptor.forClass(SupportStaffPresenceEntity.class);
        verify(presenceRepo).saveAndFlush(captor.capture());
        assertEquals(SupportStaffPresenceStatus.ONLINE.name(), captor.getValue().getPresence());
    }

    @Test
    void claim_whenAlreadyTaken_throwsConflict() {
        when(botService.requireConfig(10L)).thenReturn(config);
        SupportStaffPresenceEntity presence = onlinePresence();
        when(presenceRepo.findBySiteIdAndStaffKey(10L, "s1")).thenReturn(Optional.of(presence));
        when(liveSessions.countByAssigneeStaffKeyAndHumanStatus("s1", SupportHumanStatus.LIVE.name()))
                .thenReturn(0L);
        when(botService.isHumanWithinBusinessHours(config)).thenReturn(true);
        when(liveSessions.findBySiteIdAndHumanStatus(10L, SupportHumanStatus.OFFLINE_PENDING.name()))
                .thenReturn(List.of());

        SupportLiveSessionEntity session = queuedSession();
        when(liveSessions.findById(77L)).thenReturn(Optional.of(session));
        when(liveSessions.claimIfQueued(eq(77L), eq(0), eq("s1"), eq("小张"), any()))
                .thenReturn(0);

        assertThrows(ConflictException.class, () -> service.claim(
                10L, 77L, new SupportLiveClaimRequest("s1", "小张")));
        verify(agentService, never()).appendSystemMessage(anyLong(), anyString());
    }

    @Test
    void claim_success_writesSystemMessage() {
        when(botService.requireConfig(10L)).thenReturn(config);
        SupportStaffPresenceEntity presence = onlinePresence();
        when(presenceRepo.findBySiteIdAndStaffKey(10L, "s1")).thenReturn(Optional.of(presence));
        when(liveSessions.countByAssigneeStaffKeyAndHumanStatus("s1", SupportHumanStatus.LIVE.name()))
                .thenReturn(0L);
        when(botService.isHumanWithinBusinessHours(config)).thenReturn(true);
        when(liveSessions.findBySiteIdAndHumanStatus(10L, SupportHumanStatus.OFFLINE_PENDING.name()))
                .thenReturn(List.of());

        SupportLiveSessionEntity session = queuedSession();
        SupportLiveSessionEntity claimed = queuedSession();
        claimed.setHumanStatus(SupportHumanStatus.LIVE);
        claimed.setAssigneeStaffKey("s1");
        claimed.setAssigneeDisplayName("小张");
        claimed.setVersion(1);

        when(liveSessions.findById(77L))
                .thenReturn(Optional.of(session))
                .thenReturn(Optional.of(claimed))
                .thenReturn(Optional.of(claimed));
        when(liveSessions.claimIfQueued(eq(77L), eq(0), eq("s1"), eq("小张"), any()))
                .thenReturn(1);
        when(accounts.findById(1L)).thenReturn(Optional.of(userAccount()));
        when(messages.findByAgentConversationIdOrderBySequenceNoAsc(5L)).thenReturn(List.of());
        when(presenceRepo.save(presence)).thenReturn(presence);

        SupportLiveSessionAdminResponse detail = service.claim(
                10L, 77L, new SupportLiveClaimRequest("s1", "小张"));

        assertEquals(SupportHumanStatus.LIVE.name(), detail.humanStatus());
        verify(agentService).appendSystemMessage(eq(5L), eq("客服「小张」已接入"));
    }

    @Test
    void reply_rejectsNonAssignee() {
        SupportLiveSessionEntity session = queuedSession();
        session.setHumanStatus(SupportHumanStatus.LIVE);
        session.setAssigneeStaffKey("other");
        when(liveSessions.findById(77L)).thenReturn(Optional.of(session));

        assertThrows(InvalidRequestException.class, () -> service.reply(
                10L, 77L, new SupportLiveMessageRequest("你好", "s1")));
    }

    @Test
    void close_reopensToAi_byDefault() {
        when(botService.requireConfig(10L)).thenReturn(config);
        SupportLiveSessionEntity session = queuedSession();
        session.setHumanStatus(SupportHumanStatus.LIVE);
        session.setAssigneeStaffKey("s1");
        session.setAssigneeDisplayName("小张");
        when(liveSessions.findById(77L)).thenReturn(Optional.of(session));
        when(liveSessions.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));
        when(accounts.findById(1L)).thenReturn(Optional.of(userAccount()));
        when(messages.findByAgentConversationIdOrderBySequenceNoAsc(5L)).thenReturn(List.of());

        SupportLiveSessionAdminResponse detail = service.close(
                10L, 77L, new SupportLiveCloseRequest("s1", null, null));

        assertEquals(SupportHumanStatus.AI_ACTIVE.name(), detail.humanStatus());
        assertEquals("小张", detail.assigneeDisplayName());
        assertNotNull(detail.closedAt());
        verify(agentService).appendSystemMessage(eq(5L), eq("本轮人工客服已结束，你可继续与 AI 助手对话。"));
    }

    private SupportStaffPresenceEntity onlinePresence() {
        SupportStaffPresenceEntity entity = new SupportStaffPresenceEntity();
        entity.setSiteId(10L);
        entity.setStaffKey("s1");
        entity.setDisplayName("小张");
        entity.setPresence(SupportStaffPresenceStatus.ONLINE);
        entity.setMaxConcurrent(3);
        entity.setLastSeenAt(LocalDateTime.now());
        entity.setSignedInAt(LocalDateTime.now());
        setId(entity, 9L);
        return entity;
    }

    private SupportLiveSessionEntity queuedSession() {
        SupportLiveSessionEntity session = new SupportLiveSessionEntity();
        session.setSiteId(10L);
        session.setUserId(1L);
        session.setAgentConversationId(5L);
        session.setHumanStatus(SupportHumanStatus.QUEUED);
        session.setQueuePriority(0);
        session.setVersion(0);
        session.setQueuedAt(LocalDateTime.now());
        setSessionId(session, 77L);
        return session;
    }

    private UserAccountEntity userAccount() {
        UserAccountEntity user = new UserAccountEntity(10L, "u1", "用户一");
        setUserId(user, 1L);
        return user;
    }

    private static void setId(SupportStaffPresenceEntity entity, Long id) {
        try {
            Field field = SupportStaffPresenceEntity.class.getDeclaredField("id");
            field.setAccessible(true);
            field.set(entity, id);
        } catch (ReflectiveOperationException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static void setSessionId(SupportLiveSessionEntity entity, Long id) {
        try {
            Field field = SupportLiveSessionEntity.class.getDeclaredField("id");
            field.setAccessible(true);
            field.set(entity, id);
        } catch (ReflectiveOperationException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static void setUserId(UserAccountEntity entity, Long id) {
        try {
            Field field = UserAccountEntity.class.getDeclaredField("id");
            field.setAccessible(true);
            field.set(entity, id);
        } catch (ReflectiveOperationException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static AgentChatMessageEntity stubSystemMessage(String content) {
        AgentChatMessageEntity row = new AgentChatMessageEntity(
                5L, null, 1, AgentChatMessageEntity.ROLE_SYSTEM,
                content, null, null, null,
                AgentChatMessageEntity.STATUS_COMPLETED, null, null, null, null);
        try {
            Field field = AgentChatMessageEntity.class.getDeclaredField("id");
            field.setAccessible(true);
            field.set(row, 2001L);
        } catch (ReflectiveOperationException exception) {
            throw new IllegalStateException(exception);
        }
        return row;
    }
}
