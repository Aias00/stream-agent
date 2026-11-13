# 账号侧能力缺口起草与人工审核（草案）

状态：G0（需求记录与按钮）已实现，默认关闭；G1–G3 未实现。自动起草、审核发布和模型 `reason` 仍是目标方案。

范围：只做账号侧，即登录 stream-agent 网页的账号在聊天主输入框或"我的任务"中发起的请求。业务方（应用 API Key 调用、应用任务路由 `NO_MATCH`）不在本方案范围内，相关路由行为不变。

## 1. 目标与原则

账号侧自动分派找不到合适的 Agent 时，平台记录这一需求，并用 AI 配置助手生成新 Agent 的配置草稿，交给管理员审核。审核通过后才保存、启用、授权。

原则：
- 发现需求和起草是自动或一键触发的，授权是人工的。模型输出不能注册工具、扩大允许列表或授权副作用，这条现有规则不变。
- 草稿只能从已登记、可用、MODEL 执行、READ 效果的工具中选择；写工具、外部交付工具和 Sandbox 不进入草稿。
- 不改变现有分派结果：追问仍是追问，只是附带一个"起草 Agent"的选项。
- 不新增执行路径：通过审核的 Agent 走现有原生会话与 Worker。

## 2. 现状

| 组件 | 现有行为 | 依据 |
|---|---|---|
| 账号侧自动分派 `RouterAdvisor` | 候选是当前账号可访问的已启用 Agent（`allowsAgent` 过滤，最多 64 个）和最近任务；规则优先，然后可选的模型分类；模型动作只有 `NEW_TASK`、`CONTINUE_TASK`、`STOP_TASK`、`CLARIFY` | `domain/routing/RouterAdvisor.java`、`docs/task-router.md` |
| 追问的来源 | 三种情况都返回 `CLARIFY`：没有任何可用 Agent（来源 `NONE`）；规则冲突或目标不可用（来源 `RULE`）；模型低置信度、意图不明确、目标无效或故障 | 同上 |
| AI 配置助手 `AgentAssistant` | 按自然语言需求生成未保存、不可执行的 Agent 表单草稿；只从部署允许的工具中选；受部署上限约束；需要 `agent.admin.ai-enabled=true` 和真实模型；同时最多 2 个请求 | `gateway/admin/AgentAssistant.java` |
| 通用角色预设 | 生成草稿时只选可用、MODEL 执行、READ 效果的工具 | `docs/agent-role-presets.md` |

缺口：
- 模型分类没有"候选里没有合适的 Agent"这一结果；它和"意图不明确"都落在 `CLARIFY`，无法区分。
- 追问与 AI 配置助手之间没有连接。
- `AgentAssistant` 按 `ToolSettings.allowed()` 选工具，没有按 READ 效果过滤。

## 3. 触发方式

G0 已接入下述两个入口的按钮，点击只创建需求记录并显示“已记录，等待管理员配置”；不会自动起草。功能通过 `agent.capability-gaps.enabled` 开启。

后续目标有两种触发，首版以第一种为主：

1. **用户一键触发（主路径）。** 分派返回追问时，对话中除了原有的追问文字，再提供"为这个需求起草 Agent"按钮；"我的任务"匹配失败时同样提供。用户点击即创建需求记录并进入起草。这样不依赖模型判断"没有合适的 Agent"是否准确。
2. **模型判断（辅助路径）。** 模型分类输出增加一个原因字段 `reason`：`AMBIGUOUS`（意图不明确）或 `NO_SUITABLE_AGENT`（候选中没有能完成该任务的 Agent）。只有 `NO_SUITABLE_AGENT` 且置信度达到阈值时，追问文字提示"当前没有适合的 Agent"，按钮默认高亮；仍需用户点击，不自动起草。来源为 `NONE`（没有任何可用 Agent）时同样提示。

`reason` 是新增的结构化输出字段，按现有严格解析规则校验；缺失或非法时按 `AMBIGUOUS` 处理，不影响原有动作。

## 4. 流程

