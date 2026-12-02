package com.hub.backend.modules.support.entity;

import com.hub.backend.modules.support.SupportStaffPresenceStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.LocalDateTime;

@Entity
@Table(name = "support_staff_presence",
        uniqueConstraints = @UniqueConstraint(
                name = "uk_support_staff_presence_site_staff",
                columnNames = {"site_id", "staff_key"}))
public class SupportStaffPresenceEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "site_id")
    private Long siteId;

    @Column(name = "staff_key", nullable = false, length = 128)
    private String staffKey;

    @Column(name = "display_name", nullable = false, length = 64)
    private String displayName = "";

    @Column(name = "presence", nullable = false, length = 16)
    private String presence = SupportStaffPresenceStatus.OFFLINE.name();

    @Column(name = "max_concurrent", nullable = false)
    private int maxConcurrent = 3;

    @Column(name = "last_seen_at")
    private LocalDateTime lastSeenAt;

    @Column(name = "signed_in_at")
    private LocalDateTime signedInAt;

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

    public String getStaffKey() {
        return staffKey;
    }

    public void setStaffKey(String staffKey) {
        this.staffKey = staffKey;
    }

    public String getDisplayName() {
        return displayName;
    }

    public void setDisplayName(String displayName) {
        this.displayName = displayName == null ? "" : displayName;
    }

    public String getPresence() {
        return presence;
    }

    public SupportStaffPresenceStatus presenceEnum() {
        return SupportStaffPresenceStatus.from(presence);
    }

    public void setPresence(String presence) {
        this.presence = presence;
    }

    public void setPresence(SupportStaffPresenceStatus status) {
        this.presence = status.name();
    }

    public int getMaxConcurrent() {
        return maxConcurrent;
    }

    public void setMaxConcurrent(int maxConcurrent) {
        this.maxConcurrent = maxConcurrent;
    }

    public LocalDateTime getLastSeenAt() {
        return lastSeenAt;
    }

    public void setLastSeenAt(LocalDateTime lastSeenAt) {
        this.lastSeenAt = lastSeenAt;
    }

    public LocalDateTime getSignedInAt() {
        return signedInAt;
    }

    public void setSignedInAt(LocalDateTime signedInAt) {
        this.signedInAt = signedInAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }
}
