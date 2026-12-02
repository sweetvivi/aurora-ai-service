package com.hub.backend.modules.support;

import com.hub.backend.common.exception.ConflictException;
import com.hub.backend.common.exception.InvalidRequestException;
import com.hub.backend.common.exception.NotFoundException;
import com.hub.backend.modules.agent.AgentService;
import com.hub.backend.modules.agent.entity.AgentChatMessageEntity;
import com.hub.backend.modules.agent.repository.AgentChatMessageRepository;
import com.hub.backend.modules.support.dto.SupportLiveClaimRequest;
import com.hub.backend.modules.support.dto.SupportLiveCloseRequest;
import com.hub.backend.modules.support.dto.SupportLiveInboxItemResponse;
import com.hub.backend.modules.support.dto.SupportLiveInboxResponse;
import com.hub.backend.modules.support.dto.SupportLiveMessageRequest;
import com.hub.backend.modules.support.dto.SupportLiveMessageResponse;
import com.hub.backend.modules.support.dto.SupportLiveSessionAdminResponse;
import com.hub.backend.modules.support.dto.SupportLiveTransferRequest;
import com.hub.backend.modules.support.dto.SupportLiveUserSummaryResponse;
import com.hub.backend.modules.support.dto.SupportStaffHeartbeatRequest;
import com.hub.backend.modules.support.dto.SupportStaffPresenceRequest;
import com.hub.backend.modules.support.dto.SupportStaffPresenceResponse;
import com.hub.backend.modules.support.entity.SupportBotConfigEntity;
import com.hub.backend.modules.support.entity.SupportLiveSessionEntity;
import com.hub.backend.modules.support.entity.SupportStaffPresenceEntity;
import com.hub.backend.modules.support.repository.SupportLiveSessionRepository;
import com.hub.backend.modules.support.repository.SupportStaffPresenceRepository;
import com.hub.backend.modules.user.entity.UserAccountEntity;
import com.hub.backend.modules.user.repository.UserAccountRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 坐席侧人工客服（Batch C–E）：签入、收件箱、抢单、回复、结束、转接、备注、心跳回收。
 */
@Service
public class SupportLiveStaffService {

    private static final String MSG_CLAIMED_PREFIX = "客服「";
    private static final String MSG_CLAIMED_SUFFIX = "」已接入";
    private static final String MSG_CLOSED = "本轮人工客服已结束。";
    private static final String MSG_CLOSED_REOPEN_AI = "本轮人工客服已结束，你可继续与 AI 助手对话。";
    private static final String MSG_REQUEUED = "客服已签出，正在为你重新排队…";
    private static final String MSG_REQUEUED_TIMEOUT = "客服暂时离开，正在为你重新排队…";
    private static final String MSG_TRANSFER_QUEUE = "客服已转出，正在为你重新排队…";
    private static final String MSG_TRANSFER_PREFIX = "已转接给客服「";
    private static final String MSG_TRANSFER_SUFFIX = "」";

    private final SupportBotService botService;
    private final SupportLiveSessionRepository liveSessions;
    private final SupportStaffPresenceRepository presenceRepo;
    private final AgentService agentService;
    private final AgentChatMessageRepository messages;
    private final UserAccountRepository accounts;
    private final SupportLiveEventPublisher events;

    public SupportLiveStaffService(SupportBotService botService,
                                   SupportLiveSessionRepository liveSessions,
                                   SupportStaffPresenceRepository presenceRepo,
                                   AgentService agentService,
                                   AgentChatMessageRepository messages,
                                   UserAccountRepository accounts,
                                   SupportLiveEventPublisher events) {
        this.botService = botService;
        this.liveSessions = liveSessions;
        this.presenceRepo = presenceRepo;
        this.agentService = agentService;
        this.messages = messages;
        this.accounts = accounts;
        this.events = events;
    }

