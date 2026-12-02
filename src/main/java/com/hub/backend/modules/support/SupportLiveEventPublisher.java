package com.hub.backend.modules.support;

import com.hub.backend.modules.support.dto.SupportLiveMessageResponse;
import com.hub.backend.modules.support.dto.SupportLiveSessionResponse;
import com.hub.backend.modules.support.entity.SupportLiveSessionEntity;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 人工客服领域事件发布：事务提交后再推 SSE，避免回滚后误推。
 */
@Component
public class SupportLiveEventPublisher {

    private final SupportLiveSseHub hub;

    public SupportLiveEventPublisher(SupportLiveSseHub hub) {
        this.hub = hub;
    }

    public void sessionUpdated(SupportLiveSessionEntity session, SupportLiveSessionResponse snapshot) {
        afterCommit(() -> {
            Map<String, Object> payload = sessionPayload(session, snapshot);
            hub.publishToUser(session.getSiteId(), session.getUserId(),
                    SupportLiveSseHub.EVENT_SESSION_UPDATED, payload);
            if (session.getAssigneeStaffKey() != null) {
                hub.publishToStaff(session.getSiteId(), session.getAssigneeStaffKey(),
                        SupportLiveSseHub.EVENT_SESSION_UPDATED, payload);
            }
            hub.publishToSiteStaff(session.getSiteId(),
                    SupportLiveSseHub.EVENT_SESSION_UPDATED, payload);
        });
    }

    public void messageCreated(SupportLiveSessionEntity session, SupportLiveMessageResponse message) {
        afterCommit(() -> {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("sessionId", session.getId());
            payload.put("conversationId", session.getAgentConversationId());
            payload.put("message", message);
            hub.publishToUser(session.getSiteId(), session.getUserId(),
                    SupportLiveSseHub.EVENT_MESSAGE_CREATED, payload);
            if (session.getAssigneeStaffKey() != null) {
                hub.publishToStaff(session.getSiteId(), session.getAssigneeStaffKey(),
                        SupportLiveSseHub.EVENT_MESSAGE_CREATED, payload);
            }
            // 排队中用户留言也提醒所有坐席刷新详情
            if (SupportHumanStatus.QUEUED.name().equals(session.getHumanStatus())
                    || SupportHumanStatus.OFFLINE_PENDING.name().equals(session.getHumanStatus())) {
                hub.publishToSiteStaff(session.getSiteId(),
                        SupportLiveSseHub.EVENT_MESSAGE_CREATED, payload);
            }
        });
    }

    public void sessionClaimed(SupportLiveSessionEntity session) {
        afterCommit(() -> {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("sessionId", session.getId());
            payload.put("conversationId", session.getAgentConversationId());
            payload.put("humanStatus", session.getHumanStatus());
            payload.put("assigneeStaffKey", session.getAssigneeStaffKey());
            payload.put("assigneeDisplayName", session.getAssigneeDisplayName());
            hub.publishToUser(session.getSiteId(), session.getUserId(),
                    SupportLiveSseHub.EVENT_SESSION_CLAIMED, payload);
            hub.publishToSiteStaff(session.getSiteId(),
                    SupportLiveSseHub.EVENT_SESSION_CLAIMED, payload);
        });
    }

    public void sessionClosed(SupportLiveSessionEntity session, boolean reopenToAi) {
        afterCommit(() -> {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("sessionId", session.getId());
            payload.put("conversationId", session.getAgentConversationId());
            payload.put("humanStatus", session.getHumanStatus());
            payload.put("reopenToAi", reopenToAi);
            hub.publishToUser(session.getSiteId(), session.getUserId(),
                    SupportLiveSseHub.EVENT_SESSION_CLOSED, payload);
            hub.publishToSiteStaff(session.getSiteId(),
                    SupportLiveSseHub.EVENT_SESSION_CLOSED, payload);
        });
    }

    public void inboxQueued(SupportLiveSessionEntity session) {
        afterCommit(() -> {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("sessionId", session.getId());
            payload.put("userId", session.getUserId());
            payload.put("conversationId", session.getAgentConversationId());
            payload.put("humanStatus", session.getHumanStatus());
            payload.put("queuedAt", session.getQueuedAt());
            payload.put("handoffReason", session.getHandoffReason());
            payload.put("pageUrl", session.getPageUrl());
            hub.publishToSiteStaff(session.getSiteId(),
                    SupportLiveSseHub.EVENT_INBOX_QUEUED, payload);
            hub.publishToUser(session.getSiteId(), session.getUserId(),
                    SupportLiveSseHub.EVENT_SESSION_UPDATED, payload);
        });
    }

    /** 仅推给站点坐席（内部备注等用户不可见内容）。 */
    public void publishStaffOnly(Long siteId, String event, Object payload) {
        afterCommit(() -> hub.publishToSiteStaff(siteId, event, payload));
    }

    private Map<String, Object> sessionPayload(SupportLiveSessionEntity session,
                                               SupportLiveSessionResponse snapshot) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sessionId", session.getId());
        payload.put("conversationId", session.getAgentConversationId());
        payload.put("humanStatus", session.getHumanStatus());
        payload.put("assigneeDisplayName", session.getAssigneeDisplayName());
        payload.put("assigneeStaffKey", session.getAssigneeStaffKey());
        if (snapshot != null) {
            payload.put("queuePosition", snapshot.queuePosition());
            payload.put("nextOpenAt", snapshot.nextOpenAt());
            payload.put("statusMessage", snapshot.statusMessage());
        }
        return payload;
    }

    private static void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }
}
