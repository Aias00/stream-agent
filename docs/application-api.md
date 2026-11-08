# 标准应用接入 API（首版）

本 API 面向业务后端，使用 HTTPS + JSON + `X-API-Key`。业务端通过能力 ID 和不可变版本提交任务，使用 SSE 订阅事件或轮询状态，再领取通过 JSON Schema 校验的结构化结果。Food 是适配此协议的参考业务；平台核心不包含菜谱、家庭或菜单实体。

机器可读契约：[OpenAPI 3.1](api/openapi.json)。参考配置与无第三方依赖的调用客户端见 [examples/api](../examples/api/)。

Java 和 TypeScript 后端可使用[独立 SDK](../sdk/README.md)。首版覆盖 v1 的任务 / 结果绑定、有界流读取与恢复判定；业务通过 `OperationStore` 适配自己的持久记录，继续负责用户权限、事务及领域校验。制品按固定版本及校验和导入，不依赖相邻工程源码；API Key 只交给业务后端，浏览器仍调用业务自己的接口。SDK 观察停止不自动取消服务端任务，消费游标必须在业务事务提交后保存。

本文与 [v1 OpenAPI](api/openapi.json)继续描述无工具结构化生成。默认关闭的 v2 受控工具任务已实现，支持授权只读工具及额外显式启用的固定策略 Sandbox，见 [P1 接入指南](agent-tasks.md)和独立 [v2 OpenAPI](api/agent-tasks-openapi.json)；不要把 v2 字段或能力交给 v1。v3 人工交互见统一执行协议，外部文本参考资料见[上下文资源](context-resources.md)；外部业务写入和其余资源能力仍以[中台实施计划](agent-platform-plan.md)与[协议演进草案](api/agent-task-proposal.md)标识的未实现范围为准。

新增 [v3 统一执行 API](executions.md)把单 Agent、预配置工作流版本和有界动态协作纳入同一发布 / 授权 / 调用入口，默认关闭；不改变本文 v1 协议。多个已发布能力也可继续通过独立的[有界工作流 API](workflows.md)组合。该入口使用额外关闭开关，既可引用 v1 无工具能力，也可引用已启用的 v2 只读工具 / Sandbox 能力；不改变本文单任务请求、结果或 SSE/ACK 契约。

## 已实现的边界

- 管理后台“接入应用”：应用登记、环境隔离、能力授权、API scope、队列/并发/请求/Token 配额、启停、Key 签发与撤销、最近 50 个任务及累计用量。
- 每个应用是独立执行租户；多个 Key 共用应用配额。Key 仅标识应用，不能访问管理接口，也不代表业务用户或资源权限。
- V54 可选[应用内业务租户与用户配额](application-business-tenants.md)：管理员启用后，后端成对传递 `X-Agent-Tenant` / `X-Agent-Subject`，冻结任务归属并约束准入、Worker 并发、RPM 与 Token；所有后续操作保持同一身份。原无头任务与新 scoped 任务双向隔离。
- 能力由 `id@version` 标识，发布时冻结 Agent 配置、输入 Schema、结果 Schema。版本内容不可覆盖；可停用，修改需发布新版本。原 Agent 的停用仍生效。
- 首版只接受无工具、零历史的专用 Agent，支持结构化生成。业务端复核业务规则、权限与用户确认后自行写库。
- V62 支持[应用知识库与 Agent 检索策略](application-rag.md)：管理员将应用检索策略版本绑定到能力，执行时按持久业务租户和用户身份自动召回。调用请求和 API Key scope 不变；知识库管理使用独立的后台管理员权限。
- v1 / v2 / v3 已支持独立的[不可变文本上下文资源](context-resources.md)：`context:write` 上传，`context:read` 查询或引用，按应用、业务租户和用户精确隔离；不等于原生知识库或会话历史。
- 原生会话已有工具、MCP、Skill、知识与 Memory，但这些能力不对 v1 开放。v2 开放显式注册且授权的服务作用域只读工具，并通过独立部署策略和冻结契约开放 Sandbox；不自动开放 MCP、任意外部写工具或用户上下文。应用任务另有 Header API Key 鉴权的 WebSocket 订阅入口，见下文；原生 `/ws` 继续使用独立的 Session 身份与协议。
- 执行复用原有持久 Run、Worker、租约、取消与 fencing。结果校验和 Run 完成在同一事务提交；不通过校验的原始模型输出不通过结果 API 返回。
- 支持异步 HTTP 轮询、SSE 事件订阅，以及按能力版本绑定模型和执行配置；Webhook、OAuth、业务连接器尚未开放。

## 启用与部署

默认 `AGENT_API_ENABLED=false`。启用需要 `AGENT_AUTH_ENABLED=true`。纯应用 API 部署可关闭用户登录并将外部 JWT secret/issuer/audience/JWKS 留空；业务客户端只需 API Key，无需兑换 JWT。已有 JWT、账号登录、管理 Cookie/CSRF 保持各自身份边界。

```dotenv
AGENT_API_ENABLED=true
AGENT_AUTH_ENABLED=true
AGENT_API_ALLOW_INSECURE_LOOPBACK=false
```

Gateway、Runtime 和所有执行该类任务的 Worker 应一致启用 API；未启用的 Worker 领取 API 任务时会拒绝执行。根目录与分角色 Compose 均透传以上开关，默认关闭；Kubernetes 在 `agent-config` ConfigMap 中配置，通过 Gateway API 的 HTTPS `Gateway` 与 `HTTPRoute` 将 `/api/v1`、`/api/v2`、`/api/v3` 转发到应用 Gateway。参考入口使用 Envoy Gateway v1.9.3 和 Envoy Proxy v1.39.6，安装与版本要求见[分布式部署](distributed-deployment.md)。`AGENT_API_ALLOW_INSECURE_LOOPBACK` 不会放行容器间或外部入口的明文 HTTP。

数据库迁移 V35–V41 随应用启动执行，应先备份并按现有发布流程升级各角色。V38 修正历史应用 ID 别名引用，并按应用当前配置同步执行租户配额，保留原有 Key、任务和用量记录；发现原生租户数据冲突时跳过该租户的配额同步。V40 增加公共事件保留水位，迁移本身不删除历史事件；v1 清理仍默认关闭，详见下文。V41 从已发布定义回填能力协议列并建立索引，支持管理目录先筛选协议再分页；不修改定义快照或应用授权。升级时各角色使用同一版本，避免旧发布端遗漏新增协议列。

入口要求服务看到真实 HTTPS scheme；可直接配置 Spring Boot TLS。Kubernetes 参考入口由 Envoy 终止 TLS，沿用 `agent-ingress-tls` Secret；`ClientTrafficPolicy` 先清洗客户端 `Forwarded` 与相关 `X-Forwarded-*` 头，再由 Envoy 根据真实连接生成转发信息，仅应用 Gateway 配置 `SERVER_FORWARD_HEADERS_STRATEGY=framework`。该信任依赖 NetworkPolicy 将应用 HTTP 端口限制为指定 Envoy 数据面可达，不能单独开启转发头信任后允许公网直连后端。自定义代理须建立相同边界，不能仅凭客户端发送的 `X-Forwarded-Proto` 放行。仅本机开发可显式设 `AGENT_API_ALLOW_INSECURE_LOOPBACK=true`，此时请求 host 和对端地址都必须为 loopback；Tailscale 地址不属于 loopback。

参考入口为流式请求取消代理请求总时限，并显式保留 90 秒流空闲超时，避免 SSE 或 WebSocket 持续输出时被固定请求时限截断；这不改变任务期限、生成预算或应用自身的连接与背压限制。自定义负载均衡器还需核对其超时和缓冲设置，详见[分布式部署](distributed-deployment.md)。