    @Transactional
    public SupportStaffPresenceResponse updatePresence(Long siteId, SupportStaffPresenceRequest request) {
        Long resolvedSiteId = resolveSiteId(siteId);
        String staffKey = requireStaffKey(request.staffKey());
        SupportStaffPresenceStatus presence = SupportStaffPresenceStatus.from(request.presence());
        SupportBotConfigEntity config = botService.requireConfig(resolvedSiteId);

        SupportStaffPresenceEntity entity = presenceRepo
                .findBySiteIdAndStaffKey(resolvedSiteId, staffKey)
                .orElseGet(() -> {
                    SupportStaffPresenceEntity created = new SupportStaffPresenceEntity();
                    created.setSiteId(resolvedSiteId);
                    created.setStaffKey(staffKey);
                    created.setMaxConcurrent(config.getHumanMaxConcurrentDefault() > 0
                            ? config.getHumanMaxConcurrentDefault()
                            : SupportConstants.DEFAULT_HUMAN_MAX_CONCURRENT);
                    return created;
                });

        String displayName = trimToNull(request.displayName());
        if (displayName != null) {
            entity.setDisplayName(displayName);
        } else if (entity.getDisplayName() == null || entity.getDisplayName().isBlank()) {
            entity.setDisplayName(defaultDisplayName(staffKey));
        }

        if (request.maxConcurrent() != null) {
            entity.setMaxConcurrent(request.maxConcurrent());
        }

        LocalDateTime now = LocalDateTime.now();
        SupportStaffPresenceStatus previous = entity.getId() == null
                ? SupportStaffPresenceStatus.OFFLINE
                : entity.presenceEnum();

        if (presence == SupportStaffPresenceStatus.OFFLINE
                && previous != SupportStaffPresenceStatus.OFFLINE) {
            requeueLiveSessions(staffKey, now);
        }

        entity.setPresence(presence);
        entity.setLastSeenAt(now);
        if (presence == SupportStaffPresenceStatus.ONLINE || presence == SupportStaffPresenceStatus.BUSY) {
            if (entity.getSignedInAt() == null || previous == SupportStaffPresenceStatus.OFFLINE) {
                entity.setSignedInAt(now);
            }
            promoteOfflinePending(resolvedSiteId, config, now);
        } else {
            entity.setSignedInAt(null);
        }

        SupportStaffPresenceEntity saved = presenceRepo.saveAndFlush(entity);
        return toPresenceResponse(saved);
    }

    @Transactional
    public SupportStaffPresenceResponse heartbeat(Long siteId, SupportStaffHeartbeatRequest request) {
        Long resolvedSiteId = resolveSiteId(siteId);
        String staffKey = requireStaffKey(request.staffKey());
        SupportStaffPresenceEntity entity = presenceRepo
                .findBySiteIdAndStaffKey(resolvedSiteId, staffKey)
                .orElseThrow(() -> new NotFoundException("请先签入人工客服"));
        if (entity.presenceEnum() == SupportStaffPresenceStatus.OFFLINE) {
            throw new InvalidRequestException("当前已签出，请先签入");
        }
        LocalDateTime now = LocalDateTime.now();
        entity.setLastSeenAt(now);
        SupportStaffPresenceEntity saved = presenceRepo.saveAndFlush(entity);
        promoteOfflinePending(resolvedSiteId, botService.requireConfig(resolvedSiteId), now);
        return toPresenceResponse(saved);
    }

    @Transactional(readOnly = true)
    public SupportStaffPresenceResponse currentPresence(Long siteId, String staffKey) {
        Long resolvedSiteId = resolveSiteId(siteId);
        String key = requireStaffKey(staffKey);
        return presenceRepo.findBySiteIdAndStaffKey(resolvedSiteId, key)
                .map(this::toPresenceResponse)
                .orElseGet(() -> new SupportStaffPresenceResponse(
                        null,
                        resolvedSiteId,
                        key,
                        defaultDisplayName(key),
                        SupportStaffPresenceStatus.OFFLINE.name(),
                        SupportConstants.DEFAULT_HUMAN_MAX_CONCURRENT,
                        0L,
                        null,
                        null,
                        null));
    }

