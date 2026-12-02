package com.hub.backend.modules.support;

import com.hub.backend.common.exception.InvalidRequestException;
import com.hub.backend.common.exception.NotFoundException;
import com.hub.backend.modules.agent.AgentService;
import com.hub.backend.modules.agent.entity.AgentChatMessageEntity;
import com.hub.backend.modules.agent.entity.AgentConversationEntity;
import com.hub.backend.modules.agent.entity.AgentEntity;
import com.hub.backend.modules.agent.repository.AgentChatMessageRepository;
import com.hub.backend.modules.auth.dto.CurrentUser;
import com.hub.backend.modules.support.dto.SupportLiveMessageRequest;
import com.hub.backend.modules.support.dto.SupportLiveMessageResponse;
import com.hub.backend.modules.support.dto.SupportLiveRequest;
import com.hub.backend.modules.support.dto.SupportLiveSessionResponse;
import com.hub.backend.modules.support.entity.SupportBotConfigEntity;
import com.hub.backend.modules.support.entity.SupportLiveSessionEntity;
import com.hub.backend.modules.support.repository.SupportLiveSessionRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * 用户侧人工客服状态机：转人工 / 取消 / 会话查询 / 消息收发（Batch B–C）。
 */
@Service
public class SupportLiveHumanService {

    private static final Set<String> OPEN_STATUSES = Set.of(
            SupportHumanStatus.QUEUED.name(),
            SupportHumanStatus.LIVE.name(),
            SupportHumanStatus.OFFLINE_PENDING.name());

