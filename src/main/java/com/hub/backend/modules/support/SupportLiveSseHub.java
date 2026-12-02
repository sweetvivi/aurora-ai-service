package com.hub.backend.modules.support;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 人工客服长连接 SSE 订阅中心（一期单机内存）。
 *
 * <p>用户按 {@code siteId:userId} 订阅；坐席按 {@code siteId:staffKey} 订阅。
 * 业务写路径通过 {@link SupportLiveEventPublisher} 扇出事件。</p>
 */
@Component
public class SupportLiveSseHub {

    private static final Logger log = LoggerFactory.getLogger(SupportLiveSseHub.class);

    public static final String EVENT_HEARTBEAT = "heartbeat";
    public static final String EVENT_SESSION_UPDATED = "session.updated";
    public static final String EVENT_MESSAGE_CREATED = "message.created";
    public static final String EVENT_SESSION_CLAIMED = "session.claimed";
    public static final String EVENT_SESSION_CLOSED = "session.closed";
    public static final String EVENT_INBOX_QUEUED = "inbox.queued";

    private final ObjectMapper objectMapper;
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> userEmitters =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> staffEmitters =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, CopyOnWriteArrayList<SseEmitter>> siteStaffEmitters =
            new ConcurrentHashMap<>();

    public SupportLiveSseHub(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public SseEmitter subscribeUser(Long siteId, Long userId) {
        Objects.requireNonNull(userId, "userId");
        SseEmitter emitter = newEmitter();
        String key = userKey(siteId, userId);
        register(userEmitters, key, emitter);
        sendSafe(emitter, EVENT_HEARTBEAT, Map.of("ts", System.currentTimeMillis()));
        return emitter;
    }

    public SseEmitter subscribeStaff(Long siteId, String staffKey) {
        Objects.requireNonNull(siteId, "siteId");
        Objects.requireNonNull(staffKey, "staffKey");
        SseEmitter emitter = newEmitter();
        String key = staffKey(siteId, staffKey);
        CopyOnWriteArrayList<SseEmitter> staffList =
                staffEmitters.computeIfAbsent(key, ignored -> new CopyOnWriteArrayList<>());
        staffList.add(emitter);
        CopyOnWriteArrayList<SseEmitter> siteList =
                siteStaffEmitters.computeIfAbsent(siteId, ignored -> new CopyOnWriteArrayList<>());
        siteList.add(emitter);

        Runnable cleanup = () -> {
            remove(staffEmitters, key, emitter);
            removeSiteStaff(siteId, emitter);
        };
        emitter.onCompletion(cleanup);
        emitter.onTimeout(() -> {
            cleanup.run();
            try {
                emitter.complete();
            } catch (Exception ignored) {
                /* already completed */
            }
        });
        emitter.onError(ex -> cleanup.run());
        sendSafe(emitter, EVENT_HEARTBEAT, Map.of("ts", System.currentTimeMillis()));
        return emitter;
    }

    public void publishToUser(Long siteId, Long userId, String event, Object data) {
        if (userId == null) {
            return;
        }
        fanOut(userEmitters.get(userKey(siteId, userId)), event, data);
    }

    public void publishToStaff(Long siteId, String staffKey, String event, Object data) {
        if (siteId == null || staffKey == null || staffKey.isBlank()) {
            return;
        }
        fanOut(staffEmitters.get(staffKey(siteId, staffKey)), event, data);
    }

    /** 向站点所有已订阅坐席广播（新排队提醒等）。 */
    public void publishToSiteStaff(Long siteId, String event, Object data) {
        if (siteId == null) {
            return;
        }
        fanOut(siteStaffEmitters.get(siteId), event, data);
    }

    /** 对本机所有活跃连接发心跳；各实例只维护本机 emitter，无需分布式锁。 */
    public void heartbeatAll() {
        Map<String, Object> payload = Map.of("ts", System.currentTimeMillis());
        for (CopyOnWriteArrayList<SseEmitter> list : userEmitters.values()) {
            fanOut(list, EVENT_HEARTBEAT, payload);
        }
        for (CopyOnWriteArrayList<SseEmitter> list : staffEmitters.values()) {
            fanOut(list, EVENT_HEARTBEAT, payload);
        }
    }

    private SseEmitter newEmitter() {
        return new SseEmitter(SupportConstants.LIVE_SSE_TIMEOUT_MS);
    }

    private void register(ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> map,
                          String key,
                          SseEmitter emitter) {
        CopyOnWriteArrayList<SseEmitter> list =
                map.computeIfAbsent(key, ignored -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        emitter.onCompletion(() -> remove(map, key, emitter));
        emitter.onTimeout(() -> {
            remove(map, key, emitter);
            try {
                emitter.complete();
            } catch (Exception ignored) {
                /* already completed */
            }
        });
        emitter.onError(ex -> remove(map, key, emitter));
    }

    private void remove(ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> map,
                        String key,
                        SseEmitter emitter) {
        CopyOnWriteArrayList<SseEmitter> list = map.get(key);
        if (list == null) {
            return;
        }
        list.remove(emitter);
        if (list.isEmpty()) {
            map.remove(key, list);
        }
    }

    private void removeSiteStaff(Long siteId, SseEmitter emitter) {
        CopyOnWriteArrayList<SseEmitter> list = siteStaffEmitters.get(siteId);
        if (list == null) {
            return;
        }
        list.remove(emitter);
        if (list.isEmpty()) {
            siteStaffEmitters.remove(siteId, list);
        }
    }

    private void fanOut(List<SseEmitter> emitters, String event, Object data) {
        if (emitters == null || emitters.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : emitters) {
            if (!sendSafe(emitter, event, data)) {
                try {
                    emitter.complete();
                } catch (Exception ignored) {
                    /* already dead */
                }
            }
        }
    }

    private boolean sendSafe(SseEmitter emitter, String event, Object data) {
        try {
            emitter.send(SseEmitter.event().name(event).data(serialise(data)));
            return true;
        } catch (IOException | IllegalStateException exception) {
            log.debug("SSE send failed ({}): {}", event, exception.getMessage());
            return false;
        }
    }

    private String serialise(Object data) {
        try {
            return objectMapper.writeValueAsString(data == null ? Map.of() : data);
        } catch (JsonProcessingException exception) {
            log.warn("SSE serialize failed: {}", exception.getMessage());
            return "{}";
        }
    }

    private static String userKey(Long siteId, Long userId) {
        return (siteId == null ? "0" : siteId) + ":u:" + userId;
    }

    private static String staffKey(Long siteId, String staffKey) {
        return siteId + ":s:" + staffKey;
    }
}
