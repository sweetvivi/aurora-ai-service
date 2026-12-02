package com.hub.backend.modules.support.repository;

import com.hub.backend.modules.support.entity.SupportStaffPresenceEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface SupportStaffPresenceRepository extends JpaRepository<SupportStaffPresenceEntity, Long> {

    Optional<SupportStaffPresenceEntity> findBySiteIdAndStaffKey(Long siteId, String staffKey);

    List<SupportStaffPresenceEntity> findBySiteIdAndPresence(Long siteId, String presence);

    long countBySiteIdAndPresence(Long siteId, String presence);

    @Query("""
            select p from SupportStaffPresenceEntity p
             where p.presence in ('ONLINE', 'BUSY')
               and p.lastSeenAt is not null
               and p.lastSeenAt < :cutoff
            """)
    List<SupportStaffPresenceEntity> findStaleSignedIn(@Param("cutoff") LocalDateTime cutoff);
}
