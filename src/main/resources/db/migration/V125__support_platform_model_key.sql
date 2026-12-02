-- 客服对话模型改为「平台 Key 拉取后手选」，不再依赖站点模型目录 / 默认模型。

ALTER TABLE support_bot_config
    ADD COLUMN platform_model_key VARCHAR(128) NULL AFTER platform_api_key;

-- 兼容：把原先绑在 support-bot 上的默认模型 key 回填到新字段（有则填，无则保持空，需管理端重新拉取选择）。
UPDATE support_bot_config c
    INNER JOIN agents a
        ON a.sn = c.agent_sn
       AND a.status = 'ACTIVE'
    INNER JOIN agent_models am
        ON am.agent_id = a.id
       AND am.is_default = 1
    INNER JOIN llm_models m
        ON m.id = am.model_id
SET c.platform_model_key = m.model_key
WHERE c.platform_model_key IS NULL
  AND m.model_key IS NOT NULL
  AND m.model_key <> '';
