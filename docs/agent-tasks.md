# 受控工具 Agent 任务 API（P1 / v2）

状态：当前工作区已实现，默认关闭。本文说明实际接口；代码完成不代表运行实例已升级或启用。原有 Food 生成任务继续使用 [v1](application-api.md)，无需修改凭据或请求。持久人工交互已在 v3 工作流提供，外部文本参考资料见下文；受控写入及其余资源能力仍见[协议演进草案](api/agent-task-proposal.md)，不能按草案中的未来接口调用当前服务。

机器可读契约：[v2 OpenAPI 3.1](api/agent-tasks-openapi.json)。[v3 统一执行](executions.md)可将本指南的基础能力用于单 Agent、固定模板或有界动态协作；v2 的任务、SSE 与 ACK 契约保持不变。[中台实施计划](agent-platform-plan.md)记录阶段依赖和目标环境验收。

## 外部文本参考资料

创建任务可选 `context_refs:[{resource_id,revision,sha256}]`，引用通过 `/api/v1/context-resources` 上传的不可变纯文本或 Markdown。应用和 Key 除 `tasks:create` 外还需 `context:read`，上传 / 删除另需 `context:write`；所有操作使用同一精确业务租户和用户身份。最多 4 项，原文合计 64000 个 Unicode 码点 / 256 KiB；input 仍限 4000 个 UTF-16 代码单元 / 16000 UTF-8 字节。省略与 `[]` 不改变旧幂等指纹。

引用属于只读参考输入，不改变已发布工具白名单、Sandbox 策略或执行授权；资源文本不能用作权限。完整正文与包装计入执行上下文预算，超限时在模型调用前失败；上传成功不代表所选模型窗口足够。软删除、保留正文 / 元数据配额、无 TTL / 自动 GC 和 V58 升级要求见[上下文资源协议](context-resources.md)。

## 已实现的边界

- 使用应用自己的 `X-API-Key`、能力版本授权和配额，提交可调用授权只读工具或固定策略 Sandbox 的持久任务。v1 与 v2 共用执行内核和应用配额，但能力目录、任务入口和创建幂等命名空间分开。
- 工具必须显式注册为应用可用，同时满足部署白名单、当前应用能力授权、当前 Agent 工具范围、冻结工具契约以及 Worker 实际注册。仅声明“只读”或指定工具名称不足以获得应用调用权限。
- 允许内置 `clock_now`、`math_calculate`，以及通过 `ToolRegistry.registerServiceReadOnly` 注册的部署侧只读适配器。该注册入口要求版本、输入和结果 Schema，并拒绝 `knowledge_`、`memory_`、`sandbox_`、`mcp_` 前缀。`sandbox_execute` 通过独立受控注册及冻结沙箱策略开放；MCP、原生知识/Memory/Skill 和任意外部写工具仍未向应用开放。
- 工具按顺序调用，公开能力的 `max_parallel_calls=1`。中间模型文字可作为未校验预览；最终结果只取最后一个无工具调用轮次，经过冻结 Schema 校验后与完成事件原子提交。
- REST 提交、查询、结果、取消、SSE / WebSocket 工具进度及可选的持久业务消费者 ACK 均已实现。独立的[有界工作流 API](workflows.md)可组合已发布能力并复用这些子任务接口；没有人工输入/审批、连接配置、附件、产物或定时调度接口，原生 `/ws` 仍使用原生 Session 协议。

P1 只有应用服务身份，没有最终用户委派。业务适配器只能访问该应用获授的服务级数据或预登记资源范围，必须从可信 `Invocation` 读取身份并在业务服务校验资源 ACL。输入里的家庭、用户或工单编号，以及 `business_reference`，都不是授权证明。

## 启用与升级

```dotenv
AGENT_API_ENABLED=true
AGENT_API_AGENT_TASKS_ENABLED=true
AGENT_AUTH_ENABLED=true
AGENT_TOOLS_ENABLED=true
AGENT_TOOLS_ALLOW_WRITES=false
AGENT_TOOLS_ALLOWED=clock_now,math_calculate
```

所有参与新任务的 Gateway、Runtime、Worker 使用兼容构建及一致的应用 API 开关；发布能力的 Gateway 和 Worker 使用一致的工具白名单。`AGENT_API_AGENT_TASKS_ENABLED` 默认 `false`，关闭时不注册本指南的 v2 能力/单任务控制器，新版本中关闭此开关的 Worker 不执行 v2 任务；`/api/v2/workflows` 使用独立开关，无工具 v1 节点不依赖此开关。V39 新增协议版本、任务 revision 和取消命令回执，既有任务按 v1 保留。先备份并完成迁移、升级所有可能领取任务的 Worker，再开启 v2 受理；升级前的旧二进制不具备 v2 识别能力，不能与已启用的 v2 执行池混跑。

V42 增加持久业务消费者与 ACK 水位。迁移不会把已有普通订阅自动注册成消费者；只有显式使用 `consumer` 才启用下述持久恢复与未确认事件保留。

