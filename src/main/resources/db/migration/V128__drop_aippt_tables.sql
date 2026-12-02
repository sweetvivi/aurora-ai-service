-- V128: 下线 AI PPT 模板平台残留。
-- Java 模块与 /api/v1/ppt/**、/api/v1/aippt/** 已不存在；清理 V105–V107 留下的 aippt_*，
-- 以及导航里残留的 ppt 显隐配置（布局 JSON 里的 ppt key 由读取端静默跳过）。
-- 子表先于父表；IF EXISTS 保证空库/已删过的环境可重复执行。

DROP TABLE IF EXISTS aippt_template_pages;
DROP TABLE IF EXISTS aippt_jobs;
DROP TABLE IF EXISTS aippt_templates;

DELETE FROM app_site_settings
WHERE setting_key = 'navigation.ppt.visible';