```mermaid
flowchart TD
    A[账号侧分派返回追问] --> B[对话显示追问 + 起草按钮]
    B -->|用户点击| C[创建需求记录: 账号、需求原文、来源]
    C --> D{同账号近期已有相同需求?}
    D -->|是| E[关联到已有记录, 不重复起草]
    D -->|否| F{起草配额可用?}
    F -->|否| G[PENDING_QUOTA]
    F -->|是| H[异步调用 AI 配置助手起草]
    H --> I[Agent 草稿进入待审核列表]
    I --> J{管理员审核}
    J -->|驳回| K[REJECTED, 对话中提示]
    J -->|修改后通过| L[现有保存 / 启用 / 账号可用性授权]
    L --> M[对话中提示: 可用新 Agent 重新提交]
```

起草在请求事务外异步执行，不延长分派耗时。

## 5. 需求记录

G0 已通过 `V101__capability_gaps.sql` 新增 `agent_capability_gap`，只包含需求记录字段；另有 `agent_capability_gap_gate` 按账号串行化创建事务。G1/G2 的草稿与审核字段尚未添加。

| 字段 | 说明 |
|---|---|
| `gap_id` | 需求 ID |
| `account_hash` | 发起账号（与现有 Router 台账一致，使用账号哈希） |
| `session_id` | 发起时的对话，可为空；用于回到原对话提示 |
| `source` | G0：`NONE` / `RULE` / `DEFAULT` / `MODEL` / `GOAL_STATE`；与账号 RouterAdvisor 的追问来源一致（`MODEL*` 归一为 `MODEL`） |
| `request_hash` | 需求原文哈希，用于去重 |
| `requirement_text` | 需求原文，最多 4000 字符（与 `AgentAssistant` 上限一致） |
| `status` | G0 仅 `OPEN` / `EXPIRED`；后续阶段：`PENDING_QUOTA`、`DRAFTING`、`DRAFTED`、`DRAFT_FAILED`、`APPROVED`、`REJECTED`、`EXPIRED` |
| `draft` | Agent 表单草稿 JSON |
| `draft_call_id` | 起草模型调用台账 ID，用量独立记账 |
| `reviewed_by`、`reviewed_at`、`review_note` | 审核记录 |
| `agent_ref` | 通过后保存的 Agent ID 与 revision |
| `created_at`、`updated_at`、`expires_at` | 未处理记录按保留期过期，`requirement_text` 随之清除 |
| `revision` | 状态迁移 CAS |

## 6. 草稿生成

复用 `AgentAssistant` 的模型调用、JSON 严格解析与部署上限校验，新增内部起草入口：
- 工具候选：只取可用、MODEL 执行、READ 效果的工具，规则与通用角色预设相同。
- 基线：按需求选一个通用角色预设作为初始配置（`creation=true`），再由助手填充指令、名称、工具与预算。
- 引擎：默认 `native@1`；pi 引擎上线后可以作为建议字段出现，由管理员决定。
- 输入只包含需求原文、基线配置、可用工具名与部署上限；不包含对话历史、工具结果、凭据。
- 需求原文按不可信数据处理，沿用 `AgentAssistant` 的提示约束；草稿的系统提示词在审核界面完整展示。
- 草稿不保存为 Agent，不启用，不授权。
- 起草失败记 `DRAFT_FAILED`，后台可手动重试或手动补充描述后重试。

## 7. 审核与发布

后台新增"能力需求"列表：
- 显示发起账号、需求原文、来源、草稿全文、建议工具及其效果、建议预算。
- 操作：驳回（可填原因）；在现有 Agent 编辑器中修改；通过。
- 通过：用现有 Agent 保存流程创建 Agent（服务端校验照常），按现有用户与组织权限设置发起账号的可用性。资源授权（ACL）不自动生成，如需要由管理员在 ACL 页面单独配置。任何一步失败停在该步，记录保持 `DRAFTED` 并显示失败原因。
- 通知：只在后台显示待处理数，不发告警通知，不发邮件。

## 8. 原请求的后续处理

- 审核通过后，在发起时的对话里显示提示："已为该需求配置 Agent（名称）"，并提供"用新 Agent 重新提交"按钮。按钮走现有新建会话命令，绑定新 Agent，把原需求原文作为第一条输入；用户可编辑后再发送。
- 驳回时在原对话提示驳回原因。
- 不自动重新执行。

## 9. 隐私、安全与保留

