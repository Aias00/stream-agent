# 持久工作项、输入归属与人工待办

这是持续 Agent 路线 P1 的后端显式协调实现。WorkItem 保存业务目标和续办状态，Input 保存持久输入及唯一当前归属，Attempt 关联既有 Task/Run，Report 表达执行后的业务判断，Attention 保存待回答的问题。任务完成不代表目标完成，也不会自动获得执行外部动作的权限。

默认关闭：同时设置 `AGENT_API_ENABLED=true`、`AGENT_API_WORK_ITEMS_ENABLED=true` 才注册业务和管理接口。先备份数据库，再统一升级相关角色，Flyway V63 新建七类表；不修改既有任务数据。现有 API Key 不会自动获得新增 scope，应用和凭证都需明确授权。该能力目前只派发 v1 任务；V67 已支持持久预约扫描，到期仅追加输入，不自动派发模型任务。v2/v3、自动来源订阅、自动执行调度、工作项专用事件流属于后续阶段。

## 边界与通信

采用 HTTPS JSON，身份认证、可信代理、`X-Agent-Tenant` / `X-Agent-Subject` 及限流沿用应用 API。身份头的确切名称以[主协议](api/openapi.json)为准。业务后端持有 API Key，不应交给浏览器；管理员只读面板使用现有管理会话 Cookie。全部响应 `Cache-Control: no-store`。

应用、业务租户、业务用户精确匹配，区分大小写，不允许跨作用域路由。跨界资源隐藏为 404。新建工作项检查业务身份必填和启用策略；派发时再次检查任务、能力、模型、工具、上下文资源、队列及并发配额。停用身份后，已有工作的查询与整理仍可进行，不能借工作项绕过执行准入。

## 接口与权限

所有成功请求返回 HTTP 200 JSON。[OpenAPI](api/work-items-openapi.json)提供请求字段。下面路径均以 `/api/v1/work-items` 为前缀。

| 方法与路径 | 权限 | 请求正文 |
|---|---|---|
| POST / | work:write | goal、可选 deadline_seconds |
| GET / | work:read | cursor、limit 查询参数 |
| GET /{id} | work:read | 无 |
| POST /{id}/inputs | work:write | expected_revision、text |
| GET /{id}/inputs/{input} | work:read | 无 |
| POST /{id}/inputs/{input}/execute | work:execute，以及 tasks:create | expected_revision、task（原 v1 请求） |
| POST /{id}/inputs/{input}/disposition | work:write | expected_revision、action、reason；ROUTE 另需 target_work_id、target_revision |
| POST /{id}/reports | work:report | expected_revision、attempt_id、kind、summary |
| POST /{id}/attention/{attention}/answer | work:write | expected_revision、text |
| POST /{id}/transitions | work:write；STOP 另需 tasks:cancel | expected_revision、action、reason |

除 execute 以输入 ID 作为固定执行身份外，所有 POST 要求 `Idempotency-Key`，格式 `[a-zA-Z0-9_.:-]{1,128}`。业务调用方应同时持有 tasks:read，以查询既有任务状态、结果与 SSE/WebSocket 流；工作项查询本身不转发模型流。

创建相同幂等键和目标/期限返回同一工作项的当前投影。输入按原始工作项和事件键去重；转交后重投原始事件只返回原输入与当前归属，不再生成新输入。处置、报告、回答、状态转换保存命令回执；完全相同请求即使 revision 已变化也返回原回执，改变正文返回 409。执行使用私有命名空间，不能通过公开任务幂等键预占。幂等性不绕过已撤销凭证的检查。

## 状态与一致性

