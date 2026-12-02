-- 客服挂件默认品牌色对齐站内主色 #1677ff（仅改仍为旧默认绿的行 + 列默认值）
ALTER TABLE support_bot_config
    MODIFY COLUMN brand_color VARCHAR(32) NOT NULL DEFAULT '#1677ff';

UPDATE support_bot_config
SET brand_color = '#1677ff'
WHERE brand_color = '#16a34a';
