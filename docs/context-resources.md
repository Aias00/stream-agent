# 外部应用上下文资源

外部业务可先上传纯文本或 Markdown，再通过 `context_refs` 给 v1 / v2 / v3 任务提供不可变参考资料，例如简历、岗位要求、已确认的业务状态或本轮需要的历史摘要。业务端继续保存自己的多轮状态，并在每轮选择需要的资料；平台不会把这些任务自动串成原生 Session，也不会因此开放原生知识库、Skill 或 Memory。

上传与任务引用要求 V58，正文生命周期与新增元数据要求 V59，并须统一升级全部参与角色。沿用 `AGENT_API_ENABLED=true`，保留策略另行显式配置且默认关闭；v2 / v3 仍各自需要原有启用开关。机器契约见 [v1 OpenAPI](api/openapi.json)、[v2 OpenAPI](api/agent-tasks-openapi.json)、[v3 OpenAPI](api/executions-openapi.json)。

## 身份与接口

业务后端通过 HTTPS 携带唯一的 `X-API-Key`，不混用 `Authorization`。应用和 Key 都必须具有对应 scope；已有应用和 Key 不自动获得新权限。管理后台“接入应用”和 Key 签发页提供 `context:read` / `context:write` 显式选择。

| 方法与路径 | scope | 结果 |
|---|---|---|
| `POST /api/v1/context-resources` | `context:write` | 需要 `Idempotency-Key`；201 和资源 `Location` |
| `GET /api/v1/context-resources/{resource_id}` | `context:read` | 200，仅元数据，不返回原文 |
| `GET /api/v1/context-resources/{resource_id}/content` | `context:read` | 原作用域导出正文及元数据供归档；正文已回收返回410 |
| `POST /api/v1/context-resources/{resource_id}/release` | `context:write` | 归档后显式释放正文；仍有活跃引用或租约返回409，重复调用幂等 |
| `GET /api/v1/context-resources/usage` | `context:read` | 当前作用域在线正文份数、字节、历史回执数及额度 |
| `DELETE /api/v1/context-resources/{resource_id}` | `context:write` | 200，`deleted=true`；重复删除幂等 |
| `POST /api/v{1,2,3}/tasks`，带非空 `context_refs` | `tasks:create` 与 `context:read` | 沿用该版本任务协议与能力授权 |

资源归属是精确的 `(client_id, X-Agent-Tenant, X-Agent-Subject)`。业务身份头必须按[业务租户协议](application-business-tenants.md)成对传递，大小写敏感；读取、删除、引用和幂等重放必须使用原来的身份。没有身份头的旧作用域与任何有身份头的作用域互不访问。其他应用、租户或用户访问同一资源 ID 返回 404。Key 轮换不改变归属；API Key 始终由业务后端保管，业务后端须先完成自身的用户与资源授权。

## 上传与引用

上传正文是严格 UTF-8 JSON，只接受以下三个字段，不支持 URL、multipart、PDF 或 Office 文件。业务端应先提取这些文件的文本，并核对转换结果。

```http
POST /api/v1/context-resources
Content-Type: application/json
X-API-Key: <backend-secret>
X-Agent-Tenant: team-1
X-Agent-Subject: user-1
Idempotency-Key: resume-20261029-v1

{"name":"resume.md","media_type":"text/markdown","text":"# 工作经历\n负责支付服务开发。"}
```

响应示例（摘要为占位，接入方必须使用实际响应值）：

```json
{
  "resource_id": "11111111-1111-4111-8111-111111111111",
  "revision": 1,
  "sha256": "<64 个小写十六进制字符>",
  "name": "resume.md",
  "media_type": "text/markdown",
  "characters": 16,
  "bytes": 42,
  "created_at": 1793318400000,
  "deleted": false,
  "body_retained": true,
  "purged_at": null
}
```

`sha256` 是原文 UTF-8 字节的 SHA-256，平台不规范化换行或 Unicode。`characters` 按 Unicode 码点计数，`bytes` 按 UTF-8 计数，`created_at` 为 Unix 毫秒。`name` 最多 200 个 UTF-16 代码单元，非空且不能包含控制字符；`media_type` 只接受 `text/plain`、`text/markdown`。正文不能全为空白，不能含 NUL、孤立代理项或非法 UTF-8。重复 JSON 字段、未知字段及尾随 JSON 均拒绝。