任务创建或安全重新排队的事务提交后，`WorkerNotifications` 立即唤醒本机 Worker；启用 Redis 时，沿当前通知命名空间的 `:worker-ready` 通道向其他角色发送仅含 `ready` 的提示。执行完成释放名额时也唤醒本机并广播，其他空闲 Worker 可及时重新检查租户额度。并发提示由单个领取循环合并，SQL 候选公平排序和租约决定唯一执行；启动扫描及默认 100ms 排队扫描、1000ms 恢复扫描仍保留。该机制无需新增开关，Redis 提示失败不能回滚已受理任务，也不替代 SQL。

应用 API 要求 HTTPS；仅本机开发可显式设置 `AGENT_API_ALLOW_INSECURE_LOOPBACK=true` 使用 loopback HTTP，不能用于容器间或远程 HTTP。管理 API 另需启用[管理后台](admin-console.md#首次启用)，使用管理员 Cookie、准确的 `Origin` 与 `X-CSRF-Token`，不能用应用 Key 发布能力。

示例需要支持工具调用的 OpenAI 兼容模型。生产 `fake` 模型不能证明真实工具循环或 Schema 结果；模型路由和执行配置仍由平台管理，发布能力时可选择 `modelBindingId`、`executionProfileId`，不接收调用方提供的模型 URL 或密钥。

## 发布一个可调用的计算能力

后台提供 Sandbox 专用发布表单；其他只读工具能力使用以下管理 API 发布。示例选择内置 `math_calculate`，其实际契约版本为 `1`。Schema 必须与 Worker 注册一致：对象属性顺序不影响摘要，数组顺序保留；省略约束、添加字段或更换版本都会导致 Worker 拒绝使用不一致的工具。

先创建 Agent：`POST /api/admin/console/agents`，正文如下。`revision=0` 用于创建；保存后修改需使用返回的新 revision。

```json
{
  "id": "api_calculate",
  "revision": 0,
  "name": "应用计算",
  "systemPrompt": "Use math_calculate to evaluate the supplied expression. Return its value as one JSON object with a string value field.",
  "enabled": true,
  "contextMaxCharacters": 16000,
  "historyTurns": 0,
  "ragTopK": 1,
  "maxInputTokens": 4096,
  "maxOutputTokens": 512,
  "maxRunTokens": 8192,
  "allowedTools": ["math_calculate"],
  "maxToolCalls": 4,
  "maxToolRetries": 2,
  "updatedAt": 0
}
```

再调用 `POST /api/admin/console/integrations/agent-capabilities`。注意管理请求采用下列 camelCase 字段，业务任务请求使用下一节的 snake_case；不要向原 v1 `/integrations/capabilities` 发布工具能力。

```json
{
  "capability": {
    "id": "utility.calculate",
    "version": "1",
    "agentId": "api_calculate",
    "inputSchema": {
      "type": "object",
      "properties": {"expression": {"type": "string", "maxLength": 512}},
      "required": ["expression"],
      "additionalProperties": false
    },
    "resultSchema": {
      "type": "object",
      "required": ["value"],
      "properties": {"value": {"type": "string", "pattern": "^-?[0-9]+([.][0-9]+)?$"}},
      "additionalProperties": false
    },
    "deadlineSeconds": 120
  },
  "agentTaskPolicy": {
    "tools": [{
      "name": "math_calculate",
      "version": "1",
      "inputSchema": {
        "type": "object",
        "properties": {"expression": {"type": "string", "maxLength": 512}},
        "required": ["expression"],
        "additionalProperties": false
      },
      "resultSchema": {
        "type": "object",
        "required": ["value"],
        "properties": {"value": {"type": "string", "pattern": "^-?[0-9]+([.][0-9]+)?$"}},
        "additionalProperties": false
      }
    }]
  }
}
```

平台计算并冻结工具 `contractHash`，客户端无需提供。发布校验不能替代 Worker 的真实注册检查；缺失、非服务作用域、写工具或契约不一致在执行前被拒绝。自定义业务仅在受信部署代码中注册适配器，管理 JSON 不能安装代码、指定任意 MCP 服务或扩大工具权限。

将上述两份正文分别保存为本地 `agent.json` 和 `capability.json` 后，使用现有管理会话执行。以下变量分别是服务地址、与部署配置一致的 Origin、私有 Cookie 文件及该会话的 CSRF token；登录与 Cookie 获取沿用[管理协议](admin-console.md)。

```sh
curl --fail-with-body -b "$ADMIN_COOKIE_JAR" \
  -H "Origin: $STREAM_AGENT_ORIGIN" -H "X-CSRF-Token: $ADMIN_CSRF" \
  -H 'Content-Type: application/json' --data-binary @agent.json \
  "$STREAM_AGENT_URL/api/admin/console/agents"

curl --fail-with-body -b "$ADMIN_COOKIE_JAR" \
  -H "Origin: $STREAM_AGENT_ORIGIN" -H "X-CSRF-Token: $ADMIN_CSRF" \
  -H 'Content-Type: application/json' --data-binary @capability.json \
  "$STREAM_AGENT_URL/api/admin/console/integrations/agent-capabilities"
```

`GET /api/admin/console/integrations/agent-capabilities` 查看 v2 发布记录；启停继续使用 `PUT /api/admin/console/integrations/capabilities/{id}/versions/{version}`，正文为 `{"enabled":false}` 或 `true`。能力 `id@version` 在两个协议间共用发布命名空间，已存在的版本不可覆盖；变更工具、Schema 或执行配置需发布新版本。

在“接入应用”给指定应用增加 `utility.calculate@1` 授权，配置 `capabilities:read/tasks:create/tasks:read/tasks:cancel` 中实际需要的 scope，然后签发有期限的 Key。已有 Key 具备相应 scope 时可以继续使用，无需因新增能力重新签发。Key 只在业务后端保管；应用 API 与管理 API 的身份互不替代。

## 发布 Sandbox 能力

Sandbox 是 v2 基础能力的一种受控工具，不是第四种执行模式。单 Agent、固定工作流节点和多 Agent 成员可引用同一个沙箱基础能力；规划器仍为无工具能力，不能改变容器配置。应用按 `能力 id@version` 获授执行范围，调用时不能提供镜像、运行时、宿主命令、挂载、网络设置或更大的资源限额。

除前面的 v2 / 身份 / 工具开关外，部署方必须显式配置：

```dotenv
AGENT_TOOLS_ALLOW_WRITES=true
AGENT_TOOLS_ALLOWED=clock_now,math_calculate,sandbox_execute
AGENT_SANDBOX_ENABLED=true
AGENT_SANDBOX_APPLICATION_ENABLED=true
AGENT_SANDBOX_POLICY_ID=python
AGENT_SANDBOX_POLICY_VERSION=1
# 应用模式要求真实可用的镜像摘要，替换下面的占位值；不得使用浮动标签。
AGENT_SANDBOX_IMAGE=python@sha256:<已验证的64位摘要>
AGENT_SANDBOX_RUNTIME=
AGENT_SANDBOX_TIMEOUT_MS=3000
AGENT_SANDBOX_MAX_OUTPUT_BYTES=8192
```

`AGENT_SANDBOX_APPLICATION_ENABLED` 默认 `false`。所有参与角色须使用一致的策略标识、版本、固定镜像与限制；Worker 还需要可用的 Docker CLI / 隔离 daemon 及预先拉取的镜像。普通镜像、Compose 与 Kubernetes 模板不会自动提供沙箱 daemon。`AGENT_TOOLS_ALLOW_WRITES=true` 是现有沙箱工具的部署前提，不授予应用任意外部写工具权限。容器安全限制、并发额度和运行环境说明见[工具 Sandbox](tools-mcp-sandbox.md#sandbox)。

后台操作顺序：

1. 在 Agent 管理创建专用 Agent，启用、历史轮数设为 `0`、允许工具包含 `sandbox_execute`，并配置任务 / Token / 工具调用次数预算。系统提示说明何时运行 Python，以及最终结构化结果要求。
2. 在“应用接入 → 受控工具基础能力（v2）”点击“发布 Sandbox 基础能力”。选择该 Agent 和部署预置的策略版本，填写能力 ID、不可变版本、输入 / 结果 Schema，按需选择已有模型绑定和执行配置。
3. 页面展示策略时间 / 输出上限及固定容器边界，提交时原样携带服务端提供的工具契约与策略快照。发布只保存能力定义，不执行代码、不签发 API Key。修改策略或契约后须发布新的基础能力版本；Worker 不会把已发布快照静默替换为另一镜像或限额。
4. 在应用的基础能力授权中加入该 `id@version`。直接调用沿用 `/api/v2/tasks`；使用三种统一模式时，再发布引用它的 v3 能力并授予统一能力版本及全部基础能力版本。
5. 在该应用的后台试运行中选择已有有效 Key ID 和统一能力版本，输入业务 JSON 后显式执行。试运行沿用应用当前权限与配额，不增加沙箱权限。

管理 API 对应 `GET /api/admin/console/integrations/sandbox-policies`，返回 `{items:[{policy,toolContract}],nextCursor:null}`；当前部署提供零个或一个策略。`policy` 字段为 `id`、`version`、`image`、`runtime`、`timeoutMs`、`maxOutputBytes`；`toolContract` 包含 `sandboxPolicy` 快照和与 Worker 一致的输入 / 输出 Schema 及契约摘要。该目录仅向已登录管理员开放；业务目录仅返回策略公开摘要。

变更镜像、runtime 或预算时，应同时更新策略版本并发布新的基础能力 / 统一能力版本。执行时比较完整策略，不能靠保留旧版本号绕过契约校验。当前部署只接受一个策略快照；切换前应排空已有沙箱任务、统一更新各角色，再发布并授权新能力。旧快照不匹配时会停止继续执行，不能把这套配置视为多个沙箱版本并行运行的管理系统。

发布继续调用 `POST /api/admin/console/integrations/agent-capabilities`，正文形状与上面的计算示例相同，将 `agentTaskPolicy.tools` 设为管理目录返回的 `toolContract`。只读工具和沙箱契约也可通过管理 API 放在同一工具列表中；沙箱只能使用专用契约，不能把它伪装成只读工具或借通用注册入口扩大服务权限。

若发布响应丢失，页面保留原能力版本与草稿并提示结果未知；先刷新工具能力记录核对，再显式解锁编辑。不会自动重试、自动改版本或自动执行。实际执行继续产生工具台账和 `agent.sandbox.run` 追踪，沙箱执行 span 仅记录元数据，不记录代码或完整结果；工具台账的有界结果仍按原有审计保留。模型正文是否采集仍受原有观测开关控制。

真实 Docker 容器测试需要 `SANDBOX_TEST_ENABLED=true` 及可用运行环境。模拟进程 / 模拟模型测试不等于验证容器隔离；环境未运行 Docker 专项时不视为已验收真实沙箱。实际执行与跳过情况以对应的[验收记录](validation.md)为准。

## 业务调用接口

每次请求仅传一个 `X-API-Key`，不能同时传 `Authorization`。创建和取消还需唯一的 `Idempotency-Key`。

| 方法与路径 | scope | 当前响应 |
|---|---|---|
| `GET /api/v2/capabilities` | `capabilities:read` | `items` 中只有已授权且启用的 v2 能力 |
| `GET /api/v2/capabilities/{id}?version=1` | `capabilities:read` | 公开 Schema、runtime、features、工具预算与期限 |
| `POST /api/v2/tasks` | `tasks:create` | `202`、`Location` 与任务快照 |
| `GET /api/v2/tasks/{id}` | `tasks:read` | 任务快照与事件水位 |
| `GET /api/v2/tasks/{id}/result` | `tasks:read` | 已校验结果；未就绪或失败无结果时 `409` |
| `GET /api/v2/tasks/{id}/events?preview=true` | `tasks:read` | SSE；预览默认关闭，可选 `consumer` 启用持久业务消费 |
| `GET /api/v2/tasks/{id}/events/ws` | `tasks:read` | WebSocket 升级；事件与恢复语义同 SSE，ACK 仍走 HTTP |
| `GET /api/v2/tasks/{id}/consumers/{consumer}` | `tasks:read` | 已注册消费者的 ACK、读取和任务水位 |
| `POST /api/v2/tasks/{id}/consumers/{consumer}/ack` | `tasks:read` | 累计确认 `{"event_id":"<task_id>:<sequence>"}`，返回消费者水位 |
| `POST /api/v2/tasks/{id}/cancel` | `tasks:cancel` | `200` 取消命令回执；要求任务 revision |

能力描述的 `task_protocol_versions=["2"]`，`execution_kind="agent_task"`；`runtime` 为 `kind="native"`、`version="1"`、`features=["structured_result","tool_calling"]`；`runtime.capabilities` 明确 `streaming / cancellation / structured_result / tool_calling=true`，`interaction / checkpoint / handoff=false`。业务 `features` 按实际契约包含 `read_only_tools`、`sandbox_execution`，并包含 `tool_progress`；`tool_policy.mode` 为 `read_only`、`sandbox` 或 `mixed`。带沙箱时另有 `tool_policy.sandbox={id,version,timeout_ms,max_output_bytes}` 摘要；不向应用暴露容器镜像或运行时。`interaction_kinds=[]`，目录不泄漏 Agent 提示词、原始工具契约或供应商配置；目录中有能力也不能绕过执行时的当前授权检查。

```sh
curl --fail-with-body -H "X-API-Key: $STREAM_AGENT_API_KEY" \
  "$STREAM_AGENT_URL/api/v2/capabilities/utility.calculate?version=1"

curl --fail-with-body -H "X-API-Key: $STREAM_AGENT_API_KEY" \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: calculation-001' \
  --data '{"capability_id":"utility.calculate","capability_version":"1","input":{"expression":"12*(3+4)"},"required_features":["read_only_tools","tool_progress"],"accepts_interactions":[],"business_reference":{"request_id":"calculation-001"}}' \
  "$STREAM_AGENT_URL/api/v2/tasks"
```

| 创建字段 | 当前约束 |
|---|---|
| `capability_id`、`capability_version`、`input` | 必填，分别为字符串、字符串和匹配能力 Schema 的对象 |
| `business_reference` | 可省略；最多 8 个字符串属性、1024 UTF-8 字节，只用于业务关联，规则同 v1 |
| `required_features` | 可省略或为空；可要求 `read_only_tools`、`sandbox_execution`、`tool_progress`。所选能力的冻结契约必须实际支持全部要求，否则 `422 FEATURE_UNSUPPORTED`，仅部署全局支持不够 |
| `accepts_interactions` | 可省略或为空数组；任何非空列表 `422 INTERACTION_UNSUPPORTED` |
| `deadline_seconds` | 可省略；整数 1–300，只能缩短能力、应用及执行配置共同允许的任务期限，超限 `422 TASK_DEADLINE_TOO_LARGE` |

创建和取消只接受 `application/json`，整体正文最多 16000 UTF-8 字节、JSON 深度最多 24，拒绝重复字段、尾随 JSON 和非对象根节点。未知顶层字段返回 `400 UNKNOWN_FIELD`；`context_refs` 是已支持的独立引用字段，不能传 `subject/connection_ids/attachment_ids/context_id` 等未来字段。`input` 还受序列化后 4000 个 UTF-16 代码单元及自身 Schema 限制；结果仍为最多 65536 UTF-8 字节的对象 JSON。Schema 使用受限 draft 2020-12，不允许远程引用。

## 状态、结果与幂等

P1 状态仍为 `QUEUED/RUNNING/COMPLETED/FAILED/CANCELLED/EXPIRED`；没有等待或 `CANCELLING` 状态。`result_status` 独立为 `PENDING/VALIDATED/INVALID`，只有校验成功才是 `COMPLETED`。期限由维护任务持久终结，GET 不触发执行或修改状态。

v2 快照在原有 `id/status/capability_id/capability_version/created_at/deadline/business_reference/result_status/error/links` 上增加 `protocol_version="2"`、数字 `revision`、字符串 `event_sequence`、`last_event_id`、`min_retained_sequence` 及三项保留期限字段。`revision` 随受理、执行和终态等状态事件变化，文本或工具进度只推进事件序号，不改变 revision。时间使用 UTC epoch 毫秒。

结果接口和 `task.completed.data.result` 返回相同结构：

```json
{
  "task_id": "6e90dc9a-a7d9-4871-9d55-f0327c1e117b",
  "validation": "VALIDATED",
  "schema_hash": "<发布时冻结的Schema摘要>",
  "capability_version": "1",
  "data": {"value": "84"}
}
```

`tool.failed` 的 `status="FAILED"` 表示确定的工具失败，不一定导致整个任务失败，模型可以解释失败并生成合规结果。沙箱另可产生 `status="UNKNOWN"`、`error="TOOL_OUTCOME_UNCERTAIN"`、`outcome_uncertain=true`，表示结果未能确认；不能当成代码从未执行，也不应据此自动再次执行。客户端结合任务终态处理，UNKNOWN 台账不复用为已完成结果。`COMPLETED` 只证明最终结构通过校验，不能证明业务结论正确。业务方继续检查自己的领域规则。P1 不执行业务写入，也没有外部工具副作用的确认回执 API；事件业务 ACK 只声明消费进度，不证明模型结论或外部操作成功。

创建幂等键为 1–128 个字母数字或 `_.:-`，作用域为同应用的 v2 创建命令；Key 轮换不改变作用域。相同键和规范化请求返回原任务当前快照，不重新生成；同键异体 `409 IDEMPOTENCY_CONFLICT`。v1 与 v2 同键可以创建不同任务，因此跨版本切换必须由业务方保存调用入口和 task ID，不能盲目向两个入口重试。同一创建命令重放沿用原请求和原任务的能力快照，不重新协商另一能力的 `required_features`，不要求原能力仍启用，但仍要求当前应用、Key 和 `tasks:create` scope 有效。

## SSE、工具进度与恢复

业务后端保存 `TASK_ID` 后订阅。普通订阅重连时增加 `Last-Event-ID: <上次成功处理的ID>`；需要服务端持久保存业务消费进度时，使用下节的固定 `consumer` 与 ACK。浏览器通过业务后端代理，不持有长期应用 Key。

```sh
curl --no-buffer --fail-with-body \
  -H "X-API-Key: $STREAM_AGENT_API_KEY" -H 'Accept: text/event-stream' \
  "$STREAM_AGENT_URL/api/v2/tasks/$TASK_ID/events?preview=true"
```

持久事件的 SSE ID 与 JSON envelope 的 `event_id` 一致，`sequence` 是十进制字符串，不能转换成 JavaScript Number：

```text
id: 6e90dc9a-a7d9-4871-9d55-f0327c1e117b:3
event: tool.started
data: {"protocol_version":"2","event_id":"6e90dc9a-a7d9-4871-9d55-f0327c1e117b:3","task_id":"6e90dc9a-a7d9-4871-9d55-f0327c1e117b","sequence":"3","task_revision":2,"occurred_at":1800000002000,"type":"tool.started","data":{"call_id":"968f0159-bf3f-40ca-8729-dc61a6001bc5","tool":"math_calculate","status":"STARTED"}}
```

| 持久事件 | `data` 内容 |
|---|---|
| `task.accepted/task.running/task.queued` | `status`；无副作用的安全自动恢复可重新排队 |
| `task.preview` | `delta`、`validation="UNVALIDATED"`；P1 没有分段 ID，可能含中间模型轮次，不保证可拼成最终 JSON |
| `tool.started` | 不透明 `call_id`、已授权的公开 `tool` 名称、`status="STARTED"` |
| `tool.completed` | `call_id`、`tool`、`status="COMPLETED"`、`duration_ms`；复用记录可有 `cached=true` |
| `tool.failed`（确定失败） | `call_id`、`tool`、`status="FAILED"`、`duration_ms`、固定 `error="TOOL_EXECUTION_FAILED"`；复用记录可有 `cached=true`，不透传原始错误 |
| `tool.failed`（沙箱结果不确定） | `call_id`、`tool="sandbox_execute"`、`status="UNKNOWN"`、`duration_ms`、固定 `error="TOOL_OUTCOME_UNCERTAIN"`、`outcome_uncertain=true`；没有 `cached` |
| `task.completed` | `status="COMPLETED"` 和完整的已校验 `result`，当前不是仅返回结果链接 |
| `task.failed/task.cancelled/task.expired` | 终态 `status` 与固定 `error`，不含原生异常正文 |

工具进度由同任务的只读工具或可信 Sandbox 台账及冻结授权名称投影。沙箱的 started / completed / failed 沿用已有 SSE 事件，内部 `tool.unknown` 映射为上表 `tool.failed` 的 UNKNOWN 分支；其他写工具不会因此进入应用事件。工具进度不公开源码、原始参数、stdout、完整工具结果、容器镜像或原生异常。预览始终未经校验，不能据此写入业务正式数据。事件事务提交后通知订阅读取 SQL 日志，复用现有本地/Redis 提示与有界轮询兜底。

客户端处理成功后保存 ID，按 ID 去重；普通订阅由该已提交 ID 恢复，持久消费者由数据库 ACK 水位恢复。过滤预览会造成序号间隔；跨任务、格式错误或超出水位的游标返回 `400 INVALID_EVENT_CURSOR`，跨应用及错误协议入口访问任务返回 `404 TASK_NOT_FOUND`。断订阅不取消任务，重连不重新执行。

收到终态事件后连接关闭；若游标已消费终态，重连得到不带 SSE ID 的 `task.snapshot` 后关闭。快照正文为 `{"task": <v2任务快照>, "result": <完成时的结果>}`，水位在其中的 `task` 内；它没有持久 envelope，不消耗 sequence，也不能追加为新文本。连接级 `stream.error` 同样无 ID，正文只有 `code/retryable`；可重试错误保留游标并退避，撤销或过期凭据应停止重连。心跳为每 15 秒的 SSE 注释。

v1/v2/v3 的 SSE 与应用 WebSocket 共享限额：每个 Gateway 最多 128 条、同应用跨 Gateway 最多 8 条、每条最长 300 秒；租约 30 秒，断开后释放或到期回收。慢客户端按需求读取，有界队列、续租、授权复核和时限不依赖持续消费。订阅握手计入应用请求频率，内部读取不重复收费。WebSocket 的握手和 JSON 消息形状见[应用 WebSocket 事件订阅](application-api.md#应用-websocket-事件订阅)。

公共事件读取同时限制每页 64 条及默认 262144 UTF-8 字节；字节截页立即继续读取，关闭预览只越过明确过滤的事件。编码 SSE 帧默认最多 131072 字节，待完成网络正文默认最多 524288 字节。存在尚未完成的 headers/body/trailer 写入且 30 秒没有完成进展会关闭该响应；没有未完成写入、仅等待模型内容时不触发此超时。连接关闭不取消任务，不能保证拥塞时还能发送 `stream.error`；普通订阅按最后成功处理的完整事件 ID 恢复，持久消费者重连仍从已提交的 ACK 恢复。配置及各层字节口径见 [SSE 字节预算与事件保留](application-api.md#sse-字节预算与事件保留)。

### 持久业务消费者与 ACK

首次成功订阅 `/api/v2/tasks/{id}/events?consumer=food-events&preview=false` 会注册该任务的消费者。`consumer` 必须匹配 `[a-z0-9][a-z0-9_-]{0,63}`：1–64 个小写字母、数字、下划线或短横线，首字符只能是字母或数字。同一业务处理链固定使用一个 ID，不按进程启动或连接次数生成新 ID；每任务最多 16 个消费者。首次注册时固定 `preview`，之后变更返回 `409 CONSUMER_OPTIONS_MISMATCH`。

同一任务、同一消费者共享数据库检查点，更换 Gateway、进程重启或同应用 Key 轮换都不重置它。重连从 `last_ack_seq` 之后开始，使用相同 `consumer` 和 `preview`，建议省略 `Last-Event-ID`；即使提供合法的该头部，也不能越过数据库 ACK 水位。该模式仍允许重复投递，同名消费者的多个连接不构成服务端独占分区或工作队列。

业务后端应先在自己的事务中完成领域校验、业务写入、事件 ID 去重及处理游标保存，再调用 ACK。ACK 是累计确认，表示该消费者已处理到指定可见事件的整个前缀；只确认成功提交的完整事件，不用网页接收位置或 `delivered_seq` 生成 ACK。事务提交后 ACK 请求失败，可以重发同一 ACK；崩溃重连遇到重复事件时，以业务侧去重记录避免重复写入。预览关闭造成的序号空洞无需补造事件；预览开启时，也不能把未校验文本直接当正式业务结果。

```sh
curl --no-buffer --fail-with-body \
  -H "X-API-Key: $STREAM_AGENT_API_KEY" -H 'Accept: text/event-stream' \
  "$STREAM_AGENT_URL/api/v2/tasks/$TASK_ID/events?consumer=food-events&preview=false"

curl --fail-with-body -H "X-API-Key: $STREAM_AGENT_API_KEY" \
  "$STREAM_AGENT_URL/api/v2/tasks/$TASK_ID/consumers/food-events"

# EVENT_ID 来自已完成业务事务的持久事件；此处使用 jq 生成正文。
jq -n --arg event_id "$EVENT_ID" '{event_id:$event_id}' | \
  curl --fail-with-body -H "X-API-Key: $STREAM_AGENT_API_KEY" \
    -H 'Content-Type: application/json' --data-binary @- \
    "$STREAM_AGENT_URL/api/v2/tasks/$TASK_ID/consumers/food-events/ack"
```

查询与 ACK 都需要 `tasks:read`，ACK 不要求 `Idempotency-Key`。正文只能有字符串 `event_id`，最多 1024 UTF-8 字节；重复字段、尾随 JSON、未知字段或非法 ID 均拒绝。重复或较旧的有效 ACK 返回当前检查点，不回退水位。跨任务、非正序号或超过该消费者读取水位的 ACK 返回 `400 INVALID_EVENT_ACK`；消费者尚未通过 SSE 注册时返回 `404 CONSUMER_NOT_FOUND`，超过注册上限返回 `429 CONSUMER_LIMITED`。

响应包含 `consumer_id`、`preview`、字符串 `last_ack_seq/delivered_seq/event_sequence/min_retained_sequence`，以及 `last_ack_event_id`；尚未 ACK 时后者为 `null`。`delivered_seq` 仅表示服务端已为该消费者取出日志页的最高可见序号，是 ACK 的上界，不证明 socket 已发送、客户端已收到或业务已提交。心跳、`task.snapshot` 与 `stream.error` 没有持久事件 ID，不能 ACK。

未 ACK 后缀会阻止保留清理越过最慢消费者的水位，消费者不会因断线、停用应用、撤销 Key 或长时间未连接自动失效；当前没有消费者删除或重置接口。应使用固定、少量的业务消费者并持续处理和确认。首次注册之前若历史已清理，返回 `410 EVENT_HISTORY_EXPIRED`，不能通过传入新的 `Last-Event-ID` 把残缺日志登记成可靠全量消费；需改用任务/结果快照核对业务状态。通用约定与参考客户端见[持久业务消费与 ACK](application-api.md#持久业务消费与-ack)，上述 v2 路由已纳入 [OpenAPI](api/agent-tasks-openapi.json)。

### 事件保留与过期恢复

V40 已实现终态公共事件清理：`AGENT_API_EVENTS_RETENTION_MS` 默认 604800000（7 天），0 暂停登记与清理。新终态的 `events_expires_at=finished_at+保留时长`；活动任务、关闭保留或尚待登记的历史终态仍为 `null`。历史终态首次登记采用当前数据库时间加完整保留时长，因此从旧版本的 `null` 变为截止时间时获得完整宽限期，不会刚升级就删除。已登记截止不会随配置修改自动延长；清理分批执行，截止只表示最早可删时间。

`min_retained_sequence` 为已删除最高序号加一，开始为 `"1"`，全部清空后为 `event_sequence+1`；最后水位和 revision 不回退。旧游标小于已删除最高序号时，握手返回 HTTP `410 EVENT_HISTORY_EXPIRED`，已连接后的读取则返回同码 `stream.error`、`retryable=false`；不传游标的从头重放同样受此约束。读取 `GET /api/v2/tasks/{id}` 替换本地状态，完成时另取 `/result`；随后普通订阅可用快照里的 `last_event_id` 收到终态 `task.snapshot` 后关闭，不重放已删预览。仍保留的边界可从 `min_retained_sequence-1` 继续读取。普通慢订阅不会阻止清理；已注册持久消费者则保护各自未 ACK 后缀，清理最多推进到所有消费者的最小 `last_ack_seq`。消费者模式不能用快照游标跳过未确认事件。

清理只删除公共事件，不删除任务、结果、幂等回执或原生审计；`task_expires_at/idempotency_expires_at` 仍为 `null`。v1 事件默认不清理，只有显式开启独立 `AGENT_API_EVENTS_V1_RETENTION_MS` 才采用相同机制。后续任务/结果/幂等的不同保留期尚未实现。

## 取消与 CAS

先读取任务快照的 `revision`，以非负安全整数提交；不要使用字符串，也不要用 event sequence 代替。下例需要 `jq`：

```sh
TASK_REVISION=$(curl --fail-with-body -H "X-API-Key: $STREAM_AGENT_API_KEY" \
  "$STREAM_AGENT_URL/api/v2/tasks/$TASK_ID" | jq -er '.revision')
jq -n --argjson revision "$TASK_REVISION" '{expected_revision:$revision}' > cancel.json
curl --fail-with-body -H "X-API-Key: $STREAM_AGENT_API_KEY" \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: cancel-calculation-001' \
  --data-binary @cancel.json "$STREAM_AGENT_URL/api/v2/tasks/$TASK_ID/cancel"
```

成功响应为 `{"command_id":"…","accepted_revision":3,"task":{...}}`。`accepted_revision` 是已提交状态的修订号。P1 直接通过事务取消，不广播 `task.cancelling`；已过期任务会持久终结为 `EXPIRED`。若任务已完成且提交了它的当前 revision，回执保留 `COMPLETED`，不会改写终态。

同任务、同幂等键及原正文重放原取消回执，回执中的快照是当时提交的状态；查询当前状态应另用 GET。回执重放先于 revision 检查。新命令的 revision 不匹配返回 `409 REVISION_CONFLICT`，即使任务已经完成；读取最新快照后若仍需取消，使用新键和新 revision。网络超时且结果未知时，使用原键及原正文核对，不直接换键。每任务最多保留 128 条取消命令回执，超过返回 `429 COMMAND_LIMITED`。

## 授权、错误与验证边界

Key 仅标识应用。撤销/到期会阻止之后的访问并关闭对应订阅，但不会仅因 Key 轮换自动取消已受理任务；同应用另一有效且有 scope 的 Key 可继续读取或控制。停用应用、撤销能力授权、停用 Agent 或收回其工具范围会在执行复核时阻断后续调用。目录缓存、工具结果缓存和冻结配置都不能绕过当前撤权。

取消会隔离旧执行者、停止后续工具调度，并尝试取消上游。已经发出的外部请求不能保证撤回，适配器仍必须受控、只读且正确处理超时。存在工具历史的进程故障不能通过自动从头执行来伪装续跑；P1 尚无执行 checkpoint 恢复或公开重试端点，业务消费检查点不改变此限制。

已处理的 HTTP 错误为 `application/problem+json`，含 `type/title/status/code/request_id`，当前不含通用 HTTP `retryable` 字段。常见错误：401 凭据无效；403 scope/能力/执行权限拒绝；404 不可见任务或关闭的功能；409 幂等、revision、能力协议冲突或无可领取结果；410 订阅游标所需历史已清理；413 正文过大；422 输入 Schema、特性或期限不符；429 配额；503 准入或数据库繁忙。429/503 带 `Retry-After: 1`。具体错误并不表示可以更换幂等键重试；错误路由、媒体类型等框架响应不保证上述形状。

本轮接入回归入口包括 `AgentTaskHttpTest`（真实 HTTP/SSE + Worker + 两个隔离业务的确定性模型夹具）、`ApiTaskEventsV2Test`（事件、回滚、隔离、撤权和大序号）、`AgentTaskToolPolicyTest`（工具契约及执行复核）。数据库夹具支持按配置选择 H2/MySQL；本轮执行使用 H2，没有执行 MySQL 回归。可在隔离测试环境执行：

```sh
mvn -B -Dfrontend.skip=true \
  -Dtest=AgentTaskHttpTest,ApiTaskEventsV2Test,AgentTaskToolPolicyTest test
```

事件治理的独立回归为 `ApiEventRetentionTest`（UTF-8 页预算、过期游标、分批并发清理、v1 兼容及 V40 迁移）、`SseFrameBudgetTest/CompatibleSseBudgetTest`（跨网络块的完整 SSE 帧预算）、`SseWriteGuardTest/SseTransportHttpTest`（待完成写入、停滞及真实传输关闭）。部署变量可用 `node --test scripts/api-deployment-config.test.mjs` 验证；该脚本不会读取运行 `.env`，也不启动容器。

持久业务 ACK 的回归入口为 `ApiEventConsumerTest`（注册、累计 ACK、保留保护、并发与隔离）及 `AgentTaskHttpTest` 的 v2 SSE/检查点/ACK 场景。它验证至少一次恢复和协议边界，不能代替业务服务自身事务及去重策略的验收。

2026-10-27 的 SSE 背压补强回归覆盖 155 个后端用例，失败、错误、跳过均为 0；重复执行的 HTTP 用例不重复计数。包括真实 TCP 停读、恢复、字节上限、HTTP/2 流隔离、编码缓冲区拒绝/取消时精确释放，以及 API/Worker、Redis 通知和 H2 迁移清理。部署配置另有 5 项通过。此次未运行 MySQL 或目标环境容量验收，也未重启演示服务。

这些夹具不等于 Food 家庭私有资源、真实模型规划质量、生产服务凭据、目标环境吞吐或新版本部署验收。Food 当前 v1 生成链路保持原协议；要试用 P1，应发布独立能力并接入服务级只读数据，先核对授权拒绝、工具事件、最终结果、取消竞争和断线恢复。