    /** 当前已签入（ONLINE / BUSY）坐席，供转接选择。 */
    @Transactional(readOnly = true)
    public List<SupportStaffPresenceResponse> listSignedInStaff(Long siteId) {
        Long resolvedSiteId = resolveSiteId(siteId);
        List<SupportStaffPresenceEntity> rows = new ArrayList<>();
        rows.addAll(presenceRepo.findBySiteIdAndPresence(
                resolvedSiteId, SupportStaffPresenceStatus.ONLINE.name()));
        rows.addAll(presenceRepo.findBySiteIdAndPresence(
                resolvedSiteId, SupportStaffPresenceStatus.BUSY.name()));
        return rows.stream()
                .sorted((a, b) -> {
                    String an = a.getDisplayName() == null ? a.getStaffKey() : a.getDisplayName();
                    String bn = b.getDisplayName() == null ? b.getStaffKey() : b.getDisplayName();
                    return an.compareToIgnoreCase(bn);
                })
                .map(this::toPresenceResponse)
                .collect(Collectors.toList());
    }

    @Transactional
    public SupportLiveInboxResponse inbox(Long siteId,
                                          String tab,
                                          String staffKey,
                                          int page,
                                          int pageSize) {
        Long resolvedSiteId = resolveSiteId(siteId);
        promoteOfflinePending(resolvedSiteId, botService.requireConfig(resolvedSiteId), LocalDateTime.now());

        String normalizedTab = tab == null || tab.isBlank() ? "queued" : tab.strip().toLowerCase(Locale.ROOT);
        int safePage = Math.max(page, 1);
        int safeSize = pageSize < 1 ? 20 : Math.min(pageSize, 100);

        Page<SupportLiveSessionEntity> result = switch (normalizedTab) {
            case "mine" -> {
                String key = requireStaffKey(staffKey);
                yield liveSessions.findBySiteIdAndAssigneeStaffKeyAndHumanStatus(
                        resolvedSiteId,
                        key,
                        SupportHumanStatus.LIVE.name(),
                        PageRequest.of(safePage - 1, safeSize,
                                Sort.by(Sort.Direction.DESC, "claimedAt")
                                        .and(Sort.by(Sort.Direction.DESC, "id"))));
            }
            case "all_live" -> liveSessions.findBySiteIdAndHumanStatus(
                    resolvedSiteId,
                    SupportHumanStatus.LIVE.name(),
                    PageRequest.of(safePage - 1, safeSize,
                            Sort.by(Sort.Direction.DESC, "claimedAt")
                                    .and(Sort.by(Sort.Direction.DESC, "id"))));
            case "closed" -> liveSessions.findBySiteIdAndClosedAtIsNotNull(
                    resolvedSiteId,
                    PageRequest.of(safePage - 1, safeSize,
                            Sort.by(Sort.Direction.DESC, "closedAt")
                                    .and(Sort.by(Sort.Direction.DESC, "id"))));
            case "queued" -> liveSessions.findBySiteIdAndHumanStatus(
                    resolvedSiteId,
                    SupportHumanStatus.QUEUED.name(),
                    PageRequest.of(safePage - 1, safeSize,
                            Sort.by(Sort.Direction.DESC, "queuePriority")
                                    .and(Sort.by(Sort.Direction.ASC, "queuedAt"))
                                    .and(Sort.by(Sort.Direction.ASC, "id"))));
            default -> throw new InvalidRequestException(
                    "未知 tab，可选 queued / mine / all_live / closed");
        };

        Map<Long, UserAccountEntity> users = loadUsers(result.getContent().stream()
                .map(SupportLiveSessionEntity::getUserId)
                .collect(Collectors.toSet()));

        List<SupportLiveInboxItemResponse> items = result.getContent().stream()
                .map(session -> toInboxItem(session, users.get(session.getUserId())))
                .toList();

        long queuedCount = liveSessions.countBySiteIdAndHumanStatus(
                resolvedSiteId, SupportHumanStatus.QUEUED.name());
        return new SupportLiveInboxResponse(items, result.getTotalElements(), queuedCount);
    }

