package com.hub.backend.modules.support;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 向本机人工客服 SSE 连接定期发送 heartbeat，避免代理空闲断连。
 */
@Component
public class SupportLiveSseHeartbeatScheduler {

    private final SupportLiveSseHub hub;

    public SupportLiveSseHeartbeatScheduler(SupportLiveSseHub hub) {
        this.hub = hub;
    }

    @Scheduled(fixedDelayString = "${app.support.live-sse-heartbeat-ms:15000}")
    public void tick() {
        hub.heartbeatAll();
    }
}
