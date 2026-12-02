# 站内人工客服（同会话实时对话）一期完整方案

> 状态：Batch A–E 已落地（前端 SSE + 转接/备注/FAQ 文案收尾已接上）  
> 范围：用户挂件 + Java 后端 + 管理端坐席收件箱  
> 原则：**一期功能做全**；**工程上分多批交付**，每批可独立上线验证  
> 参考：Intercom / Zendesk Messaging / Crisp 的「同线程 handoff」；[Knocket](https://knocket.trtc.io/) 的「一收件箱 + AI 接力」产品形态（不接入其 SaaS）

---

## 1. 背景与目标

### 1.1 现状问题

当前站内客服（`modules/support` + `SupportWidget`）能力：

| 能力 | 现状 |
|---|---|
| AI 问答 | 有：FAQ / 知识库 + `support-bot` Agent SSE 流式对话 |
| 转人工 | **留言工单**：用户填内容 → 写入 `support_handoffs` → 后台改状态 |
| 人工对话 | **无**：坐席无法与用户在同一会话里实时互聊 |
| 工作时间 | AI 侧有 `online_mode` / `schedule_json`；**人工班次与坐席在线态缺失** |

管理端已有：「客服机器人」「知识库」「客服会话（只读）」「转人工工单」。

### 1.2 一期目标

把「留言转人工」升级为 **真实人工客服**：

1. 用户与坐席在**同一条客服会话**里实时对话（不再以独立工单为主路径）。
2. 支持**营业时间 + 坐席签入**；非工作时间可同会话留言，上班后自动进队列。
3. 管理端提供**坐席收件箱**（抢单、回复、结束、转接、内部备注）。
4. AI 与人工可接力；转交时保留完整上下文（暖移交）。
5. 一期把主路径相关能力做全；二期再做技能组路由、SLA、质检、多渠道等。

### 1.3 非目标（明确不做）

- 不接入 Knocket / Crisp / Intercom 等第三方作为主通道。
- 不做 Telegram / 邮件 / 独立 Contact Page 等多渠道统一 inbox。
- 不做电话、视频客服。
- 不做复杂技能组、自动分配算法、质检打分、满意度问卷（留二期）。
- 不把客服咨询重新变成扣用户余额（延续现有平台 Key 计费）。

---

## 2. 产品原则

1. **一条会话**：用户感知始终是挂件里那一条聊天；转人工 = 模式切换，不是跳表单页。
2. **诚实可用性**：非营业或无人在线时，绝不假装「正在接入」；文案告知下次可服务时间。
3. **暖移交**：坐席接入前已看到 AI 全文、用户身份、页面 URL、转人工原因；用户无需复述。
4. **一收件箱**：所有待人工处理的会话进同一管理端收件箱（待接入 / 进行中 / 已结束）。
5. **离线仍是会话**：下班留言写入同一消息流，状态为 `OFFLINE_PENDING`，**不是**新开一套工单产品。
6. **AI 与人工职责分离**：`LIVE` 期间 AI 不得自动回复；结束后可按策略回到 AI（可配置）。

---

## 3. 角色与主流程

### 3.1 角色

| 角色 | 说明 |
|---|---|
| 用户 | 已登录站内用户（与现挂件一致；未登录仅 FAQ / 引导登录，人工会话要求登录） |
| AI 客服 | 现有 `support-bot` |
| 坐席 | 持管理端密钥（或后续 RBAC 客服角色）的运营人员；可签入/签出 |
| 管理员 | 配置营业时间、欢迎文案、AI、知识库；可查看全部会话 |

### 3.2 用户主路径（营业中且有空闲）

```
打开挂件 → FAQ / AI 聊天
  → 点「转人工」或 AI 引导转人工
  → 系统消息：正在接入人工…
  → 状态 QUEUED（可显示排队人数）
  → 坐席抢单 → LIVE
  → 系统消息：客服「张三」已接入
  → 双方实时互聊
  → 坐席结束 → CLOSED（可选「仍可由 AI 继续」）
```

### 3.3 非营业 / 无人在线

```
转人工
  → 系统说明下次营业时间（或「客服暂时全忙」）
  → 用户在同会话继续输入（视为留言）
  → 状态 OFFLINE_PENDING（忙时可先 QUEUED 等待）
  → 进入营业且有签入坐席后 → 自动进入 QUEUED
  → 坐席抢单后 LIVE
```

### 3.4 坐席主路径

```
签入 → 打开「人工客服」收件箱
  → 待接入列表抢单（或系统提示音）
  → 右侧看上下文 + 回复
  → 可写内部备注、转给其他在线坐席
  → 结束会话 / 标记已解决
  → 下班前签出（进行中会话：转出或保留给本人，规则见 §6）
```

---

## 4. 领域模型与状态机

### 4.1 会话人工状态 `human_status`

挂在客服会话上（复用 `agent_conversations` 中 `support-bot` 会话，或等价扩展表；见 §5）。

| 状态 | 含义 | AI 是否可回 | 用户可发 | 坐席可回 |
|---|---|---|---|---|
| `AI_ACTIVE` | 默认，仅 AI | 是 | 是 | 否 |
| `QUEUED` | 已请求人工，等待坐席 | 否 | 是（排队中补充说明） | 抢单后 |
| `LIVE` | 已有坐席接待 | 否 | 是 | 是 |
| `OFFLINE_PENDING` | 非工作时间留言待处理 | 否 | 是 | 否（未接入） |
| `CLOSED` | 本轮人工结束 | 可配置回 AI | 新开一轮可再聊 | 只读 |

### 4.2 状态迁移

```
                 request_human
AI_ACTIVE ─────────────────────► QUEUED ──claim──► LIVE ──close──► CLOSED
    │                              ▲                  │
    │ offline hours / no agent     │ business open    │ transfer
    └──────────► OFFLINE_PENDING ──┘                  └──► LIVE(other agent)
                     │
                     └── user cancel / expire ──► AI_ACTIVE 或 CLOSED
```

规则要点：

- `request_human`：校验登录；写系统消息；快照 transcript（若需）；按营业时间与在线坐席数决定进 `QUEUED` 还是 `OFFLINE_PENDING`。
- `claim`：仅 `QUEUED`；坐席必须已签入；未超个人并发上限；乐观锁防双抢。
- `close`：坐席或超时策略；写系统消息；可选 `reopen_to_ai=true` 回到 `AI_ACTIVE`。
- `transfer`：`LIVE` → 另一坐席的 `LIVE`（或回 `QUEUED` 供他人抢）。
- 用户主动「取消排队」：`QUEUED` / `OFFLINE_PENDING` → `AI_ACTIVE`。

### 4.3 消息发送方 `sender_role`

在现有 `agent_chat_messages.role` 上扩展语义（或增加 `sender_type` 字段）：

| 值 | 展示 |
|---|---|
| `user` | 用户 |
| `assistant` | AI |
| `agent` | 人工坐席（展示坐席昵称） |
| `system` | 系统提示（接入中、已接入、已结束、非工作时间说明） |

`agent` 消息需关联 `agent_staff_id`（或管理员身份标识）。

### 4.4 坐席在线态 `presence`

| 状态 | 含义 |
|---|---|
| `OFFLINE` | 签出，不接新会话 |
| `ONLINE` | 签入，可抢单 |
| `BUSY` | 签入但暂停接新（仍可继续已有 LIVE） |

并发：`max_concurrent`（站点默认，如 3）；当前 `LIVE` 数 ≥ 上限则不可再 claim。

---

## 5. 数据设计

### 5.1 策略：会话复用 + 扩展表

**推荐**：继续用现有 `agent_conversations`（`support-bot`）作为用户可见会话主表，新增人工客服扩展，避免两套消息流。

#### 5.1.1 `support_live_sessions`（人工会话扩展，1:1 挂 conversation）

| 字段 | 类型 | 说明 |
|---|---|---|
| id | BIGINT PK | |
| site_id | BIGINT | |
| agent_conversation_id | BIGINT UK | 关联 AI/人工共用会话 |
| user_id | BIGINT | |
| human_status | VARCHAR(32) | 见 §4.1 |
| queued_at | DATETIME(6) | 进入排队时间 |
| offline_at | DATETIME(6) | 进入离线待处理时间 |
| claimed_at | DATETIME(6) | |
| closed_at | DATETIME(6) | |
| assignee_staff_key | VARCHAR(128) | 当前坐席标识（与管理端身份对齐） |
| assignee_display_name | VARCHAR(64) | 对用户展示名 |
| handoff_reason | VARCHAR(64) | USER_CLICK / AI_SUGGEST / … |
| page_url | VARCHAR(512) | 转人工时页面 |
| queue_priority | INT | 默认 0，投诉等可提高 |
| last_user_message_at | DATETIME(6) | |
| last_agent_message_at | DATETIME(6) | |
| version | INT | 乐观锁抢单 |
| created_at / updated_at | DATETIME(6) | |

索引：`(site_id, human_status, queued_at)`、`(assignee_staff_key, human_status)`、`user_id`。

#### 5.1.2 `support_staff_presence`

| 字段 | 类型 | 说明 |
|---|---|---|
| id | BIGINT PK | |
| site_id | BIGINT | |
| staff_key | VARCHAR(128) | 管理端操作者稳定键 |
| display_name | VARCHAR(64) | |
| presence | VARCHAR(16) | ONLINE / OFFLINE / BUSY |
| max_concurrent | INT | |
| last_seen_at | DATETIME(6) | 心跳 |
| signed_in_at | DATETIME(6) | |
| updated_at | DATETIME(6) | |

UK：`(site_id, staff_key)`。

#### 5.1.3 `support_business_hours`（或并入 `support_bot_config`）

一期可直接扩展 `support_bot_config`：

| 字段 | 说明 |
|---|---|
| human_enabled | 是否启用人工通道 |
| human_timezone | 默认 Asia/Shanghai |
| human_schedule_json | 周历时段，格式与现 AI `schedule_json` 对齐或共用解析器 |
| human_offline_message | 非工作时间提示模板（可含 `{next_open}`） |
| human_busy_message | 营业中但无签入坐席时的提示 |
| human_max_concurrent_default | 坐席默认并发 |
| reopen_to_ai_on_close | 结束人工后是否回到 AI |
| queue_eta_enabled | 是否对用户展示排队人数 |

`human_schedule_json` 示例：

```json
{
  "weeks": {
    "mon": [["09:00", "12:00"], ["13:30", "18:00"]],
    "tue": [["09:00", "12:00"], ["13:30", "18:00"]],
    "wed": [["09:00", "12:00"], ["13:30", "18:00"]],
    "thu": [["09:00", "12:00"], ["13:30", "18:00"]],
    "fri": [["09:00", "12:00"], ["13:30", "18:00"]],
    "sat": [],
    "sun": []
  },
  "holidays": ["2026-01-01"],
  "holiday_overrides": {}
}
```

#### 5.1.4 消息表扩展 `agent_chat_messages`

| 变更 | 说明 |
|---|---|
| 允许 `role=agent` / `system` | 或新增 `sender_type` |
| `staff_key` NULL | 人工消息作者 |
| `visibility` | `PUBLIC` / `INTERNAL`（内部备注仅坐席可见） |

内部备注：`visibility=INTERNAL`，用户拉取消息时过滤。

#### 5.1.5 旧表 `support_handoffs`

| 策略 | 说明 |
|---|---|
| 迁移 | 历史 NEW 工单可生成 `OFFLINE_PENDING` 会话或保留只读 |
| 入口 | 用户侧下线「提交留言工单」主按钮；文案改为「转人工」 |
| 管理端 | 「转人工工单」页降级为历史归档，或合并进收件箱的「历史留言」筛选 |
| 接口 | `POST /handoff` 逐步改为内部调用「request human + 首条留言」，对外可保留兼容一季 |

### 5.2 可用性判定（服务端统一）

```
humanChannelOpen =
  config.human_enabled
  && withinBusinessHours(now, schedule, tz)
  && count(presence == ONLINE && currentLive < max) > 0   // 可选：无 ONLINE 仍允许 QUEUED

请求转人工时：
  if !human_enabled → 拒绝并提示
  else if !withinBusinessHours → OFFLINE_PENDING + 离线文案
  else if no ONLINE staff → QUEUED 或 OFFLINE_PENDING（配置项 prefer_queue_when_empty）
  else → QUEUED
```

一期建议：营业中即使暂时无人签入也进 `QUEUED`，并提示「客服稍后接入」；非营业进 `OFFLINE_PENDING`。

---

## 6. 接口设计

前缀约定：

- 用户：`/api/v1/support/...`（现有 `SupportController` 扩展）
- 管理：`/api/admin/v1/support/...`（现有 `SupportAdminController` 扩展）

### 6.1 用户侧

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/widget-config` | 扩展返回：`humanEnabled`、`humanAvailable`、`humanStatus`、`nextOpenAt`、`queuePosition`、营业文案 |
| POST | `/chat/stream` | 现有 AI 流式；若会话已非 `AI_ACTIVE` → 4xx「当前为人工接待」 |
| POST | `/live/request` | 转人工：`{ conversationId?, pageUrl, reason? }` → 返回 session 状态 |
| POST | `/live/cancel` | 取消排队 / 离线待处理 |
| GET | `/live/session` | 当前用户进行中的人工会话摘要 |
| GET | `/live/messages` | 分页拉消息（含 agent/system；不含 INTERNAL） |
| POST | `/live/messages` | 用户在 QUEUED/LIVE/OFFLINE_PENDING 发文本 |
| GET | `/live/events` | SSE：状态变更、新消息、坐席接入/结束（见 §7） |

### 6.2 坐席侧（管理端）

| 方法 | 路径 | 说明 |
|---|---|---|
| GET/PUT | `/config` | 扩展人工班次等字段 |
| POST | `/staff/presence` | `{ presence, displayName?, maxConcurrent? }` 签入/签出/忙碌 |
| POST | `/staff/heartbeat` | 刷新 `last_seen_at`；超时自动 OFFLINE |
| GET | `/live/inbox` | 列表：`tab=queued\|mine\|all_live\|closed` + 分页筛选 |
| GET | `/live/sessions/{id}` | 详情：用户资料摘要、状态、消息、AI 上下文 |
| POST | `/live/sessions/{id}/claim` | 抢单 |
| POST | `/live/sessions/{id}/messages` | 坐席回复 PUBLIC |
| POST | `/live/sessions/{id}/notes` | 内部备注 INTERNAL |
| POST | `/live/sessions/{id}/transfer` | `{ toStaffKey? }` 空则退回 QUEUED |
| POST | `/live/sessions/{id}/close` | `{ reopenToAi?, resolution? }` |
| GET | `/live/events` | 坐席 SSE：新排队、自己会话新消息 |

用户资料摘要（只读）：userId、username、nickname、注册时间、最近消费/余额（若权限与现有 admin 能力允许）。

### 6.3 错误与文案（对用户友好）

| 场景 | 建议文案 |
|---|---|
| 未登录转人工 | 请先登录后再联系人工客服 |
| 人工通道关闭 | 人工客服暂未开放，请继续使用 AI 助手或查看帮助 |
| 非工作时间 | 人工客服工作时间为…，下次可服务约 {next_open}。你可先留言，我们上班后会接上这条对话 |
| 抢单失败 | 会话已被其他同事接入 |
| LIVE 时打 AI | 当前由人工客服为你服务 |

---

## 7. 实时通道

### 7.1 选型

- **一期采用 SSE**（项目已有 `SseEmitter` 于 chat / support / agent）。
- 用户与坐席各维护一条轻量 event 流；断线自动重连 + `Last-Event-Id` 或重拉消息补洞。
- 不在一期引入 WebSocket 集群粘滞；若单机 SSE 连接数成为瓶颈再评估。

### 7.2 事件类型

| event | 载荷要点 |
|---|---|
| `session.updated` | humanStatus、assigneeDisplayName、queuePosition |
| `message.created` | 消息 id、role、content、createdAt |
| `session.claimed` | 坐席展示名 |
| `session.closed` | reopenToAi |
| `inbox.queued` | 仅坐席：新排队提醒 |
| `heartbeat` | 保活 |

### 7.3 降级

SSE 失败时：前端 3–5s 轮询 `/live/messages` + `/live/session`；坐席轮询 inbox。功能可用，体验略降。

---

## 8. 前端改造

### 8.1 用户挂件 `SupportWidget.vue`

| 改动 | 说明 |
|---|---|
| 去掉主路径「留言表单提交工单」 | 改为「转人工」一键请求 |
| 消息气泡 | 支持 agent / system 样式（坐席名、系统灰条） |
| 状态条 | 排队中 / 某某客服服务中 / 下班留言已记录 |
| 输入框 | AI 模式走 stream；人工/排队/离线走 `POST /live/messages` |
| 订阅 | 打开挂件且存在 live session 时连 `/live/events` |
| FAQ 文案 | 更新「如何联系人工客服」等种子与管理端默认可编辑文案 |

`SupportLauncher`：人工有未读坐席消息时角标（复用 unreadCount）。

### 8.2 管理端

| 页面 | 动作 |
|---|---|
| **人工客服（新主入口）** | 收件箱三栏或列表+详情：待接入 / 我的 / 已结束；抢单、回复、备注、转接、结束 |
| 客服机器人配置 | 增加人工开关、班次、离线文案、并发、结束后是否回 AI |
| 客服会话 | 与收件箱合并或改为「只读全部会话（含纯 AI）」 |
| 转人工工单 | 标「历史」或只读归档；菜单可二期隐藏 |

导航建议（`AdminLayout`）：

- 客服机器人  
- 知识库  
- **人工客服** ← 新主入口  
- 客服会话（可选合并）  
- 转人工工单（历史）

坐席工作台 UX：

- 顶栏：签入状态切换 + 心跳  
- 待接入角标 + 提示音（用户可关）  
- 详情顶栏：用户信息条 + 转人工原因 + 页面链接  
- 消息区：AI 历史与人工消息统一时间线；内部备注不同底色且角标「仅内部」

---

## 9. 业务规则细则（一期就要定清）

1. **登录**：人工会话必须登录；与现 AI「平台 Key、不扣用户余额」一致。  
2. **单用户并发**：同一用户同一站点仅 1 条非 CLOSED 人工会话；再次转人工复用该会话。  
3. **排队顺序**：默认 `queued_at ASC`；`queue_priority` 高者优先。  
4. **抢单**：`UPDATE ... WHERE version=? AND human_status='QUEUED'`。  
5. **签出**：若仍有 LIVE，禁止直接 OFFLINE，或强制先结束/退回队列（产品选「强制退回 QUEUED」更安全）。  
6. **心跳超时**：`last_seen_at` 超过 N 分钟（如 2 分钟）视为 OFFLINE，其 LIVE 会话退回 QUEUED 并系统提示「客服暂时离开，正在为你重新排队」。  
7. **用户长时间无消息**：LIVE 超过 T1（如 30 分钟）无用户消息 → 坐席可一键结束；可选自动提醒。  
8. **敏感操作**：退款、改余额等仍走现有管理能力；客服会话内只沟通，不在聊天里直接改账（一期）。  
9. **审计**：claim / close / transfer / 坐席消息写入现有 audit 或 request log。  
10. **多站点**：所有查询带 `site_id`，与现 support 一致。

---

## 10. 与现有模块的衔接

| 现有 | 衔接方式 |
|---|---|
| `SupportChatService` | `human_status != AI_ACTIVE` 时拒绝 AI stream |
| `SupportHandoffService` | 改为委托 `LiveHumanService.request(...)` 或废弃用户入口 |
| `SupportConversationAdminService` | 只读能力并入 live inbox 详情 |
| `SupportBotConfig` | 扩展人工字段；AI `online_mode` 与人工班次**分开** |
| `AgentChatService` / messages | 扩展 role 与 visibility |
| AdminGuard | 一期继续 X-Admin-Key；文档注明二期可拆「客服角色」 |

---

## 11. 分批实现计划（一期功能全做完，多次交付）

> 每一批结束都应：**可演示、可上线、不破坏上一批**。  
> 「一期做全」= Batch 1–5 全部做完才算一期结束；不是把下面某批当成二期砍掉。

### Batch A — 骨架与配置（约基础）✅

**交付**

- DB：`support_live_sessions`、`support_staff_presence`、config 人工字段、消息 role/visibility 扩展  
- 营业时间解析（复用/对齐现 schedule 工具）  
- Admin：配置页可编辑人工班次与文案  
- 单元测试：班次判定、状态枚举

**验收**：配置可保存；`withinBusinessHours` 单测通过。（已落地）

### Batch B — 转人工状态机（无实时也可）✅

**交付**

- `POST /live/request|cancel`、session 查询  
- AI 在非 AI_ACTIVE 时拒答  
- 挂件：转人工按钮 → 状态条；去掉工单表单主路径  
- 系统消息写入  
- 旧 handoff 兼容或只读

**验收**：营业中转人工 → QUEUED；非营业 → OFFLINE_PENDING；可取消回 AI。（已落地）

### Batch C — 坐席收件箱与回复（轮询可先）✅

**交付**

- presence 签入/签出/心跳  
- inbox 列表 + claim + 发消息 + close  
- 管理端「人工客服」页（先轮询 3s）  
- 用户 `POST /live/messages` + 拉消息  
- 挂件展示坐席气泡

**验收**：两端可完整互聊并结束会话；双人抢单仅一人成功。（已落地）

### Batch D — 实时与体验打磨 ✅

**交付**

- 用户/坐席 SSE events  
- 排队人数、接入/结束系统提示  
- 提示音、未读角标  
- 心跳超时回收会话  
- 暖移交信息条（用户资料、pageUrl、原因）

**验收**：无需手动刷新即可看到对方消息；坐席掉线会话回队。（已落地；SSE 失败时自动降级轮询）

### Batch E — 转接、备注、迁移与文案收尾 ✅

**交付**

- transfer、内部备注  
- 结束后回 AI 开关生效  
- FAQ/知识库文案更新  
- handoff 历史迁移/归档页  
- 接口文档（Knife4j）与本方案验收清单勾选  
- 基础集成测试：request → claim → message → close

**验收**：一期 §12 清单主路径已覆盖；工单改为历史归档入口。单元测试覆盖核心状态机；完整 HTTP 集成测试可按环境补齐。

---

## 12. 一期验收清单

- [x] 用户可在挂件与 AI 对话，并一键转人工（无工单表单）  
- [x] 营业时间外转人工进入同会话留言，并展示下次可服务时间  
- [x] 营业时间内进入排队；坐席签入后可抢单  
- [x] 抢单后双方实时（或准实时）互聊，消息留在同一会话  
- [x] AI 在排队/人工中不会抢答  
- [x] 坐席可结束会话；按配置回到 AI 或保持关闭  
- [x] 坐席可转接、写内部备注（用户不可见）  
- [x] 坐席心跳超时，会话安全回队并通知用户  
- [x] 双坐席同时抢单不会重复分配  
- [x] 同一用户不会并行多条人工会话  
- [x] 管理端可配置班次、文案、并发、是否启用人工  
- [x] 历史 handoff 可查，用户侧不再引导「提交工单」  
- [x] 客服对话仍不扣终端用户余额  

---

## 13. 二期候选（不做进本一期）

- 技能组 / 自动分配 / 负载均衡  
- SLA 超时升级、满意度评价  
- 企业微信 / 飞书机器人提醒（可只做通知，回复仍回本站）  
- 客服 RBAC 角色（与全站 Admin Key 分离）  
- WebSocket 集群、移动端专属 SDK  
- 聊天内快捷退款/补额操作  
- 多渠道（邮件、Telegram、独立联系页）

---

## 14. 风险与对策

| 风险 | 对策 |
|---|---|
| SSE 连接占线程/内存 | 短超时 + 心跳；超限降级轮询；监控连接数 |
| 坐席忘记签出占会话 | 心跳超时自动 OFFLINE + 会话回队 |
| 与 AI stream 并发写消息 | 状态门禁；DB 层 conversation 写串行 |
| 旧工单用户习惯 | 文案引导 + 一季兼容 API |
| Admin Key 共用权限过大 | 文档标明；二期拆角色；审计全开 |
| 消息 role 兼容旧客户端 | 未知 role 降级展示为系统/助手 |

---

## 15. 文档与代码落点（实现时对照）

| 区域 | 路径 |
|---|---|
| 后端领域 | `modules/support`（新增 Live* Service） |
| 管理 API | `modules/admin/support/SupportAdminController` |
| 用户 API | `modules/support/SupportController` |
| 迁移 | `db/migration/Vxxx__support_live_human.sql` |
| 用户挂件 | `web-app/src/components/support/SupportWidget.vue` |
| 管理端 | `web-app/src/views/admin/` 新增 Live 收件箱；改 `AdminLayout` 菜单 |
| API 封装 | `web-app/src/api/support.ts`、`supportAdmin.ts` |

---

## 16. 总结

一期交付的是 **自研「同会话人工客服」**：AI 与真人在一条时间线接力，管理端一收件箱接待，班次与签入决定是否即时接入，离线留言仍留在会话内。  
工程上按 **Batch A → E** 连续交付，每批可验证；**A–E 全部完成** 即为一期「做全」，其后能力进二期清单。