    @Transactional(readOnly = true)
    public SupportLiveSessionAdminResponse sessionDetail(Long siteId, Long sessionId) {
        SupportLiveSessionEntity session = requireSession(siteId, sessionId);
        UserAccountEntity user = accounts.findById(session.getUserId()).orElse(null);
        List<SupportLiveMessageResponse> messageList = messages
                .findByAgentConversationIdOrderBySequenceNoAsc(session.getAgentConversationId())
                .stream()
                .filter(AgentChatMessageEntity::isActive)
                .map(row -> toMessage(row, session.getAssigneeDisplayName()))
                .toList();
        return toAdminDetail(session, user, messageList);
    }

    @Transactional
    public SupportLiveSessionAdminResponse claim(Long siteId, Long sessionId, SupportLiveClaimRequest request) {
        Long resolvedSiteId = resolveSiteId(siteId);
        String staffKey = requireStaffKey(request.staffKey());
        SupportStaffPresenceEntity presence = requireOnlineForClaim(resolvedSiteId, staffKey);
        String displayName = trimToNull(request.displayName());
        if (displayName == null) {
            displayName = presence.getDisplayName() == null || presence.getDisplayName().isBlank()
                    ? defaultDisplayName(staffKey)
                    : presence.getDisplayName();
        }

        long liveCount = liveSessions.countByAssigneeStaffKeyAndHumanStatus(
                staffKey, SupportHumanStatus.LIVE.name());
        if (liveCount >= presence.getMaxConcurrent()) {
            throw new InvalidRequestException("已达到个人并发上限（" + presence.getMaxConcurrent() + "），请先结束部分会话");
        }

        promoteOfflinePending(resolvedSiteId, botService.requireConfig(resolvedSiteId), LocalDateTime.now());

        SupportLiveSessionEntity session = requireSession(resolvedSiteId, sessionId);
        if (session.humanStatusEnum() != SupportHumanStatus.QUEUED) {
            throw new ConflictException("会话已被其他同事接入或不在排队中");
        }

        LocalDateTime now = LocalDateTime.now();
        int updated = liveSessions.claimIfQueued(
                session.getId(), session.getVersion(), staffKey, displayName, now);
        if (updated != 1) {
            throw new ConflictException("会话已被其他同事接入");
        }

        SupportLiveSessionEntity claimed = liveSessions.findById(sessionId)
                .orElseThrow(() -> new NotFoundException("人工会话不存在"));
        String systemText = MSG_CLAIMED_PREFIX + displayName + MSG_CLAIMED_SUFFIX;
        AgentChatMessageEntity systemRow =
                agentService.appendSystemMessage(claimed.getAgentConversationId(), systemText);
        presence.setLastSeenAt(now);
        presenceRepo.save(presence);

        events.sessionClaimed(claimed);
        events.messageCreated(claimed, toMessage(systemRow, displayName));
        return sessionDetail(resolvedSiteId, claimed.getId());
    }

    @Transactional
    public SupportLiveMessageResponse reply(Long siteId, Long sessionId, SupportLiveMessageRequest request) {
        Long resolvedSiteId = resolveSiteId(siteId);
        String staffKey = requireStaffKey(request.staffKey());
        String content = requireContent(request.content());
        SupportLiveSessionEntity session = requireSession(resolvedSiteId, sessionId);
        if (session.humanStatusEnum() != SupportHumanStatus.LIVE) {
            throw new InvalidRequestException("仅进行中的会话可回复");
        }
        if (!Objects.equals(staffKey, session.getAssigneeStaffKey())) {
            throw new InvalidRequestException("仅当前接待坐席可回复");
        }
        requireSignedIn(resolvedSiteId, staffKey);

        AgentChatMessageEntity saved = agentService.appendAgentStaffMessage(
                session.getAgentConversationId(), content, staffKey);
        session.setLastAgentMessageAt(LocalDateTime.now());
        liveSessions.save(session);
        SupportLiveMessageResponse message = toMessage(saved, session.getAssigneeDisplayName());
        events.messageCreated(session, message);
        return message;
    }

