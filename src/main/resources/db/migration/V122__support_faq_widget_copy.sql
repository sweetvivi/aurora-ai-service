-- 客服种子 FAQ 对齐当前挂件交互：右下角「请联系我们」→ 首页「留言转人工」。
-- 仅覆盖仍为旧引导文案的行，避免覆盖运营已改写的答案。

UPDATE support_faq
SET answer = '点击页面右下角「请联系我们」打开客服挂件。在首页点「留言转人工」，填写问题（至少 10 个字）与选填联系方式后提交即可。离线或助手关闭时也会引导留言。我们的同事会尽快处理。',
    keywords = '人工,客服,转人工,留言',
    updated_at = CURRENT_TIMESTAMP(6)
WHERE question = '如何联系人工客服？'
  AND (
      answer LIKE '%帮助中心%'
      OR answer LIKE '%Help%'
      OR answer LIKE '%Chat%'
      OR answer LIKE '%打开「聊天」%'
      OR answer LIKE '%点击「转人工」%'
  );

UPDATE support_faq
SET answer = '登录后打开顶部或侧栏进入「个人中心」，可查看余额与消费记录。充值请按余额页指引完成支付，或使用兑换码充值。到账异常时，请在客服挂件「留言转人工」并附上订单号/支付截图。',
    keywords = '充值,余额,账单,支付,兑换码',
    updated_at = CURRENT_TIMESTAMP(6)
WHERE question = '如何充值或查看余额？'
  AND (
      answer LIKE '%个人中心 / 账户%'
      OR answer LIKE '%转人工并附上订单号%'
  );

UPDATE support_faq
SET answer = '请先确认账号、密码与验证码无误，并尝试清除浏览器缓存或换浏览器后重试。若仍无法登录，请在客服挂件「留言转人工」，并留下注册邮箱/手机号与报错截图，我们会协助核查。',
    keywords = '登录,密码,验证码,账号',
    updated_at = CURRENT_TIMESTAMP(6)
WHERE question = '账号登录不上怎么办？'
  AND answer LIKE '%请转人工并留下注册邮箱%';

UPDATE support_faq
SET answer = '多数情况会自动重试。可刷新任务列表查看最新状态；确认余额充足后也可换模型再试。若长时间无进度，请记录功能入口、模型名称与大概提交时间，在客服挂件「留言转人工」，我们会排查上游与配额。',
    keywords = '失败,排队,超时,任务,生成',
    updated_at = CURRENT_TIMESTAMP(6)
WHERE question = '生成失败或一直排队怎么处理？'
  AND answer LIKE '%记录任务时间与所用模型后转人工%';

UPDATE support_faq
SET answer = '当前可使用的功能与模型，以侧栏已开放入口及各功能页可选列表为准。侧栏若出现「即将开放」，表示该能力尚未对当前站点开放。不同模型在速度、价格与能力上有差异，具体以页面展示为准。',
    keywords = '模型,功能,能力,支持,即将开放',
    updated_at = CURRENT_TIMESTAMP(6)
WHERE question = '支持哪些模型和功能？'
  AND answer LIKE '%模型」目录%';

UPDATE support_faq
SET answer = '退款需人工审核。请在客服挂件首页点「留言转人工」，说明订单号、金额与原因；符合规则的订单我们会尽快处理并回复。',
    keywords = '退款,退费,订单,留言',
    updated_at = CURRENT_TIMESTAMP(6)
WHERE question = '如何申请退款？'
  AND (
      answer LIKE '%提交「转人工」%'
      OR answer LIKE '%客服挂件提交「转人工」%'
  );