    private static final DateTimeFormatter NEXT_OPEN_DISPLAY =
            DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.ROOT);

    private static final String MSG_REQUESTING = "正在为你接入人工客服，请稍候…";
    private static final String MSG_CANCELLED = "已取消人工排队，你可继续与 AI 助手对话。";
    private static final String MSG_AI_BLOCKED_LIVE = "当前由人工客服为你服务";
    private static final String MSG_AI_BLOCKED_QUEUE = "当前正在等待人工客服，暂无法使用 AI 对话";
    private static final String MSG_AI_BLOCKED_OFFLINE = "你的留言已记录，等待人工客服上班后处理，暂无法使用 AI 对话";
    private static final String MSG_HUMAN_DISABLED = "人工客服暂未开放，请继续使用 AI 助手或查看帮助";
    private static final String MSG_CANNOT_SEND = "当前没有进行中的人工会话，无法发送消息";

    private final SupportBotService botService;
    private final SupportScheduleEvaluator scheduleEvaluator;
    private final SupportLiveSessionRepository liveSessions;
    private final AgentService agentService;
    private final AgentChatMessageRepository chatMessages;
    private final SupportLiveEventPublisher events;

    public SupportLiveHumanService(SupportBotService botService,
                                   SupportScheduleEvaluator scheduleEvaluator,
                                   SupportLiveSessionRepository liveSessions,
                                   AgentService agentService,
                                   AgentChatMessageRepository chatMessages,
                                   SupportLiveEventPublisher events) {
        this.botService = botService;
        this.scheduleEvaluator = scheduleEvaluator;
        this.liveSessions = liveSessions;
        this.agentService = agentService;
        this.chatMessages = chatMessages;
        this.events = events;
    }

    /**
     * 若用户存在进行中的人工会话，则禁止 AI stream。
     *
     * @return 拒绝原因；允许 AI 时 empty
     */
    @Transactional(readOnly = true)
    public Optional<String> aiBlockReason(CurrentUser user) {
        if (user == null || user.userId() == null) {
            return Optional.empty();
        }
        return findOpenSession(user.userId(), user.siteId())
                .map(session -> switch (session.humanStatusEnum()) {
                    case LIVE -> MSG_AI_BLOCKED_LIVE;
                    case QUEUED -> MSG_AI_BLOCKED_QUEUE;
                    case OFFLINE_PENDING -> MSG_AI_BLOCKED_OFFLINE;
                    default -> MSG_AI_BLOCKED_LIVE;
                });
    }

    @Transactional(readOnly = true)
    public Optional<SupportLiveSessionResponse> currentSession(CurrentUser user) {
        return findOpenSession(user.userId(), user.siteId())
                .map(session -> toResponse(session, botService.requireConfig(user.siteId())));
    }

    @Transactional
    public SupportLiveSessionResponse request(CurrentUser user, SupportLiveRequest request) {
        SupportBotConfigEntity config = botService.requireConfig(user.siteId());
        if (!config.isHumanEnabled()) {
            throw new InvalidRequestException(MSG_HUMAN_DISABLED);
        }

        Optional<SupportLiveSessionEntity> existingOpen = findOpenSession(user.userId(), user.siteId());
        if (existingOpen.isPresent()) {
            SupportLiveSessionEntity open = existingOpen.get();
            // 幂等：已在人工流程中则直接返回（可补全 pageUrl / reason）
            boolean dirty = false;
            String pageUrl = trimToNull(request == null ? null : request.pageUrl());
            String reason = normalizeReason(request == null ? null : request.reason());
            if (pageUrl != null && (open.getPageUrl() == null || open.getPageUrl().isBlank())) {
                open.setPageUrl(pageUrl);
                dirty = true;
            }
            if (reason != null && (open.getHandoffReason() == null || open.getHandoffReason().isBlank())) {
                open.setHandoffReason(reason);
                dirty = true;
            }
            if (dirty) {
                liveSessions.save(open);
            }
            return toResponse(open, config);
        }

        AgentConversationEntity conversation = resolveConversation(user, request);
        SupportLiveSessionEntity session = liveSessions
                .findByAgentConversationId(conversation.getId())
                .orElseGet(() -> newSession(user, conversation.getId()));

        String pageUrl = trimToNull(request == null ? null : request.pageUrl());
        String reason = normalizeReason(request == null ? null : request.reason());
        if (pageUrl != null) {
            session.setPageUrl(pageUrl);
        }
        if (reason != null) {
            session.setHandoffReason(reason);
        }

        LocalDateTime now = LocalDateTime.now();
        boolean withinHours = botService.isHumanWithinBusinessHours(config);
        String systemMessage;
        if (withinHours) {
            session.setHumanStatus(SupportHumanStatus.QUEUED);
            session.setQueuedAt(now);
            session.setOfflineAt(null);
            session.setClaimedAt(null);
            session.setClosedAt(null);
            session.setAssigneeStaffKey(null);
            session.setAssigneeDisplayName(null);
            systemMessage = MSG_REQUESTING;
        } else {
            session.setHumanStatus(SupportHumanStatus.OFFLINE_PENDING);
            session.setOfflineAt(now);
            session.setQueuedAt(null);
            session.setClaimedAt(null);
            session.setClosedAt(null);
            session.setAssigneeStaffKey(null);
            session.setAssigneeDisplayName(null);
            systemMessage = renderOfflineMessage(config);
        }

        SupportLiveSessionEntity saved = liveSessions.saveAndFlush(session);
        AgentChatMessageEntity systemRow =
                agentService.appendSystemMessage(conversation.getId(), systemMessage);
        SupportLiveSessionResponse response = toResponse(saved, config, systemMessage);
        events.sessionUpdated(saved, response);
        events.messageCreated(saved, SupportLiveStaffService.toMessage(systemRow, null));
        if (saved.humanStatusEnum() == SupportHumanStatus.QUEUED) {
            events.inboxQueued(saved);
        }
        return response;
    }

    @Transactional
    public SupportLiveSessionResponse cancel(CurrentUser user) {
        SupportLiveSessionEntity session = findOpenSession(user.userId(), user.siteId())
                .orElseThrow(() -> new NotFoundException("当前没有进行中的人工会话"));
        SupportHumanStatus status = session.humanStatusEnum();
        if (status != SupportHumanStatus.QUEUED && status != SupportHumanStatus.OFFLINE_PENDING) {
            throw new InvalidRequestException(
                    status == SupportHumanStatus.LIVE
                            ? "客服已接入，无法取消；请等待客服结束会话"
                            : "当前状态无法取消人工");
        }

        session.setHumanStatus(SupportHumanStatus.AI_ACTIVE);
        session.setQueuedAt(null);
        session.setOfflineAt(null);
        session.setAssigneeStaffKey(null);
        session.setAssigneeDisplayName(null);
        SupportLiveSessionEntity saved = liveSessions.saveAndFlush(session);
        AgentChatMessageEntity systemRow =
                agentService.appendSystemMessage(saved.getAgentConversationId(), MSG_CANCELLED);

        SupportBotConfigEntity config = botService.requireConfig(user.siteId());
        SupportLiveSessionResponse response = toResponse(saved, config, MSG_CANCELLED);
        events.sessionUpdated(saved, response);
        events.messageCreated(saved, SupportLiveStaffService.toMessage(systemRow, null));
        return response;
    }

    @Transactional(readOnly = true)
    public Optional<SupportLiveSessionEntity> findOpenSession(Long userId, Long siteId) {
        List<SupportLiveSessionEntity> open = liveSessions.findOpenByUserAndSite(
                userId, siteId, OPEN_STATUSES);
        if (open.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(open.get(0));
    }

    /**
     * 用户拉取公开消息（不含 INTERNAL）。
     *
     * @param afterId 仅返回 id 大于该值的消息；null 表示全量（有上限）
     */
    @Transactional(readOnly = true)
    public List<SupportLiveMessageResponse> listMessages(CurrentUser user, Long afterId, int limit) {
        SupportLiveSessionEntity session = findOpenSession(user.userId(), user.siteId())
                .orElseThrow(() -> new NotFoundException("当前没有进行中的人工会话"));
        int safeLimit = limit < 1 ? 100 : Math.min(limit, 200);
        return chatMessages.findByAgentConversationIdOrderBySequenceNoAsc(session.getAgentConversationId())
                .stream()
                .filter(AgentChatMessageEntity::isActive)
                .filter(row -> SupportMessageVisibility.from(row.getVisibility()).visibleToUser())
                .filter(row -> afterId == null || (row.getId() != null && row.getId() > afterId))
                .map(row -> SupportLiveStaffService.toMessage(row, session.getAssigneeDisplayName()))
                .limit(safeLimit)
                .toList();
    }

    @Transactional
    public SupportLiveMessageResponse postMessage(CurrentUser user, SupportLiveMessageRequest request) {
        SupportLiveSessionEntity session = findOpenSession(user.userId(), user.siteId())
                .orElseThrow(() -> new InvalidRequestException(MSG_CANNOT_SEND));
        SupportHumanStatus status = session.humanStatusEnum();
        if (!status.isOpenHuman()) {
            throw new InvalidRequestException(MSG_CANNOT_SEND);
        }
        String content = request == null ? null : request.content();
        if (content == null || content.isBlank()) {
            throw new InvalidRequestException("请填写消息内容");
        }
        String trimmed = content.strip();
        AgentChatMessageEntity saved = agentService.appendUserMessage(
                session.getAgentConversationId(), trimmed);
        session.setLastUserMessageAt(LocalDateTime.now());
        liveSessions.save(session);
        SupportLiveMessageResponse message =
                SupportLiveStaffService.toMessage(saved, session.getAssigneeDisplayName());
        events.messageCreated(session, message);
        return message;
    }

    private AgentConversationEntity resolveConversation(CurrentUser user, SupportLiveRequest request) {
        AgentEntity agent = botService.requireAgent();
        Long conversationId = request == null ? null : request.conversationId();
        if (conversationId != null) {
            return agentService.openConversation(
                    conversationId, user.userId(), agent.getId(), null, null);
        }
        return agentService.openConversation(
                null, user.userId(), agent.getId(), null, "人工客服");
    }

    private SupportLiveSessionEntity newSession(CurrentUser user, Long conversationId) {
        SupportLiveSessionEntity entity = new SupportLiveSessionEntity();
        entity.setSiteId(user.siteId());
        entity.setUserId(user.userId());
        entity.setAgentConversationId(conversationId);
        entity.setHumanStatus(SupportHumanStatus.AI_ACTIVE);
        entity.setQueuePriority(0);
        entity.setVersion(0);
        return entity;
    }

    private String renderOfflineMessage(SupportBotConfigEntity config) {
        String template = config.getHumanOfflineMessage();
        if (template == null || template.isBlank()) {
            template = SupportConstants.DEFAULT_HUMAN_OFFLINE_MESSAGE;
        }
        String nextOpen = formatNextOpenDisplay(config).orElse("稍后");
        return template.replace("{next_open}", nextOpen);
    }

    private Optional<String> formatNextOpenDisplay(SupportBotConfigEntity config) {
        ZoneId zone = resolveZone(config.getHumanTimezone());
        return scheduleEvaluator
                .nextOpenAt(config.getHumanScheduleJson(), config.getHumanTimezone(), ZonedDateTime.now(zone))
                .map(NEXT_OPEN_DISPLAY::format);
    }

    private Optional<String> formatNextOpenIso(SupportBotConfigEntity config) {
        ZoneId zone = resolveZone(config.getHumanTimezone());
        return scheduleEvaluator
                .nextOpenAt(config.getHumanScheduleJson(), config.getHumanTimezone(), ZonedDateTime.now(zone))
                .map(instant -> instant.toOffsetDateTime().toString());
    }

    private SupportLiveSessionResponse toResponse(SupportLiveSessionEntity session,
                                                  SupportBotConfigEntity config) {
        return toResponse(session, config, null);
    }

    private SupportLiveSessionResponse toResponse(SupportLiveSessionEntity session,
                                                  SupportBotConfigEntity config,
                                                  String statusMessageOverride) {
        SupportHumanStatus status = session.humanStatusEnum();
        Integer queuePosition = null;
        if (status == SupportHumanStatus.QUEUED && config.isQueueEtaEnabled()) {
            queuePosition = (int) liveSessions.countQueuedAhead(
                    session.getSiteId(),
                    session.getQueuePriority(),
                    session.getQueuedAt(),
                    session.getId()) + 1;
        }
        String nextOpenAt = status == SupportHumanStatus.OFFLINE_PENDING
                ? formatNextOpenIso(config).orElse(null)
                : null;
        String statusMessage = statusMessageOverride;
        if (statusMessage == null) {
            statusMessage = switch (status) {
                case QUEUED -> queuePosition == null
                        ? MSG_REQUESTING
                        : "正在排队，当前前方约 " + Math.max(0, queuePosition - 1) + " 人";
                case LIVE -> session.getAssigneeDisplayName() == null || session.getAssigneeDisplayName().isBlank()
                        ? "人工客服服务中"
                        : "客服「" + session.getAssigneeDisplayName() + "」正在为你服务";
                case OFFLINE_PENDING -> renderOfflineMessage(config);
                case AI_ACTIVE -> "当前为 AI 助手";
                case CLOSED -> "本轮人工已结束";
            };
        }
        return new SupportLiveSessionResponse(
                session.getId(),
                session.getAgentConversationId(),
                status.name(),
                session.getAssigneeDisplayName(),
                queuePosition,
                nextOpenAt,
                statusMessage,
                session.getPageUrl(),
                session.getHandoffReason(),
                session.getQueuedAt(),
                session.getOfflineAt(),
                session.getClaimedAt(),
                session.getUpdatedAt());
    }

    private static ZoneId resolveZone(String timezone) {
        try {
            return ZoneId.of(timezone == null || timezone.isBlank() ? "Asia/Shanghai" : timezone.strip());
        } catch (Exception exception) {
            return ZoneId.of("Asia/Shanghai");
        }
    }

    private static String normalizeReason(String reason) {
        String trimmed = trimToNull(reason);
        return trimmed == null ? "USER_CLICK" : trimmed;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.strip();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
