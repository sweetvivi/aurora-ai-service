package com.hub.backend.modules.support.entity;

import com.hub.backend.modules.support.SupportHumanStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.LocalDateTime;

@Entity
@Table(name = "support_live_sessions")
public class SupportLiveSessionEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "site_id")
    private Long siteId;

    @Column(name = "agent_conversation_id", nullable = false, unique = true)
    private Long agentConversationId;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "human_status", nullable = false, length = 32)
    private String humanStatus = SupportHumanStatus.AI_ACTIVE.name();

    @Column(name = "queued_at")
    private LocalDateTime queuedAt;

    @Column(name = "offline_at")
    private LocalDateTime offlineAt;

    @Column(name = "claimed_at")
    private LocalDateTime claimedAt;

    @Column(name = "closed_at")
    private LocalDateTime closedAt;

    @Column(name = "assignee_staff_key", length = 128)
    private String assigneeStaffKey;

    @Column(name = "assignee_display_name", length = 64)
    private String assigneeDisplayName;

    @Column(name = "handoff_reason", length = 64)
    private String handoffReason;

    @Column(name = "page_url", length = 512)
    private String pageUrl;

    @Column(name = "queue_priority", nullable = false)
    private int queuePriority = 0;

    @Column(name = "last_user_message_at")
    private LocalDateTime lastUserMessageAt;

    @Column(name = "last_agent_message_at")
    private LocalDateTime lastAgentMessageAt;

    /** 乐观锁版本，抢单时 WHERE version=?。 */
    @Column(name = "version", nullable = false)
    private int version = 0;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    public Long getId() {
        return id;
    }

    public Long getSiteId() {
        return siteId;
    }

    public void setSiteId(Long siteId) {
        this.siteId = siteId;
    }

    public Long getAgentConversationId() {
        return agentConversationId;
    }

    public void setAgentConversationId(Long agentConversationId) {
        this.agentConversationId = agentConversationId;
    }

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public String getHumanStatus() {
        return humanStatus;
    }

    public SupportHumanStatus humanStatusEnum() {
        return SupportHumanStatus.from(humanStatus);
    }

    public void setHumanStatus(String humanStatus) {
        this.humanStatus = humanStatus;
    }

    public void setHumanStatus(SupportHumanStatus status) {
        this.humanStatus = status.name();
    }

    public LocalDateTime getQueuedAt() {
        return queuedAt;
    }

    public void setQueuedAt(LocalDateTime queuedAt) {
        this.queuedAt = queuedAt;
    }

    public LocalDateTime getOfflineAt() {
        return offlineAt;
    }

    public void setOfflineAt(LocalDateTime offlineAt) {
        this.offlineAt = offlineAt;
    }

    public LocalDateTime getClaimedAt() {
        return claimedAt;
    }

    public void setClaimedAt(LocalDateTime claimedAt) {
        this.claimedAt = claimedAt;
    }

    public LocalDateTime getClosedAt() {
        return closedAt;
    }

    public void setClosedAt(LocalDateTime closedAt) {
        this.closedAt = closedAt;
    }

    public String getAssigneeStaffKey() {
        return assigneeStaffKey;
    }

    public void setAssigneeStaffKey(String assigneeStaffKey) {
        this.assigneeStaffKey = assigneeStaffKey;
    }

    public String getAssigneeDisplayName() {
        return assigneeDisplayName;
    }

    public void setAssigneeDisplayName(String assigneeDisplayName) {
        this.assigneeDisplayName = assigneeDisplayName;
    }

    public String getHandoffReason() {
        return handoffReason;
    }

    public void setHandoffReason(String handoffReason) {
        this.handoffReason = handoffReason;
    }

    public String getPageUrl() {
        return pageUrl;
    }

    public void setPageUrl(String pageUrl) {
        this.pageUrl = pageUrl;
    }

    public int getQueuePriority() {
        return queuePriority;
    }

    public void setQueuePriority(int queuePriority) {
        this.queuePriority = queuePriority;
    }

    public LocalDateTime getLastUserMessageAt() {
        return lastUserMessageAt;
    }

    public void setLastUserMessageAt(LocalDateTime lastUserMessageAt) {
        this.lastUserMessageAt = lastUserMessageAt;
    }

    public LocalDateTime getLastAgentMessageAt() {
        return lastAgentMessageAt;
    }

    public void setLastAgentMessageAt(LocalDateTime lastAgentMessageAt) {
        this.lastAgentMessageAt = lastAgentMessageAt;
    }

    public int getVersion() {
        return version;
    }

    public void setVersion(int version) {
        this.version = version;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }
}