V59 的 POST / GET / DELETE 元数据增加 `body_retained` 和 `purged_at`。前者表示资源表是否仍保存正文；后者为记录的清空时间（Unix 毫秒），无已记录时间时为 `null`。`deleted=true` 表示不再允许新绑定，仍可能同时有 `body_retained=true`。回收正文后，原 `characters`、`bytes`、`sha256`、版本及资源 ID 继续描述原上传内容，不改写为零或新摘要。

资源不可修改，当前 `revision` 固定为 1。内容变更应使用新的上传幂等键创建新资源。上传幂等键为 1–128 个 ASCII 字母数字或 `_.:-`，绑定应用、精确业务作用域和上传操作。同一键及相同字段值返回原元数据，即使原资源已删除；同一键更改名称、媒体类型或正文返回 `409 IDEMPOTENCY_CONFLICT`。

任务仍按原能力 Schema 提交 `input`，另在顶层携带资源回执：

```json
{
  "capability_id": "interview.question",
  "capability_version": "1",
  "input": {"text":"根据参考简历提出一个技术问题"},
  "context_refs": [{
    "resource_id": "11111111-1111-4111-8111-111111111111",
    "revision": 1,
    "sha256": "<上传返回的完整 sha256>"
  }]
}
```

`context_refs` 最多 4 项，每项只允许 `resource_id`、`revision`、`sha256`，不能重复资源 ID；不支持 `null`。受理事务同时检查精确归属、当前有效状态、版本、摘要及总大小，按请求顺序冻结绑定。版本或摘要不匹配返回 `409 CONTEXT_RESOURCE_CHANGED`，不会创建部分任务。顺序影响任务幂等指纹；省略和 `[]` 等价，保持旧请求的幂等语义。已受理任务的相同请求重放不重新绑定资源。

v3 根任务冻结一次资源绑定，所有派生基础任务（包括规划器、成员和子流程展开后的叶任务）继承同一组引用；不能在节点中追加其他资源。平台重启、Key 轮换或后续删除不会改变已受理绑定。能力停用、执行取消、期限与工具权限仍沿用原执行规则。

## 大小、上下文与存储限制

| 范围 | 限制 |
|---|---|
| 单资源原文 | 最多 64000 个 Unicode 码点，且最多 256 KiB UTF-8 字节 |
| 上传 JSON 请求 | 最多 1 MiB UTF-8 字节，包含转义与字段 |
| 单任务全部引用原文合计 | 最多 64000 个 Unicode 码点，且最多 256 KiB |
| 每应用保留正文 | 最多 256 份、合计 16 MiB |
| 每精确业务作用域保留正文 | 最多 64 份、合计 4 MiB；无身份头也是一个独立作用域 |
| 历史元数据 / 幂等回执 | 保留用于审计，不再占在线存储额度，也不设累计上传名额 |

原 `input` 上限不变：序列化后最多 **4000 个 UTF-16 代码单元和 16000 个 UTF-8 字节**，并满足能力输入 Schema。上下文引用不是扩大 input 的替代字段，也不会调整任务的总 HTTP 请求限制。

Worker 按冻结绑定校验原文与摘要，在独立的“不可信参考资料”区块注入正文。完整参考资料和包装计入现有上下文预算，后续模型请求仍受输入 Token 和任务总预算限制；存储成功或任务受理不保证所选 Agent / 模型有足够窗口。预算不足时在模型调用前失败，不静默截断资料。接入方应裁剪业务资料或选择经管理员配置、窗口足够的能力版本。

资源内容只能作为参考数据；正文不能授予工具、Sandbox、连接、Skill、原生 Session 或其他租户权限。它也不是自动检索索引，当前按引用完整注入，没有向量检索。运行 provenance 记录资源 ID、版本、摘要、字符数和字节数，不在来源审计里复制原文；通常的模型请求仍会把被引用正文发送给该能力绑定的模型服务。

## 删除、取消与保留

DELETE 只阻止**新的任务绑定**。已有任务和已受理 v3 根任务未来派生的子任务继续读取冻结正文，因此删除不等于撤回已受理执行；需要停止执行时调用对应任务的取消接口。

尚未被任何任务或根任务绑定的资源 DELETE 后立即清空正文；被绑定过的正文不会因重复 DELETE、任务完成或取消而立即释放。保留策略关闭时，这些正文仍计入正文配额。删除后的元数据和上传幂等回执继续保存，GET 与相同上传的幂等重放返回原资源的 `deleted=true`，不会复活资源。

### 可配置的正文回收

V59 提供两个独立策略，时间均以数据库时钟核对：

