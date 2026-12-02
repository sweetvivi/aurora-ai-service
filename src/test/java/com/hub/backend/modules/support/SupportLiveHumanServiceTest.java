package com.hub.backend.modules.support;

import com.hub.backend.common.exception.InvalidRequestException;
import com.hub.backend.modules.agent.AgentService;
import com.hub.backend.modules.agent.entity.AgentChatMessageEntity;
import com.hub.backend.modules.agent.entity.AgentConversationEntity;
import com.hub.backend.modules.agent.entity.AgentEntity;
import com.hub.backend.modules.auth.dto.CurrentUser;
import com.hub.backend.modules.support.dto.SupportLiveRequest;
import com.hub.backend.modules.support.dto.SupportLiveSessionResponse;
import com.hub.backend.modules.support.entity.SupportBotConfigEntity;
import com.hub.backend.modules.support.entity.SupportLiveSessionEntity;
import com.hub.backend.modules.agent.repository.AgentChatMessageRepository;
import com.hub.backend.modules.support.repository.SupportLiveSessionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SupportLiveHumanServiceTest {

    @Mock
    private SupportBotService botService;
    @Mock
    private SupportScheduleEvaluator scheduleEvaluator;
    @Mock
    private SupportLiveSessionRepository liveSessions;
    @Mock
    private AgentService agentService;
    @Mock
    private AgentChatMessageRepository chatMessages;
    @Mock
    private SupportLiveEventPublisher events;

    private SupportLiveHumanService service;
    private CurrentUser user;
    private SupportBotConfigEntity config;
    private AgentEntity agent;

    @BeforeEach
    void setUp() {
        service = new SupportLiveHumanService(
                botService, scheduleEvaluator, liveSessions, agentService, chatMessages, events);
        user = new CurrentUser(1L, 10L, "u1");
        config = new SupportBotConfigEntity();
        config.setSiteId(10L);
        config.setHumanEnabled(true);
        config.setHumanTimezone("Asia/Shanghai");
        config.setHumanOfflineMessage("下班了，下次约 {next_open}");
        config.setQueueEtaEnabled(true);
        agent = new AgentEntity(10L, null, "support-bot", "support-bot", "客服");
        setAgentId(agent, 99L);
        lenient().when(agentService.appendSystemMessage(anyLong(), any()))
                .thenAnswer(inv -> stubSystemMessage(inv.getArgument(1)));
    }

    @Test
    void request_withinHours_entersQueued() {
        when(botService.requireConfig(10L)).thenReturn(config);
        when(botService.isHumanWithinBusinessHours(config)).thenReturn(true);
        when(liveSessions.findOpenByUserAndSite(eq(1L), eq(10L), any())).thenReturn(List.of());
        when(botService.requireAgent()).thenReturn(agent);
        AgentConversationEntity conversation = new AgentConversationEntity(10L, 1L, 99L, null, "人工客服");
        setConversationId(conversation, 5L);
        when(agentService.openConversation(isNull(), eq(1L), eq(99L), isNull(), eq("人工客服")))
                .thenReturn(conversation);
        when(liveSessions.findByAgentConversationId(5L)).thenReturn(Optional.empty());
        when(liveSessions.saveAndFlush(any())).thenAnswer(inv -> {
            SupportLiveSessionEntity entity = inv.getArgument(0);
            setSessionId(entity, 77L);
            return entity;
        });
        when(liveSessions.countQueuedAhead(eq(10L), eq(0), any(), eq(77L))).thenReturn(2L);

        SupportLiveSessionResponse response = service.request(
                user, new SupportLiveRequest(null, "https://example.com/p", "USER_CLICK"));

        assertEquals(SupportHumanStatus.QUEUED.name(), response.humanStatus());
        assertEquals(5L, response.conversationId());
        assertEquals(3, response.queuePosition());
        verify(agentService).appendSystemMessage(eq(5L), contains("接入"));
        ArgumentCaptor<SupportLiveSessionEntity> captor = ArgumentCaptor.forClass(SupportLiveSessionEntity.class);
        verify(liveSessions).saveAndFlush(captor.capture());
        assertEquals("https://example.com/p", captor.getValue().getPageUrl());
        assertEquals(SupportHumanStatus.QUEUED.name(), captor.getValue().getHumanStatus());
    }

    @Test
    void request_outsideHours_entersOfflinePending() {
        when(botService.requireConfig(10L)).thenReturn(config);
        when(botService.isHumanWithinBusinessHours(config)).thenReturn(false);
        when(liveSessions.findOpenByUserAndSite(eq(1L), eq(10L), any())).thenReturn(List.of());
        when(botService.requireAgent()).thenReturn(agent);
        AgentConversationEntity conversation = new AgentConversationEntity(10L, 1L, 99L, null, "人工客服");
        setConversationId(conversation, 5L);
        when(agentService.openConversation(isNull(), eq(1L), eq(99L), isNull(), eq("人工客服")))
                .thenReturn(conversation);
        when(liveSessions.findByAgentConversationId(5L)).thenReturn(Optional.empty());
        when(liveSessions.saveAndFlush(any())).thenAnswer(inv -> {
            SupportLiveSessionEntity entity = inv.getArgument(0);
            setSessionId(entity, 88L);
            return entity;
        });
        when(scheduleEvaluator.nextOpenAt(nullable(String.class), nullable(String.class), any()))
                .thenReturn(Optional.of(
                        java.time.ZonedDateTime.of(2026, 11, 16, 9, 0, 0, 0,
                                java.time.ZoneId.of("Asia/Shanghai"))));

        SupportLiveSessionResponse response = service.request(user, new SupportLiveRequest(null, null, null));

        assertEquals(SupportHumanStatus.OFFLINE_PENDING.name(), response.humanStatus());
        assertTrue(response.statusMessage().contains("11-16 09:00"));
        verify(agentService).appendSystemMessage(eq(5L), contains("11-16 09:00"));
    }

    @Test
    void request_whenHumanDisabled_rejects() {
        config.setHumanEnabled(false);
        when(botService.requireConfig(10L)).thenReturn(config);

        assertThrows(InvalidRequestException.class,
                () -> service.request(user, new SupportLiveRequest(null, null, null)));
        verify(liveSessions, never()).saveAndFlush(any());
    }

    @Test
    void cancel_fromQueued_returnsAiActive() {
        when(botService.requireConfig(10L)).thenReturn(config);
        SupportLiveSessionEntity open = new SupportLiveSessionEntity();
        open.setSiteId(10L);
        open.setUserId(1L);
        open.setAgentConversationId(5L);
        open.setHumanStatus(SupportHumanStatus.QUEUED);
        open.setQueuedAt(LocalDateTime.now());
        setSessionId(open, 7L);
        when(liveSessions.findOpenByUserAndSite(eq(1L), eq(10L), any())).thenReturn(List.of(open));
        when(liveSessions.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));

        SupportLiveSessionResponse response = service.cancel(user);

        assertEquals(SupportHumanStatus.AI_ACTIVE.name(), response.humanStatus());
        verify(agentService).appendSystemMessage(eq(5L), contains("取消"));
    }

    @Test
    void cancel_fromLive_rejects() {
        SupportLiveSessionEntity open = new SupportLiveSessionEntity();
        open.setSiteId(10L);
        open.setUserId(1L);
        open.setAgentConversationId(5L);
        open.setHumanStatus(SupportHumanStatus.LIVE);
        setSessionId(open, 7L);
        when(liveSessions.findOpenByUserAndSite(eq(1L), eq(10L), any())).thenReturn(List.of(open));

        assertThrows(InvalidRequestException.class, () -> service.cancel(user));
        verify(agentService, never()).appendSystemMessage(anyLong(), any());
    }

    @Test
    void aiBlockReason_whenQueued() {
        SupportLiveSessionEntity open = new SupportLiveSessionEntity();
        open.setHumanStatus(SupportHumanStatus.QUEUED);
        when(liveSessions.findOpenByUserAndSite(eq(1L), eq(10L), any())).thenReturn(List.of(open));

        Optional<String> reason = service.aiBlockReason(user);
        assertTrue(reason.isPresent());
        assertTrue(reason.get().contains("等待人工"));
    }

    private static void setConversationId(AgentConversationEntity conversation, long id) {
        setField(conversation, "id", id);
    }

    private static void setSessionId(SupportLiveSessionEntity entity, long id) {
        setField(entity, "id", id);
    }

    private static void setAgentId(AgentEntity agent, long id) {
        setField(agent, "id", id);
    }

    private static AgentChatMessageEntity stubSystemMessage(String content) {
        AgentChatMessageEntity row = new AgentChatMessageEntity(
                5L, null, 1, AgentChatMessageEntity.ROLE_SYSTEM,
                content, null, null, null,
                AgentChatMessageEntity.STATUS_COMPLETED, null, null, null, null);
        setField(row, "id", 1001L);
        return row;
    }

    private static void setField(Object target, String name, long id) {
        try {
            var field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            field.set(target, id);
        } catch (ReflectiveOperationException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