    @Transactional
    public SupportLiveMessageResponse addNote(Long siteId, Long sessionId, SupportLiveMessageRequest request) {
        Long resolvedSiteId = resolveSiteId(siteId);
        String staffKey = requireStaffKey(request.staffKey());
        String content = requireContent(request.content());
        SupportLiveSessionEntity session = requireSession(resolvedSiteId, sessionId);
        if (session.humanStatusEnum() != SupportHumanStatus.LIVE
                && session.humanStatusEnum() != SupportHumanStatus.QUEUED) {
            throw new InvalidRequestException("当前状态无法写内部备注");
        }
        requireSignedIn(resolvedSiteId, staffKey);

        AgentChatMessageEntity saved = agentService.appendInternalNote(
                session.getAgentConversationId(), content, staffKey);
        // 内部备注仅推给坐席侧（用户订阅会过滤 visibility，但仍避免推用户）
        SupportLiveMessageResponse message = toMessage(saved, session.getAssigneeDisplayName());
        afterCommitStaffOnly(session, message);
        return message;
    }

    @Transactional
    public SupportLiveSessionAdminResponse transfer(Long siteId,
                                                    Long sessionId,
                                                    SupportLiveTransferRequest request) {
        Long resolvedSiteId = resolveSiteId(siteId);
        String staffKey = requireStaffKey(request.staffKey());
        SupportLiveSessionEntity session = requireSession(resolvedSiteId, sessionId);
        if (session.humanStatusEnum() != SupportHumanStatus.LIVE) {
            throw new InvalidRequestException("仅进行中的会话可转接");
        }
        if (!Objects.equals(staffKey, session.getAssigneeStaffKey())) {
            throw new InvalidRequestException("仅当前接待坐席可转接");
        }
        requireSignedIn(resolvedSiteId, staffKey);

        LocalDateTime now = LocalDateTime.now();
        String toStaffKey = trimToNull(request.toStaffKey());
        if (toStaffKey == null) {
            session.setHumanStatus(SupportHumanStatus.QUEUED);
            session.setQueuedAt(now);
            session.setClaimedAt(null);
            session.setAssigneeStaffKey(null);
            session.setAssigneeDisplayName(null);
            liveSessions.saveAndFlush(session);
            AgentChatMessageEntity systemRow =
                    agentService.appendSystemMessage(session.getAgentConversationId(), MSG_TRANSFER_QUEUE);
            events.messageCreated(session, toMessage(systemRow, null));
            events.inboxQueued(session);
            return sessionDetail(resolvedSiteId, sessionId);
        }

        if (Objects.equals(toStaffKey, staffKey)) {
            throw new InvalidRequestException("不能转给自己");
        }
        SupportStaffPresenceEntity target = presenceRepo
                .findBySiteIdAndStaffKey(resolvedSiteId, toStaffKey)
                .orElseThrow(() -> new InvalidRequestException("目标坐席不存在或未签入"));
        // ONLINE / BUSY 均可接收转接；OFFLINE 不可
        if (target.presenceEnum() == SupportStaffPresenceStatus.OFFLINE) {
            throw new InvalidRequestException("目标坐席已签出，无法转接");
        }
        long liveCount = liveSessions.countByAssigneeStaffKeyAndHumanStatus(
                toStaffKey, SupportHumanStatus.LIVE.name());
        if (liveCount >= target.getMaxConcurrent()) {
            throw new InvalidRequestException("目标坐席已达并发上限");
        }

        String displayName = trimToNull(request.toDisplayName());
        if (displayName == null) {
            displayName = target.getDisplayName() == null || target.getDisplayName().isBlank()
                    ? defaultDisplayName(toStaffKey)
                    : target.getDisplayName();
        }
        session.setAssigneeStaffKey(toStaffKey);
        session.setAssigneeDisplayName(displayName);
        session.setClaimedAt(now);
        liveSessions.saveAndFlush(session);
        String systemText = MSG_TRANSFER_PREFIX + displayName + MSG_TRANSFER_SUFFIX;
        AgentChatMessageEntity systemRow =
                agentService.appendSystemMessage(session.getAgentConversationId(), systemText);
        events.sessionClaimed(session);
        events.messageCreated(session, toMessage(systemRow, displayName));
        return sessionDetail(resolvedSiteId, sessionId);
    }