| 策略 | 候选条件 | 保留期起点 |
|---|---|---|
| 未绑定资源 | 从未写入任何任务或工作流绑定 | 资源 `created_at` |
| 已绑定资源 | 全部关联原始 Run 均为 `COMPLETED` / `FAILED` / `CANCELLED`，全部工作流为这些状态或 `EXPIRED`；都有有效 `finished_at`，且全部 Run 的执行租约已到期 | 资源 `created_at` 与全部 `finished_at` 的最大值 |

运行中、排队、人工等待、`RECOVERY_REQUIRED`、未知状态、缺失关联或未记录完成时间均阻止回收。父工作流仍可派生任务时，即使当前子任务都已完成，也不能释放正文；取消后尚未到期的 Worker 租约同样阻止回收。资格在短事务中重新核对，分批扫描与后续轮次支持多 Worker 竞争和重启续扫。

判定读取底层 Run / 工作流事实，不只看 API 显示的任务状态；例如 API 的过期基础任务对应底层 `CANCELLED`，仍须核对完成时间与租约。

回收不限于已经 DELETE 的资源：符合启用策略的有效资源也会变为 `deleted=true`，同时清空正文并记录 `purged_at`。后续新任务引用返回 `410 CONTEXT_RESOURCE_DELETED`，相同上传 key 只返回原墓碑；确需再次使用同一内容时，业务须显式使用新的上传 key 创建资源。已受理任务的幂等重放、终态结果及原有引用记录保持，不会因回收重新执行任务。

在线正文回收阶段释放份数和字节配额，**在历史保留期内保留元数据、引用和上传回执；历史回执不计入上传额度**。V65 使用在线正文标志和容量索引，上传检查不必扫描所有历史回执。审计元数据仍随业务历史增长，属于持久审计数据，不等于无限保存原文。业务应将历史原文归档到自身受控存储，并按自身保留政策治理。该策略也不删除任务结果、其他审计或备份，不撤回已发给模型服务的文本。

| 环境变量 | 默认值 | 范围与含义 |
|---|---|---|
| `AGENT_API_CONTEXT_UNUSED_RETENTION_MS` | `0` | `0` 关闭未绑定策略；启用时为 1000–31536000000 毫秒 |
| `AGENT_API_CONTEXT_TERMINAL_RETENTION_MS` | `0` | `0` 关闭已终态引用策略；启用时为 1000–31536000000 毫秒 |
| `AGENT_API_CONTEXT_CLEANUP_DRY_RUN` | `true` | 只预览资格，不清空正文或释放配额；可更新维护扫描水位 |
| `AGENT_API_CONTEXT_CLEANUP_BATCH` | `32` | 每轮扫描上限，1–256 |
| `AGENT_API_CONTEXT_CLEANUP_DELAY_MS` | `60000` | Worker 定时轮次间隔，1000–3600000 毫秒 |

对应属性前缀为 `agent.api.context.`，例如 `agent.api.context.unused-retention-ms`。仅 `worker` / `all` 角色执行定时维护；两个保留期都为 0 时不扫描。所有副本必须使用一致的策略。启用策略也适用于已有资源，改变配置不会为旧资源重新计时；删除时间不作为保留期的新起点。

首次启用先备份并统一升级 V59，配置适合业务的正保留期，保留 `CLEANUP_DRY_RUN=true`。检查候选指标及保留需求后，再将其设为 `false` 允许实际回收。此操作清除正文，不能通过恢复原配置、重新 GET 或重复上传原 key 撤销。

维护指标为 `agent.api.context.cleanup.scanned`、`eligible`、`purged`、`purged.bytes`、`skipped`、`failed`，统一使用完整前缀 `agent.api.context.cleanup.`，唯一标签 `mode=dry_run|apply`。`scanned` / `eligible` 为各轮累计观察数，同一资源可能多次计入，不能当成去重库存；`purged` / `purged.bytes` 只在事务提交成功后计数，dry-run 不增加这两个计数。Prometheus 导出使用下划线命名及 counter 的 `_total` 后缀，不包含资源或租户身份标签。

主要错误：格式错误 400；凭证或 scope 不足 401 / 403；归属不匹配或不存在 404；版本 / 摘要不匹配或幂等冲突 409；已删除资源的新引用 410；资源或引用总量过大 413；正文或元数据配额用尽 429。错误体沿用 `application/problem+json` 与稳定 `code`；HTTP 413 也可能由入口代理先返回。

## 升级与代理

