# Agent 任务协议演进草案

状态：**P1 只读工具任务、固定图工作流和 [v3 三模式统一执行](../executions.md)已实现，默认关闭；v3 已有版本模板及有界动态协作。本文继续保留尚未实现的交互、资源与附加传输设计，不能把后续字段与状态当作已部署能力。** 当前实际接口见 [P1 / v2 指南](../agent-tasks.md)及 [v2 OpenAPI](agent-tasks-openapi.json)，工作流见[独立指南](../workflows.md)及[工作流 OpenAPI](workflows-openapi.json)；[v1 协议](../application-api.md)和 [v1 OpenAPI](openapi.json)保持原契约。代码实现、目标环境验收及运行实例启用分别记录。

P1 支持能力发现、任务创建/查询/结果/SSE、带 CAS 和幂等键的取消。任务只有 `QUEUED/RUNNING/COMPLETED/FAILED/CANCELLED/EXPIRED`，没有人工等待或 `CANCELLING`；工具限于显式 serviceScoped 只读注册。终态事件嵌入完整 `data.result`，预览没有分段 ID，快照为无 ID 的 `{task,result?}`。V40 已增加公共事件保留：v2 默认终态后 7 天、v1 默认不清理，旧游标可返回 410；V42 的显式 consumer ACK 会保留未确认后缀，任务与幂等记录仍不自动清理。固定图工作流通过独立 `/api/v2/workflows` 复用子任务，不扩展本文单任务状态机。下文其他期限、交互、写入、连接与资源仍是设计目标；有界动态协作以独立 v3 契约为准，实际保留语义见[现行接入指南](../application-api.md#sse-字节预算与事件保留)。

目标是让 Food 以及后续业务后端按同一任务协议接入中台。业务资源、用户关系和业务数据库仍由接入方管理；中台负责 Agent 执行、权限交集、等待与恢复、事件、结构化结果及可追踪的外部操作。总体阶段见[架构与实施计划](../agent-platform-plan.md)，内核改造约束见[执行约束](../framework-execution-constraints.md)。

## 1. 兼容边界与已实现基线

以下是当前源码事实，不是本文新增承诺：

| 事项 | 当前行为 | 本文拟议变化 |
|---|---|---|
| 应用身份 | `X-API-Key` 识别应用，独立 scope、能力授权和配额 | 复用身份；新增交互 scope 必须另行授权 |
| v1 能力 | 发布时要求专用 Agent 无工具、零历史，冻结能力版本及模型/执行配置 | v2 单独发布可执行工具任务的能力，不放宽 v1 发布约束 |
| 任务 | v1/P1 v2 均为 `QUEUED/RUNNING/COMPLETED/FAILED/CANCELLED/EXPIRED` | P2 才增加持久等待、取消中状态 |
| 结果 | 已校验结果；P1 v2 已分离中间轮次与最终 JSON | P2 再引入外部操作可信回执 |
| 传输 | REST 命令、持久 SSE 事件及续传 | v2 继续此组合；额外传输后置 |
| 原生会话 | `/ws` 使用原生会话凭据、命令、ACK 与重放 | `/ws` 不是应用任务 WebSocket，不可直接携带应用 Key 使用 |

源码基线：[TaskApiController](../../src/main/java/org/streamagent/gateway/api/TaskApiController.java)、[ApiTasks](../../src/main/java/org/streamagent/domain/access/ApiTasks.java)、[ApiTaskEvents](../../src/main/java/org/streamagent/domain/access/ApiTaskEvents.java)、[ApiAccess](../../src/main/java/org/streamagent/domain/access/ApiAccess.java)。

版本规则：

- 保留 `/api/v1` 的请求字段、状态集合、错误语义和无工具能力行为。不能让旧客户端突然收到等待审批的任务。
- 工具执行已进入 P1 `/api/v2/tasks`，新交互状态与继续语义仍为 P2 提案。能力版本独立于 HTTP 版本：`menu.review@3` 可以声明只支持任务协议 2；能力版本 `2` 不等于使用 `/api/v2`。
- 不自动把旧能力升级为工具能力。新增执行模式、工具、连接范围、输入或结果契约，需要发布新的不可变能力版本并授予应用。
- 各协议共用执行内核，但不保证跨 v1/v2 的同名幂等键去重。迁移客户端必须固定一次业务操作的入口；不能超时后换协议重新提交。
- 未实现特性不得出现在运行时能力广告中。此草案中的示例不能用于当前服务联调。

## 2. 能力声明与执行策略

已实现的 P1 `GET /api/v2/capabilities` 只列当前应用有权使用且启用的版本；详情同时返回输入/结果 Schema、协议版本、执行运行时描述、特性、工具策略和限制。对外运行时描述只陈述能力，不暴露 Java 类、提示词、Worker 地址或供应商凭据。

一个只读能力详情的当前最小示例（能力本身须先发布并授权）：

```json
{
  "id": "nutrition.review",
  "version": "3",
  "task_protocol_versions": ["2"],
  "execution_kind": "agent_task",
  "runtime": {"kind": "native", "version": "1", "features": ["structured_result", "tool_calling"]},
  "features": ["read_only_tools", "tool_progress"],
  "input_schema": {
    "type": "object", "additionalProperties": false,
    "required": ["ingredient_ref"],
    "properties": {"ingredient_ref": {"type": "string", "minLength": 1, "maxLength": 128}}
  },
  "result_schema": {
    "type": "object", "additionalProperties": false,
    "required": ["summary"],
    "properties": {"summary": {"type": "string", "maxLength": 2000}}
  },
  "tool_policy": {"mode": "read_only", "max_calls": 8, "max_parallel_calls": 1},
  "interaction_kinds": [],
  "limits": {"max_task_seconds": 300, "max_interaction_seconds": 0}
}
```

特性分阶段开放：已实现的 P1 为 `read_only_tools/tool_progress`；P2 为 `human_input/approval/write_tools/connections`；P3 为 `context/attachments/artifacts/skills`。未知描述字段可忽略；客户端不得因忽略未知特性就默认拥有它。创建请求的 `required_features` 必须全部可用，否则拒绝受理；服务也不能在执行中临时启用未声明特性。

`interaction_kinds` 声明能力可能要求的 `INPUT/APPROVAL/CONNECTION_SETUP`。创建请求必须通过 `accepts_interactions` 明确支持全部可能类型；缺失按空数组处理，需要交互的能力不能向不支持的接入端下发等待任务。P1 两侧均为空数组。

工具策略是发布时冻结的执行约束，实际执行权限仍取交集：

```text
能力版本工具白名单及版本
∩ 原 Agent 配置
∩ 应用授权
∩ 当前主体/业务资源授权
∩ 连接允许范围
∩ 部署允许范围
```

工具由可信注册方声明 `READ_ONLY` 或 `WRITE`、输入/结果 Schema、版本、超时和结果脱敏规则，不由模型或客户端请求自报。P1 仅启用已授权的只读工具；公开工具名称和说明不构成调用授权。动态发现也必须先按同一授权交集过滤，调用时再次检查。工具名称、版本、配置摘要和预算写入任务快照；停用、撤权以及连接失效实时生效，快照不能永久保留被撤销的权限。

P1 只复用部署预置的只读适配器与服务凭据，访问应用获授的服务级数据或预登记资源白名单。上述示例查询公共营养数据；Food 家庭私有库存、用户级工单不能仅凭输入的资源编号开放，需待 P2 的用户范围与连接授权。新增公开连接配置不是 P1 的前置依赖，也不能提前借部署凭据绕过用户权限。

模型上下文可以包含执行所需、已授权且有大小限制的工具输入与输出；不得包含凭据或越权数据。对模型授权的数据仍不应直接原样广播到日志/SSE：公开进度与业务前端各自按接收方范围输出脱敏投影。

P2 默认所有外部写操作都需要针对具体动作的批准；租户如要允许应用自动批准，必须有单独、可审计的策略，不能从 `tasks:create`、已有 API Key 或工具描述中推导。审批通过后若工具版本、主体、连接、资源目标或参数摘要变化，需要新的交互修订，不能复用旧批准。

Schema 和输入体积沿用现有受限本地校验器，不允许远程引用；v2 放宽大小、期限或预算必须另行评审。P1 继续现有任务时间硬上限。P2 如需更长人工等待，需同时实现总期限、等待配额和清理策略，不是把现有 `generationSeconds` 拉长。

## 3. 应用、最终用户与连接凭据

### 3.1 应用 Key 的职责

沿用 HTTPS 和唯一 `X-API-Key`；Key 只证明哪个应用在请求，不证明某个业务用户已登录、已点击同意或有权修改某资源。`business_reference`、输入中的用户/家庭/订单编号均是数据，不是平台权限来源。应用后端必须执行自己的登录验证与资源 ACL；平台工具适配器也必须验证实际资源范围。

Key 轮换遵循当前边界：撤销或到期阻止该凭据之后的提交、读取、订阅和交互回复，**不因最初提交 Key 被轮换而自动取消已受理任务**。同一应用的另一有效 Key 具备相应 scope 时可读取、取消或回复；回复还必须通过该交互的审批主体策略。

执行撤权通过应用停用、精确能力授权撤销、工具/连接授权撤销或取消任务生效。Gateway、继续事务和工具派发前都复核相关授权；撤权不能撤回已经送达外部系统的操作。订阅期间仍持续复核当前订阅 Key，不把握手成功视为永久授权。

### 3.2 最终用户可信边界（P2 拟议）

当前源码 V53 已先落地[受信应用后端委派](../application-delegations.md)：管理员显式信任持 API Key 的业务后端声明其应用内用户，并按精确资源白名单签发持久 `delegation_id`；任务执行与回复复核该授权。它不实现下述独立签名证明，也不把平台任务读取改成用户级授权。下文 `X-Subject-Assertion`、签名校验及终端用户访问约束继续作为独立增强方案，不能用于当前联调。

P1 只支持应用服务主体，不声称实现跨业务用户的委派权限。P2 区分“应用自身批准”和“应用后台证明的用户批准”，策略明确允许哪一种；不存在身份时不得降级成应用批准。

用户范围建议采用单独的 `X-Subject-Assertion`，由预登记的业务身份签发方签名。校验包括固定 issuer、签名密钥、绑定当前应用的 audience、非空 subject、短时有效期；issuer 和密钥来源由平台管理，不能取请求里的 URL。初始有效期上限建议 5 分钟。签名私钥与应用 API Key 独立；原生 JWT/登录 Cookie 不被自动解释成外部业务用户。

此证明表示平台信任业务后端已经核实用户，不等同于用户本人独立签名。交互批准还必须绑定任务、交互 ID、交互修订号和动作摘要；不能拿一个用户身份证明批准任意动作。若业务要求独立于应用后台的审批人证明，应先接入相应企业身份和审批系统，再开放该策略。具体签名算法白名单、密钥轮换和身份映射为 P2 实施前必审项，不能仅添加一个 `user_id` 字段宣布完成。

主体按 `(应用 ID, issuer, subject)` 隔离；不得由证明覆盖平台租户或内部 `api:`/`api-control:` 命名空间。任务固定其可信主体，后续普通读取和回复须满足任务的用户范围；应用级后台代管读取需显式授权。更换主体不能继续同一任务。

### 3.3 connectionId 与敏感输入（P2 拟议）

协议字段使用 `connection_id`，它是平台登记的连接引用，不是 Secret，也不是新的登录凭证。连接记录绑定应用、可选最终用户、连接器/目标范围、授权范围、启停与凭据版本；仅知道 ID 不能使用连接。

- 应用 API Key 用于访问中台；上游 API Key、OAuth token、数据库密码由连接凭据存储管理，不能把二者复用。
- 连接只能通过独立的受信配置/OAuth 通道建立。管理操作沿用管理员身份和 CSRF；用户连接流程绑定对应用户、连接器和一次性配置事务。本文不定义可提交任意上游 Secret 的任务接口。
- 任务请求只引用 `connection_id`，模型只见允许使用的工具及必要的脱敏状态。派发由连接器代理注入凭据，禁止把任意 URL 与认证头交给模型决定。
- `CONNECTION_SETUP` 交互只描述缺少什么连接及绑定的配置事务。普通交互响应只提交已完成配置的连接 ID；中台复核真实配置状态、目标与权限，不能相信客户端的 `connected:true`。
- 密码、验证码、OAuth code、token、配置提交值不进入普通 task input、interaction response、SSE/WS、预览、模型上下文、审计正文或错误详情。普通事件最多提供不透明配置请求 ID 和状态；配置入口另行鉴权，不携带可复用 Secret。

## 4. 接口与创建请求：P1 实现和 P2+ 提案

下表 P1 路由已实现，默认关闭；P2/P3 路由与新增 scope 尚未实现。控制面发布与任务接口分开，实际 P1 管理请求见[接入指南](../agent-tasks.md)。

| 方法与路径 | scope | 阶段与用途 |
|---|---|---|
| `GET /api/v2/capabilities`、`GET /api/v2/capabilities/{id}?version=...` | `capabilities:read` | P1 已实现：授权能力及特性描述 |
| `POST /api/v2/tasks` | `tasks:create` | P1 已实现：受理任务，必填 `Idempotency-Key` |
| `GET /api/v2/tasks/{id}` | `tasks:read` | P1 已实现：任务权威快照 |
| `GET /api/v2/tasks/{id}/events` | `tasks:read` | P1 已实现：SSE 与续传 |
| `GET /api/v2/tasks/{id}/result` | `tasks:read` | P1 已实现：已校验最终结果 |
| `POST /api/v2/tasks/{id}/cancel` | `tasks:cancel` | P1 已实现：带 `expected_revision` 和幂等键的取消命令 |
| `GET /api/v2/tasks/{id}/interactions` | `tasks:read` | P2：任务所属交互的脱敏快照 |
| `POST /api/v2/tasks/{id}/interactions/{interaction_id}/responses` | `tasks:respond`（新增） | P2：带修订号和幂等键的回复 |
| `GET /api/v2/tasks/{id}/receipts` | `tasks:read` | P2：外部操作已知回执及 UNKNOWN 状态 |
| `POST /api/v2/attachments` | `attachments:create`（新增） | P3：登记元数据并领取受限上传指引，不接受任意源 URL |
| `GET /api/v2/attachments/{id}` | `attachments:read`（新增） | P3：已授权附件元数据与就绪状态 |
| `GET /api/v2/artifacts/{id}`、`GET /api/v2/artifacts/{id}/content` | `artifacts:read`（新增） | P3：产物元数据与鉴权下载 |

创建体仍必填 `capability_id`、`capability_version`、对象型 `input`，保留现有受限 `business_reference`。P1 已接受 required_features、空 accepts_interactions 和 deadline_seconds；其余字段仍是提案，未支持字段会拒绝：

| 字段 | 默认与约束 |
|---|---|
| `required_features` | P1 已实现；默认 `[]`，仅接受 read_only_tools/tool_progress |
| `accepts_interactions` | P1 只接受缺省或空数组；P2 才要求覆盖能力声明的交互 |
| `deadline_seconds` | P1 已实现，1–300 整数；只能缩短当前能力、应用与执行配置上限 |
| `connection_ids` | P2；只允许任务主体有权使用且与工具匹配的连接 |
| `attachment_ids` | P3；只引用同一应用/主体可读、上传完成且校验通过的附件 |
| `context_id` | P3；单独授权的不透明上下文 ID，不是原生 Session 恢复凭据 |

未知请求字段返回 `UNKNOWN_FIELD`。客户端不能指定内部 Run/Session ID、执行 epoch、租户、模型端点或任意工具清单。发布时冻结的策略和动态授权决定实际执行范围。

创建成功返回 `202 Accepted`、`Location` 和任务快照；它仅表示持久受理，不表示工具已经运行。快照至少包含 `id/status/revision/capability_id/capability_version/created_at/deadline/result_status/error/business_reference/links`，P1 已增加事件水位及值为 null 的保留期限字段；等待交互摘要和外部操作状态摘要尚未实现。时间均为 UTC epoch 毫秒；`revision` 是非负安全整数。

## 5. 任务与交互状态机（等待与取消中状态为 P2 提案）

### 5.1 任务

| 拟议状态 | 进入条件与下一步 |
|---|---|
| `QUEUED` | 已受理或已持久接受继续命令，等待 Worker |
| `RUNNING` | 当前 fenced Worker 执行模型/工具步骤 |
| `WAITING_FOR_INPUT` | 已持久保存 `INPUT` 或 `CONNECTION_SETUP` 交互及继续检查点 |
| `WAITING_FOR_APPROVAL` | 已持久保存具体写操作的批准请求，尚未派发该操作 |
| `CANCELLING` | 取消命令已提交，正在终止在途执行并归并操作状态 |
| `COMPLETED` | 最终结果校验通过；要求执行的外部写均有可确认的成功回执 |
| `FAILED` | 执行、结果校验、拒绝批准或外部操作失败；含外部结果不确定的情况 |
| `CANCELLED` | 取消已收口，不代表已送出的外部操作被回滚 |
| `EXPIRED` | 总 deadline 或等待期限到达后收口，不代表外部操作未发生 |

四个终态 `COMPLETED/FAILED/CANCELLED/EXPIRED` 不再变回运行状态。回复成功使等待态转为 `QUEUED`，执行点来自持久 continuation。没有公开“把失败任务变回运行”的通用重试端点；重新开展业务操作必须经过业务去重和已知副作用核对。

`revision` 仅在状态、交互决策或会改变后续执行的权威事实变化时递增；文本片段和心跳不使其递增。响应中的修订号用于 CAS，不是事件游标。`CANCELLING` 禁止继续派发工具；在途效果核对受独立的收口时限约束，不无限等待供应商响应。

取消和过期必须先在同一事务保存终结意图：数据库时间尚未到期且取消先被接受，最终为 `CANCELLED`，维护延迟跨过 deadline 不改成过期；到期事实先成立则收口为 `EXPIRED`。已经完成的任务返回原终态。外部效果不确定时保留 UNKNOWN，而不因取消收口超时声称没有副作用。

### 5.2 交互

P2 首版每个任务最多一个待处理交互，不实现并行审批树。交互包含：`id/task_id/kind/revision/status/expires_at`、可信宿主生成的说明、受限响应 Schema、允许回复的主体策略；批准类另有工具/资源摘要与 `action_digest`。审批视图须展示作出决定必需的动作、资源、预期业务版本及关键变更，按审批人权限过滤；不能只展示模型生成的概述或不可读摘要。普通进度事件不广播这份详细动作视图。不返回凭据、完整提示词或审批人无权读取的数据。

交互状态为 `PENDING/RESOLVED/REJECTED/EXPIRED/CANCELLED/SUPERSEDED`。`INPUT` 或连接配置成功进入 `RESOLVED`；批准拒绝进入 `REJECTED`，默认使任务 `FAILED/APPROVAL_REJECTED`。业务若要拒绝后改方案，应作为另一个明确设计的能力版本，不能在拒绝后悄悄照常执行。

同一等待步骤重新生成表单或动作摘要时递增交互 `revision`，旧内容失效；换成另一个步骤时旧交互 `SUPERSEDED` 并创建新 ID。客户端提交 `expected_revision` 必须匹配当前交互修订。批准体还须回显 `action_digest`，只批准 Host 已保存的那个动作，不能携带替换参数。

## 6. 幂等、CAS、取消竞争与恢复

### 6.1 命令去重

- `Idempotency-Key` 沿用 1–128 个字母、数字或 `_.:-`。创建去重范围为 `(应用, v2.create, key)`；交互回复为 `(应用, 任务, 交互, response, key)`；取消为 `(应用, 任务, cancel, key)`，不与 v1 共用命名空间。
- 请求指纹覆盖完整业务请求和规范化可信主体；对象属性排序、数组顺序保留。证明 token 的刷新时间或签名不同不应改变相同主体的业务指纹。禁止重复 JSON 属性；不接受客户端自报请求哈希作为事实。
- 同范围、同键、同指纹返回原命令回执，不重复受理、批准、继续或预留预算；同键异体返回 `409 IDEMPOTENCY_CONFLICT`。
- 只有成功持久提交的命令产生可重放的成功回执；格式、授权或 CAS 拒绝不能被记录为“已批准”。读取新修订后有意改变请求属于新命令，使用新键；网络超时且提交是否成功不明时仍用原键和原正文核对。
- 先验证当前 Key、scope 和资源归属，再查已有命令回执；已有回执的重放先于 CAS。这样第一次提交成功但响应丢失后，不会因为状态已改变而把同一命令误报为失败。重放不重新执行撤销过的授权动作。
- 命令回执记录原 `command_id/accepted_revision`；可以另带当前任务快照，明确它不是当时状态。重放与新的执行授权分开：新命令仍检查当前能力、工具和审批主体策略。

### 6.2 原子边界（交互与取消中状态为 P2 设计）

交互创建必须在同一事务保存任务等待态、交互、下一步所需检查点和公共事件。交互回复在短事务内锁定任务及交互，复核未终结、未到期、修订、主体和动作摘要，再持久保存决策、关闭交互、创建唯一 continuation 并追加事件。只有提交后的 continuation 能被 Worker 领取，不能由 HTTP 线程直接接着调用工具。

`INPUT` 回复还须通过冻结的响应 Schema，`CONNECTION_SETUP` 必须核实配置完成；这些检查失败时交互保持待处理。审批回复不接收替换工具参数。Schema 校验和确认不调用外部业务写接口，也不跨等待持有数据库锁。

取消请求使用任务 `expected_revision`；交互回复使用交互 `expected_revision`，不要求客户端猜测随进度变化的任务修订。两种命令都在同一任务状态锁/CAS 边界仲裁：

| 竞争 | 确定结果 |
|---|---|
| 两个设备回复同一交互 | 同一幂等命令重放；不同命令只能一个成功，其余返回已处理或修订冲突 |
| 等待超时与回复 | 用事务中的数据库时间判断；`now >= expires_at` 不再接受回复 |
| 取消先提交，回复随后到达 | 不创建 continuation，返回 `TASK_NOT_RESPONDABLE` |
| 回复先提交，取消随后到达 | 旧任务 revision 的取消先返回冲突；客户端读取快照后可重新请求取消，阻止尚未派发的 continuation；Worker 派发前仍复核取消/授权/epoch |
| 完成与取消 | 同一权威事务选定结果；P1 新取消命令先检查 revision，旧 revision 返回冲突，当前 revision 返回已有终态；取消先提交则旧 Worker 不能提交成功 |

等待期间释放 Worker 执行租约、线程和模型/工具并发名额；仍计入未终结任务数，并设独立等待数量上限。总 `deadline` 从受理开始，不因输入、批准或重连而延长；交互期限取配置等待上限与任务剩余期限的较小值。等待逾期由维护任务持久化，而不是 GET 时临时计算一个终态。

任务已用 token 和累计工具调用次数跨等待继续累加。进入等待时结清当前尝试的用量并释放未消耗的执行预留；恢复时按当前应用额度和任务剩余预算重新准入，不能因跨日、换 Worker 或新的 continuation 获得一份新的任务预算。重启与重复回复不得重复释放或重复预留。

### 6.3 崩溃恢复与外部写

恢复依据是检查点、唯一 continuation、工具调用账本及 execution epoch。检查点保存冻结配置引用、必要会话状态、已完成步骤及待执行动作摘要，避免重新从头规划并重复已做的工具操作。审批通过的事实持久化，进程重启后不要求用户为同一已确认动作重复批准；但恢复时仍检查当前授权与动作绑定。

外部写至少记录不可变 `operation_id`、连接/工具版本、参数摘要、业务幂等键以及 `NOT_DISPATCHED/IN_FLIGHT/APPLIED/REJECTED/UNKNOWN`。操作身份来自业务服务预登记的操作，或由可信执行端与已验证业务操作建立持久映射；同一业务操作跨任务仍引用原身份，不因新 Run 生成新键。业务服务约束该身份的主体、资源、动作及载荷，并在同一事务保存效果和回执。模型可引用已授权操作，但不能自行生成随机操作身份绕过去重。

批准固定不可变动作。恢复后由确定性步骤核对动作摘要、业务版本、当前授权及已有回执，再执行该动作；不重新让模型改写参数或决定重复执行。后续模型可根据已验证回执生成最终对象。实际写入与已批准版本不一致时必须重新准备并批准，而不是默默覆盖业务新状态。

超时、连接中断或 Worker 崩溃发生在写入可能已送达之后时，状态是 `UNKNOWN`：**不自动重发，不通过重新批准或换任务绕过**。先查询支持的业务回执接口或由有权限的人员核对；只有确认未执行后，才可依据明确策略创建后续操作。没有查询能力的连接器不能承诺自动恢复或 exactly-once。

一般任务以 `FAILED/EXTERNAL_EFFECT_UNKNOWN` 收口；若取消或期限终态已先提交则保持 `CANCELLED/EXPIRED`，但回执及快照仍明确 `UNKNOWN`，提示人工核对。迟到的、经验证的业务回执可追加到操作账本，不将终态改回 `COMPLETED`，也不替换已公布的最终结果。取消成功只证明平台停止后续执行，不证明外部写未发生。

原生 `RECOVERY_REQUIRED` 是租约恢复无法安全自动重启的执行状态，**不是人机批准请求**。不得映射为 `WAITING_FOR_APPROVAL`，也不得用 `run.retry` 冒充批准后继续。当前自动恢复只覆盖零输出、零工具历史等安全条件；持久交互需单独实现上述 continuation，不是放宽原判断。

## 7. 事件、续传和保留（基础事件已实现；交互和完整记录清理为提案）

v2 与 v3 持久事件已采用统一 envelope，v1/v2/v3 的 SSE / 应用 WebSocket 共用持久源与可选业务 ACK。当前 v2/v3 公共事件默认保留 7 天，v1 默认不自动清理；完整契约见[任务协议](../agent-tasks.md)与[父进度](../executions.md#父任务事件与恢复)。以下 interaction 事件仍是后续提案，不是当前可用事件或 v1 payload：

```text
id: 6e90dc9a-a7d9-4871-9d55-f0327c1e117b:7
event: interaction.required
data: {"protocol_version":"2","event_id":"6e90dc9a-a7d9-4871-9d55-f0327c1e117b:7","task_id":"6e90dc9a-a7d9-4871-9d55-f0327c1e117b","sequence":"7","task_revision":3,"occurred_at":1800000002000,"type":"interaction.required","data":{"interaction_id":"in_01","kind":"APPROVAL","revision":1,"expires_at":1800000122000,"action_digest":"sha256:example-action-digest"}}

```

`sequence` 使用十进制正整数字符串，避免跨语言整数精度损失；只在同一任务内递增。`event_id` 为 `<任务 ID>:<sequence>`，是去重和恢复位置，不是鉴权凭据。状态、结果及事件在同一事务提交；Redis/内存通知只负责唤醒，数据库日志是权威来源。事件投递至少一次，消费端按 ID 去重，不承诺每个网络连接只收到一次。

事件类型初始限定为：

| 拟议事件 | 内容边界 |
|---|---|
| `task.accepted/task.running/task.queued` | 执行状态；queued 可说明从等待继续，不代表重新生成 |
| `tool.started/tool.completed/tool.failed` | 不透明调用 ID、公开工具名、脱敏进度、结果分类和耗时；不直接序列化内部 ToolResult |
| `task.preview` | P1 已有 delta 与 validation=UNVALIDATED，没有分段 ID；分段为后续扩展，不是隐藏推理或完整内部提示词 |
| `interaction.required/interaction.resolved/interaction.closed` | 交互 ID、类型、修订与状态；不广播用户输入值或连接配置提交值 |
| `task.cancelling` | 取消已受理 |
| `task.completed/task.failed/task.cancelled/task.expired` | P1 成功嵌入完整 data.result，其余为状态与固定错误码；结果引用和外部效果摘要为后续扩展 |
| `operation.receipt` | 经验证的脱敏业务回执变化，包括迟到确认；不能把它当作重新执行指令 |

SSE 心跳继续使用注释、不带 ID。不带 ID 的连接级 `task.snapshot` 和 `stream.error` 不占 sequence；v3 升级基线 `task.snapshot` 带 ID，属于需要去重和可选 ACK 的持久事件；`stream.error` 含固定 `code/retryable`，不暴露原始异常。未知事件类型在通过 envelope 基本校验后可忽略并保存游标；未知任务状态不能猜成终态，应查询详情并提示协议不兼容。

客户端处理成功后保存游标，以唯一 `Last-Event-ID` 请求其后事件；预览或其他可选投影被过滤时序号可有间隔。跨任务/格式错误/超过当前水位返回 `400 INVALID_EVENT_CURSOR`，跨应用或用户范围不可见返回 404。断订阅不取消任务，换 Gateway 或重启不重置 sequence。

完整保留治理仍拟议为：公共事件保留策略与已发布承诺绑定，任务快照与最终结果至少 30 天、创建/响应/取消幂等墓碑至少 90 天，均从首次终结计算。这些任务及墓碑清理要求尚未实现；当前公共事件清理以实际协议文档为准。活跃任务的日志和命令记录不按时间提前清理；未核清的外部操作回执也不能按普通任务 TTL 自动删除。受理时固定保留时长策略，快照返回 `events_expires_at/task_expires_at/idempotency_expires_at`，终结前这些绝对期限为空。策略只能延长已作出的保留承诺，不能在重连过程中悄悄缩短。

活跃日志不裁剪不等于不限量：能力和部署必须约束任务事件数、事件总字节、结果大小和等待任务数量。达到上限前停止新增模型/工具步骤，保留提交固定失败码 `EVENT_BUDGET_EXCEEDED`、终态及回执所需空间；不能丢掉中间日志却声称连续可恢复。未核清操作的长期保留纳入应用存储配额并告警，不能靠自动删除 UNKNOWN 释放空间。

日志被裁剪后，过旧游标返回 `410 EVENT_HISTORY_EXPIRED` 及当前权限下可访问的快照链接，不能返回空流伪装已经追上。快照在同一一致读边界返回任务、待处理交互、结果/回执引用和 `last_event_id/event_sequence/min_retained_sequence`。v2 消费端可用快照替换本地投影，再从其水位继续；缺失的预览不可恢复，不把快照追加成新文本。此水位恢复是 v2 明确语义，不改变 v1 无 ID 快照的既有处理约定。

终态任务重连仍先补发所给游标之后已保留的事件，包括迟到的 `operation.receipt`，追平本次读取水位后返回快照并关闭；没有新事件时直接返回快照。不保持无限期连接，后续核对可再次订阅或查询 `receipts`。任务详情清理后，同范围同键同指纹的创建重放在墓碑仍在时返回 `410 TASK_RECORD_EXPIRED`，不新建任务；同键异体仍为幂等冲突。墓碑也过期后平台不再保证去重，业务方必须使用永不复用的操作键并保留自己的回执。

## 8. 预览、最终结果、业务回执与产物

三个事实必须分开：

1. **预览**是过程展示。中间模型轮次、工具进度和文本片段可能被修订或最终失败，不能直接落业务库。
2. **最终结果**是平台按该能力版本的 Schema 校验通过的完整对象。v2 只收集最后一个不再提出工具调用的模型轮次作为结果候选；不能把工具前后的多轮文字拼成 JSON。响应包含 `task_id/capability_version/schema_hash/validation/data`，`validation=VALIDATED` 只证明平台结构校验通过。
3. **业务回执**来自实际执行业务操作的系统，按 `operation_id` 记录 `APPLIED/REJECTED/UNKNOWN`、不透明回执 ID 和验证时间。模型说“保存成功”、HTTP 202、平台任务受理、用户点击批准，都不是业务已落库证明。

能力声明仅生成建议时，`COMPLETED` 不意味着 Food 已保存菜单；Food 领取最终结果后仍需自己的字段归一化、业务校验和幂等写入。声明包含外部写入时，平台完成需要所要求写操作的明确成功回执；若部分成功后另一步失败，任务 `FAILED` 并保留部分回执，不能隐去已发生的操作。跨系统不承诺分布式事务。

写入型能力发布时同时固定结果字段与可信回执的绑定。`menu_id/receipt_id` 等权威业务字段必须由实际操作的已验证回执确定性投影，或在完成前逐项核对；模型只生成允许的说明字段。模型声称回执 B 而实际是 A 时不能仅凭 Schema 通过就完成，应按发布策略用 A 组装结果，或以 `RESULT_RECEIPT_MISMATCH` 失败并保留 A。已成功写入不能因结果组装失败再执行一次。

P3 附件与产物都使用不透明 ID。附件元数据至少包括归属、大小、声明 MIME、内容摘要、上传/扫描状态与期限；任务受理引用时校验归属，真正消费前再次校验就绪与权限。产物记录任务、类型、媒体类型、大小、摘要、Schema 或格式版本和期限，引用不会自动授予跨应用访问权。

事件只携带元数据和 ID，不塞大块二进制、不返回宿主文件路径、原生恢复 token 或永久可公开 URL。下载每次鉴权；若后续采用临时签名链接，必须限定对象、用途和短期限，不让模型自行构造下载地址。上传完整性、体积限制和内容检查完成前，附件不能进入模型/工具。附件和产物 API 也不等于完成上下文记忆或 Skill 执行能力。

## 9. 错误与客户端处理（含尚未实现的扩展）

P1 HTTP 错误实际包含 `type/title/status/code/request_id`，没有 HTTP `retryable`；连接级 stream.error 已有 code/retryable。后续提案才为 HTTP problem 增加 retryable；需要恢复时可增加相对 `snapshot_url` 或当前修订号。不可见资源不返回其他应用的状态、修订或链接。下表是实现目标，**不是当前服务已支持的完整错误集合**。

| HTTP / code | 客户端动作 |
|---|---|
| 400 `UNKNOWN_FIELD/INVALID_REQUEST/INVALID_EVENT_CURSOR` | 修正请求，不自动重放坏参数 |
| 401 `INVALID_API_KEY/INVALID_SUBJECT_ASSERTION` | 修复凭据；刷新主体证明不改变操作幂等键 |
| 403 `SCOPE_DENIED/FEATURE_NOT_GRANTED/SUBJECT_DENIED` | 申请授权；不能降级主体或更换连接绕过 |
| 404 `TASK_NOT_FOUND/INTERACTION_NOT_FOUND/CONNECTION_NOT_FOUND` | 停止访问；也用于隐藏跨范围资源 |
| 409 `IDEMPOTENCY_CONFLICT` | 保留原操作记录，人工或业务逻辑核对请求差异 |
| 409 `REVISION_CONFLICT/INTERACTION_ALREADY_RESOLVED/INTERACTION_STALE/TASK_NOT_RESPONDABLE` | 读取快照；不得以新键自动批准新动作 |
| 409 `RESULT_NOT_READY/TASK_HAS_NO_RESULT` | 前者等待事件，后者读取终态原因 |
| 409 `CONNECTION_NOT_READY` | 进入已授权的独立配置流程，不把凭据填到任务里 |
| 410 `INTERACTION_EXPIRED/EVENT_HISTORY_EXPIRED/TASK_RECORD_EXPIRED/ARTIFACT_EXPIRED` | 按类型读取可用快照或告知记录过期；不重新执行业务操作 |
| 413 `INPUT_TOO_LARGE/ATTACHMENT_TOO_LARGE` | 缩小内容或使用允许的引用 |
| 422 `INPUT_SCHEMA_INVALID/RESPONSE_SCHEMA_INVALID` | 修正输入或回复；不自动重生成 |
| 422 `FEATURE_UNSUPPORTED/INTERACTION_UNSUPPORTED` | 该版本或接入端不能完成请求，显式升级或换经授权的能力 |
| 429 `QUEUE_LIMITED/WAITING_LIMITED/STREAM_LIMITED/RATE_LIMITED` | 遵守 `Retry-After`，同一命令保持原键 |
| 503 `SERVICE_BUSY` | 有界退避；提交结果未知时仍用原键重试查询受理结果 |

任务终态错误码另包含 `RESULT_SCHEMA_INVALID/RESULT_RECEIPT_MISMATCH/APPROVAL_REJECTED/INTERACTION_DEADLINE_EXCEEDED/TASK_DEADLINE_EXCEEDED/AUTHORIZATION_REVOKED/EXTERNAL_EFFECT_UNKNOWN/EVENT_BUDGET_EXCEEDED`。它们通过任务和事件读取，不对应创建请求的 HTTP 错误；结果校验失败后查询结果返回 `TASK_HAS_NO_RESULT`。

网络重试只恢复同一个平台命令，不是重试外部业务副作用。`EXTERNAL_EFFECT_UNKNOWN` 一律不自动重放写操作；客户端也不能收到它后自动换幂等键重新提交整个任务。

## 10. 一次 v2 提交、批准与完成示例（P2 拟议，未实现）

假定管理员已发布 `menu.save@4`：允许一个受控写工具，最终结果 Schema 要求字符串 `menu_id` 和 `receipt_id`，两个字段均绑定保存操作的可信回执；特性为 `approval/write_tools/connections`。应用拥有该版本、连接 `conn_menu` 及必要 scope，审批策略允许应用后台明确批准。该示例不是独立最终用户审批的证明。

提交（`X-API-Key` 留在业务后端；示例只用占位符）：

```http
POST /api/v2/tasks
Content-Type: application/json
X-API-Key: <application-key>
Idempotency-Key: menu-save-request-123

{"capability_id":"menu.save","capability_version":"4","input":{"menu_ref":"draft-123"},"business_reference":{"request_id":"food-123"},"required_features":["approval","write_tools","connections"],"accepts_interactions":["APPROVAL"],"connection_ids":["conn_menu"],"deadline_seconds":300}
```

返回 `202` 与 `/api/v2/tasks/6e90dc9a-a7d9-4871-9d55-f0327c1e117b`。应用订阅其 `/events`；准备写入时收到第 7 节的 `interaction.required`，再读取 `/interactions` 获得待处理条目：

```json
{
  "items": [{
    "id": "in_01", "task_id": "6e90dc9a-a7d9-4871-9d55-f0327c1e117b",
    "kind": "APPROVAL", "revision": 1, "status": "PENDING",
    "expires_at": 1800000122000,
    "summary": "保存草稿 draft-123 对应的菜单",
    "action": {
      "tool": "menu_save", "operation_id": "menu-save-food-123",
      "resource": {"kind": "menu_draft", "id": "draft-123", "expected_version": "9"},
      "change": "按已冻结的第 9 版草稿创建菜单"
    },
    "action_digest": "sha256:example-action-digest",
    "approver_policy": "application",
    "response_schema": {
      "type": "object", "additionalProperties": false, "required": ["decision"],
      "properties": {"decision": {"enum": ["APPROVE", "REJECT"]}}
    }
  }]
}
```

应用取得符合其业务要求的确认后回复；传的是已保存动作的摘要，不能替换菜单参数：

```http
POST /api/v2/tasks/6e90dc9a-a7d9-4871-9d55-f0327c1e117b/interactions/in_01/responses
Content-Type: application/json
X-API-Key: <application-key>
Idempotency-Key: food-123-approval-1

{"expected_revision":1,"action_digest":"sha256:example-action-digest","response":{"decision":"APPROVE"}}
```

返回 `202` 的命令回执和当前任务快照。之后按已提交顺序出现 `interaction.resolved`、`task.queued`、`task.running`、脱敏工具事件与 `operation.receipt`。确定性步骤保存已批准动作，平台用可信回执投影权威字段；最后模型轮次的结果候选完成字段核对及 Schema 校验后，才出现终态：

```text
id: 6e90dc9a-a7d9-4871-9d55-f0327c1e117b:14
event: task.completed
data: {"protocol_version":"2","event_id":"6e90dc9a-a7d9-4871-9d55-f0327c1e117b:14","task_id":"6e90dc9a-a7d9-4871-9d55-f0327c1e117b","sequence":"14","task_revision":7,"occurred_at":1800000030000,"type":"task.completed","data":{"status":"COMPLETED","result_status":"VALIDATED","result_url":"/api/v2/tasks/6e90dc9a-a7d9-4871-9d55-f0327c1e117b/result","external_effects":"APPLIED"}}

```

结果接口返回：

```json
{"task_id":"6e90dc9a-a7d9-4871-9d55-f0327c1e117b","capability_version":"4","schema_hash":"sha256:example-schema-digest","validation":"VALIDATED","data":{"menu_id":"menu-456","receipt_id":"receipt-789"}}
```

摘要中的 `example-*` 仅表示示例占位符；实际摘要必须由服务端对规范化事实计算。业务回执接口可独立核对 `receipt-789`；最终 JSON 中自报的回执编号本身不是已执行证据。回复超时应使用原键重发；审批已过期、已取消或动作已变时，应展示当前状态，不能自动再次批准。

## 11. 实现约束、阶段与验收

实现必须先解决当前内核的三个边界：

- v1 `requireServiceAgent` 对原 `RUN_SCOPES` 做精确匹配。v2 必须单独投影受控工具权限，不能给所有应用服务身份直接增加工具 scope，不能破坏现有 v1 身份判断。
- P1 已分离过程预览、工具事件和最后无工具调用轮次的结果；用“工具前解释 + 工具后合法 JSON”验证结果仍正确，用最终非法 JSON 验证失败。
- 租约恢复与人工等待不同。检查点、交互、continuation、fencing 及取消需要持久原子边界；不得保留阻塞线程等待用户，不得依赖内存 Future 或原生 `run.retry` 作为恢复机制。

发布 v2 前，所有 Worker 必须先具备任务协议/续点版本准入，确认不识别新任务的旧进程已退出；如果保留旧 Worker，就必须以旧领取和恢复查询均无法访问的状态或分区隔离新任务。新增版本字段或 Gateway 开关不会自动改变旧 Worker 的 SQL 行为。机制与回退约束见[发布与回退](../agent-platform-plan.md#发布与回退)。

| 阶段 | 范围 | 进入下一阶段的验收条件 |
|---|---|---|
| **P0：文档（已完成）** | 架构、协议、状态机和实施顺序评审；后续提案不进入实际 OpenAPI | 确认兼容策略、身份/连接边界、取消与 UNKNOWN、Schema/错误/保留约定；不声称已有联调结果 |
| **P1：只读工具任务（已实现，默认关闭）** | 已授权只读工具、脱敏工具进度、native AgentRuntime 能力描述、最终结果分离 | 第二业务仅新增配置/适配模块；工具越权拒绝；v1 原回归不变；SSE 重连/撤权/幂等及中间多轮输出测试通过 |
| **P2：持久交互与受控写** | 持久输入/批准、连接与用户范围、操作回执 | H2/MySQL 验证双回复、取消/超时竞争、Key 轮换、撤权；真实进程重启后同一交互可继续且最多派发一次 continuation；外部 UNKNOWN 不自动重放 |
| **P3：上下文与资源生命周期** | 上下文引用、附件/产物、Skill 版本/批准/启停 | 跨应用与跨用户引用拒绝；过期和日志缺口显式恢复；Skill 内容版本可追溯，停用与更新不绕过权限 |
| **P4：编排和附加传输** | 固定图、v3 有界动态协作、父进度 SSE / 可选 ACK 及 v1/v2/v3 应用任务 WebSocket 已实现；人工交互编排、定时调度、A2A 与 Webhook 仍待业务证据与设计 | 父编排状态与进度事件同事务持久化，子任务复用现有执行状态机、命令/事件和幂等；重复调度不重复创建节点任务；新增传输保持游标、鉴权和背压边界 |

P2 还需覆盖：批准后换连接/参数不能继续；秘密不出现在事件、日志和模型夹具；已受理任务不因提交 Key 轮换而自动停止；另一有效 Key 回复仍受审批主体约束；写请求发出后杀 Worker 显示 UNKNOWN；取消返回后迟到业务回执保留而终态不反转；实际回执 A 与模型自报 B 不会产生错误的成功结果；等待跨日与重复回复不重复计费或恢复完整预算。通过测试只表示相应夹具验收，不替代真实业务和部署环境验收。

P4 的 WebSocket 必须作为拟议应用任务传输适配另行设计路径、鉴权和连接限额，不能直接复用当前原生 `/ws`。它传递同一命令、修订号、幂等键、事件 ID 和快照规则，不另创可绕过 REST 授权的执行入口。Webhook、A2A 和第三方 AgentRuntime 也不因本文出现通用任务就自动具备兼容性。

## 12. 参考与适用边界

本工程基线：[现有应用 API](../application-api.md)、[工具与 MCP](../tools-mcp-sandbox.md)、[业务闭环分析](../framework-business-contract.md)。

Cindy 参考固定在提交 `7119f8726f641e237d914ae35d32742824dcdda8`，只借鉴已区分信任边界的设计与客户端实现，不据公开客户端仓推断其未公开后端的保证：

- [渐进发现规则](https://github.com/makecindy/cindy/blob/7119f8726f641e237d914ae35d32742824dcdda8/docs/ghost-progressive-discovery.md)：摘要常驻、细节按需，以及发现不等于授权。
- [安装确认实现](https://github.com/makecindy/cindy/blob/7119f8726f641e237d914ae35d32742824dcdda8/apps/desktop/src/main/cindy-brain/ghostInstallConsent.ts)：等待在锁外、提交前复核绑定事实；本文将该原则用于任务交互。
- [输入交接规则](https://github.com/makecindy/cindy/blob/7119f8726f641e237d914ae35d32742824dcdda8/docs/product-rules/input-handoff.md)及[会话实现](https://github.com/makecindy/cindy/blob/7119f8726f641e237d914ae35d32742824dcdda8/apps/desktop/src/main/input-handoff/session.ts)：修订号防旧提交、敏感值专用通道；桌面进程内会话本身不能替代中台持久等待。
- [跨端协议约定](https://github.com/makecindy/cindy/blob/7119f8726f641e237d914ae35d32742824dcdda8/docs/dev-rules/protocol-compatibility.md)：特性声明、可选字段和执行 Host 保持权威。
- [插件安全与作者契约](https://github.com/makecindy/cindy/blob/7119f8726f641e237d914ae35d32742824dcdda8/docs/dev-rules/plugin-security-and-authoring.md)：其可信本机 Node/Skill 权限模型不等于本工程多租户执行隔离；不直接照搬同账号设备即可信的授权前提。