同一实例可以同时提供账号登录的网页会话和 API Key 应用任务。将匿名演示实例切换到 `AGENT_AUTH_ENABLED=true` 会改变匿名会话接入条件，应同步配置登录方式并验证两类入口。本机采用一个中台实例，见[统一部署记录](#本机统一部署)；是否分角色扩容按容量与部署要求决定。

## 管理步骤

1. 启用现有管理后台并登录，使用 HTTPS 进入“Agent 配置”，创建无工具且 `historyTurns=0` 的专用 Agent。
2. 在“接入应用 → 能力版本”发布能力，填写两份 Schema 和任务期限。示例为 `food.recipe.generate@1`。
3. 创建 `food-development` 应用，授权该能力及必要 scope；生产另建应用并使用独立 Key。应用环境创建后不可修改。
4. 签发有限期限的 Key，仅本次返回明文，平台只保存 SHA-256 摘要。将明文放入 Food 后端密钥管理，禁止下发到浏览器、移动端或日志。
5. 轮换时先签发新 Key，更新业务后端，确认后撤销旧 Key。每个应用最多 10 把未过期且未撤销的 Key；期限最多 366 天。

管理路由位于 `/api/admin/console/integrations`，沿用现有管理员 Cookie 和写操作 CSRF 校验。客户端 Key 没有管理权限。管理端 `/clients`、`/capabilities`、`/agent-capabilities`、`/model-bindings`、`/execution-profiles` 返回 `items` 和 `nextCursor`；`limit` 默认为 100，可取 1–100，继续请求使用 `cursor=nextCursor`，为空表示结束。应用和配置按 ID 排序，能力按 ID、版本排序；游标绑定所属目录和协议筛选，不能跨目录使用。`/agent-capabilities` 在分页前筛选 v2，不受其他协议记录数量影响。管理页面支持继续加载，失败时保留已加载记录和未保存草稿。分页不提供目录快照，在游标之前新建的记录需要重新加载后查看。

公共能力目录按当前应用授权查询，完整返回已授权且启用的版本（每应用最多授权 64 个版本），不使用管理目录分页。

`GET /clients/{id}/keys` 返回 `items` 和 `nextCursor`。第一页包含所有有效 Key，并返回最多 `limit` 条已撤销或已过期记录；`limit` 默认为 100，可取 1–100。历史记录按创建时间倒序排列，继续请求时携带上页的 `cursor=nextCursor`，后续页面仅含历史记录。`nextCursor` 为空表示结束，游标不能跨应用使用；分页期间 Key 状态仍可能变化，客户端应按 Key ID 去重。后台提供“加载更多”以查看和撤销历史 Key。

应用身份以创建时保存的 ID 为准。对数据库可解析的大小写别名，管理操作、Key 身份与执行配额统一使用该 ID；不会将已有 ID 全部转成小写或合并支持区分大小写的数据库中的独立应用。

`api:` 和 `api-control:` 为内部执行与配置管理保留的租户前缀，前缀检查不区分大小写。原生用户 JWT、本地账号、OIDC、组织和 SCIM 不能使用这些租户；历史原生登录会话同样拒绝继续访问。现有纯 API 应用的租户名、Key、任务与用量保持不变。

若 `api:<clientId>` 已存在原生组织、用户策略或原生会话，应用配置保存返回 `409 TENANT_NAMESPACE_CONFLICT`，不覆盖历史配额。首次登记遇到已有配额记录但无对应 API 应用时也保守拒绝，包括旧版本失败登记遗留的记录；新版本失败登记会整体回滚，不再遗留配额记录。历史数据保留可查，需要先核对并显式处理冲突；不会自动重命名或删除用户租户。已执行的 V38 不会重复执行，旧版本曾覆盖的配额只能依据备份核对恢复。

## 公共接口

| 方法与路径 | scope | 说明 |
|---|---|---|
| `GET /api/v1/capabilities` | `capabilities:read` | 已授权且启用的能力列表 |
| `GET /api/v1/capabilities/{id}?version=1` | `capabilities:read` | 输入/结果契约 |
| `POST /api/v1/context-resources` | `context:write` | 上传纯文本 / Markdown；需要 `Idempotency-Key`，返回 201 和 Location |
| `GET /api/v1/context-resources/{id}` | `context:read` | 查询元数据，不返回正文 |
| `DELETE /api/v1/context-resources/{id}` | `context:write` | 软删除；已有任务绑定继续可读 |
| `POST /api/v1/tasks` | `tasks:create`，有引用另需 `context:read` | 必填 `Idempotency-Key`，返回 202 和 Location |
| `GET /api/v1/tasks/{id}` | `tasks:read` | 持久任务状态 |
| `GET /api/v1/tasks/{id}/events` | `tasks:read` | SSE 事件、断线续传及可选未校验预览 |
| `GET /api/v1/tasks/{id}/consumers/{consumer}` | `tasks:read` | 查询已注册的持久消费进度 |
| `POST /api/v1/tasks/{id}/consumers/{consumer}/ack` | `tasks:read` | 累计确认已提交的业务处理进度 |
| `GET /api/v1/tasks/{id}/usage` | `tasks:read` | 当前任务 Run 的实际模型 token 用量快照 |
| `GET /api/v1/tasks/{id}/result` | `tasks:read` | 校验成功的结果对象 |
| `POST /api/v1/tasks/{id}/cancel` | `tasks:cancel` | 取消尚未终结的任务 |

每次请求只传一个 `X-API-Key`，不要混用 `Authorization`。创建请求示例：

```json
{
  "capability_id": "food.recipe.generate",
  "capability_version": "1",
  "input": {"dishName": "番茄炒蛋", "servings": 3, "preference": "少油"},
  "business_reference": {"request_id": "food-request-123"}
}
```

创建请求接受必填的 `capability_id`、`capability_version`、`input`，以及可选 `business_reference`、`context_refs`；未知字段返回 `400 UNKNOWN_FIELD`。`context_refs` 最多 4 项，每项为上传返回的 `{resource_id,revision,sha256}`，省略与 `[]` 保持原幂等语义；顺序和版本被冻结。资源合计最多 64000 个 Unicode 码点 / 256 KiB，并受所选能力上下文预算约束；原 input 仍限 4000 个 UTF-16 代码单元与 16000 UTF-8 字节。详见[上传、引用、删除与配额](context-resources.md)。协议草案中的任意工具、交互、URL 或附件字段仍不可提交到 v1。

`business_reference` 仅用于关联，最多 8 个字符串属性、共 1024 UTF-8 字节；键为 1–64 个 ASCII 字母数字或 `_.-`，值最多 256 字符。不能凭其中的 user_id/family_id 推导平台权限。Food 必须先验证自身登录态、家庭成员关系、资源 ACL，再调用平台；领取结果后再次验证当前用户是否有权使用。

任务字段包含 `id`、`status`、能力版本、毫秒时间戳 `created_at/deadline`、关联信息、`result_status`、固定错误码 `error` 和相对链接。状态为 `QUEUED/RUNNING/COMPLETED/FAILED/CANCELLED/EXPIRED`；只有结构化结果校验成功才标为 `COMPLETED`。期限由 Worker 持久化终结，查询本身不改状态；已经终结的任务不会仅因时间流逝变成过期。

结果响应含 `task_id`、`validation=VALIDATED`、`schema_hash`、`capability_version`、`data`。业务结果仍需 Food 执行自己的 Zod/refine、单位归一化、业务约束与写入校验。示例 Schema 只是接口示例，不声称替代 Food 当前业务定义。

## SSE 订阅与恢复

任务提交成功后，业务后端可立即请求 `GET /api/v1/tasks/{id}/events`，携带 `Accept: text/event-stream` 和唯一的 `X-API-Key`；订阅需要 `tasks:read`，沿用 HTTPS 与 loopback 开发规则。默认只推送状态与最终结果，`?preview=true` 才推送未校验的生成片段。推荐链路为“中台 SSE → Food 后端 → Food 浏览器连接”；API Key 留在业务后端，浏览器继续使用 Food 的登录身份和家庭权限。

```text
id: 65e94f97-7d73-4057-bb2a-287ed1383695:3
event: task.preview
data: {"task_id":"65e94f97-7d73-4057-bb2a-287ed1383695","delta":"{\"title\":","validation":"UNVALIDATED"}

```

| SSE event | 语义 |
|---|---|
| `task.accepted` | 已持久化受理，状态 QUEUED |
| `task.running` | Worker 已领取并开始执行 |
| `task.queued` | 自动恢复或安全的模型容量等待重新入队；沿用原任务与事件序号 |
| `task.preview` | 可选的文本增量 `delta`，明确为 `UNVALIDATED` |
| `task.completed` | 成功终态，`result` 为与结果接口一致的已校验对象 |
| `task.failed`、`task.cancelled`、`task.expired` | 失败、取消或过期终态，包含固定错误码 |
| `task.snapshot` | 无事件 ID 的当前状态快照；兼容旧任务或已消费终态后的重连 |
| `stream.error` | 无事件 ID 的连接错误通知，包含 `code` 与 `retryable`，随后关闭 |

持久事件包含 `task_id`，事件 ID 为 `<task UUID>:<正整数序号>`。序号只在一个任务内有意义，来自已提交的公共事件日志；正常事件不包含内部 Session 凭据、提示词或原生执行异常详情。心跳为 SSE 注释，空闲时每 15 秒发送，不带事件 ID。终态通知后连接关闭。

客户端每次完成事件处理后保存 ID，断线时通过唯一的 `Last-Event-ID` 请求其后的事件；不传则从头读取。跨任务、格式错误或超过当前序号的游标返回 400；跨应用任务返回 404。消费端按事件 ID 去重；预览关闭时可以出现序号间隔。重连不会重新生成任务。v1 公共日志默认随任务保留，只有显式设置 `AGENT_API_EVENTS_V1_RETENTION_MS>0` 才启用终态清理；已被清理的旧游标返回 `410 EVENT_HISTORY_EXPIRED`。进程重启或更换 Gateway 不会重置事件序号。

不带 `consumer` 时，`Last-Event-ID` 保持原有游标续传语义，服务端不持久保存该订阅的业务处理进度，保留清理也不等待它。浏览器 EventSource 自动记录的最后接收 ID 不代表业务事务完成。需要服务端持久确认及未处理历史保护时，使用下述显式 consumer 模式；两种模式都允许重放重复事件。

### 应用 WebSocket 事件订阅

`GET /api/v{1,2,3}/tasks/{id}/events/ws` 提供业务后端之间的 WebSocket 订阅，读取对应版本的同一份持久日志。握手必须通过 HTTPS/WSS 携带且只携带一个 `X-API-Key`；显式启用的 loopback 开发例外保持不变。不能把 Key 放入 URL、`Authorization`、子协议或首帧。鉴权、任务归属、版本开关、游标与共享订阅额度在返回 HTTP 101 前检查，失败仍返回 `application/problem+json`。原生 `/ws` 继续使用 Session 协议。

支持 `Last-Event-ID` Header、`consumer` 查询参数，以及 v1/v2 的 `preview=true|false`。v3 父流只提供进度，`preview=true` 返回 `400 PREVIEW_UNSUPPORTED`。仅订阅一个任务，不支持连接内切换任务或多路复用。浏览器不能直接通过原生 WebSocket API 设置 `X-API-Key`；应由业务后端持有 Key、订阅中台，再使用自身的用户认证向页面转发。

每个服务端文本帧是一个完整 JSON 对象，`data` 保留对应 SSE 事件的原结构：

```json
{
  "event": "task.running",
  "id": "11111111-1111-4111-8111-111111111111:3",
  "data": {"task_id":"11111111-1111-4111-8111-111111111111","status":"RUNNING"}
}
```

上例使用 v1 payload；v2/v3 的 `data` 是带 `protocol_version/event_id/sequence/type/data` 的原持久 envelope。开场控制帧为 `{"event":"stream.comment","comment":"connected","retry_ms":1000}`，心跳为 `{"event":"stream.comment","comment":"heartbeat"}`。非持久快照、`stream.error` 和注释不带 `id`；v3 历史活动任务的持久 baseline `task.snapshot` 例外有 `id`，应像其他日志事件一样处理。

本入口只接收订阅，ping/pong 保持协议控制用途；发送文本或二进制应用消息会以 1008 策略错误关闭连接。创建、取消与可选业务 ACK 继续调用 HTTP 接口，收到 WebSocket 帧不会自动确认业务处理。不要把 `retry_ms` 当作任务重试指令，也不要在断开后重新创建任务。

SSE 与 WebSocket、v1/v2/v3 共用每应用 8 条、每 Gateway 128 条订阅额度和 30 秒数据库租约；每次连接最长 300 秒，重连使用原任务与游标。凭证复验和续租独立于下游消费需求。应用 WebSocket 复用 `AGENT_API_STREAM_MAX_FRAME_BYTES`、`AGENT_API_STREAM_MAX_PENDING_BYTES` 与 `AGENT_API_STREAM_WRITE_STALL_MS`，默认分别为 131072 字节、524288 字节、30000ms；原生 `/ws` 仍使用独立的 `AGENT_TRANSPORT_WS_*` 配置。完整编码后的 JSON 帧也计入帧预算，不能仅检查 `data` 的长度。超限或写入停滞可能直接断开，不保证还能发送错误帧；只保存已经完整处理的事件 ID。

关闭、握手失败和取消期间迟到的订阅结果均释放观察者资源，不取消持久任务。消费组 ACK、保留水位与重复交付语义见下一节；v3 父事件的内容和升级步骤见[统一执行事件](executions.md#父任务事件与恢复)。

### 持久业务消费与 ACK

v1/v2 与 v3 父任务共用以下消费语义，各任务分别保存自己的日志和确认水位，路径版本必须与任务一致。业务后端首次订阅 `GET /api/v1/tasks/{id}/events?consumer=food-menu&preview=false` 即注册 consumer；v2/v3 使用相同后缀，v3 的 preview 固定为 false。ID 必须匹配 `[a-z0-9][a-z0-9_-]{0,63}`，每任务最多 16 个。首次注册从序号 0 开始，必须在所需历史被清理前注册；历史已清理时返回 `410 EVENT_HISTORY_EXPIRED`，不能靠快照恢复逐事件处理。

注册时固定 `preview`，之后改变它返回 `409 CONSUMER_OPTIONS_MISMATCH`。关闭预览后可见序号允许有间隔；累计 ACK 表示该固定投影中、直到所确认 ID 为止的所有可见事件均已持久处理。不带 ID 的连接级 `task.snapshot`、`stream.error` 和注释不单独 ACK；v3 带 ID 的持久基线 `task.snapshot` 仍按普通事件处理并确认。

业务事务提交后，确认已处理事件：

```bash
curl --fail-with-body -X POST \
  -H "X-API-Key: $STREAM_AGENT_API_KEY" -H 'Content-Type: application/json' \
  --data "{\"event_id\":\"$TASK_ID:42\"}" \
  "$STREAM_AGENT_URL/api/v1/tasks/$TASK_ID/consumers/food-menu/ack"
```

正文只能包含字符串 `event_id`，禁止重复字段、尾随 JSON 或额外属性，上限 1024 UTF-8 字节。接口需要 `tasks:read`，沿用 HTTPS、应用和协议隔离；无需 `Idempotency-Key`。ACK 累计、单调且幂等，丢失响应可以重复提交。跨任务、零序号、超出出库水位的 ACK 返回 `400 INVALID_EVENT_ACK`；未知 consumer 返回 `404 CONSUMER_NOT_FOUND`，非法名称返回 `400 INVALID_CONSUMER_ID`，超过 16 个返回 `429 CONSUMER_LIMITED`。

`GET /tasks/{id}/consumers/{consumer}` 与成功 ACK 返回相同状态：

```json
{
  "consumer_id": "food-menu",
  "preview": false,
  "last_ack_seq": "42",
  "last_ack_event_id": "65e94f97-7d73-4057-bb2a-287ed1383695:42",
  "delivered_seq": "44",
  "event_sequence": "44",
  "min_retained_sequence": "1"
}
```

首次确认前 `last_ack_seq="0"`、`last_ack_event_id=null`；各水位均为十进制字符串。`delivered_seq` 只表示数据库日志已取出供发送的高水位，可能包含过滤位置，不证明 socket 已送达或业务处理完成。ACK 是应用对自身处理结果的声明，平台无法验证外部事务。

可靠模式重连始终从服务端 `last_ack_seq` 后读取。`Last-Event-ID` 仍验证格式、任务归属和高水位，但不能替代 ACK、跳过未确认事件。业务后端必须将业务更新、事件 ID 去重和处理游标放在同一业务事务中，提交后再 ACK；事务失败不 ACK，重放按 ID 去重。不要在仅接收、打印、转发或浏览器回调开始时确认。这是至少一次交付，不是 exactly-once。

同一 consumer 的多条连接共享累计进度，平台不做独占分配。接入方需自行串行或协调处理，不能在较早事件未提交时先确认较高 ID；不同业务消费方应使用各自稳定的 consumer。不要每次重连随机创建名称。本地持久 checkpoint 丢失时应恢复业务存储或人工核对，不能用 transport `Last-Event-ID` 冒充已完成的业务进度。

已注册 consumer 的未确认后缀阻挡终态日志清理越过所有 consumer 的最小 ACK；原有 TTL 继续决定最早可清理时间，ACK 不提前删除未到期的数据。无 consumer 的任务保持原 TTL 行为。当前没有 consumer 自动失效、删除或重置接口，永久不再确认的 consumer 会持续保留未处理日志，应纳入运营监控与数据容量规划。

[Python SSE 示例](../examples/api/sse-client.py) 支持两个版本及可靠消费：

```bash
AGENT_API_URL="$STREAM_AGENT_URL" AGENT_API_KEY="$STREAM_AGENT_API_KEY" \
  python3 examples/api/sse-client.py "$TASK_ID" --protocol 2 \
  --consumer food-menu --state-file ./food-menu-inbox.sqlite
```

示例把事件收件箱和去重游标写入同一 SQLite 事务后 ACK；这只是示例选择的持久处理动作，不表示 Food 菜单更新已完成。生产应将该事务替换为菜单更新、去重及处理游标的共同事务；若选择“持久收件箱后 ACK”，后续处理的可靠性由业务自己的收件箱与可靠 Worker 承担。示例建议单进程运行并保留状态文件；启动时发现服务端 ACK 领先本地 checkpoint 会拒绝继续。该检查不提供跨进程锁或独占权，多实例必须共享并协调同一业务存储，或使用独立 consumer，不能各持一份 SQLite 却共用同一 consumer。不能通过随机换名或收到的游标恢复丢失的业务状态。回归命令：`python3 scripts/sse-client.test.py`。

如果游标已经消费最终事件，重连会获得不带 ID 的终态 `task.snapshot` 后关闭。升级前没有公共事件日志的旧任务也使用快照兼容；完成快照可携带已校验结果。快照不推进断线续传游标，不应作为新的增量事件追加到预览中。断开订阅不会取消 Worker，取消仍调用独立的取消接口。

握手前的鉴权、游标及限额错误使用原有 HTTP problem 响应。响应头提交后的错误通过 `stream.error` 通知并关闭；`retryable=true` 可以保留游标退避重连，凭证失效或授权撤销等 `retryable=false` 错误应停止重试。服务端会持续复核凭证和应用权限，不把握手成功当作整个连接期间的永久授权。

首版每个 Gateway 最多 128 条订阅，同一应用跨 Gateway 最多 8 条，多个 Key 共用限额。共享连接名额使用 30 秒数据库租约，异常断开后可能需等待租约回收；单次连接最多 300 秒，客户端可带游标重连。订阅握手计入应用请求限额，内部读取与心跳不重复消耗该限额。事件事务提交后立即通知订阅者读取日志；同进程使用本地通知，分角色部署在 `AGENT_REDIS_ENABLED=true` 时由 Worker 异步发布、Gateway 独立订阅，不依赖 Runtime 转发。通知仅含任务标识和序号，SQL 日志继续负责授权、重放和结果。Redis 关闭、通知丢失或滚动升级时，保留 250ms 轮询兜底。

每批最多读取 64 条，且 JSON payload 总量受 UTF-8 字节预算约束；先查有界元数据，再读取预算内正文。字节截页会立即续读，游标仅越过已读取或明确过滤的预览，不跳过尚未发送的有效事件。读取通过现有数据库准入执行，不在网络事件线程阻塞 JDBC。通知按任务合并，续租、授权复核和连接时限独立于消费速度。Worker 首段输出直接持久化，后续保留 25ms / 16 条的批处理上限。

### SSE 字节预算与事件保留

下列变量已投影到 Spring 配置、两套 Compose、示例 env 和 Kubernetes ConfigMap；各角色应使用一致值。字节量均按 UTF-8 计费。上游模型的完整 SSE 事件也受独立预算约束，跨网络块累积仍不能绕过限制。

| 环境变量 | 默认值 | 作用 |
|---|---:|---|
| `AGENT_API_STREAM_PAGE_BYTES` | 262144 | 每次公共日志读取的 JSON payload 总字节数，仍最多 64 条 |
| `AGENT_API_STREAM_MAX_FRAME_BYTES` | 131072 | 下游完整编码 SSE 帧上限，包含 `id/event/data` 和换行；日志层也先检查单条 JSON payload |
| `AGENT_API_STREAM_MAX_PENDING_BYTES` | 524288 | 单个 SSE 响应中已交给 Netty、写入尚未完成的正文总字节数 |
| `AGENT_API_STREAM_WRITE_STALL_MS` | 30000 | 存在待完成 headers/body/trailer 写入时，持续没有写入完成进展的关闭期限 |
| `AGENT_API_EVENTS_RETENTION_MS` | 604800000 | v2 终态公共事件保留 7 天；0 暂停登记和删除 |
| `AGENT_API_EVENTS_V1_RETENTION_MS` | 0 | v1 保持原保留行为；显式正值才开启相同清理机制 |
| `AGENT_API_EVENTS_CLEANUP_BATCH` | 256 | 每次 Worker 清理最多删除的公共事件条数 |
| `AGENT_API_EVENTS_CLEANUP_DELAY_MS` | 60000 | Worker 清理轮次间隔 |
| `AGENT_MODELS_MAX_SSE_EVENT_BYTES` | 262144 | 单个上游模型 SSE 事件的原始字节预算 |
| `AGENT_MODELS_MAX_STREAM_BYTES` | 4194304 | 每次模型请求累计原始响应字节预算；范围 16384–67108864 |
| `AGENT_MODELS_MAX_STREAM_EVENTS` | 8192 | 每次模型请求完整上游 SSE 事件数预算，包含心跳、role、usage 等非文本事件；范围 16–65536 |

日志页要求 `1024 <= MAX_FRAME_BYTES <= PAGE_BYTES <= 8388608`，待完成写入预算至少容纳一帧；上游事件预算范围为 16384–1048576 字节。字节指标与预算只统计已提交且 promise 未完成的正文，不包含内核/TLS 缓冲或上游预取，不能解释为连接总内存硬上限。写入停滞计时则覆盖 headers、body 和 trailer；正文 pending bytes 为 0 时仍可能有未完成的头部或尾部写入。没有任何未完成写入、仅等待模型产生内容时，不触发该停滞超时。连接中断只释放订阅，Worker 任务继续执行。

日志层遇到过大可见事件不会跳游标；正常订阅路径已完成 HTTP 200 握手，因此返回 SSE `stream.error`，固定 `code=EVENT_FRAME_TOO_LARGE/retryable=false`，不能据此期待 HTTP 413。编码后的帧过大、待完成写入超限或写入停滞可能直接关闭响应，甚至已发送部分帧，不能保证还能写出错误帧。客户端只有处理完整事件后才保存 ID，丢弃未完成帧；同一帧持续超限时查询任务状态和结果并检查预算配置，不要重新提交业务任务。HTTP/2 关闭该响应的流，不关闭其他任务的连接流。

仅 `COMPLETED/FAILED/CANCELLED/RECOVERY_REQUIRED` 对应的终态公共日志允许清理，活动任务和普通慢订阅不会改变保留期限；显式 consumer 的未 ACK 后缀另受上述保留保护。新终态在同一事务登记 `finished_at + retention`；历史终态的截止为空时，维护任务首次登记 `当前数据库时间 + retention`，不会按陈旧完成时间立即删除。截止值持久化后不因修改配置追溯延长；0 会暂停清理，重新启用后已登记的截止仍有效。迁移不删数据，清理分批推进水位；截止是最早允许清理时间，尚存事件不会仅因时间到点而拒绝读取。

公共事件删除不删除任务、最终结果、创建/取消幂等记录或原生执行审计。旧游标落在已删除范围时，握手返回 HTTP `410 EVENT_HISTORY_EXPIRED`；已连接的订阅在后续读取时得到 `stream.error`、相同固定码与 `retryable=false`，不应原样无限重试。v1 调用方可查询任务与结果并停止重放；v2 还可从任务快照取得水位，再用 `last_event_id` 读取终态快照，具体字段见 [v2 恢复约定](agent-tasks.md#sse工具进度与恢复)。

预览可能是不完整 JSON，也可能最终校验失败。Food 只能把它用于“正在生成”的展示，不能据此创建正式菜谱或执行业务写入；只在 `task.completed.result.validation=VALIDATED` 或结果接口成功后继续自身业务校验和保存。SSE 是新增传输能力，不代表已兼容 A2A；业务端需实现订阅与转发，并部署对应版本后生效。参考 [SSE 客户端](../examples/api/sse-client.py)。

## 幂等、撤销与重试

`Idempotency-Key` 为 1–128 个字母数字或 `_.:-`，由业务后端生成并持久化。相同应用、相同幂等键、相同规范化请求返回原任务；更换 API Key 不改变幂等范围。对象属性顺序不影响指纹，数组顺序保留；同键不同请求返回 409。首版未提供任务清理接口，幂等记录与任务一同保留。

已接受任务的幂等重放不依赖能力、模型绑定或执行配置继续启用，也不依赖原能力授权继续保留；它只返回原任务，不新建 Run 或重复预留预算。重放仍要求应用启用、Key 有效且具备当前 `tasks:create` scope，并计入请求频率限制；输入大小和深度限制仍生效。能力与执行授权检查适用于新任务。

跨应用任务读取、结果领取和取消均返回 404。Key scope 是应用 scope 的子集；每次请求复核凭证期限、撤销、应用启停和 scope。提交时再次检查，避免鉴权与入队间的撤销竞态。撤销 Key 阻止之后访问，已接收任务由应用授权继续执行；需要停止时取消任务、停用应用或移除能力授权。停用与撤权会在执行授权检查处生效，不承诺撤回已经发出的模型请求。

配额包含应用每分钟全部已鉴权 API 请求（包括轮询），未完成任务数、Worker 执行并发和原有 Token 预留预算。管理页 Token 是累计预留/实际返回用量及缺失用量次数，不是供应商结算账单。

已处理的 API 错误采用 `application/problem+json`，含 `status/code/request_id`。常见状态：401 凭证无效；403 scope、能力或传输不允许；404 不可见资源；409 幂等冲突/结果未就绪/终态无结果；413 输入过大；422 输入或结果 Schema 不符；429 配额；503 数据库或接入繁忙。429/503 返回 `Retry-After: 1`。框架层未知路由等响应不保证相同格式。

提交超时或 503 后使用原幂等键重试，建议指数退避和抖动。轮询建议 2–5 秒起并遵守应用请求限额；终态停止轮询。结果未就绪是 `RESULT_NOT_READY`，终态无结果为 `TASK_HAS_NO_RESULT`，模型结构不合法为 `RESULT_SCHEMA_INVALID`，不要把这些当成自动重新生成指令。

任务已超 deadline 时，超时清理和 Worker 租约恢复通过同一持锁事务取消执行，持久化 `EXPIRED / TASK_DEADLINE_EXCEEDED` 并发布 `task.expired`。即使已有预览输出或自动恢复次数耗尽，也不会因维护任务执行顺序不同而改为 `task.failed`；已完成或已取消的终态不被改写。

## Schema 与执行限制

使用本地 JSON Schema draft 2020-12 对象根节点，发布前先按内置元 Schema 检查定义和嵌套正则；例如 `required` 必须是字符串数组，定义无效返回 400，不发布能力版本。禁止 `$ref/$dynamicRef/$recursiveRef`，Schema 加载仅允许类路径资源，不解析远程引用。Schema 最多 16000 字符、嵌套深度最多 24；正则用 RE2。输入限制 16000 UTF-8 字节且序列化后最多 4000 字符，结果最多 65536 UTF-8 字节，拒绝结果中的重复字段、尾随内容、Markdown 包裹和非对象 JSON。建议显式 `additionalProperties:false` 和字符串/数组上限。

Agent 的业务系统指令仍最多 8000 字符。新发布的 v1/v2 能力将业务指令与宿主生成的 JSON 输出协议、结果 Schema 分开冻结；协议指令存入内部执行快照，不能由应用请求或 Agent 配置直接指定。v3 单 Agent、固定工作流和动态协作引用能力时保留同一份冻结指令，后续编辑 Agent 不改写已发布版本。

发布预检和正式发布均要求“业务指令 + 协议指令及 Schema + 至少 1000 字符余量”不超过 Agent 与部署上下文上限的较小值；超出返回 `422 PUBLICATION_CONTEXT_EXCEEDED`，不会写入能力版本。这一预检只保证固定指令有足够空间，不保证任意输入、身份上下文或技能都能容纳。执行时 Worker 将冻结协议加入实际模型系统消息，继续计入原有共享上下文、模型输入估算和任务 Token 预算，不放宽部署硬上限；上下文溯源只额外记录协议指令摘要。

历史快照没有该内部字段时，Worker 原样使用旧 Agent 系统指令中已嵌入的输出协议，不重复追加，也不重写旧 JSON 或版本摘要。升级时必须先将所有可能执行新定义的 Worker 升级到支持独立协议指令的版本，再通过新版 Gateway 发布新能力；旧 Worker 不支持新快照，不能混用执行。

能力可选择预置模型绑定；未选择时继承 Agent 的 providerBindingId（兼容旧 modelBindingId），Agent 也未设置时沿用部署默认 Provider 和模型。生产 fake 模型不保证生成符合 Schema 的结果，应配置真实兼容模型后联调。应用结构化任务不会触发 TTS，普通聊天保留原语音行为。

## 模型绑定与执行配置

V55 可由部署方为模型路由配置共享容量组，限制多个应用合计发往同一上游的聊天并发、RPM 与 TPM 预留。它叠加在原有应用及任务预算之上；外部 API Key、模型绑定和任务请求格式保持兼容。

V60 为安全的首次模型容量拒绝增加持久等待：任务回到 `QUEUED` 并发布 `task.queued`，复用原 task ID、幂等键及 workflow 子任务关系，业务端继续订阅或查询原任务。等待释放执行并发，仍占 pending 名额；并发不足至少 1 秒后再试，分钟额度不足等待下一窗口。首次等待期限取 60 秒、执行配置的原生成剩余期限和原 API deadline 的最早值，后续重试不延长。仍排队或再次准入拒绝时确认等待期限耗尽，返回 `FAILED / MODEL_CAPACITY_WAIT_EXPIRED`；API deadline 已到则优先 `EXPIRED / TASK_DEADLINE_EXCEEDED`。已获准执行的模型继续受剩余生成预算限制，运行中超时沿用原执行失败语义。

整个 Run 已有任何模型预留记录、工具调用或输出，或者原输入为音频、自定义处理器不满足安全边界时，不自动重排；单次预留超过整个 TPM、策略不匹配及模型调用本身超时也不等待。配置、详细边界、错误码及升级要求见[模型容量](model-capacity.md)。

V36 新增配置目录。管理员可在“模型与执行配置”维护两类有 revision 的配置，保存时使用乐观锁；未提供配置引用的旧请求和已发布版本继续按原方式执行。

应用、模型绑定与执行配置保存期间可以切换编辑对象；旧请求返回后只刷新列表，不覆盖当前对象的未保存草稿，也不改变新请求的保存状态或错误提示。

- `ModelBinding`：包含 ID、名称、启停、部署路由别名 `route`、模型名 `model`。`default` 使用部署默认兼容模型端点和凭证；也可引用运营方预置的其他路由。接口和数据库快照不包含端点 URL 或供应商密钥。
- `ExecutionProfile`：包含任务最长时间 `maxTaskSeconds`（10–300 秒）、生成最长时间 `generationSeconds`（1–90 秒）、首响应时间 `firstResponseSeconds`（1 秒至生成上限）、流式空闲时间 `idleSeconds`（1–60 秒）、输入/输出/任务 Token 预算。首响应和空闲时间分别配置，均不得超过生成时间；生成时间不得超过任务时间。显式配置不再被模型传输层原先的 15 秒上限截断。

`firstResponseSeconds` 在下游请求首个完整上游 SSE 帧时开始计时；HTTP 响应头或不完整帧不能结束等待，完整心跳、role 或 usage 帧可以。之后由 `idleSeconds` 限制有未满足读取需求时等待下一完整帧的时间。下游需求耗尽，或正在同步处理已交付帧时不计空闲超时；恢复读取后重新计时，追加读取需求不会延长已启动的计时。TTS 正文读取采用同样的背压规则，首片与空闲时限均为 15 秒。这里没有新增预取或数据队列。

这些时限不是首个可展示文本的时限；持续心跳与背压暂停仍受整段 `generationSeconds` 限制。Worker 不对过滤后的文本重复套用空闲计时，ASR 及工具自身的预算继续生效。`generationSeconds` 从构建上下文前开始计算，原生 Runtime 的工具调用、重试与模型轮次共享该绝对截止时间；工具预算取自身期限与生成期限的较小值，超过生成期限不得再派发后续工具。

旧请求和已冻结快照缺少 `firstResponseSeconds` 时按其 `idleSeconds` 归一化；显式零值、负数或超过生成上限会被拒绝。未选择执行配置的普通聊天保留传输层原默认值：纯文本首响应 15 秒、工具模式首响应 60 秒，空闲均为 15 秒。新的后台表单和示例默认首响应 60 秒、空闲 15 秒、生成 90 秒。这些是失败保护配置，不会让供应商更快输出。

能力发布请求可增加 `modelBindingId`、`executionProfileId`，两个字段均可省略或为 null；Provider＋模型依次使用能力显式绑定、Agent Provider 绑定、部署默认接入。发布时冻结实际选中绑定的具体值与 revision，Token 预算取 Agent、执行配置与部署上限的最小值，任务期限还受应用配额约束。编辑配置只影响随后发布的能力版本；停用配置会在提交与执行授权检查中阻止对应能力继续使用。已有结果仍可由有读取权限的应用领取。恢复启用不会自动重启已取消或失败的任务。

模型绑定只覆盖应用能力的文本生成，普通聊天与 ASR/TTS 保持部署配置。文本路由明确声明 `protocol`，可选 `openai-chat`、`openai-responses`、`anthropic`、`gemini`，默认 `openai-chat`。`provider` 继续只是观测标签，不参与协议猜测。`provider-profile` 默认 `none`；可选 `deepseek-chat` 仅允许搭配 `openai-chat`，首期显式关闭 thinking，支持普通文本和函数工具调用。未知协议、未知 profile 或非法组合会被拒绝。

默认 Chat 路径保持原行为；其他协议及 DeepSeek profile 通过 connect 0.1.0 进行请求和流事件转换。HTTP 请求、完整 SSE 帧解析、首响应/空闲期限、取消及缓冲释放由本工程控制，转换器不自行订阅或重试上游。每次模型请求还受全局 `max-stream-bytes` 与 `max-stream-events` 限制，按转换前数据计费：字节包括原始 HTTP 响应正文中的 SSE 边界和注释，事件数包括完整 comment、role、usage 帧；跨工具轮次的新模型请求重新计数，任务 Token 与生成总期限仍共同约束各轮。累计字节预算允许小于单事件预算，此时较小的累计预算先阻断响应。

首期兼容范围是普通文本及函数工具调用，不承诺完整 thinking、签名历史、多模态内容或供应商托管工具跨协议无损转换；遇到未支持内容拒绝继续处理。没有自动供应商降级，也不承诺模型侧原生 strict Schema，最终结构化结果仍由平台校验。应用 v1/v2、事件重放和授权协议不因上游协议选择而变化。

`base-url` 必须是对应 API 前缀：Chat/Responses、Anthropic 使用 `/v1`，Gemini 使用 `/v1beta`；不要填 `/chat/completions`、`/responses`、`/messages` 等具体 endpoint。默认 `openai-chat + none` 不改变现有 Magpie 地址或分组模型名。ASR/TTS 保留原兼容媒体接口，只支持部署默认协议为 `openai-chat`；非 Chat 默认协议同时配置 ASR 或启用 TTS 会被拒绝。需要语音和其他文本协议并用时，保留 Chat 默认配置，把其他协议放在命名路由。

| `protocol` | 相对 API 前缀的请求路径 | 凭据处理 |
|---|---|---|
| `openai-chat` | `/chat/completions` | Bearer |
| `openai-responses` | `/responses` | Bearer |
| `anthropic` | `/messages` | `x-api-key`，协议版本 `2023-06-01` |
| `gemini` | `/models/{编码后的模型名}:streamGenerateContent?alt=sse` | `x-goog-api-key`，密钥不放入 URL |

部署方可通过 Spring 配置预置命名路由，例如 Worker 私有配置：

```yaml
agent:
  models:
    routes:
      magpie:
        enabled: true
        protocol: openai-chat
        provider-profile: none
        base-url: http://127.0.0.1:3425/v1
        api-key: ${MAGPIE_API_KEY:}
        provider: openai-compatible
```

`route=magpie, model=group/free-models` 即选择该路由分组。其他命名路由使用相同结构声明自己的 `protocol`、`provider-profile`、端点和密钥；默认路由分别对应环境变量 `AGENT_MODELS_PROTOCOL` 与 `AGENT_MODELS_PROVIDER_PROFILE`。绑定执行时继承所选路由的协议与 profile，同时复制部署全局的单事件、累计字节及累计事件预算；命名路由不能单独放宽这些预算。

Gateway 只需声明相同路由别名的 `enabled: true`，可省略 URL 与密钥；Worker 必须具备所有启用路由的端点，缺失会拒绝启动。各 Worker 配置必须一致。路由数量最多 32；缺失或停用的路由不回退到其他凭证。发布快照冻结别名与模型名称；协议、profile、端点和密钥仍由部署方管理，不写入业务快照或管理表单，更新部署配置可能改变实际供应商行为。

管理接口仍受管理员 Cookie、CSRF 和传输规则保护：

| 方法与管理路径（前缀 `/api/admin/console/integrations`） | 作用 |
|---|---|
| `GET /model-routes` | 只返回可选路由别名 |
| `GET /model-bindings`、`PUT /model-bindings/{id}` | 查询、创建或更新模型绑定 |
| `GET /execution-profiles`、`PUT /execution-profiles/{id}` | 查询、创建或更新执行配置 |

创建 revision 为 0，保存返回新 revision，冲突返回 409；列表首版最多 100 项。参考 `examples/api/model-binding.json`、`execution-profile.json`、`food-recipe-capability-v2.json`，使用第二版前须给 Food 应用增加 `food.recipe.generate@2` 授权。

调整超时后需发布引用新配置的能力版本，再让业务方选择该版本；编辑配置不会改写既有能力的冻结快照或在途任务。首响应排查可结合 [首文本与 SSE 交付指标](observability.md#首文本与-sse-交付延迟)，分别观察模型、持久化与 Gateway 交付耗时。

## A2A 适配设计（尚未实现）

设计按 [A2A 1.0 规范](https://a2a-protocol.org/latest/specification/)评审，保留现有 REST 接口，并在 Gateway 增加协议适配层。不能仅更换返回字段就声明兼容，需用固定版本 SDK 做互操作验收；届时明确协议版本和未支持能力。

该适配属于[中台实施计划](agent-platform-plan.md)的 P4；[Agent 任务协议草案](api/agent-task-proposal.md)先明确中台自身的任务与交互语义，不自动构成 A2A 兼容声明。

| 现有能力 | 计划映射 |
|---|---|
| 能力 ID + 不可变版本 | 独立、固定版本的 Agent 入口与 Agent Card |
| 通过 Schema 验证的输入对象 | 用户 Message 中的结构化数据部分 |
| 已持久化 API task ID | A2A task ID，复用同一个 Run |
| QUEUED / RUNNING / COMPLETED | SUBMITTED / WORKING / COMPLETED |
| CANCELLED / FAILED / EXPIRED | CANCELED / FAILED / FAILED，期限原因另行标识 |
| 校验后结果对象 | 完成任务的结构化 Artifact，携带 Schema 摘要 |
| API Key、应用 scope、授权、配额 | 继续由现有接入管理校验 |

首阶段保持一轮结构化任务：公开 context 使用独立的不透明标识，不下发原 Session 恢复凭据。以应用、能力版本和 messageId 建立幂等映射；跨 REST/A2A 重试的业务去重语义需要另行约定。读取、取消和列表必须验证应用及入口归属，不能只凭 task ID 放行。Agent Card 不暴露提示词、内部模型配置或密钥；尚未实现的 A2A 流式订阅、推送和多轮继续能力不作广告，现有 REST 任务 SSE 不等于 A2A 流式实现。现有任务持久化、授权和配额仍为唯一执行依据。

## 验证状态

2026-10-26 已在本机隔离环境执行两组最终回归，共 **134 项通过，失败/错误/跳过均为 0**：

- H2 + MySQL 8.4：59 项，覆盖应用凭证、跨应用隔离、并发幂等与限流、过期/撤销、配置快照、原持久任务与租户配额。
- 兼容与迁移：75 项，覆盖 V34 → V35 保留旧会话/任务/恢复凭据、原鉴权/账号登录/管理后台、WebSocket/gRPC、真实子进程重启恢复、Worker 取消和故障处理、任务指标；其中数据库参数化用例同时运行 H2/MySQL。
- `ApiPlatformHttpTest` 使用独立随机端口服务和本地兼容模型接口夹具，实际经过 HTTP → Worker → 模型流式响应 → 结果校验 → 持久化查询，分别验证合法结果完成和非法模型输出失败。

MySQL 回归发现并修复数据库/JVM 时区不同导致的时间戳误读；时间读取统一经过 `DatabaseClock` 返回 epoch 毫秒，避免凭证过期和租约判断偏移。回归使用默认 America/Los_Angeles JVM 与 UTC 数据库，未以强制 JVM UTC 掩盖该问题。

可复现命令（Java 21；`MYSQL_TEST_URL` 指向专用可创建/删除随机测试数据库的 MySQL，夹具使用 root / test-password，禁止指向生产库）：

```bash
MYSQL_TEST_URL='jdbc:mysql://127.0.0.1:13316/mysql?allowPublicKeyRetrieval=true&useSSL=false' \
mvn -B -Dfrontend.skip=true -Dgrpc.codegen.version=1.78.0 \
  -Dtest=ApiPlatformTest,DurableStoreTest,TenantGovernanceTest,TenantResourcesTest,TenantResourceMigrationTest test

MYSQL_TEST_URL='jdbc:mysql://127.0.0.1:13316/mysql?allowPublicKeyRetrieval=true&useSSL=false' \
mvn -B -Dfrontend.skip=true -Dgrpc.codegen.version=1.78.0 \
  -Dtest=ApiPlatformMigrationTest,ApiPlatformHttpTest,SessionSecurityTest,SessionReadAuthorizationTest,AgentRuntimeConfigurationTest,AgentSessionTest,AdminConsoleHttpTest,AdminConsoleSecurityTest,UserLoginHttpTest,RestartRecoveryTest,TransportIntegrationTest,WorkerCancellationIntegrationTest,WorkerResilienceTest,RunCallerPermissionsTest,TaskMetricsStoreTest test
```

Java 编译、前端静态检查/生产构建、包边界检查已通过。此轮属于本机隔离回归，没有远程部署配置；原演示服务未重启。尚未验收真实 Food、Magpie 模型质量、生产 TLS/代理边界、分角色集群或管理页面浏览器交互，不代表这些环境已完成上线验收。

### 模型绑定与执行配置增量回归

V36 及模型绑定改造完成后，另执行 **73 项最终回归，失败/错误/跳过均为 0**。这是针对当前增量的结果，前面的 134 项为上一轮记录，不将重复执行项相加。

覆盖 H2/MySQL 配置保存、乐观锁、发布快照冻结、停用拦截、迁移兼容；真实 HTTP + Worker 的独立模型名称和路由凭证选择、生成超时与输出预算；管理员 Cookie/CSRF、路由信息脱敏；结构化任务禁止 TTS、聊天保留 TTS；普通聊天兼容传输、上下文及部署预算上限。命名路由端点缺失时 Worker 拒绝启动，Gateway 只声明别名的配置仍可校验。

```bash
MYSQL_TEST_URL='jdbc:mysql://127.0.0.1:13316/mysql?allowPublicKeyRetrieval=true&useSSL=false' \
mvn -B -Dfrontend.skip=true -Dgrpc.codegen.version=1.78.0 \
  -Dtest=ApiPlatformTest,ApiPlatformMigrationTest,ApiPlatformHttpTest,ExecutionRoutingTest,CompatibleTransportIntegrationTest,AgentRuntimeConfigurationTest,AgentSessionTest,AdminConsoleHttpTest,WorkerCancellationIntegrationTest,ContextIntegrationTest,ContextBudgetIntegrationTest,FrameworkBudgetPolicyTest,ExecutionControlsTest test
```

前端静态检查和生产构建、后端包边界检查通过。A2A 本轮只完成映射设计，未进行 A2A SDK 互操作验收。

### SSE 增量回归

V37 增加公共事件投影日志及订阅租约。最新一轮 **80 项通过，失败/错误/跳过均为 0**，覆盖 H2/MySQL 的幂等、事务回滚、过期和取消、Worker fencing、事件分页/续传、连接限额及续租；HTTP 实测预览早于完成到达、终态重连快照、跨应用拒绝、撤销后关闭及观察断开不取消任务。慢订阅仅请求首帧后停止消费，仍能按连接时限释放租约；租约续期独立于输出需求执行。

同时验证原有持久输出、重放、WebSocket/gRPC 和 Worker 取消。Python SSE 客户端通过本地 HTTP 夹具验证 BOM/多行 data、断线带游标重连、重复抑制、终态退出和拒绝重定向。

```bash
MYSQL_TEST_URL='jdbc:mysql://127.0.0.1:13316/mysql?allowPublicKeyRetrieval=true&useSSL=false' \
mvn -B -Dfrontend.skip=true -Dgrpc.codegen.version=1.78.0 \
  -Dtest=ApiTaskEventsTest,ApiPlatformTest,ApiPlatformHttpTest,ApiPlatformMigrationTest,DurableStoreTest,OutputStoreTest,OutputReplayIntegrationTest,TransportIntegrationTest,WorkerCancellationIntegrationTest test
```

上述 SSE 回归阶段没有重启 `18080` 演示实例及 Food 使用的 `18081` 联调实例，也没有修改 Food 代码。SSE 需要部署包含 V37 的新版中台，并由业务后端订阅/转发后生效。生产代理的缓冲与超时、浏览器端转发、分角色集群及 SSE 容量仍待验收。

### 代码审查修复回归

五项审查问题已修复：发布前校验 Schema 定义、统一应用真实 ID 与执行配额、有效 Key 全量可见且历史可分页、公共能力目录先按授权过滤、不可用模型路由明确显示并允许替换或停用。V38 仅执行数据修正，不改变数据库大小写规则；旧 Key 摘要、任务结果、用量及调度记录保留。

本轮隔离 H2/MySQL 回归 **150 项通过，失败/错误/跳过均为 0**，包括 V37→V38 历史数据迁移、大小写别名认证与任务租户一致性、237 条混合 Key 历史完整分页、超过 100 项能力目录的授权可见性、非法 Schema 的 HTTP 拒绝，以及 SSE、原有 WebSocket/gRPC、输出重放和 Worker 取消。

```bash
MYSQL_TEST_URL='jdbc:mysql://127.0.0.1:13316/mysql?allowPublicKeyRetrieval=true&useSSL=false' \
mvn -B -Dfrontend.skip=true -Dgrpc.codegen.version=1.78.0 \
  -Dtest=BoundedJsonSchemaTest,ApiCapabilityCatalogTest,ApiClientIdentityTest,ApiClientIdentityMigrationTest,ApiKeyPaginationTest,ApiTaskEventsTest,ApiPlatformTest,ApiPlatformHttpTest,ApiPlatformMigrationTest,ExecutionRoutingTest,DurableStoreTest,OutputStoreTest,OutputReplayIntegrationTest,TransportIntegrationTest,WorkerCancellationIntegrationTest,TenantGovernanceTest,TenantResourcesTest,IdentityCollationTest test

node --test frontend/tests/*.test.mjs
npm run build:web
python3 scripts/check-backend-packages.py
```

两个浏览器回归通过：不可用路由替换/停用、Key 历史加载/去重及轮换后刷新。TypeScript 检查、前端生产构建和包边界检查通过。上述回归阶段没有重启现有实例，后续启动情况如下。

### 深度审查修复回归

后续深度审查修复了五项问题：Compose 未传递应用 API 开关、原生用户与内部执行租户重名、停用能力后无法幂等重放、任务 deadline 与租约恢复竞争，以及管理页旧保存响应覆盖当前草稿。Kubernetes 配置、接入协议与 OpenAPI 同步更新。

后端回归覆盖 H2/MySQL 的历史身份与配额保护、账号/JWT/OIDC/SCIM 边界、Key 轮换与撤销、能力与模型配置禁用后的重放、两种维护顺序及并发下唯一的到期终态、旧 Worker 隔离，以及既有 SSE、WebSocket/gRPC、输出重放和执行恢复。旧 SCIM 迁移测试改为检查待执行迁移数，并保留历史数据完整性断言；租户管理迁移夹具按旧表结构准备历史 Run，避免新运行时代码依赖升级前不存在的表。

按各测试类的最后一次执行结果汇总，**385 项后端回归通过，失败/错误/跳过均为 0**；首次暴露的旧迁移夹具失败均已修正并重跑通过。另有 **5 项真实 Chromium 回归、4 项 Compose 配置检查通过**。TypeScript 检查、前端生产构建、JAR 打包与后端包边界检查通过。

```bash
MYSQL_TEST_URL='jdbc:mysql://127.0.0.1:13316/mysql?allowPublicKeyRetrieval=true&useSSL=false' \
mvn -B -Dfrontend.skip=true -Dgrpc.codegen.version=1.78.0 \
  -Dtest=BoundedJsonSchemaTest,ApiTaskIdempotencyTest,ApiTaskExpiryRecoveryTest,TenantNamespacesTest,ApiCapabilityCatalogTest,ApiClientIdentityTest,ApiClientIdentityMigrationTest,ApiKeyPaginationTest,ApiTaskEventsTest,ApiPlatformTest,ApiPlatformHttpTest,ApiPlatformMigrationTest,ExecutionRoutingTest,DurableStoreTest,OutputStoreTest,OutputReplayIntegrationTest,TransportIntegrationTest,WorkerCancellationIntegrationTest,TenantGovernanceTest,TenantResourcesTest,IdentityCollationTest,AutomaticRunRecoveryTest,BackgroundMaintenanceTest,RunExecutionJournalTest,SessionSecurityTest,UserLoginsTest,OrganizationAccessTest,UserAccessPolicyTest,OidcLoginTest,ScimUsersTest,ScimAccessTest,AccountInvitationsTest,TenantAdministrationTest test

node --test frontend/tests/*.test.mjs scripts/api-deployment-config.test.mjs
npm run build:web
python3 scripts/check-backend-packages.py
```

部署配置检查只渲染 Compose，不启动容器业务服务；浏览器测试使用隔离 HTTP 夹具。本次代码修复没有提交、推送或重启运行中的实例，需部署新版构建包后生效。

### 首响应优化回归

本轮复用 V37 事件日志，增加提交后本地 / Redis 唤醒、首段输出直通、分阶段首文本指标及独立首响应时限。旧执行配置和已排队快照兼容缺失字段；Worker 过滤心跳后的输出流不再重复计空闲超时，总生成期限继续生效。

回归覆盖 H2/MySQL 配置与快照、事务回滚不通知、读取期间提交的竞态、丢通知回退、慢消费者及撤权清理。真实 HTTP + Worker 验证：首响应 4 秒 / 空闲 1 秒时，延迟 2 秒的首帧及持续心跳后文本均成功；无首帧、帧间空闲及持续心跳超过总生成期限均失败并取消上游。首文本与首次提交指标在成功任务各计一次，心跳不误计为文本。原有任务、幂等、恢复、WebSocket/gRPC、工具、TTS 和追踪链也纳入回归。

最终按测试类去重汇总，**235 项后端回归通过，失败 / 错误 / 跳过均为 0**；包含真实 Redis 的 Worker / Gateway 通知实例间唤醒、断开订阅后的 SQL 回退和原生输出缓存回归。**6 项真实 Chromium 回归**、TypeScript 检查、前端生产构建、JAR 打包和后端包边界检查通过。这些结果不替代独立进程部署或容量验收。

新增链路的定向复现命令如下。MySQL 使用隔离测试实例；Redis 使用隔离端口，或由 `ApiEventRedisGatewayTest` / `RedisReplayTest` 启动本机 `redis-server`，原生通知集成测试需要显式设置 `REDIS_TEST_PORT`。

```sh
MYSQL_TEST_URL='jdbc:mysql://127.0.0.1:13316/mysql?allowPublicKeyRetrieval=true&useSSL=false' \
REDIS_TEST_PORT=16389 \
mvn -B -Dfrontend.skip=true -Dgrpc.codegen.version=1.78.0 \
  -Dtest=OutputBatchingTest,FirstOutputTelemetryTest,ModelObservationsTest,CompatibleModelTimeoutTest,ExecutionProfileTimeoutTest,WorkerProfileTimeoutIntegrationTest,ApiEventNotificationsTest,ApiEventStreamsWakeupTest,ApiEventRedisGatewayTest,ApiTaskEventsTest,RedisOutputNotificationTest,RedisReplayTest test

node --test frontend/tests/*.test.mjs
npm run build:web
python3 scripts/check-backend-packages.py
```

代码回归阶段使用隔离夹具，未调用实际 Magpie 路由、修改 Food 或重启运行实例。实际首文本 P50/P95 和代理 / 浏览器交付时间仍需新版部署后观测；移除平台等待不代表供应商首文本耗时同步降低。

### 完整审查修复回归（2026-10-27）

本轮修复了八项问题：SSE / WebSocket 路径别名遗漏流控保护、撤权取消遗漏执行日志和公共事件、工具派发未共享生成期限、取消音频的断线事务窗口、管理目录超过 100 项不可见、Kubernetes 缺少应用 API 路由、旧测试夹具假设失效，以及新增回归未接入 CI。管理目录分页失败保留编辑草稿和一次性 Key 展示；旧页迟到响应不会覆盖重新加载后的列表。

最终 `mvn verify` 完整运行 **949 项：912 项通过、37 项跳过，失败和错误均为 0**，并成功生成可运行 JAR。跳过项依赖未配置的 MySQL 或 Docker Sandbox 测试环境；本轮使用隔离 H2、真实临时 Redis、真实 HTTP / SSE / WebSocket / gRPC 及独立 JVM 重启夹具，不代表 MySQL、Docker Sandbox 或目标容量验收。另修正 Redis 监听测试的 Mockito 同步锁自阻塞：通过回调信号等待后再验证，不延长超时或重复发布事件。

前端生产构建通过；`test:node` 11 项、`test:admin` 21 项，以及原有聊天控制器 Playwright 22 项全部通过。`test:admin` 串行运行各浏览器夹具，避免共享 Vite 优化缓存竞争；CI 已执行脚本和管理页回归。后端包边界、Ingress / workflow YAML 及差异格式检查通过。

```bash
npm run build:web
npm run test:node
npm run test:admin
npx playwright test tests/chat-controller.spec.js tests/chat-controller-conversations.spec.js
# Java 21；将 16379 替换为已启动的专用测试 Redis 端口，禁止使用生产实例。
REDIS_TEST_PORT=16379 mvn -B -Dfrontend.skip=true -Dgrpc.codegen.version=1.78.0 verify
```

本轮仅修改代码、文档并完成隔离验证，没有部署或重启演示服务。V41 随后续服务升级执行，升级边界见上文。

## 本机启动记录（2026-10-26）

此前按重启指令，主实例已使用第一轮审查修复的构建包启动，监听 `100.115.150.8:18080`，内部 gRPC 为 loopback `19090`；首页返回 200，就绪检查返回 `UP`。原 H2 数据库已备份并从 V36 迁移到 V38，模型继续指向本机 Magpie 的 `group/free-models`，TTS 关闭。该实例保留匿名聊天模式，`AGENT_API_ENABLED=false`、`AGENT_AUTH_ENABLED=false`；此启动记录不包含后续深度审查修复。

Food 的独立 API 地址为 `127.0.0.1:18081`。主实例重启时发现原 `/tmp` 运行目录已丢失；后续调用排查确认，独立实例已在 Food 工程的 `.local/stream-agent/` 持久目录恢复，并使用自己的发布包、数据库与私有配置。

随后按重启指令，本轮首响应优化构建已于 23:28（主实例）及 23:30（独立 API，均为本机 PDT 时间）部署。两者使用同一构建摘要 `c59f2a3103e05dcd7c10246649a512bc05a7aa84221be5cc52b76e9980839f99`，分别从独立发布目录启动；HTTP / gRPC 监听地址保持上述配置，就绪和存活检查均为 `200 / UP`。两个 H2 数据库均在进程正常停止后备份，旧发布包保留。

独立 API 复用原数据库和凭证，原 API Key 查询能力目录返回 200，历史任务仍为 6 个完成、1 个失败，无排队或执行中任务。没有重新签发 Key、修改 Food 业务配置或调用初始化授权流程；主实例继续使用匿名聊天模式。首文本指标已暴露，重启后尚无新的模型调用样本。此处记录检查时状态，不保证后续持续在线。

## 本机统一部署

以下保留统一合并、V50 和 V51 的历史验收。最近部署为 [V54 与 Food 业务租户接入](validation.md#2026-10-28-v54-与-food-业务租户接入部署)，当前发布与开关摘要统一维护在 [README](../README.md#标准应用-api-接入)。历史任务数量、PID 与开关描述只适用于对应验收时点。

随后按“只保留一个”的要求，两套本机实例已合并。原聊天数据库经停机检查没有业务记录；原应用 API 数据库整体迁入本工程 `data/stream-agent.mv.db`，保留两个已发布能力版本、原应用和 API Key、7 个历史任务及 SSE 日志。两份数据库、运行配置及旧发布包均已私有备份。

当前只有一个 Stream Agent JVM，HTTP 监听 `127.0.0.1:18080`，内部 gRPC 监听 `127.0.0.1:19090`。Food 后端使用该 loopback HTTP 地址；Tailscale Serve 将 `https://aiass-mac-mini.tail73d4c.ts.net` 代理至同一 HTTP 端口，原 Tailscale 8080 服务配置保留，未启用 Funnel。旧 `18081/19091` 无监听，原 `http://100.115.150.8:18080` 直连入口不再使用。

统一实例启用应用 API、身份校验与内置账号登录。网页登录使用独立的原生租户和账号，仅授予默认 Agent 的聊天读、执行、取消权限，不使用 Food 的应用身份。管理员与登录 Cookie 使用 Secure，Origin 为上述 HTTPS 地址；仅监听 loopback 的后端使用 `SERVER_FORWARD_HEADERS_STRATEGY=framework` 识别 Tailscale 代理的 HTTPS scheme，WebSocket Origin 同步限制为该地址。HTTP 应用 API 例外仍仅允许 loopback，没有放宽远程传输检查。

Food 实际配置只切换 `STREAM_AGENT_URL`，原 API Key 保持不变；API 已重启加载新地址，网站和 PostgreSQL 保持运行。Food 的本地辅助脚本现只管理其业务服务，中台检查为只读；旧中台部署/启动/停止命令被拒绝，`agent:update` 只做兼容状态检查，修改调用配置可使用 `local:restart-api`。旧 `.local/stream-agent/` 保留历史归档，不再承担中台生命周期。

统一合并时，本机及 HTTPS 入口的就绪、存活、能力目录检查均通过；原 Key 可读取 `food.recipe.generate@2` 和 `@3`，历史任务仍为 6 个完成、1 个失败。通过 HTTPS 重放一项历史任务的 52 条 SSE 事件，预览和完成事件完整，结果读取仍为 `VALIDATED`。网页登录和首次改密门禁通过实际 HTTPS 验证，验证会话已退出；初始密码仅保存在本机权限 0600 的私有文件，不进入文档或 Git。完整 Chromium 经严格 TLS 校验打开登录页成功，WSS 握手返回 101 并正常关闭，未发送业务消息。Food API 与网站健康检查通过，9 项辅助脚本隔离检查通过。上述为合并阶段的历史验收，没有创建新的模型生成任务，实际首文本延迟等待后续调用观测。

### 2026-10-28 条件与子流程版本部署

统一实例已升级为 `20261028-071950-workflow-expressions`，启动时 PID 为 `80447`；JAR SHA-256：`7f8f4034d32a3d59be5567345555f651bfe28c79dcbe1f99ba7d992cc4f90031`。停止旧实例并完成离线备份后，运行 H2 数据库由 V50 迁移至 V51。发布包包含条件 / 静态子流程以及随后通过 124 项定向回归的 Worker 输出优化；验证边界见[部署验收](validation.md#2026-10-28-本机条件与子流程版本部署)。

仍只保留一个中台实例，地址、原 API Key、模型配置与功能开关沿用。HTTP / gRPC 为 `127.0.0.1:18080` / `127.0.0.1:19090`，Tailscale HTTPS 地址不变，v2 / v3 尚未开启。备份标识为 `pre-workflow-expressions-20261028-071950`，位于 `/Users/aias/Library/Application Support/stream-agent/backups`。

本机及 HTTPS 健康检查通过，原 Food Key 可读取全部 33 个历史任务（31 个完成、2 个失败），能力目录和抽查结果与重启前一致。HTTPS SSE 终态回放正常，WSS 握手 101、终态收到后以 1000 关闭。未创建新的模型生成任务或重新验收网页登录；具体证据见备份目录 `verification.json`。

### 2026-10-28 定义治理版本部署

统一实例已部署发布 `20261028-050001-definition-governance` 并重启，启动时 PID 为 `29980`。JAR SHA-256 为 `52b1060791e26840ce9ccbd6960c1976959d5fa6b2e79e137413137302a32545`，与定义治理完整回归后的构建一致。运行 H2 数据库从 V38 迁移至 V50；HTTP / gRPC 仍监听 `127.0.0.1:18080` / `127.0.0.1:19090`，继续使用同一个中台实例。

发布及离线备份保存在 `/Users/aias/Library/Application Support/stream-agent` 下，备份标识为 `pre-governance-20261028-050001`。私有配置和凭证不写入文档或 Git。

重启后，本机及 Tailscale HTTPS 的 readiness / liveness 均返回 `200 / UP`，原 Food API Key 查询能力目录返回 200，并可读取全部 15 个历史任务（13 个 `COMPLETED`、2 个 `FAILED`）；抽查历史结果为 `VALIDATED`。通过 Tailscale HTTPS 重放 3 条业务 SSE 事件，其中包含 `task.completed`；本机 WebSocket 重放 3 条业务事件后以 1000 正常关闭。严格 TLS 校验的 Python 客户端直连 WSS，握手返回 101，收到 4 条 JSON 消息（含流控制消息），终态为 `task.completed`，关闭码为 1000。验证结果保存在本次备份目录的 `verification.json`。本轮没有重新验收网页登录，也没有创建新的模型生成任务。

`AGENT_API_AGENT_TASKS_ENABLED=false`、`AGENT_API_EXECUTIONS_ENABLED=false` 保持原配置，因此 v2 / v3 任务入口及依赖 v3 开关的定义治理接口尚未启用；安装新版与 V50 迁移不会自动开启它们。


## 结构化执行过程

SSE / WebSocket 的既有事件增加 PROCESSING 组件、父子关系和 Plan 进度投影，原事件 ID、重放与 ACK 不变。应用 Key 不暴露给浏览器；后台试运行使用独立管理 Cookie SSE。详见[执行过程与运行保护](execution-progress.md)。


### Task 用量快照

`GET /api/v1/tasks/{id}/usage` 与 `/api/v2/tasks/{id}/usage` 使用对应版本 Task 的 `tasks:read` 权限和相同应用、业务租户及用户归属检查；不暴露 Run ID、会话 ID 或其他任务数据。

响应包含 `task_id`、`scope=task_run`、`observed_at`、`model_calls`、`missing_usage_calls`、`complete`、`known_input_tokens`、`known_output_tokens`、`known_total_tokens` 和 `input_tokens` / `output_tokens` / `total_tokens`。以 `agent_model_usage` 已持久化记录为依据，包含同一 Run 所有 epoch 和调用种类，不将预留 token 当作实际消耗。任务未终止或任一调用缺少输入/输出 usage 时，`complete=false`，后三个完整用量字段为 null，已知部分保留在 `known_*` 中。任务结束后仍可刷新以观察延迟补记。终止且没有模型调用记录的任务计为零调用；接口无法还原上游未报告或尚未持久化的用量。`billing=false`，不代表费用结算。独立 Workflow 子 Task 需由调用方分别统计并去重。

## Task 执行概况

`GET /api/v1/tasks/{id}/execution`、`GET /api/v2/tasks/{id}/execution` 提供中台通用的只读持久执行证据，要求 `tasks:read`，沿用对应协议的应用、业务租户及用户归属检查；其他身份或协议访问返回 404。GET 不领取任务、不修复结果、不刷新用量、不触发模型、工具或业务写入。响应在只读一致性事务内构建。

响应包含 `task_id`、能力绑定、Task `status`、`run_status`、`result_status`、`error` 和数据库时钟的 `observed_at`。例如 Run 已完成但 JSON 结果不合法时，返回 `run_status=COMPLETED`、`status=FAILED`、`error=RESULT_SCHEMA_INVALID`，不能把它算成业务成功。

`timing` 使用毫秒，返回受理时间、最近一次开始、首个持久输出、结束、最近一次领取排队、从受理到首输出、服务端总耗时和当前已过时间。未开始／未结束／历史缺失的边界为 null；终态缺少结束时间时，不按当前时间继续增长。首个持久输出不等于模型首字或客户端 TTFT，故 `client_ttft_ms`、`business_delivery_ms` 固定为 null，不能推算。

`attempts` 返回 Run 的执行 epoch、状态、原因码及已完成耗时；`steps` 返回步骤的最新投影和时间，不保证覆盖所有 epoch，也不能相加作为总耗时；`model_calls` 返回调用 ID、epoch、类型、调用创建时间和实际输入／输出计量。该表没有可靠的每次调用完成边界，不伪造模型耗时。明细各最多 100 条，附截断标志及 `detail_limit`；attempts/model_calls 为最新优先，steps 按开始顺序。`usage` 始终聚合该 Run 全部已记录模型调用；缺失用量或尚在执行时完整总量为 null，已知量仍可查看，`billing=false`。业务创建的后继 Task 是独立资源，不混入原 Run 的 epoch。

TypeScript SDK 提供 `getExecution(binding, identity)`，校验任务与能力绑定；Java SDK 可通过 `AgentHttp.request("GET", "/api/v1/tasks/{id}/execution", null, null, identity, timeout)` 读取。SDK 不将该路径开放为写接口。服务端 v2 同样支持该接口；当前 SDK 高层便利方法仍属于 v1。SDK 源码更新需业务方显式升级依赖，平台部署不会自动替换外部工程的 SDK。

这不是整条业务链路的时延报告：模型首正文、每次生成、协议实际交付仍需 Trace 或客户端观测；业务等待派发、业务验收及发布回执由业务侧记录。原始提示、回答正文、工具参数和隐藏推理不在此响应中。

## 公共执行容量与拒绝反馈

`GET /api/v1/capacity` 使用同一应用 API Key 与业务身份，需要 `tasks:create`。返回本应用聚合的 `tasks`、`executions` 队列 active/limit/available/can_submit，以及 `max_running`、`dispatch_available`。不返回 Task ID、业务正文或其他应用信息。它不创建任务、不占槽位；`advisory=true` 明确表示快照并非原子预留，也不是供应商吞吐保证。

Task v1/v2、工作流 v2、统一执行 v3 和通过 Task 派发的 WorkItem 共用 `ExecutionAdmission` 的队列容量判断；保持既有幂等重放先于新增准入、原队列限额与错误码。业务租户、授权、Worker 和模型路由限制继续在各自边界执行，快照不能绕过它们。

队列拒绝保持原 `QUEUE_LIMITED`／`WORKFLOW_QUEUE_LIMITED`／`EXECUTION_QUEUE_LIMITED`，追加可公开的 `capacity` 数据。容量类错误提供 `retryable` 和 `retry_after_seconds`，可立即重试者同时提供 Retry-After；存储等非瞬时限额不再统一承诺 1 秒后重试。客户端必须保留原操作身份，未知结果不能当作已失败重新建任务。

外部结果交付写操作必须经过显式 Agent 工具授权，协议与配置见 [任务交付工具授权](task-delivery-tools.md)。登记工具不等于授权；历史任务不能追授权限。

Agent 工具可用性与资源授权分别管理，执行前检查 ACL，见 [Agent ACL](agent-acl.md)。

WorkItem 的 execute 根据已发布能力契约选择 v1 或 v2 Task；重放、停止和技术重试使用对应协议，执行列表包含 protocol_version。v1 发布期限仍不超过 300 秒；v2 可显式发布最长 3600 秒的工具型任务，并同时受应用和执行配置期限限制。