    @Transactional
    public SupportLiveSessionAdminResponse close(Long siteId, Long sessionId, SupportLiveCloseRequest request) {
        Long resolvedSiteId = resolveSiteId(siteId);
        String staffKey = requireStaffKey(request.staffKey());
        SupportLiveSessionEntity session = requireSession(resolvedSiteId, sessionId);
        if (session.humanStatusEnum() != SupportHumanStatus.LIVE) {
            throw new InvalidRequestException("仅进行中的会话可结束");
        }
        if (!Objects.equals(staffKey, session.getAssigneeStaffKey())) {
            throw new InvalidRequestException("仅当前接待坐席可结束会话");
        }

        SupportBotConfigEntity config = botService.requireConfig(resolvedSiteId);
        boolean reopenToAi = request.reopenToAi() == null
                ? config.isReopenToAiOnClose()
                : Boolean.TRUE.equals(request.reopenToAi());

        LocalDateTime now = LocalDateTime.now();
        session.setClosedAt(now);
        // 保留接待坐席信息供「已结束」详情与历史气泡展示；mine/进行中仅查 LIVE，不会误入。
        AgentChatMessageEntity systemRow;
        if (reopenToAi) {
            session.setHumanStatus(SupportHumanStatus.AI_ACTIVE);
            systemRow = agentService.appendSystemMessage(
                    session.getAgentConversationId(), MSG_CLOSED_REOPEN_AI);
        } else {
            session.setHumanStatus(SupportHumanStatus.CLOSED);
            systemRow = agentService.appendSystemMessage(
                    session.getAgentConversationId(), MSG_CLOSED);
        }
        liveSessions.saveAndFlush(session);
        events.sessionClosed(session, reopenToAi);
        events.messageCreated(session, toMessage(systemRow, null));
        return sessionDetail(resolvedSiteId, sessionId);
    }

    /**
     * 心跳超时回收：将长时间无心跳的 ONLINE/BUSY 坐席置 OFFLINE，并回队其 LIVE 会话。
     *
     * @return 被回收的坐席数
     */
    @Transactional
    public int reclaimStalePresence(int timeoutMinutes) {
        int minutes = timeoutMinutes < 1
                ? SupportConstants.STAFF_HEARTBEAT_TIMEOUT_MINUTES
                : timeoutMinutes;
        LocalDateTime cutoff = LocalDateTime.now().minusMinutes(minutes);
        List<SupportStaffPresenceEntity> stale = presenceRepo.findStaleSignedIn(cutoff);
        int count = 0;
        for (SupportStaffPresenceEntity entity : stale) {
            LocalDateTime now = LocalDateTime.now();
            requeueLiveSessions(entity.getStaffKey(), now, MSG_REQUEUED_TIMEOUT);
            entity.setPresence(SupportStaffPresenceStatus.OFFLINE);
            entity.setSignedInAt(null);
            entity.setLastSeenAt(now);
            presenceRepo.save(entity);
            count++;
        }
        return count;
    }