| 对象 | 状态或行为 |
|---|---|
| WorkItem | OPEN → END → ENDED；ENDED → RESUME → OPEN；OPEN → STOP → STOPPED，STOPPED 不可恢复；OPEN → ARCHIVE → ENDED，保留恢复入口 |
| OPEN 阶段投影 | WAITING_INPUT（有待办）、WORKING（有活动任务）、ROUTING（有退回输入）、WAITING_EVENT（等待预约）、BLOCKED（续办受阻）、IDLE；到期显示 EXPIRED |
| Input | PENDING → DISPATCHED → PROCESSED；PENDING → RETURNED → ROUTE 后在目标变为 PENDING；PENDING/RETURNED 可 IGNORE |
| Report | PROGRESS 仅用于活动执行；WAITING_INPUT、READY、BLOCKED、FAILED、DROPPED 为最终报告；READY 要求 Run 已 COMPLETED |
| Attention | WAITING_INPUT 最终报告创建 OPEN 待办；回答创建一条新 PENDING 输入并标记 RESOLVED；STOP 标记 CANCELLED |

数据库应用门禁与工作项行锁串行化变更，revision 从 1 递增。新命令必须携带当前 revision；路由同时校验源和目标 revision。工作项、输入派发、Task 创建与 Attempt 关联在同一事务，失败不留下半条任务。一个输入只能绑定一次执行，同一工作项同时最多一个活动执行；完成后必须先提交最终报告才能派发下一条输入。最终报告不可换键覆盖，历史 Attempt 不能提交新报告。

GET 输入只是读取，不写“模型已读”确认；DISPATCHED 表示任务已绑定，PROCESSED 表示可信后端已提交最终报告，均不能据此推断最终用户已消费结果。结果流的可选业务 ACK 仍使用既有 Task 消费协议。

输入归属转交必须先 RETURN，再显式 ROUTE；不自动猜测目标。原始来源不变，当前归属改变，原拥有者不再读取正文。转交/忽略/退回及 END/RESUME/STOP/ARCHIVE 原因持久记录在 history。每条输入最多转交 8 次。

END 要求没有活动执行、未处理输入和未回答待办；不会因为模型说“完成”而自动结束。RESUME 不延长原期限。STOP 使用既有任务取消机制取消活动任务、忽略未派发输入并取消待办；过期后仍可 STOP 释放资源。取消依赖原 Worker 的持久取消与租约机制，不保证正在进行的外部副作用可撤销。

## 接入闭环示例

1. 后端用稳定业务意图 ID 作为创建幂等键，提交 `{"goal":"持续整理本周菜单","deadline_seconds":86400}`，保存返回的工作项 ID。
2. 用户补充偏好时，提交 inputs，正文带当前 `expected_revision`，幂等键使用业务事件 ID。冲突时重新 GET 当前工作项；不要给同一事件换键重试。
3. 后端读取当前拥有的 input，决定采纳、退回或忽略。采纳后，组装原 v1 capability 请求，通过 execute 派发。返回 `attempt_id` 和 `task.id`；任务流与结果仍从原 Task 接口读取。
4. Run 完成后，后端校验结果，再提交最终报告。需要澄清就使用 WAITING_INPUT，界面展示持久 attention；用户回答后提交 answer，得到下一条输入，再决定执行。
5. 验收后端确认目标完成时提交 END。后续在原期限内可 RESUME；不再需要的工作使用 STOP。不要把模型输出中的“已完成”直接转换为 END。

```mermaid
sequenceDiagram
    participant B as 可信业务后端
    participant W as WorkItems / DB
    participant T as Task / Worker
    participant U as 业务用户
    B->>W: create + append（幂等与 revision）
    B->>W: execute（显式 task 请求）
    W->>T: 同事务创建 Task 与 Attempt
    T-->>B: 既有 SSE / WebSocket / result
    B->>W: WAITING_INPUT 最终报告
    W-->>B: 持久 Attention
    B->>U: 展示问题
    U->>B: 回答
    B->>W: answer → 新 PENDING 输入
    B->>W: 再次显式 execute
    T-->>B: 新执行结果
    B->>W: READY 报告 → END
```

## 执行与人工信任边界

目标及输入正文不会隐式拼入模型 prompt。可信业务后端读取输入，明确组装 `task.input`、能力版本和上下文资源，再显式 execute。读取、追加、回答、路由、报告和管理查询均不启动模型。回答不是立即恢复同一 Run，而是产生新输入，后端决定是否创建下一次执行。

