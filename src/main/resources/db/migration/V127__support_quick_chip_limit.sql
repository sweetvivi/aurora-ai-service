-- 客服挂件底部快捷 FAQ 条数可配置（前台原先写死 3）。

ALTER TABLE support_bot_config
    ADD COLUMN quick_chip_limit INT NOT NULL DEFAULT 3 AFTER queue_eta_enabled;