    private void promoteOfflinePending(Long siteId, SupportBotConfigEntity config, LocalDateTime now) {
        if (!config.isHumanEnabled() || !botService.isHumanWithinBusinessHours(config)) {
            return;
        }
        List<SupportLiveSessionEntity> pending = liveSessions.findBySiteIdAndHumanStatus(
                siteId, SupportHumanStatus.OFFLINE_PENDING.name());
        for (SupportLiveSessionEntity session : pending) {
            session.setHumanStatus(SupportHumanStatus.QUEUED);
            session.setQueuedAt(now);
            session.setOfflineAt(null);
            liveSessions.save(session);
            AgentChatMessageEntity systemRow = agentService.appendSystemMessage(
                    session.getAgentConversationId(), "人工客服已上班，正在为你接入…");
            events.inboxQueued(session);
            events.messageCreated(session, toMessage(systemRow, null));
        }
    }

    private void requeueLiveSessions(String staffKey, LocalDateTime now) {
        requeueLiveSessions(staffKey, now, MSG_REQUEUED);
    }

    private void requeueLiveSessions(String staffKey, LocalDateTime now, String systemText) {
        List<SupportLiveSessionEntity> live = liveSessions.findByAssigneeStaffKeyAndHumanStatus(
                staffKey, SupportHumanStatus.LIVE.name());
        for (SupportLiveSessionEntity session : live) {
            session.setHumanStatus(SupportHumanStatus.QUEUED);
            session.setQueuedAt(now);
            session.setClaimedAt(null);
            session.setAssigneeStaffKey(null);
            session.setAssigneeDisplayName(null);
            liveSessions.save(session);
            AgentChatMessageEntity systemRow =
                    agentService.appendSystemMessage(session.getAgentConversationId(), systemText);
            events.inboxQueued(session);
            events.messageCreated(session, toMessage(systemRow, null));
        }
    }

    private void afterCommitStaffOnly(SupportLiveSessionEntity session,
                                      SupportLiveMessageResponse message) {
        // 内部备注：只推站点坐席，不推用户
        Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("sessionId", session.getId());
        payload.put("conversationId", session.getAgentConversationId());
        payload.put("message", message);
        events.publishStaffOnly(session.getSiteId(), SupportLiveSseHub.EVENT_MESSAGE_CREATED, payload);
    }

    private SupportStaffPresenceEntity requireOnlineForClaim(Long siteId, String staffKey) {
        SupportStaffPresenceEntity presence = presenceRepo.findBySiteIdAndStaffKey(siteId, staffKey)
                .orElseThrow(() -> new InvalidRequestException("请先签入后再抢单"));
        if (!presence.presenceEnum().canClaimNew()) {
            throw new InvalidRequestException(
                    presence.presenceEnum() == SupportStaffPresenceStatus.BUSY
                            ? "当前为忙碌状态，无法接新会话"
                            : "请先签入后再抢单");
        }
        return presence;
    }

    private void requireSignedIn(Long siteId, String staffKey) {
        SupportStaffPresenceEntity presence = presenceRepo.findBySiteIdAndStaffKey(siteId, staffKey)
                .orElseThrow(() -> new InvalidRequestException("请先签入"));
        if (presence.presenceEnum() == SupportStaffPresenceStatus.OFFLINE) {
            throw new InvalidRequestException("已签出，无法操作");
        }
    }

    private SupportLiveSessionEntity requireSession(Long siteId, Long sessionId) {
        Long resolvedSiteId = resolveSiteId(siteId);
        SupportLiveSessionEntity session = liveSessions.findById(sessionId)
                .orElseThrow(() -> new NotFoundException("人工会话不存在"));
        if (!Objects.equals(session.getSiteId(), resolvedSiteId)) {
            throw new NotFoundException("人工会话不存在");
        }
        return session;
    }

    private SupportStaffPresenceResponse toPresenceResponse(SupportStaffPresenceEntity entity) {
        long liveCount = liveSessions.countByAssigneeStaffKeyAndHumanStatus(
                entity.getStaffKey(), SupportHumanStatus.LIVE.name());
        return new SupportStaffPresenceResponse(
                entity.getId(),
                entity.getSiteId(),
                entity.getStaffKey(),
                entity.getDisplayName(),
                entity.getPresence(),
                entity.getMaxConcurrent(),
                liveCount,
                entity.getLastSeenAt(),
                entity.getSignedInAt(),
                entity.getUpdatedAt());
    }