- 需求原文来自账号本人，保存需在配置中开启（默认关闭整个功能）。
- G0 保留期可配置，默认 7 天；到期的 `OPEN` 每小时清理一次，每批最多 1000 条，清空原文并置为 `EXPIRED`；读取接口在清理前也隐藏已到期原文。关闭功能后清理仍继续。后续阶段：过期、驳回或通过后清除 `requirement_text`，只保留哈希与审核记录。
- 只有管理员和发起账号本人能看到需求原文；其他账号不可见。
- 起草不扩大任何现有权限；通过审核前，草稿对分派和执行不可见。

## 10. 限流与去重

- G0 去重：同账号、需求去首尾空白后相同 `request_hash`、未过期的 `OPEN` 记录复用原 `gap_id`，`occurrences` 加一；不延长保留期。账号门闩保证并发去重与配额检查在同一事务内完成。每账号默认最多 50 条未过期 `OPEN`，超限返回 429；重复需求仍可累计。相近需求聚类不在首版范围。
- 起草配额：每账号每小时、全局每小时分别限制；超出时 `PENDING_QUOTA`，恢复后按时间顺序起草。
- 起草并发沿用 `AgentAssistant` 的并发上限；模型调用设超时。
- 起草模型用量单独记账，不计入任何 Run。

## 11. 与其他方案的关系

- 通用 Agent：若已配置一个职责宽泛的通用 Agent 作为候选，大部分请求会分派给它，追问与起草只在通用 Agent 也不合适时出现。两者可以同时存在。
- pi 接入：本方案不依赖 pi。pi 上线、并补齐"平台工具代理给 pi"和"Skill 下发给 pi"后，草稿可以建议 pi 引擎。

## 12. 分阶段计划与验收

| 阶段 | 内容 | 验收 |
|---|---|---|
| G0 | 已实现：需求表与迁移；两处追问起草按钮；记录与去重；过期清理；账号及管理只读列表与待处理数。配置：`agent.capability-gaps.enabled=false`、`agent.capability-gaps.retention-ms=604800000`、`agent.capability-gaps.max-open-per-account=50`、`agent.capability-gaps.cleanup-delay-ms=3600000` | 关闭时分派行为与耗时完全不变；H2 与 MySQL 迁移通过；其他账号看不到需求原文 |
| G1 | 自动起草（READ 工具过滤、预设基线）；配额与并发；起草用量记账 | 草稿不含非 READ 工具；超配额进入 `PENDING_QUOTA`；起草失败不影响分派；提示注入样例不能让草稿出现未授权工具 |
| G2 | 审核界面与通过流程；原对话提示与重新提交按钮；后台待处理数已在 G0 提供 | 每一步失败可见且不留下部分保存；审计完整；重新提交走新会话，不改旧会话 |
| G3 | 模型分类增加 `reason`，`NO_SUITABLE_AGENT` 提示 | `reason` 缺失或非法时行为与现在一致；原有四种动作的解析与执行不变 |

## 13. 已确认的决定

- 通知：只在后台显示待处理数。
- 发起账号：不限制角色，任何可使用账号侧分派的账号都能发起；审核由管理员进行。当前部署只有一个账号。
- 需求原文保留期：默认 7 天，可配置。

G0 配置环境变量依次为 `AGENT_CAPABILITY_GAPS_ENABLED`、`AGENT_CAPABILITY_GAPS_RETENTION_MS`、`AGENT_CAPABILITY_GAPS_MAX_OPEN_PER_ACCOUNT`、`AGENT_CAPABILITY_GAPS_CLEANUP_DELAY_MS`。保留期范围为 1 毫秒至 365 天，账号上限为 1–10000，清理间隔为 1 毫秒至 7 天；非法配置在启动加载时失败。

账号接口：`POST /api/account/tasks/gaps` 创建记录，`GET /api/account/tasks/gaps?cursor&limit` 读取本人记录。管理员接口：`GET /api/admin/console/capability-gaps` 和 `GET /api/admin/console/capability-gaps/summary`，只读且需要管理登录。列表使用 `items` / `nextCursor`，每页 1–100 条。功能关闭时接口返回 404，身份无效返回 401，参数非法返回 400，账号配额超限返回 429；管理接口先验证管理员身份。原文只对本人和管理员可见，不写入日志或 span 属性。