Report 来自持有 work:report 的可信业务后端，并校验真实 Run 状态；不是模型自行证明结果可靠，也不是独立审批人的签名。Attention 的回答权限同样属于业务应用，应用应自行验证终端用户与业务资源权限。版本绑定审批、工具副作用授权和外部回执属于 P2，不应拿 READY 或 END 代替它们。

期限默认 86400 秒，可选 60～2592000 秒，使用数据库时间；新任务截止时间取原任务预算与工作项剩余期限中的较小值。到期阻止新输入、派发、报告、回答及续办，已有记录仍可查询、已有任务依靠原执行超时机制收敛，不新增工作项专属到期扫描器。

## 容量与管理

执行准入默认限制：每应用 1024 个、每租户/用户作用域 128 个有待处理输入或活跃 Run 的工作项。空闲跟踪、等待补充资料和技术阻塞本身不占用执行名额；新输入、回答、重试和预约触发在进入队列时检查容量。存储配额独立计算，默认每应用 8192 个、每作用域 1024 个留存工作项，包含已结束记录。限制分别通过 `AGENT_API_WORK_MAX_OPEN` / `MAX_SCOPE_OPEN` 与 `MAX_RETAINED` / `MAX_SCOPE_RETAINED` 配置。

每工作项最多 256 条输入（当前或原始归属均计数）、32 次执行、256 条报告、2048 条命令。goal/summary 最多 2000、正文 4000、原因 1000 个 UTF-16 代码单元；请求体最多 32768 字节，拒绝非法 UTF-8、未知字段及重复 JSON 字段。历史记录暂不自动删除；执行配额与存储配额不能混为一谈。

管理后台“应用接入 → 持续工作与人工待办”按需加载，提供列表分页、作用域、执行尝试、输入归属、报告和待办的只读视图；浏览器没有业务 API Key，也没有自动执行权限。管理接口为 `/api/admin/console/integrations/clients/{clientId}/work-items` 及 `/{id}`，沿用现有管理员认证。

总体阶段与后续边界见[持续 Agent 路线](continuous-agent-roadmap.md)。

## 持久预约复查

统一升级至 V67 后，可在工作项下安排后续核实，权限仍为 `work:write`：

```http
POST /api/v1/work-items/{id}/wakeups
Idempotency-Key: schedule-check-1
```

```json
{
  "expected_revision": 4,
  "key": "check-ci",
  "source_input_id": "本工作项已有的输入 UUID",
  "due_at": 1794000000000,
  "about": "重新检查外部条件，以当前事实决定是否继续"
}
```

`due_at` 为 UTC Unix 毫秒，必须晚于当前数据库时间且严格早于工作项总期限。key 为 1–64 个 ASCII 字母、数字或 `_.:-`，区分大小写；同一 key 的新预约替换旧预约，历史版本保留。最多 128 个预约版本。接口使用原有精确应用/租户/主体归属、revision CAS 和幂等回执，重复命令不重复预约。

到期后生成新的 PENDING 输入，不自动创建 Task。输入包含 `lineage_root / parent_input_id / lineage_depth`，复查说明属于资料，不是新的权限。自动唤醒与转交累加深度，人工回答保留深度，超过 8 层返回 `WORK_LINEAGE_LIMITED` 或将预约标为 BLOCKED；旧输入的已有 route_count 在迁移时保留到 lineage_depth。业务后端看到新输入后，再通过原 execute 接口选择能力并派发。

取消：`POST /{id}/wakeups/{key}/cancel`，携带幂等键以及 `{"expected_revision":5,"reason":"条件已经解决"}`。已触发的预约不能靠取消撤销已生成的输入，应按原输入处置协议处理。STOP 取消尚未触发的预约，END 在仍有预约时返回 WORK_UNFINISHED；退回/忽略/转交源输入也会取消对应预约。替换、取消、扫描与 STOP 在相同数据库锁顺序下串行化。

