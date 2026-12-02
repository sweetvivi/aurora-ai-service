-- 站内人工客服一期 Batch A：会话扩展、坐席在线态、配置字段、消息可见性。

ALTER TABLE support_bot_config
    ADD COLUMN human_enabled TINYINT(1) NOT NULL DEFAULT 0 AFTER platform_api_key,
    ADD COLUMN human_timezone VARCHAR(64) NOT NULL DEFAULT 'Asia/Shanghai' AFTER human_enabled,
    ADD COLUMN human_schedule_json TEXT NULL AFTER human_timezone,
    ADD COLUMN human_offline_message VARCHAR(1024) NOT NULL DEFAULT '人工客服当前不在服务时间，请留言，我们将在 {next_open} 后处理。' AFTER human_schedule_json,
    ADD COLUMN human_busy_message VARCHAR(1024) NOT NULL DEFAULT '客服暂时全忙，已为你排队，请稍候。' AFTER human_offline_message,
    ADD COLUMN human_max_concurrent_default INT NOT NULL DEFAULT 3 AFTER human_busy_message,
    ADD COLUMN reopen_to_ai_on_close TINYINT(1) NOT NULL DEFAULT 1 AFTER human_max_concurrent_default,
    ADD COLUMN queue_eta_enabled TINYINT(1) NOT NULL DEFAULT 1 AFTER reopen_to_ai_on_close;

UPDATE support_bot_config
SET human_schedule_json = '{"weeks":{"mon":[["09:00","12:00"],["13:30","18:00"]],"tue":[["09:00","12:00"],["13:30","18:00"]],"wed":[["09:00","12:00"],["13:30","18:00"]],"thu":[["09:00","12:00"],["13:30","18:00"]],"fri":[["09:00","12:00"],["13:30","18:00"]],"sat":[],"sun":[]},"holidays":[],"holiday_overrides":{}}'
WHERE human_schedule_json IS NULL;

CREATE TABLE IF NOT EXISTS support_live_sessions (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    site_id BIGINT NULL,
    agent_conversation_id BIGINT UNSIGNED NOT NULL,
    user_id BIGINT UNSIGNED NOT NULL,
    human_status VARCHAR(32) NOT NULL DEFAULT 'AI_ACTIVE',
    queued_at DATETIME(6) NULL,
    offline_at DATETIME(6) NULL,
    claimed_at DATETIME(6) NULL,
    closed_at DATETIME(6) NULL,
    assignee_staff_key VARCHAR(128) NULL,
    assignee_display_name VARCHAR(64) NULL,
    handoff_reason VARCHAR(64) NULL,
    page_url VARCHAR(512) NULL,
    queue_priority INT NOT NULL DEFAULT 0,
    last_user_message_at DATETIME(6) NULL,
    last_agent_message_at DATETIME(6) NULL,
    version INT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_support_live_sessions_conversation (agent_conversation_id),
    KEY idx_support_live_sessions_queue (site_id, human_status, queued_at),
    KEY idx_support_live_sessions_assignee (assignee_staff_key, human_status),
    KEY idx_support_live_sessions_user (user_id),
    CONSTRAINT fk_support_live_sessions_conversation
        FOREIGN KEY (agent_conversation_id) REFERENCES agent_conversations (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS support_staff_presence (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    site_id BIGINT NULL,
    staff_key VARCHAR(128) NOT NULL,
    display_name VARCHAR(64) NOT NULL DEFAULT '',
    presence VARCHAR(16) NOT NULL DEFAULT 'OFFLINE',
    max_concurrent INT NOT NULL DEFAULT 3,
    last_seen_at DATETIME(6) NULL,
    signed_in_at DATETIME(6) NULL,
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_support_staff_presence_site_staff (site_id, staff_key),
    KEY idx_support_staff_presence_site_presence (site_id, presence)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

ALTER TABLE agent_chat_messages
    ADD COLUMN staff_key VARCHAR(128) NULL AFTER role,
    ADD COLUMN visibility VARCHAR(16) NOT NULL DEFAULT 'PUBLIC' AFTER staff_key;
