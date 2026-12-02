package com.hub.backend.modules.support.repository;

import com.hub.backend.modules.support.entity.SupportLiveSessionEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface SupportLiveSessionRepository extends JpaRepository<SupportLiveSessionEntity, Long> {

    Optional<SupportLiveSessionEntity> findByAgentConversationId(Long agentConversationId);

    List<SupportLiveSessionEntity> findByUserIdAndHumanStatusNot(Long userId, String humanStatus);

    List<SupportLiveSessionEntity> findBySiteIdAndHumanStatusOrderByQueuePriorityDescQueuedAtAsc(
            Long siteId, String humanStatus);

    List<SupportLiveSessionEntity> findBySiteIdAndHumanStatus(Long siteId, String humanStatus);

    List<SupportLiveSessionEntity> findByAssigneeStaffKeyAndHumanStatus(
            String assigneeStaffKey, String humanStatus);

    Page<SupportLiveSessionEntity> findBySiteIdAndHumanStatus(
            Long siteId, String humanStatus, Pageable pageable);

    /**
     * 已结束收件箱：含「结束关闭」(CLOSED) 与「结束并回 AI」(AI_ACTIVE 且 closedAt 有值)。
     */
    Page<SupportLiveSessionEntity> findBySiteIdAndClosedAtIsNotNull(Long siteId, Pageable pageable);

    Page<SupportLiveSessionEntity> findBySiteIdAndAssigneeStaffKeyAndHumanStatus(
            Long siteId, String assigneeStaffKey, String humanStatus, Pageable pageable);

    long countBySiteIdAndHumanStatus(Long siteId, String humanStatus);

    long countByAssigneeStaffKeyAndHumanStatus(String assigneeStaffKey, String humanStatus);

    /**
     * 乐观锁抢单：仅当仍为 QUEUED 且 version 匹配时成功。
     *
     * @return 1 成功；0 已被他人抢走或状态已变
     */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update SupportLiveSessionEntity s
               set s.humanStatus = 'LIVE',
                   s.assigneeStaffKey = :staffKey,
                   s.assigneeDisplayName = :displayName,
                   s.claimedAt = :claimedAt,
                   s.offlineAt = null,
                   s.version = s.version + 1
             where s.id = :id
               and s.humanStatus = 'QUEUED'
               and s.version = :version
            """)
    int claimIfQueued(@Param("id") Long id,
                      @Param("version") int version,
                      @Param("staffKey") String staffKey,
                      @Param("displayName") String displayName,
                      @Param("claimedAt") LocalDateTime claimedAt);

    @Query("""
            select s from SupportLiveSessionEntity s
             where s.userId = :userId
               and (:siteId is null or s.siteId = :siteId)
               and s.humanStatus in :statuses
             order by s.updatedAt desc, s.id desc
            """)
    List<SupportLiveSessionEntity> findOpenByUserAndSite(
            @Param("userId") Long userId,
            @Param("siteId") Long siteId,
            @Param("statuses") Collection<String> statuses);

    @Query("""
            select count(s) from SupportLiveSessionEntity s
             where s.siteId = :siteId
               and s.humanStatus = 'QUEUED'
               and (
                    s.queuePriority > :priority
                    or (s.queuePriority = :priority and s.queuedAt is not null
                        and :queuedAt is not null and s.queuedAt < :queuedAt)
                    or (s.queuePriority = :priority and s.queuedAt = :queuedAt and s.id < :id)
               )
            """)
    long countQueuedAhead(
            @Param("siteId") Long siteId,
            @Param("priority") int priority,
            @Param("queuedAt") java.time.LocalDateTime queuedAt,
            @Param("id") Long id);
}
