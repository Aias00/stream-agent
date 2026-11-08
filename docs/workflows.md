# 有界多 Agent 工作流 API

工作流使用一张预先确定的能力依赖图，持久派发子任务并汇总指定节点的结果。每个子任务仍由一个 Agent 执行，复用已有 Run、Worker、权限、预算、Schema 校验和恢复机制。不同节点可绑定不同 Agent；模型不能在执行中增加节点或扩大工具权限。

本接口默认关闭，源码实现、测试验收和运行环境启用分别记录。机器可读契约见[工作流 OpenAPI 3.1](api/workflows-openapi.json)，单任务接口继续见[v1](application-api.md)与[v2](agent-tasks.md)。该原始固定图接口保持兼容，不提供动态图，也不接受 `when`、`skippedResult` 或 `subflow` 新字段。条件和发布时静态展开子流程只用于 [v3 工作流定义](executions.md#条件与子流程)，不改变本页 v2 请求及其 OpenAPI。面向统一发布与调用的 [v3 三模式 API](executions.md)另行支持单 Agent、预配置工作流版本（含有界条件与静态子流程）和有界动态协作；Food 旧接入无需自动迁移。图形流程编辑、人工等待、外部业务写工具与定时执行仍未开放。固定策略 Sandbox 可作为已发布 v2 基础能力用于节点，需满足[沙箱部署与授权](agent-tasks.md#发布-sandbox-能力)，图本身不能指定或扩大容器权限。

本轮没有重启或修改运行实例的开关；部署与启用需要按下述升级步骤单独执行。

## 启用与身份

```dotenv
AGENT_AUTH_ENABLED=true
AGENT_API_ENABLED=true
AGENT_API_WORKFLOWS_ENABLED=true
# 仅当图中引用 v2 只读工具或 Sandbox 能力时需要：
AGENT_API_AGENT_TASKS_ENABLED=true
```

`AGENT_API_WORKFLOWS_ENABLED` 默认 `false`。只有无工具 v1 能力的工作流不需要打开 v2 工具任务开关；工作流位于 `/api/v2/workflows` 不代表其子节点一律采用 v2。Gateway、Runtime、Worker 使用兼容构建与一致开关，先迁移数据库、升级所有参与角色，再开启受理。根目录 Compose、分角色 Compose 和 Kubernetes ConfigMap 已透传该开关；现有 `/api/v2` Gateway API 路由覆盖新入口，无需新增公开管理路径。

V43 新增工作流、节点和取消回执表，保留原有单任务及消费者记录。关闭工作流开关停用本原始父入口；协调器在工作流或 v3 统一执行任一开关启用时仍工作，不等于取消已经创建的子任务；停用前应按业务要求显式取消或等待收敛，重新启用后从持久图继续扫描。

每次请求使用一个应用 `X-API-Key`，不能同时发送 `Authorization`。沿用 HTTPS 要求，仅显式开启的 loopback 开发 HTTP 例外。创建、查询、取消分别需要 `tasks:create`、`tasks:read`、`tasks:cancel`；应用必须获授每个节点的精确能力版本。Key 不代表最终用户或业务资源 ACL。

首次创建冻结整个图、所有能力及权限上限。Key 的过期、撤销或轮换不会撤回已经接受的工作；后续 HTTP 查询/控制仍需当前有效且有权限的 Key。应用停用、能力授权撤销等执行权限变化会阻止新的子任务派发，并取消其余未完成子任务；增加授权不会扩大已冻结的图。不要使用撤销单个 Key 代替取消工作流。

## 接口

| 方法与路径 | 权限 | 行为 |
|---|---|---|
| `POST /api/v2/workflows` | `tasks:create` | 必须提供 `Idempotency-Key`；返回 `202`、`Location` 和工作流快照 |
| `GET /api/v2/workflows/{id}` | `tasks:read` | 读取持久父状态、revision、节点状态和子任务链接 |
| `GET /api/v2/workflows/{id}/result` | `tasks:read` | 成功后返回指定结果节点的校验结果；未完成或失败不返回成功结果 |
| `POST /api/v2/workflows/{id}/cancel` | `tasks:cancel` | 必须提供 `Idempotency-Key` 与 `expected_revision`；返回持久命令回执 |

创建与取消正文必须是 JSON 对象，UTF-8 最多 65,536 字节、嵌套深度最多 24；重复属性、尾随 JSON、未知字段均拒绝。幂等键格式与单任务一致：`[a-zA-Z0-9_.:-]{1,128}`。同应用、同键、同请求返回原工作流，不重复创建节点；同键不同请求返回 `409 IDEMPOTENCY_CONFLICT`。工作流创建使用独立幂等命名空间，不与 v1/v2 单任务创建混用。

## 定义依赖图

以下示例假定应用已获授 `menu.draft@1` 和 `menu.review@1`。两者分别发布为无工具 v1 或受控工具 v2 能力；`menu.review` 的输入 Schema 应允许 `text` 和 `draft`，每个冻结 Agent 的 `maxRunTokens` 不超过 64,000。能力发布沿用[应用接入管理](application-api.md)或[v2 工具发布](agent-tasks.md)，请求不能直接指定 Agent、模型 URL、工具列表、沙箱策略或凭据。

```json
{
  "nodes": [
    {
      "id": "draft",
      "capability_id": "menu.draft",
      "capability_version": "1",
      "input": {"text": "生成两人份晚餐草案，返回约定的 JSON。"}
    },
    {
      "id": "review",
      "capability_id": "menu.review",
      "capability_version": "1",
      "input": {"text": "检查草案并返回最终菜单 JSON。"},
      "bindings": [
        {"input_key": "draft", "from_node": "draft", "result_pointer": ""}
      ]
    }
  ],
  "result_node": "review",
  "max_parallel": 2,
  "max_tokens": 128000,
  "deadline_seconds": 120,
  "business_reference": {"request": "menu-draft-42"}
}
```

将 JSON 保存为 `workflow.json` 后提交：

```sh
curl "$AGENT_BASE_URL/api/v2/workflows" \
  -H "X-API-Key: $AGENT_API_KEY" \
  -H "Idempotency-Key: menu-draft-42" \
  -H "Content-Type: application/json" \
  --data-binary @workflow.json
```

图约束如下：

- `nodes` 为 1–8 个节点，`id` 在图内唯一，格式 `[a-z][a-z0-9_-]{0,31}`；每个节点必须有 `capability_id`、`capability_version` 和对象 `input`。
- `depends_on` 最多 8 项且不能重复；每项 `bindings.from_node` 也自动成为依赖。禁止环、自身依赖和未知节点。只有依赖全部成功且结果经过校验，节点才能派发。
- 每节点最多 16 项 `bindings`，把来源节点的已验证 `data` 按本地 RFC 6901 JSON Pointer 读取，再放进当前输入的一个顶层 `input_key`，字段名格式 `[A-Za-z0-9_.-]{1,64}`。`result_pointer` 最多 256 个字符，空值表示完整 `data`，例如 `/answer` 表示其 `answer` 字段；不接受 URI fragment，`~` 必须按 `~0` 或 `~1` 转义。它不读取预览、内部工具原文或结果响应 envelope，不执行表达式或字符串模板。
- 绑定目标不能重复，也不能覆盖静态 `input` 字段。静态及最终组装的每个输入对象最多 4,000 个序列化字符、16,000 个 UTF-8 字节，并需通过冻结输入 Schema 校验；缺失路径或超限不静默截断，也不启动一个缺失输入的子任务。图结构、静态输入等约束不满足时返回 `400 INVALID_WORKFLOW`。
- `result_node` 必填，所有节点都必须是该节点或其祖先；不接受与最终结果无关的额外分支。汇总也应显式发布为图中的能力节点。
- `max_parallel` 默认 2，范围 1–4；它限制本工作流同时派发的非终态子任务数，应用/租户的更小共享并发额度仍生效。
- `max_tokens` 必填，范围 1–10,000,000，必须覆盖所有冻结 Agent 的 `maxRunTokens` 之和；`allocated_tokens` 在受理时就记录该总和。节点采用保守固定分配，重试不会释放分配额度；这是 Token 预留上界，不是上游实际用量或计费上界承诺。应用日限额、单任务模型预算和工具预算仍独立生效。
- `deadline_seconds` 默认 120，范围 1–300，不能超过应用的 `maxTaskSeconds`；各子任务截止时间不能超过父工作流剩余期限，也不能突破能力/执行配置自身的限制。
- `business_reference` 沿用单任务约束：最多 8 个字符串属性、总 UTF-8 大小最多 1,024 字节；仅用于关联，不授予业务权限。

每个应用同时活动的父工作流最多 `min(64, client.maxPending)` 个，超限返回 `429 WORKFLOW_QUEUE_LIMITED`。子任务另外共享该应用原有任务队列与执行额度；`max_parallel` 不能绕过这些限制。

## 状态、结果与取消

父状态是 `QUEUED`、`RUNNING`、`COMPLETED`、`FAILED`、`CANCELLED`、`EXPIRED`。节点状态为 `WAITING`、`DISPATCHED`、`COMPLETED`、`FAILED`、`CANCELLED`、`EXPIRED`、`SKIPPED`；`WAITING` 表示等待依赖或调度资源，不是人工交互。`DISPATCHED` 表示已有持久子任务，详细排队/运行状态从子任务查询。

父快照包含 `id/status/revision/result_node/max_parallel/max_tokens/allocated_tokens/deadline/created_at/updated_at/finished_at/error/business_reference/nodes/links`。每个节点给出 `id/status/task_id/protocol_version/links`；协议版本是 JSON 整数 1 或 2，未派发时 `task_id=null`、`links={}`。父链接仅有 `self/result`；子任务使用实际 v1 或 v2 的 `self/result/events` 链接。

工作流成功结果形状如下。`data` 就是指定结果节点的最终校验结果，不再自动调用额外模型汇总：

```json
{
  "workflow_id": "11111111-1111-4111-8111-111111111111",
  "result_node": "review",
  "task_id": "22222222-2222-4222-8222-222222222222",
  "data": {"menu": []}
}
```

首个节点失败触发 fail-fast：不继续派发依赖节点，取消其他未完成子任务，未执行节点记为 `SKIPPED`。父取消、期限到达与执行授权撤销也阻止后续派发，并收敛子任务状态；旧执行者不能覆盖已终止的父状态。取消只控制中台执行，不回滚应用已经保存的数据。

截止时间按子任务的实际持久完成事实判断。若全部节点已在父 deadline 前完成，协调器即使在停机恢复后才观察到，也投影为 `COMPLETED`；迟到的取消请求不能反转这项成功。成功父任务的 `finished_at` 为所有子任务 `finished_at` 的最大值，`updated_at` 是父快照投影更新时间，二者可能不同。

取消请求沿用 v2 单任务的 CAS 规则：

```json
{"expected_revision": 3}
```

`expected_revision` 必须是 0–9,007,199,254,740,991 的 JSON 整数，不能是字符串。提交新的 `Idempotency-Key`，成功返回 `{command_id,accepted_revision,workflow}`。相同键先读取已持久化的回执；换参数返回 409，新的命令携带过期 revision 返回 409。对已终态工作流的合法新命令可返回当前终态，不把已完成任务改成取消。

## 调度、进度与恢复边界

图、节点派发关系、预算分配和命令回执由数据库保存。每个节点最多关联一个子任务；协调器重复扫描、并发调度或重启，不能通过换子任务 ID 重复执行。父工作流等待依赖时不占用一个 Worker 执行槽，子任务按既有租约和 epoch 领取。

创建及子任务终态提交后发出本地唤醒；启用 Redis 时可跨角色通知，250ms 扫描作为兜底。通知只是提示，数据库状态决定是否派发及如何收敛。子任务遇到进程故障仍遵守既有恢复限制；工作流不会凭空恢复供应商中断的生成流，也不自动绕过工具结果不确定性重新执行节点。

父工作流没有聚合 SSE、WebSocket、consumer 或 ACK 接口。应用轮询父快照取得子任务链接，再使用相应子任务协议的 SSE、`Last-Event-ID` 和可选持久 consumer ACK；不同子任务的序号不能合并成一个父游标。父查询不驱动执行；断开查询或子任务 SSE 不取消工作流。

工作流与业务落库依旧分开：得到 `COMPLETED` 和最终 `data` 后，Food 等接入方检查业务权限与规则，再提交自己的数据库事务。当前没有父工作流自动保留清理、删除/重置接口或动态图编辑；子任务公共事件按原 TTL / consumer ACK 规则保留，任务结果与幂等记录保持原契约。

## 关联执行观测

子任务共享工作流 trace，通过 `workflow.id`、`workflow.node_id` 关联；Langfuse observation metadata 对应 `workflow_id`、`workflow_node_id`。查整张图时使用 `workflow_id`，查看具体节点时再按 `workflow_node_id` 或原有 `task_id` 筛选。同一个 trace 含多个子任务，`task_id` 不再唯一标识整条 trace，不能只读 trace 顶层的单个 task metadata 代表全部节点。

`agent.workflow.submit` 记录图的受理，`agent.workflow.dispatch` 关联每次实际子任务创建，`agent.workflow.finish` 记录父状态收敛；终态观测等待外层事务结束，回滚标记为错误。其下继续使用原有排队、Worker、模型、工具及交付 span。

原有子任务受理、排队、模型/工具、输出和 SSE/ACK 的观测边界保持不变；span 不替代持久图和子任务台账，也不能证明 Food 的业务事务已完成。导出和采样配置仍见[Langfuse 接入](langfuse.md)，本轮没有启用真实 Collector 或远端导出。

测试和构建结果见[验证记录](validation.md)。确定性本地模型夹具不能替代真实业务质量、生产数据库竞争、供应商容量或多 Agent 成本验收；是否启用多个 Agent 应按具体业务效果评估。

## 可选批量 Map/Reduce（源码实现，默认关闭）

`AGENT_API_BATCH_WORKFLOWS_ENABLED=true` 在原工作流开关之外开放 `POST /api/v2/workflows/batches`。它将输入集合编译为同一个协调器管理的持久 DAG，不创建第二套执行器，也不自动迁移 repo-triage。平台负责节点派发、并发、期限、恢复、取消和可靠事件；业务负责证据拆分、评审提示、业务验收与 GitHub 提交。

```json
{
  "items": [
    {"input": {"text": "分析第一组证据"}, "context_refs": []},
    {"input": {"text": "分析第二组证据"}, "context_refs": []}
  ],
  "map": {"capability_id": "review.chunk", "capability_version": "1"},
  "reduce": {
    "capability_id": "review.merge", "capability_version": "1",
    "input": {"text": "依据附带的已校验结果生成汇总结论"}
  },
  "fan_in": 4,
  "max_parallel": 2,
  "max_tokens": 1000000,
  "deadline_seconds": 3600,
  "retry": {"max_attempts": 3, "backoff_seconds": 30},
  "business_reference": {"request": "example-1"}
}
```

身份、幂等和授权沿用原工作流；额外需要 `context:read`、`context:write`。最多 256 个输入、512 个展开节点、4 个并发节点，父期限最多 86,400 秒；每个子任务仍受应用和发布能力的独立期限、输入与工具约束。正文最多 1 MiB，单节点输入最多 4,000 字符／16,000 UTF-8 字节。旧 `/workflows` 入口仍为 8 节点、300 秒，不能绕过旧约束。

`fan_in` 为 2–8，默认 4，平台自动生成逐层汇总图；即使只有一个输入，也有一个汇总节点。叶子只继承自己提供的 `context_refs`，不共享其他叶子的资料。汇总节点收到一个不可变上下文资源，内容为 `{"results":[{"node_id":"…","task_id":"…","data":{}}]}`，只包含直接依赖的 Schema 校验成功结果。资源绑定父流程用于保留保护。既有上下文资源数量、字节和保留策略继续生效；汇总超出单资源容量时明确失败，不静默截断。

重试次数 1–5（包含首次），退避按指数增长、最多 300 秒，且必须在父期限内。仅重试已分类的上游临时错误、限流、首响应／空闲／结构化修复超时、子任务期限到期及结果 Schema 不匹配。显式取消、授权失败、输出限额、未知错误不自动重试；存在 UNKNOWN 工具调用或已开始／完成的写操作也不重试。每次重试创建新 Task，使用独立内部幂等身份，保留此前 Task ID。父 `allocated_tokens` 包含所有节点预留和额外重试预留；余额不足不再重试。

查询原 `GET /workflows/{id}` 可见 `mode=BATCH`、节点 attempt、下次重试时间、全部尝试 Task ID，以及覆盖全部尝试的已知输入／输出 token、缺失 usage 调用数。缺失用量不是零；活跃或缺失 usage 时 `usage.lower_bound=true`。该统计不等同于包含缓存定价和工具费用的完整成本账单。

批量父事件复用持久事件表、通知与扫描兜底：

- `GET /api/v2/workflows/{id}/events`：SSE，支持 `Last-Event-ID` 和可选 `consumer`。
- `GET /api/v2/workflows/{id}/consumers/{consumer}`：查询消费位置。
- `POST /api/v2/workflows/{id}/consumers/{consumer}/ack`：正文 `{"event_id":"<workflow-id>:<seq>"}`，业务 ACK 可选。

这些父事件接口仅对批量流程开放，普通 v2 工作流与 v3 执行不能串读。节点事件包含当前 Task、attempt 和执行状态；每条事件附带完成／总数计数，不重复携带整个批量计划。SSE 快照保持有界，完整节点与历史尝试从查询接口读取。子任务原有 SSE／WebSocket 不变；本轮未新增批量父 WebSocket 或 SDK 专用封装。

V76 增量迁移新增批量标记、节点重试字段和尝试台账，必须先完成所有实例升级再开启入口。本地完整迁移测试包含当前工作区 V75 会计迁移；V75 尚未作为本批量功能部署验收，不能只抽取 V76 跳过迁移顺序。当前运行服务、PR 调度和已接受任务保持原版本，后续切换新 PR 事件应单独灰度，不重跑历史 PR。

本轮源码验证：上述 10 个工作流、父事件、HTTP 集成和上下文测试类共 103 项通过；其中批量专项 8 项，覆盖最大集合的有界事件、重启协调、叶子隔离、重试台账、历史尝试 Trace 关联、全尝试 token 汇总、预算不足、未知写操作及取消。测试使用隔离数据库和本地模拟供应商，未调用线上模型、GitHub 发布或迁移运行数据库。OpenAPI 本地引用和差异格式检查通过。尚未进行多机故障／真实负载及在线灰度验收。

### 2026-11-05 local canary deployment

The isolated platform release is running, readiness is UP and the business page returns HTTP 200. Offline database/configuration backups were verified before restarting. V75 additive schema and V76 orchestration schema migrated in order; accounting code and compact prompt drafts were excluded. Existing timeout-recovery and task-execution-report fixes were retained.

Release validation: 113 targeted Java tests passed. Business source: 243 tests passed. The isolated business release retained typed-lossless-v4: 242 tests passed, one explicitly skipped test covers the unshipped compact prompt optimization. A real application credential reached batch ingress with the expected validation error, creating no model tasks.

apache/shenyu events starting at ID 324 use platform batches. All 323 existing events are pinned to legacy; other repositories retain their existing backend. The scheduler restarted with its one-hour intervals unchanged. No forced collection, historical replay or review publication was invoked. Actual new PR execution, final delivery and sustained load remain to be observed; readiness does not prove a completed real PR review.

Release metadata: platform PID 10949; artifact SHA-256 49eefff7bb1afd2a733f74babba607031bb1c4bb7a18aa105a0f44781fab3277. Backup locations are recorded in local current-release and platform-workflow-adapter-deployment metadata. Disable the repository canary for new events to roll back business routing; accepted workflows retain their frozen backend. Database rollback requires stopping the service and restoring the matching offline database, configuration and prior artifact together.

批量协议允许 `reduce.context_refs` 绑定所有汇总节点共用的不可变证据，最多 3 个引用，为引擎生成的已校验依赖结果保留第 4 个引用。引用进入计划指纹与父流程持久保留关系；不自动下发给 map 叶子。权限、租户隔离及上下文总容量仍使用原有校验。无此字段的历史批量计划保持兼容。