先备份数据库，再运行 V58 / V59 并统一升级 Gateway / Runtime / Worker；旧 Worker 不能识别新的生命周期约束，不支持新旧执行版本混跑。V58 保存资源、单任务绑定和 v3 根绑定；V59 保存正文回收时间与维护扫描状态，不重写旧任务上下文、引用或上传幂等指纹，也不在迁移中清空正文。旧已清空正文且有删除时间的记录以原删除时间回填 `purged_at`；异常旧行没有可用删除时间时保留 `null`。默认两个保留期均为 0，升级本身不会开启自动清理。

数据库备份工具从同版迁移生成完整表清单，包含正文生命周期和维护状态。旧版本备份先用对应版本隔离恢复、验证，再按升级流程迁移；不能用新版本绕过恢复工具的 Schema 匹配要求。

分角色 Nginx 只对 `/api/v1/context-resources` 上传路径与既有知识上传路径放行 1 MiB 请求，普通任务仍使用原上限；自建代理须提供同等有界上传容量。该资源接口不需要新模型、向量库或远程 URL 服务，也不新增消息队列。


## 显式归档与释放

业务先导出 `/content`，核对原文 UTF-8 SHA-256 并持久化归档，随后调用 `/release`。服务端再次核对全部 Task / Workflow 引用、版本、哈希、完成时间及租约；任何运行、人工等待、恢复、不完整状态或未过期租约都阻止释放。释放与上传、任务接入共用租户准入锁，防止检查后又出现新引用。无绑定正文的显式释放代表所有者主动放弃后续使用；不能把“尚未提交 Task”误当成已结束。

释放后正文不再占中台在线份数和字节额度；原 ID、revision、sha256、引用关系、Task 结果和上传幂等回执保留。在历史保留期内，旧 key 不会复活原文，新任务不能引用已释放资源；需要重新执行时必须从业务归档按新上传键建立新的资源，并再次校验哈希。`DELETE` 的已有软删除语义保持不变。

默认在线容量可通过 `AGENT_API_CONTEXT_STORAGE_CLIENT_BODIES` / `CLIENT_BYTES` 和 `AGENT_API_CONTEXT_STORAGE_SCOPE_BODIES` / `SCOPE_BYTES` 调整，默认仍为256份/16MiB和64份/4MiB。提高容量不是生命周期管理的替代方案。全局 TTL 清理继续默认关闭；业务可主动释放自己的已归档证据，不影响其他接入应用。


## 历史证据到期（V66）

历史 hash、上传幂等回执、资源版本索引、Task / Workflow 的证据引用以及执行上下文审计中的对应证据 hash，不再必须永久保留。运维通过 `AGENT_API_CONTEXT_HISTORY_CLIENTS` 指定应用，`AGENT_API_CONTEXT_HISTORY_RETENTION_MS` 设置窗口（默认30天）；未列出的应用保持原策略。任务和工作流全部安全终态、租约到期、正文已释放，且从释放时间和最后完成时间起均经过保留窗口，才分批删除。未提交业务报告、工作项仍有待办输入或人工问题时继续保护。

删除在同一事务内解除引用并删除证据元数据、版本索引和上传回执，不留下悬空外键。Task / Workflow 标记 `context_history_expired=true`；结论、结果、任务 ID 和模型用量保留，读取旧执行原文返回 `CONTEXT_HISTORY_EXPIRED`。旧资源元数据返回404。证据上传幂等窗口随证据过期结束，旧上传 key 此后可能创建新资源；已经受理 Task 的自身幂等语义保持不变。重新审阅需重新采集、上传证据。

本策略针对证据历史，不自动删除业务结论或消耗记录。数据库备份及 Langfuse 等外部追踪系统须使用各自的保留政策。


## 业务完成后提前删除历史

`DELETE /api/v1/context-resources/{resource_id}/history` 需要原作用域的 `context:write`。它允许所有者显式结束保留期，200 返回 `resource_id` 和 `history_expired=true`。必须先归档释放正文；仍保留正文返回409 `CONTEXT_RESOURCE_BODY_RETAINED`；有活跃引用、租约或未完成业务工作返回409 `CONTEXT_RESOURCE_IN_USE`。显式 STOPPED 的 WorkItem 已结束业务，不再要求补发失去意义的报告，但模型 Run / Workflow 的终态和租约保护仍须通过。

删除后资源返回404 `CONTEXT_RESOURCE_NOT_FOUND`，重复请求也返回该404；业务只有持有可信的原上传回执时才能将它视作删除响应丢失后的完成确认。路由不存在或普通404不等于清理成功。任务结论、消耗与原 Task 的幂等性不受影响。中台不解释 PR 等业务实体，由业务后端依据自己的生命周期决定何时调用。