    private SupportLiveInboxItemResponse toInboxItem(SupportLiveSessionEntity session, UserAccountEntity user) {
        return new SupportLiveInboxItemResponse(
                session.getId(),
                session.getAgentConversationId(),
                session.getUserId(),
                user == null || user.getUsername() == null ? "" : user.getUsername(),
                user == null || user.getNickname() == null ? "" : user.getNickname(),
                session.getHumanStatus(),
                session.getAssigneeStaffKey(),
                session.getAssigneeDisplayName(),
                session.getHandoffReason(),
                session.getPageUrl(),
                session.getQueuePriority(),
                session.getQueuedAt(),
                session.getOfflineAt(),
                session.getClaimedAt(),
                session.getClosedAt(),
                session.getLastUserMessageAt(),
                session.getLastAgentMessageAt(),
                session.getUpdatedAt());
    }

    private SupportLiveSessionAdminResponse toAdminDetail(SupportLiveSessionEntity session,
                                                          UserAccountEntity user,
                                                          List<SupportLiveMessageResponse> messageList) {
        SupportLiveUserSummaryResponse summary = new SupportLiveUserSummaryResponse(
                session.getUserId(),
                user == null || user.getUsername() == null ? "" : user.getUsername(),
                user == null || user.getNickname() == null ? "" : user.getNickname(),
                user == null ? null : user.getCreatedAt(),
                user == null ? null : user.getLastLoginAt());
        return new SupportLiveSessionAdminResponse(
                session.getId(),
                session.getAgentConversationId(),
                session.getSiteId(),
                session.getHumanStatus(),
                session.getAssigneeStaffKey(),
                session.getAssigneeDisplayName(),
                session.getHandoffReason(),
                session.getPageUrl(),
                session.getQueuePriority(),
                session.getVersion(),
                session.getQueuedAt(),
                session.getOfflineAt(),
                session.getClaimedAt(),
                session.getClosedAt(),
                session.getLastUserMessageAt(),
                session.getLastAgentMessageAt(),
                session.getCreatedAt(),
                session.getUpdatedAt(),
                summary,
                messageList);
    }

    static SupportLiveMessageResponse toMessage(AgentChatMessageEntity row, String fallbackStaffName) {
        String staffName = AgentChatMessageEntity.ROLE_AGENT.equals(row.getRole())
                ? fallbackStaffName
                : null;
        return new SupportLiveMessageResponse(
                row.getId(),
                row.getRole(),
                row.getContent() == null ? "" : row.getContent(),
                row.getVisibility(),
                row.getStaffKey(),
                staffName,
                row.getSequenceNo(),
                row.getCreatedAt());
    }

    private Map<Long, UserAccountEntity> loadUsers(Set<Long> ids) {
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<Long, UserAccountEntity> map = new HashMap<>();
        for (UserAccountEntity account : accounts.findAllById(ids)) {
            map.put(account.getId(), account);
        }
        return map;
    }

    private Long resolveSiteId(Long siteId) {
        if (siteId != null) {
            return siteId;
        }
        return botService.requireConfig(null).getSiteId();
    }

    private static String requireStaffKey(String staffKey) {
        String trimmed = trimToNull(staffKey);
        if (trimmed == null) {
            throw new InvalidRequestException("请填写 staffKey");
        }
        return trimmed;
    }

    private static String requireContent(String content) {
        String trimmed = trimToNull(content);
        if (trimmed == null) {
            throw new InvalidRequestException("请填写消息内容");
        }
        return trimmed;
    }

    private static String defaultDisplayName(String staffKey) {
        if (staffKey.length() <= 8) {
            return "客服" + staffKey;
        }
        return "客服" + staffKey.substring(0, 8);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.strip();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
