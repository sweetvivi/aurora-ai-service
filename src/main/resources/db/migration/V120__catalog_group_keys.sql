-- 目录同步专用：只读账号在每个分组下各一把 key，用来枚举该分组真实的可用模型。
--
-- 为什么要这么做：`GET /api/pricing` 只报「这个模型理论上挂在哪些分组」，渠道没起、
-- 插件没配 channel mapping、模型没定价时它照样列出来 —— 于是前端给出一个必然失败的模型
-- （例如 veo3.1 / seedance2 / Gemini 系插件模型）。而用「该分组的 key」调 `GET /v1/models`
-- 拿到的是这一刻真正能路由的模型清单，是唯一可靠的来源。
--
-- 一把 key 只能属于一个分组（New API 的 token.group 是单值），所以每组各存一把。
-- 这些 key 建在只读同步账号名下、长期保留：
--   * 不建在真实用户名下 —— 否则会占用户自己的 token 名额，注销时还要连带清理；
--   * 不每轮重建 —— 建 key 会吃上游限流，且会话/令牌数量本身有上限。
-- 分组本身由每日一次的分组检测维护（`newapi_groups`），这里只保存「分组 → key」。

CREATE TABLE IF NOT EXISTS newapi_catalog_group_keys (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    site_id BIGINT UNSIGNED NULL,
    group_key VARCHAR(64) NOT NULL,
    token_name VARCHAR(50) NOT NULL,
    newapi_token_id BIGINT UNSIGNED NULL,
    key_ciphertext TINYBLOB NULL,
    key_nonce VARBINARY(12) NULL,
    key_tag VARBINARY(16) NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'PROVISIONING',
    last_error VARCHAR(512) NULL,
    model_count INT NULL,
    last_checked_at DATETIME(6) NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
        ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_newapi_catalog_group_keys_group (group_key),
    UNIQUE KEY uk_newapi_catalog_group_keys_name (token_name),
    UNIQUE KEY uk_newapi_catalog_group_keys_token (newapi_token_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 模型条目带上「前端可以按分组筛选」的展示分组。`upstream_groups` 记的是上游分组名，
-- 属于内部路由信息；这里存一份给前端看的、按实际可用性收敛过的分组名列表。
-- MySQL 8.0 不支持 ADD COLUMN IF NOT EXISTS，按 V97 的写法先查 information_schema。
SET @add_display_groups = (
    SELECT IF(
        EXISTS(
            SELECT 1 FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE()
              AND TABLE_NAME = 'llm_models'
              AND COLUMN_NAME = 'display_groups'
        ),
        'DO 0',
        'ALTER TABLE llm_models ADD COLUMN display_groups VARCHAR(512) NULL COMMENT ''面向展示的可用分组（逗号分隔，已按分组 key 实测筛过）'' AFTER upstream_groups'
    )
);
PREPARE stmt FROM @add_display_groups;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