GET 工作项新增 `wakeups` 元数据；没有其他待处理输入时，等待预约显示 WAITING_EVENT，达到续办限制显示 BLOCKED。应用/身份暂时停用会保存原因、延后复查；到期唤醒不绕过后来派发时的撤权和准入检查。等待期间不占模型执行槽，也不持续生成 token。Worker 扫描默认 1000ms，通过 `AGENT_API_WORK_WAKEUP_SCAN_MS` 配置。

结果修复与验证边界见 [Agent Autoloop 参考改造](agent-autoloop-adoption.md)。

## 技术恢复与业务等待分离

`POST /{id}/recovery` 记录受信业务后端的恢复状态：`RECOVERING / BLOCKED / RESOLVED`、有限错误分类、下次重试时间（毫秒）、尝试次数。要求 `work:write`、幂等键和 `expected_revision`。恢复状态持久保存并进入 WorkItem 视图；它不调用模型、不授予工具权限、不创建或回答人工 attention。真实人工待办优先展示；工作停止、到期和活动 Run 状态仍以原状态机为准。未解决的技术恢复阻止 END；STOP 取消执行并清除恢复状态。

`POST /{id}/inputs/{input}/retry` 为最后一次失败 Task 创建一个带 lineage 的后继输入，保留旧 Task 和执行历史；请求仅含 `expected_revision`，要求 `work:write` 和幂等键，后续 `/execute` 仍单独校验 `work:execute`、Task 权限、发布版本、配额及截止时间。只允许失败终态，拒绝活动执行、已有后继输入、真实人工待办、已完成写操作或结果未知的工具操作，避免重放外部副作用。创建恢复输入本身不会调用模型。技术恢复计划由接入方的持久调度推进，中台不会因收到 recovery 元数据自动执行。

参考 OpenSuperAgent 的 Task/Run 分层、持久 Inbox 和恢复输入；保留本工程多租户、CAS、lineage、租约、fencing 以及显式授权边界，不引入它的单实例锁或任意 shell 执行。

V69 调整：报告和人工待办的问题字段使用 LONGTEXT。`POST /{id}/reports` 的完整请求体技术上限为 512 KiB（包含 JSON 转义和信封），summary 最多 65536 UTF-16 单元；这是传输/存储边界，不是回答篇幅策略。其他工作项接口的 32 KiB 请求体及原字段校验不变。完整澄清问题持久保存并进入 attention，不进行静默裁剪。

### 归档与来源关闭

`ARCHIVE` 转换需要 `work:write` 和 `tasks:cancel`，使用 revision 与 Idempotency-Key。它取消未完成输入、预约、待办与活跃执行，解除技术恢复状态，将工作项标为 ENDED，保留报告和尝试历史。归档不撤销已经发生的外部业务操作。来源真实重开后，可在原期限内 RESUME；不会自动延长期限。

GitHub 来源状态由业务适配器核验，中台不认识 PR 或 Issue。适配器的 `sources:sync` 为独立中台预约任务，每 15 分钟核验至多四条最久未检查的来源，同一来源至少间隔一小时。未合并关闭的 PR 与关闭 Issue 自动归档；合并 PR 继续使用原有回执对账及清理链路。查询失败不视作关闭，未知交付回执阻止清理，真实重开来源保留恢复路径。

### 2026-11-10 存量事项处理记录

本轮核实的 128 条开放事项中，21 条 GitHub 来源已经关闭、2 条为演示数据，均通过带幂等键的 ARCHIVE 命令归档，保留全部历史。另有 12 条等待输入事项完成当前 GitHub 快照补采，并以明确标注的自动证据补充解除原问题，创建独立复核输入；这不是人工确认或业务事实补造，复核仍可提出真正缺失的问题。7 条技术阻塞创建新的复核事件，旧失败、恢复次数和交付身份均保留，只有新复核成功才解除技术恢复状态。

部署后即时观测：105 条 OPEN，其中 98 条 IDLE、7 条 BLOCKED；IDLE 不等于执行已成功，其中包含待调度输入。19 条复核请求已进入业务队列，尚未计为完成。新的来源关闭核验属于中台持久调度下的独立业务任务，不插入每次审阅的关键路径。
