package com.hub.backend.modules.support;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 坐席心跳超时回收：长时间无心跳则强制 OFFLINE，LIVE 会话退回排队。
 */
@Component
public class SupportStaffPresenceReaper {

    private static final Logger log = LoggerFactory.getLogger(SupportStaffPresenceReaper.class);

    private final SupportLiveStaffService liveStaffService;

    public SupportStaffPresenceReaper(SupportLiveStaffService liveStaffService) {
        this.liveStaffService = liveStaffService;
    }

    @SchedulerLock(name = "support-staff-presence-reaper", lockAtMostFor = "2m")
    @Scheduled(fixedDelayString = "${app.support.staff-presence-reaper-interval-ms:30000}")
    public void reclaimStale() {
        int reclaimed = liveStaffService.reclaimStalePresence(
                SupportConstants.STAFF_HEARTBEAT_TIMEOUT_MINUTES);
        if (reclaimed > 0) {
            log.info("Reclaimed {} stale support staff presence(s)", reclaimed);
        }
    }
}
