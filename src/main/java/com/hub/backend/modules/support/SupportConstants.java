package com.hub.backend.modules.support;

import com.hub.backend.modules.agent.entity.AgentEntity;

public final class SupportConstants {

    public static final String AGENT_SN = AgentEntity.SN_SUPPORT_BOT;
    public static final String AGENT_KEY = AgentEntity.KEY_SUPPORT_BOT;

    public static final String ONLINE_ALWAYS = "ALWAYS";
    public static final String ONLINE_SCHEDULED = "SCHEDULED";

    public static final String DEFAULT_HUMAN_OFFLINE_MESSAGE =
            "人工客服当前不在服务时间，请留言，我们将在 {next_open} 后处理。";
    public static final String DEFAULT_HUMAN_BUSY_MESSAGE =
            "客服暂时全忙，已为你排队，请稍候。";
    public static final int DEFAULT_HUMAN_MAX_CONCURRENT = 3;

    /** 坐席心跳超时（分钟）：超过则自动 OFFLINE 并回队 LIVE 会话。 */
    public static final int STAFF_HEARTBEAT_TIMEOUT_MINUTES = 2;

    /** 人工客服长连接 SSE 超时（毫秒）；客户端断线后应自动重连。 */
    public static final long LIVE_SSE_TIMEOUT_MS = 30L * 60L * 1000L;

    /** SSE 心跳间隔（毫秒）。 */
    public static final long LIVE_SSE_HEARTBEAT_MS = 15_000L;

    public static final int KNOWLEDGE_TOP_K = 5;
    public static final int KNOWLEDGE_MAX_CHARS = 6000;
    public static final int CHUNK_SIZE = 800;
    public static final int TRANSCRIPT_MAX_MESSAGES = 30;
    public static final int TRANSCRIPT_MAX_CHARS = 8000;

    private SupportConstants() {
    }
}
