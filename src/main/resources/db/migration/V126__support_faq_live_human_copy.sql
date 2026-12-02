-- 人工客服一期 Batch E：FAQ 文案从「留言工单」改为「同会话转人工」。

UPDATE support_faq
SET answer = '点击页面右下角「请联系我们」打开客服挂件。在首页或对话页点「转人工」即可接入真人客服；营业时间内会进入排队，非工作时间可在同一会话留言，上班后继续处理。无需再填写旧版工单表单。',
    keywords = '人工,客服,转人工,留言,真人',
    updated_at = CURRENT_TIMESTAMP(3)
WHERE question = '如何联系人工客服？'
  AND (
      answer LIKE '%留言转人工%'
      OR answer LIKE '%填写问题%'
      OR answer LIKE '%点击「转人工」%'
  );

UPDATE support_faq
SET answer = '登录后打开顶部或侧栏进入「个人中心」，可查看余额与消费记录。充值请按余额页指引完成支付，或使用兑换码充值。到账异常时，请在客服挂件点「转人工」并附上订单号/支付截图。',
    updated_at = CURRENT_TIMESTAMP(3)
WHERE (
      question LIKE '%余额%'
      OR question LIKE '%充值%'
  )
  AND (
      answer LIKE '%留言转人工%'
      OR answer LIKE '%转人工并附上订单号%'
  );

UPDATE support_faq
SET answer = '请先确认账号、密码与验证码无误，并尝试清除浏览器缓存或换浏览器后重试。若仍无法登录，请在客服挂件点「转人工」，并留下注册邮箱/手机号与报错截图，我们会协助核查。',
    updated_at = CURRENT_TIMESTAMP(3)
WHERE question LIKE '%无法登录%'
  AND answer LIKE '%留言转人工%';

UPDATE support_faq
SET answer = '多数情况会自动重试。可刷新任务列表查看最新状态；确认余额充足后也可换模型再试。若长时间无进度，请记录功能入口、模型名称与大概提交时间，在客服挂件点「转人工」，我们会排查上游与配额。',
    updated_at = CURRENT_TIMESTAMP(3)
WHERE answer LIKE '%留言转人工%'
  AND (
      question LIKE '%任务%'
      OR question LIKE '%失败%'
      OR question LIKE '%卡住%'
  );

UPDATE support_faq
SET answer = '退款需人工审核。请在客服挂件点「转人工」，说明订单号、金额与原因；符合规则的订单我们会尽快处理并回复。',
    updated_at = CURRENT_TIMESTAMP(3)
WHERE question LIKE '%退款%'
  AND (
      answer LIKE '%留言转人工%'
      OR answer LIKE '%提交「转人工」%'
      OR answer LIKE '%客服挂件提交「转人工」%'
  );
