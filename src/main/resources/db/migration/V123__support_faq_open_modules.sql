-- FAQ「支持哪些模型和功能？」对齐当前已开放的 11 个侧栏模块。
-- 仅覆盖仍为泛化「即将开放」口径的答案，避免冲掉运营改写。

UPDATE support_faq
SET answer = '当前已开放功能共 11 项：模型对话、AI绘画、超级智能体、智能修图、图片生成、论文助手、视频生成3.0、AI画布、电商工具、AI教育、免费工具。具体模型与费用以各功能页展示为准；未在上述清单中的入口视为尚未开放。',
    keywords = '模型,功能,能力,支持,侧栏',
    updated_at = CURRENT_TIMESTAMP(6)
WHERE question = '支持哪些模型和功能？'
  AND (
      answer LIKE '%即将开放%'
      OR answer LIKE '%模型」目录%'
      OR answer LIKE '%侧栏已开放入口及各功能页可选列表为准%'
  );
