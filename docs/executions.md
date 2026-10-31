# 统一执行能力：单 Agent、工作流与动态协作

多 Agent 的交互流程、结果隔离与评审边界见[协作机制](multi-agent-collaboration.md)。

当前工作区已实现三种模式的统一发布、授权和调用，默认关闭。管理页面“应用接入 → 统一执行能力”提供版本列表、启停、复制版本和结构化 JSON 编辑；选定接入应用后还可进行真实后台试运行；不提供图形流程编辑器。业务只选择已发布的能力版本，不需要按模式切换接口。

机器可读契约见 [v3 OpenAPI](api/executions-openapi.json)。[v1 单任务](application-api.md)、[v2 受控工具任务](agent-tasks.md)及[原始固定图工作流](workflows.md)保持原有调用方式与授权语义。v3 父任务 ID 与原始 v2 工作流 ID 隔离，不能换用旧工作流入口读取或取消 v3 父任务；子任务按自己的 v1/v2 链接访问。本文描述源码能力，不表示现有服务已重启、开关已开启或 Food 已迁移。

## 外部文本参考资料

创建任务可选 `context_refs:[{resource_id,revision,sha256}]`，引用通过 `/api/v1/context-resources` 上传的不可变纯文本或 Markdown。应用和 Key 除 `tasks:create` 外还需 `context:read`，上传 / 删除另需 `context:write`；所有操作使用同一精确业务租户和用户身份。最多 4 项，原文合计 64000 个 Unicode 码点 / 256 KiB；input 仍限 4000 个 UTF-16 代码单元 / 16000 UTF-8 字节。省略与 `[]` 不改变旧幂等指纹。

v3 受理时冻结父级绑定，单 Agent、工作流叶节点、动态规划器与成员均继承同一版本和顺序。后续删除只阻止新根任务引用，已受理父任务的未来子任务继续可读；参考资料不能授予工具、委派或连接权限。完整正文与包装计入执行上下文预算，超限时在模型调用前失败；上传成功不代表所选模型窗口足够。软删除、保留正文 / 元数据配额、无 TTL / 自动 GC 和 V58 升级要求见[上下文资源协议](context-resources.md)。

## 三种模式及共同边界

| 模式 | 发布内容 | 执行方式 |
|---|---|---|
| `SINGLE_AGENT` | 一个已有 v1/v2 基础能力版本 | 创建一个持久子任务，复用既有 Agent / Run / Worker |
| `WORKFLOW` | 固定有向无环图、结果节点、外部输入绑定；可选条件与固定版本子流程 | 发布时展开子流程；根据依赖和条件派发叶任务，最终取指定节点的已校验结果 |
| `MULTI_AGENT` | 固定规划器、成员白名单、成员结果投影和轮次限制 | 规划器每轮选择成员及输入，等本批成员完成后再次规划，或返回最终结果 |

三者使用同一应用 API Key、版本化输入 / 结果 Schema、幂等创建、查询、结果和 CAS 取消接口。规划、执行、评审、汇总可以作为 Agent 的业务职责；这些职责不是部署角色、独立权限类型或可绕过发布策略的调度指令。

动态协作只允许规划器选择发布时冻结的成员名称和符合其 Schema 的输入。规划器不能指定 Agent ID、能力版本、URL、工具清单、新成员、沙箱镜像 / 运行时或任意依赖图。每个规划器 / 成员调用仍是单 Agent 子任务；父协调器只推进数据库状态，等待期间不占 Worker 执行槽。持久人工输入仅支持静态工作流，见下文；[V53 应用委派](application-delegations.md)可限制三种模式的执行。外部业务写工具、连接调用适配器、定时执行、第三方 AgentRuntime 与无界自主递归尚未实现。

固定策略 Sandbox 通过 v2 基础能力接入：`SINGLE_AGENT.single.capability`、工作流节点和动态协作成员均可引用已发布的沙箱能力版本，规划器仍要求无工具。应用需同时具备统一能力、所有传递子流程定义及所有基础能力的当前授权；镜像、权限和资源限制冻结在工具契约中，任何模式及后台试运行都不能扩大。发布和部署步骤见[Sandbox 能力](agent-tasks.md#发布-sandbox-能力)。

## 配置、升级与兼容

```dotenv
AGENT_AUTH_ENABLED=true
AGENT_API_ENABLED=true
AGENT_API_EXECUTIONS_ENABLED=true
# 只有动态协作需要；其余两种模式不依赖这个开关。
AGENT_API_MULTI_AGENT_ENABLED=true
# 仅当引用 v2 只读工具或 Sandbox 基础能力时需要。
AGENT_API_AGENT_TASKS_ENABLED=true
```

新增两个开关均默认 `false`，在 application.properties、根 Compose、分角色 Compose 和 Kubernetes ConfigMap 中保持一致。`AGENT_API_EXECUTIONS_ENABLED` 开启 v3 公开接口和管理发布 / 授权接口；`AGENT_API_MULTI_AGENT_ENABLED` 另外允许动态任务受理与推进。预配置 `WORKFLOW` 和 `SINGLE_AGENT` 不要求打开原始 `/api/v2/workflows` 的 `AGENT_API_WORKFLOWS_ENABLED`。v2 工具基础能力仍受自身开关限制。

先备份并执行 V44（执行版本及独立应用授权）和 V45（统一任务模式、动态状态和节点类型）及后续适用迁移，升级全部参与角色，再开启受理。新增条件 / 子流程定义要求 V51（节点来源、跳过原因与持久结果），须停止旧父任务写入者并统一升级 Gateway / Runtime / Worker 后再发布和受理；旧二进制无法安全解释新冻结图。本机统一实例已于 2026-10-28 完成新版部署、重启及 V51 迁移，v3 仍保持关闭；见[部署记录](application-api.md#2026-10-28-条件与子流程版本部署)。SQL 是执行、版本、派发和预算事实；本地 / Redis 提交后提示加周期扫描负责及时调度，丢失提示不会创造第二个子任务。不要将只识别旧工作流的 Worker 与新动态任务混跑。关闭动态开关会暂停新增动态派发，已有子 Run 仍按原机制执行；父期限、撤权和取消处理继续生效，关闭开关不等于批量取消。已失败的规划器 / 成员仍会投影 FAILED 并取消其他活动子任务；已完成的 delegate 决策在关闭期间不会被消费为下一轮。

HTTPS 与 `X-API-Key` 要求沿用[应用 API](application-api.md#启用与部署)。同一请求只接受一个 Key，不支持同时使用 `Authorization`。生产代理必须正确建立 HTTPS / 转发头信任边界；显式 loopback HTTP 例外仅供本机开发。Kubernetes 公共白名单已增加 `/api/v3`，没有开放 `/admin/`、`/api/admin`、Actuator 或内部 gRPC。

## 可选应用用户委派

V53 新增可选 `delegation_id`：受信业务后端按管理员登记的能力、scope、资源与连接白名单签发限时授权，任务冻结引用并在执行期间复核。委派任务的人工回复必须携带原 ID；不提供时旧应用级任务继续按原协议运行。连接登记不自动创建工具或网络权限，业务用户读取 ACL 仍由接入后端验证。流程、配置及升级要求见[应用委派与连接管理](application-delegations.md)。

## 后台试运行

管理后台在“应用接入”选择一个已有应用后显示“后台试运行”。先显式选择该应用的有效 **Key ID**，再选择有权调用的统一能力版本；页面展示模式、输入 / 结果 Schema，填写 JSON 后点击“提交试运行”。这是一次真实执行，会调用模型及已授权工具并计入应用 RPM、任务、Token 和租户配额，不是模拟或不计费的预览。页面不会自动执行、签发 Key、要求原始 Key、保存输入 / 输出到 localStorage，或替业务端落库。

使用原有管理员 Cookie；所有写操作继续要求准确 Origin 与 CSRF。`key_id` 只是选择现有凭证策略，不是登录凭据，不能凭 Key ID 单独调用这些端点；后台试运行明确拒绝 `X-API-Key` 与 `Authorization` 请求头。后端每次检查该 Key 确属所选应用、当前有效、未撤销，并检查 Key 与应用 scope 的交集及共享 RPM。目录和创建检查当前统一 / 基础能力授权，创建与后续执行沿用原有任务、Token 和租户配额；后续派发仍受当前授权约束。查看历史 / 结果和取消检查当前 Key scope 及试运行归属，因此能力撤权后仍可查看已受理任务或取消。创建至少需要 `tasks:create` 与 `tasks:read`；目录需要 `capabilities:read`，页面因此要求三者齐备才能选择并提交；取消另需 `tasks:cancel`，提交人工回答另需 `tasks:respond`，不会自动授予旧应用或凭证。权限不足的按钮禁用并说明原因。

已有管理控制台与统一执行开关即可使用，无额外试运行开关；动态能力仍需 `AGENT_API_MULTI_AGENT_ENABLED`。升级执行 V46，新增试运行归属记录，受理任务与试运行登记在同一事务提交。创建幂等命名空间与生产 v3 调用独立，后台查询 / 取消只允许登记为该应用后台试运行的任务，不能用生产任务 ID 绕过这一范围。创建及取消记录管理员与 Key ID 审计，不写原始密钥、输入或结果正文。

[试运行 OpenAPI](api/execution-trials-openapi.json)描述以下路径，前缀为 `/api/admin/console/integrations/clients/{client}/execution-trials`，每个请求必须带且只带一个 `key_id=<Key ID>` 查询参数：

| 方法与相对路径 | 用途 |
|---|---|
| `GET /capabilities?key_id=...&limit=100&cursor=...` | 分页读取当前有权调用的三模式版本，返回 `{items,nextCursor}` |
| `GET ?key_id=...&limit=20&cursor=...` | 分页读取当前应用的近期试运行元数据，不返回输入、结果、Schema 或冻结配置 |
| `POST ?key_id=...` | 原 v3 snake_case 创建正文及 `Idempotency-Key`，返回 202 和完整任务快照 |
| `GET /{id}?key_id=...` | 任务及节点状态、模式、实际能力版本 |
| `GET /{id}/result?key_id=...` | 原 v3 最终结果包装 |
| `POST /{id}/cancel?key_id=...` | `{expected_revision}` 及 `Idempotency-Key`，返回 `{command_id,accepted_revision,task}` |
| `GET /{id}/interactions?key_id=...`、`GET /{id}/interactions/{interaction}?key_id=...` | 读取该试运行的持久人工请求与回答 Schema |
| `POST /{id}/interactions/{interaction}/responses?key_id=...` | `{expected_revision,request_hash,response}` 及 `Idempotency-Key`，返回原子回答回执 |

Key 元数据复用 `GET /api/admin/console/integrations/clients/{client}/keys`，不返回原始密钥。近期记录按应用归属，不按创建 Key 或管理员单独划分；Key 轮换后可选择同应用另一个当前有效且权限足够的 Key 查看。应用停用返回 `403 TRIAL_CLIENT_DISABLED`，Key 不可用返回 `403 TRIAL_KEY_UNAVAILABLE`，scope 不足返回 `SCOPE_DENIED`；这些错误不应被当成管理员会话失效。

提交发生网络错误或 5xx 时，页面显示“结果未知”，保留原输入、能力版本与幂等键；“重试原试运行”使用完全相同的请求。取消结果未知同样保留原 revision 和命令键，轮询读到新 revision 也不自动更换。已明确返回的 CAS 冲突要求先刷新任务，再由用户明确取消。页面不会自动重试任何创建、取消或回答命令。人工节点显示等待状态与截止时间，点击“查看人工输入”后才加载请求正文和回答 Schema；回答可填写 JSON。未知回答结果保留原回答、修订、请求摘要和幂等键，刷新到新状态也不重写原命令。明确冲突后保留草稿，要求刷新并再次确认；无 `tasks:respond` 的凭证只能查看。

任务查询在前台以 2 秒串行轮询，遇 429 / 服务错误 / 网络错误退避为 4、8、16、至多 30 秒，成功后恢复正常间隔。隐藏标签页暂停并中止在途读取，恢复可见时只读刷新；终态停止轮询，最终结果只从父 result 接口读取。查询也计入应用 RPM，低额度应用应适当减少同时打开的试运行页面。页面不订阅父 SSE，也不自动访问返回的子任务链接。

切换应用、Key 或能力会中止旧读取并丢弃迟到响应，不将前一选择的任务或结果展示给后一选择；这不会取消已受理的执行。请求可能已经成功时，页面明确提示到该应用“近期试运行”查找。页面刷新也可从近期记录重新打开任务，但不会保存本地草稿或自动恢复一个新的执行命令。

## 发布与授权

平台管理员使用原有管理 Cookie、准确 Origin 与 CSRF，应用 Key 无法发布版本或修改授权。管理请求为严格 camelCase JSON，包括 `workflow.template` 内部字段；这与原始 `/api/v2/workflows` 的 snake_case 请求不同。管理正文最多 128 KiB UTF-8、深度 24；拒绝重复字段、尾随 JSON、未知字段及类型强制转换。

| 管理路径，前缀 `/api/admin/console/integrations` | 用途 |
|---|---|
| `GET /execution-definitions?limit=100&cursor=...` | 分页查看所有执行版本及启停状态 |
| `POST /execution-definitions` | 发布不可变版本，同时冻结全部基础能力定义 |
| `PUT /execution-definitions/{id}/versions/{version}` | `{ "enabled": false }` 启停版本 |
| `GET /clients/{id}/execution-grants` | 读取独立统一能力授权及 revision |
| `PUT /clients/{id}/execution-grants` | `{ "expectedRevision": 0, "grants": ["menu.generate@1"] }` CAS 替换授权 |

授权必须同时满足：当前应用和 Key scope、统一能力及全部传递子流程定义的精确 `id@version` 授权、该定义的全部基础能力 `id@version` 授权，以及各基础能力当前 Agent / 模型绑定 / 执行配置 / 工具策略。MULTI_AGENT 需要规划器和全部候选成员的基础授权，不根据某次模型选择临时放大权限。发布不自动授予任何应用访问权；修改统一授权也不会改动应用的基础 `grants`，两者 revision 独立。最多 64 个统一授权；CAS 冲突返回 409，页面保留未保存输入，管理员需重新加载核对。

版本内容、Schema、图、成员和基础配置快照不可覆盖；变更需新版本。当前应用停用、顶层 / 子流程 / 基础授权撤销、相关版本停用会阻止后续派发，并终止活动编排及取消未完成子任务；冻结快照不是永久授权。原始受理 Key 轮换 / 撤销不会中止已合法接受的执行；后续查询与取消仍须有效且获授相应 scope 的 Key。其他应用访问任务返回 404。业务资源 ACL 仍由业务后端 / 工具适配器维护，`business_reference` 不代表授权。

### 发布单 Agent

以下假设 `text.generate@1` 已发布，输入和结果都采用示例 Schema，每次 Run 的冻结 `maxRunTokens` 不超过 64000。单模式的输入 / 结果 Schema 必须与基础能力完全一致；请使用实际已发布 Schema，不要仅复制示例改名称。

```json
{
  "id": "menu.generate", "version": "1", "mode": "SINGLE_AGENT",
  "inputSchema": {"type":"object","properties":{"text":{"type":"string","minLength":1,"maxLength":2000}},"required":["text"],"additionalProperties":false},
  "resultSchema": {"type":"object","properties":{"text":{"type":"string","minLength":1,"maxLength":2000}},"required":["text"],"additionalProperties":false},
  "limits": {"maxTokens":64000,"deadlineSeconds":120,"maxParallel":1,"maxSteps":1},
  "single": {"capability":{"id":"text.generate","version":"1"}}
}
```

### 发布预配置工作流

下例要求 `text.generate@1` 和 `text.review@1` 都接受 `{text: string}`，最终能力的结果 Schema 与发布的 `resultSchema` 一致；两个基础 Run 各不超过 64000 预留 Token。客户端只传 `input.text`，不能改节点或依赖。

```json
{
  "id": "menu.generate", "version": "2", "mode": "WORKFLOW",
  "inputSchema": {"type":"object","properties":{"text":{"type":"string","minLength":1,"maxLength":2000}},"required":["text"],"additionalProperties":false},
  "resultSchema": {"type":"object","properties":{"text":{"type":"string","minLength":1,"maxLength":2000}},"required":["text"],"additionalProperties":false},
  "limits": {"maxTokens":128000,"deadlineSeconds":120,"maxParallel":2,"maxSteps":2},
  "workflow": {
    "template": {
      "nodes": [
        {"id":"draft","capabilityId":"text.generate","capabilityVersion":"1","input":{}},
        {"id":"review","capabilityId":"text.review","capabilityVersion":"1","input":{},"bindings":[{"inputKey":"text","fromNode":"draft","resultPointer":"/text"}]}
      ],
      "resultNode":"review","maxParallel":2,"maxTokens":128000,"deadlineSeconds":120
    },
    "inputBindings": [{"nodeId":"draft","inputKey":"text","inputPointer":"/text"}]
  }
}
```

模板保留固定工作流的 1–8 节点、无环、依赖与最终节点祖先闭包约束。每节点 `dependsOn` 最多 8 项、输入绑定合计最多 16 项；外部绑定不能覆盖静态字段或节点结果绑定。JSON Pointer 是最长 256 字符的本地 RFC 6901 指针，空串表示整个值。模板中的 `maxTokens/deadlineSeconds/maxParallel` 必须等于外层 limits；不在模板固定 `businessReference`。输入绑定失败或最终输入不满足基础 Schema 时拒绝派发。

### 条件与子流程

这两项仅扩展 v3 发布定义，不改变业务 `POST /api/v3/tasks`、scope、SSE / WebSocket 或可选 ACK 协议。原始 `/api/v2/workflows` 继续使用原 snake_case 固定图语法，拒绝新字段。后台可在持久草稿 JSON 中配置并预检；没有新增图形编辑器。

叶节点可增加如下字段，`when` 与 `skippedResult` 必须同时提供：

```json
{
  "id":"review", "capabilityId":"text.review", "capabilityVersion":"1",
  "input":{"text":"检查菜单","needsReview":true},
  "when":{"inputPointer":"/needsReview","operator":"EQ","value":true},
  "skippedResult":{"text":"无需检查"}
}
```

示例假定基础能力输入允许 `needsReview`，结果允许所示 `text`；发布时仍以真实冻结 Schema 校验。条件在静态输入、外部输入与上游结果绑定全部组装后读取该节点输入。只允许 `EQ/NE/EXISTS/NOT_EXISTS/GT/GTE/LT/LTE`，不执行脚本或模型判断。`inputPointer` 使用本地 RFC 6901，空串选整个输入；缺失字段除 `NOT_EXISTS` 外均为 false，JSON null 属于存在。`EQ/NE` 接受标量比较值（含 null），数值按值比较；数值运算要求数值，不把字符串转成数字。`EXISTS/NOT_EXISTS` 的 `value` 只能缺省或 null。

`skippedResult` 必须是符合该叶结果 Schema 的对象，最多 65536 UTF-8 字节；条件值 false 时原子记录 `SKIPPED`、`CONDITION_FALSE` 和该结果，不创建模型 / 工具任务。下游仍可绑定这个已验证结果，最终节点也可使用它完成父任务；取消或失败导致的普通 `SKIPPED` 没有这种成功结果语义。父事件不复制条件输入或兜底正文，业务最终结果仍从 result 接口获取。

子流程节点以 `subflow` 代替 `capabilityId/capabilityVersion`：

```json
{
  "id":"review", "subflow":{"id":"menu.review.flow","version":"1"},
  "input":{"text":"菜单草稿"}
}
```

引用目标必须是已发布、启用的 `SINGLE_AGENT` 或 `WORKFLOW`，不能引用活动绑定或动态协作版本。单 Agent 子定义将 slot 的完整输入作为叶输入；子流程的 `inputBindings` 从 slot 完整组装后的输入对象取值；外层依赖或结果绑定引用 slot 时，映射到该子图结果叶。slot 本身不支持 `when`；需要条件时，将它配置在子流程内部的 TASK 叶节点上。

发布 / 预检时静态展开并冻结传递定义及摘要，只有一个持久父任务、一组事件 seq、一个 consumer ACK 游标和一套根预算。根为深度 0，最多 3 层子流程引用；展开后最多 8 个节点（含人工节点）且不能超过根 `maxSteps`，并保持无环和结果祖先闭包。根 `maxParallel`（最多 4）与 `deadlineSeconds`（最多 300 秒）不能大于任一传递子定义对应限制；根 `maxTokens` 必须覆盖全部展开 TASK 叶的 Run 预算总和，不因存在可跳过条件而低估准入。`allocated_tokens` 在受理时保留全部静态 TASK 叶的最坏预算；条件跳过不产生叶 Run 或实际模型调用，但不会自动退回父任务的保守分配。所有传递子定义和叶能力均需当前授权，发布不自动授予权限；版本停用或撤权仍阻止后续派发。

冻结的管理侧 `Definition.compiled` 是服务端展开结果，包含 `flatPlan/contexts/leafInputBindings/frozenSubflows`；每个 `frozenSubflows` 项保存 `{ref,definition}` 的完整不可变快照，根摘要覆盖该展开内容。这些字段不属于 `Publication` 请求。发布正文仍受 128 KiB / 深度 24 限制；含全部冻结提示词、工具契约和子定义的存储包另限 1 MiB / 深度 64，旧定义仍按深度 32 限制。普通旧定义保留原序列化形状和摘要；客户端不提交编译结果，也不会在执行途中解析活动绑定来替换已冻结子图。循环、运行时递归、多父任务嵌套和动态图修改仍未开放。持久人工输入采用下节显式节点，不是模型对话中途的续跑。

### 持久人工输入与等待恢复

V52 为 v3 `WORKFLOW` 增加显式 `HUMAN_INPUT` 节点。节点使用 `humanInput` 代替 `capabilityId/capabilityVersion` 或 `subflow`，不创建模型 Task / Run，不占 Worker 执行槽，也不分配模型 Token。它可以复用普通依赖、结果绑定与外部输入绑定，也可出现在静态子流程中；展开后仍最多 8 个节点、3 层子流程，且至少包含一个普通 TASK 叶，暂不支持纯人工图。

例如在 `generate` 节点生成候选菜单后收集回答：

```json
{
  "id":"confirm",
  "humanInput":{
    "title":"确认菜单",
    "responseSchema":{
      "type":"object",
      "properties":{"approved":{"type":"boolean"},"text":{"type":"string","maxLength":2000}},
      "required":["approved","text"],"additionalProperties":false
    },
    "timeoutSeconds":86400
  },
  "input":{},
  "bindings":[{"inputKey":"draft","fromNode":"generate","resultPointer":""}]
}
```

上述 `generate` 必须是图中已发布的 TASK。外层 `limits` 另需提供 `maxWaitSeconds`，例如 `{"maxTokens":64000,"deadlineSeconds":120,"maxParallel":1,"maxSteps":2,"maxWaitSeconds":86400}`；模板的前三项仍与外层一致，模板本身不重复声明等待预算。`humanInput.title` 为 1–256 字符；`timeoutSeconds` 为 1–86400 秒；`responseSchema` 使用平台已有的有界对象 Schema。人工节点自身不接受 `when/skippedResult`，需要条件时在后继 TASK 中判断已确认回答。若人工节点作为最终节点，统一结果 Schema 必须与其回答 Schema 一致。

依赖就绪后，协调器将组装完成的输入保存为请求正文与摘要，创建唯一交互并将节点标为 `AWAITING_INPUT`。父任务仍为 `RUNNING`；节点公开 `interaction_id`、`interaction_expires_at` 和详情链接，`task_id/protocol_version` 为 null。提交有效回答后，节点原子转为 `COMPLETED`，回答成为已校验节点结果；后续节点依赖该结果继续派发，最终结果仍经父 Schema 校验。重启后从数据库中的固定图、完成节点与交互位置继续，不重新执行已完成模型节点，也不恢复中断模型流的隐含对话状态。native `AgentRuntime` 的 interaction / checkpoint / handoff 声明保持原值。

时间预算分开计算：`deadlineSeconds` 保留 1–300 秒活动执行上限，不超过应用 `maxTaskSeconds`；`maxWaitSeconds` 为 1–604800 秒，且必须覆盖全部展开人工节点 `timeoutSeconds` 的合计。任务总 `deadline` 在受理时固定为活动预算与等待预算之和。含等待预算的任务快照额外返回 `execution_deadline` 与 `waiting_since`；暂停时前者为 null、后者为暂停起始时间，未暂停时后者为 0；旧任务省略这两项。只有图中没有已派发任务、没有可运行的普通节点且存在待回答交互时，才暂停活动计时；并行模型仍在运行时不暂停。每个交互还有自创建时起算的独立期限，受父总期限约束。回答不重置 Token 预算或总有效期；活动任务、等待交互均计入现有应用父任务上限。

| 应用接口 | 权限与用途 |
|---|---|
| `GET /api/v3/tasks/{id}/interactions` | `tasks:read`，返回最多 8 项的 `{items}` |
| `GET /api/v3/tasks/{id}/interactions/{interaction}` | `tasks:read`，返回冻结请求、回答 Schema、摘要、状态和修订 |
| `POST /api/v3/tasks/{id}/interactions/{interaction}/responses` | `tasks:respond` 与 `tasks:read`，提交回答；需要 `Idempotency-Key` |

无委派任务的回答使用以下字段；V53 委派任务还必须携带创建时的 `delegation_id`，并复核其 `tasks:create` / `tasks:respond` 权限。`expected_revision` 使用交互修订，不能使用父任务修订：

```json
{
  "expected_revision":1,
  "request_hash":"<从交互详情读取的64位摘要>",
  "response":{"approved":true,"text":"用户确认后的菜单内容"}
}
```

回答必须为符合冻结 Schema 的对象，序列化后最多 4000 个 UTF-16 代码单元和 16000 UTF-8 字节。成功返回 `{command_id,accepted_revision,interaction,task}`，包含原命令的持久回执。响应丢失时必须使用同一幂等键和完全相同的正文核对；读取新 revision 不意味着应创建新回答。同应用的新有效 Key 同时具有 `tasks:respond` 与 `tasks:read` 时可以重放，旧 Key 撤销后不能继续请求。幂等核对先检查当前凭据和任务归属，再读取原回执；新的回答还要检查当前应用执行权限、所有传递能力授权、交互修订、请求摘要及各层期限。回答、节点结果、幂等回执、事件和提交后调度通知在同一事务完成。

交互状态为 `PENDING/ANSWERED/CANCELLED/EXPIRED`。`409 REVISION_CONFLICT`、`INTERACTION_REQUEST_MISMATCH`、`INTERACTION_NOT_PENDING` 或 `INTERACTION_EXPIRED` 需要重新读取并核对；Schema 不符返回 `422 INTERACTION_RESPONSE_INVALID`。取消、撤权或期限到达会关闭未完成交互；迟到回答不能复活终态任务。SSE / WebSocket 新增 `node.awaiting_input`，仅传交互 ID、期限和链接，不包含展示正文、回答或 Schema。业务 ACK 只确认事件消费，不代表提交回答。 长等待不延长单次 SSE / WebSocket 的订阅租约或最长连接时间；连接断开后按原游标 / consumer 恢复，交互状态和截止时间仍保存在数据库。

交互请求、回答和幂等回执属于数据库持久数据，会随同版加密备份一并保存，恢复继续受全局隔离闸门保护。`expires_at` 只终止答复资格，事件保留期只清理事件日志；当前没有交互正文的独立自动删除策略。

当前权限主体是“持有同应用有效 Key 的受信业务后端”，平台不把请求里填写的用户 ID 作为已验证审批人；最终用户登录、审批权及家庭 / 菜单等业务 ACL 仍由接入方验证。此轮不开放外部业务写工具，不把 `approved:true` 当作保存成功回执。管理后台只代理已登记试运行，沿用 Cookie / Origin / CSRF；创建、读取、回答和审计均不扩大应用授权。

本轮源码需要 V52，并统一升级所有参与角色后才可发布含人工节点的定义。当前运行服务仍为已部署的 V51 版本，本轮没有重启、迁移运行库或启用 v3，见[升级要求](distributed-deployment.md#持久人工输入升级)。

### 发布动态协作

先发布一个专用、零历史、无工具的 v1 规划器基础能力 `workflow.plan@1`。其输入 Schema 必须原样采用[规划器输入 Schema](api/execution-planner-input.schema.json)，结果 Schema 必须原样采用[规划器决策 Schema](api/execution-planner-decision.schema.json)。这两份文件是 `DynamicProtocol` 的当前契约，不要附加会改变 Schema 摘要的字段。规划器提示词说明：依据 `input`、最终 `result_schema`、可用 `members` 与 `observations`，只输出 `delegate` 或 `finish` 决策；不能选择白名单外成员，最后一轮必须结束，最终结果满足本业务的发布结果 Schema。

```json
{
  "id": "menu.generate", "version": "3", "mode": "MULTI_AGENT",
  "inputSchema": {"type":"object","properties":{"text":{"type":"string","minLength":1,"maxLength":2000}},"required":["text"],"additionalProperties":false},
  "resultSchema": {"type":"object","properties":{"text":{"type":"string","minLength":1,"maxLength":2000}},"required":["text"],"additionalProperties":false},
  "limits": {"maxTokens":320000,"deadlineSeconds":120,"maxParallel":2,"maxSteps":4},
  "multiAgent": {
    "planner":{"id":"workflow.plan","version":"1"},
    "members":[
      {"name":"writer","description":"生成菜单草稿","capability":{"id":"text.generate","version":"1"},"resultPointer":"/text"},
      {"name":"reviewer","description":"检查菜单需求","capability":{"id":"text.review","version":"1"},"resultPointer":"/text"}
    ],
    "maxRounds":2
  }
}
```

成员最多 8 个，轮次 1–8；`maxSteps` 1–32 统计规划器与成员所有节点，`maxParallel` 1–4 限制一批成员调用。上述 4 步最多容纳“规划器 → 两个成员 → 规划器结束”，不能再递归创建下一批。每次委派同时预留所有被选成员和下一次规划器的步骤 / 完整 Run Token 预算，防止成员用光预算后没有额度收尾；重复调度和恢复不会返还或重复分配该预留。

规划器决策形状为 `{"action":"delegate","calls":[{"member":"writer","input":{"text":"需求"}}]}` 或 `{"action":"finish","result":{"text":"最终菜单"}}`。模型生成的成员输入需通过对应冻结 Schema；最终 `finish.result` 需通过统一结果 Schema。未知成员、非法决策、超轮次 / 步骤 / Token、缺失结果投影或上下文过大都会失败，不会静默降级为成功。

每轮规划输入包含原始业务 input、顶层结果契约 `result_schema`、全部成员的名称 / 描述 / 输入 Schema / Run 预算、已完成成员的结果投影和剩余预算。整个序列化上下文受 4000 UTF-16 代码单元 / 16000 UTF-8 字节限制，包含这些元数据，不能把上限理解为每个成员分别可用的空间。用 `resultPointer` 选择足够短且对下一轮有用的结果；超限显式拒绝，不截断上下文。当前不开放持久原生聊天历史或外部 Memory。

## 定义与活动版本治理

统一定义可先保存草稿、比较旧版本并预检，再发布不可变版本；应用可创建活动绑定并按 CAS 切换 / 回滚。后台流程和管理接口见[定义治理](execution-governance.md)。原直接发布接口保持兼容。

## 业务调用

能力发现：`GET /api/v3/capabilities?limit=100&cursor=...`，需要 `capabilities:read`，返回 `{items,nextCursor}`。只广告当前可用且同时满足顶层 / 全部传递子流程 / 基础授权的版本；公开项含 `id/version/mode/inputSchema/resultSchema/limits/definitionHash`，不返回冻结提示词、内部成员策略或凭据。分页 cursor 绑定应用，不要跨应用复用。

三种模式提交都使用同一请求。下面的版本值决定采用哪份已发布定义，客户端不传 `mode`、`graph` 或 `members`：

```http
POST /api/v3/tasks
X-API-Key: <application-key>
Idempotency-Key: <stable-business-operation-id>
Content-Type: application/json
```

```json
{
  "capability_id":"menu.generate",
  "capability_version":"3",
  "input":{"text":"制定一周高蛋白菜单"},
  "business_reference":{"request_id":"menu-request-42"}
}
```

也可用 `"capability_binding":"menu-production"` 替代 `capability_id + capability_version`，两种选择器严格二选一。`GET /api/v3/bindings` 返回当前应用可调用的绑定。绑定在新任务受理时解析，任务继续返回实际冻结版本；同一原请求的幂等重试不受后来切换、回滚或停用影响。详情见[业务调用与幂等](execution-governance.md#业务调用与幂等)。

需要 `tasks:create`。返回 `202 Accepted`、`Location: /api/v3/tasks/{id}` 和持久快照，只表示已受理。创建幂等键位于当前应用的独立 v3 命名空间；相同键 / 等价请求返回原任务，改参数返回 409，不重复创建或更新原快照。公开请求使用 snake_case，拒绝未知字段、重复字段、尾随 JSON、深度超过 24 或 HTTP 正文超过 64 KiB；input 序列化后最多 4000 UTF-16 代码单元 / 16000 UTF-8 字节并受发布 Schema 限制。`business_reference` 最多 8 个字符串字段、每值 256 字符、总计 1024 UTF-8 字节。

| 路径 | scope | 返回 |
|---|---|---|
| `GET /api/v3/tasks/{id}` | `tasks:read` | 当前父任务与子节点快照 |
| `GET /api/v3/tasks/{id}/result` | `tasks:read` | `{task_id,mode,capability_id,capability_version,data}` |
| `POST /api/v3/tasks/{id}/cancel` | `tasks:cancel` | 持久 CAS 取消回执 |

父快照包含 `id/mode/capability_id/capability_version/status/revision/result_node/max_parallel/max_tokens/allocated_tokens/deadline/created_at/updated_at/finished_at/error/business_reference/nodes/links`。状态为 `QUEUED/RUNNING/COMPLETED/FAILED/CANCELLED/EXPIRED`；时间是 epoch 毫秒，未终结时 `finished_at=0`。`nodes` 包含 `id/status/task_id/protocol_version/kind/round/links`；`kind` 是 `TASK/PLANNER/DELEGATE/HUMAN_INPUT`，静态 round 为 0，动态为 1–8，`protocol_version` 对普通任务是整数 1 或 2，对人工节点为 null。未派发节点 `task_id=null`、`links={}`。展开节点可额外返回 `source_path`，表示原始 slot / child 路径；条件跳过节点返回 `skip_reason:"CONDITION_FALSE"`。字段仅在有值时出现，旧节点不增加空字段；条件为 false 时保持 `SKIPPED`，不会创建叶 Run 或伪造子流程父任务链接。后台试运行展示来源及“条件未满足，已跳过”。

取消提交 `{"expected_revision": <当前revision>}`，并携带独立稳定 `Idempotency-Key`。revision 为非负安全整数；相同命令返回原 `{command_id,accepted_revision,task}`，改参数或版本过期返回 409。取消及首个子任务失败会终止后续派发并取消活动子任务；取消不能反转已经持久成功的结果。恢复时以子任务实际完成时间判断期限：若规定工作已在 deadline 前成功完成，协调器稍后恢复仍能投影 COMPLETED，父 `finished_at` 表示完成事实时间、`updated_at` 表示投影更新时间。

父 `links` 包含 `self/result/events/websocket_events`。三种模式均可订阅持久父级进度事件，也可使用可选 consumer ACK。已派发节点提供原 v1/v2 的对应链接；父流只聚合生命周期、节点进度和结果链接，文本预览与工具详情仍订阅子任务。子结果、规划器决策和文本预览都不等于父任务最终成功；业务确认父任务完成后，再读取统一 result 并在自身业务事务中落库。

## 父任务事件与恢复

新增以下入口，均需要当前应用 Key 的 `tasks:read`，复用任务所属应用检查；查询和观察不会驱动编排或创建缺失历史：

| 方法与路径 | 用途 |
|---|---|
| `GET /api/v3/tasks/{id}/events` | SSE 父级生命周期与节点进度 |
| `GET /api/v3/tasks/{id}/events/ws` | 同一日志的 WebSocket 订阅 |
| `GET /api/v3/tasks/{id}/consumers/{consumer}` | 查询持久业务确认水位 |
| `POST /api/v3/tasks/{id}/consumers/{consumer}/ack` | `{"event_id":"<parent-id>:<seq>"}` 累计业务 ACK |

事件序号在一个父任务内连续递增，与子任务事件序号、任务 `revision` 分开。新任务依次产生 `task.accepted`、节点进度及父终态；同一事务的节点变化先于父终态，重复扫描不会追加重复事件。持久 envelope 与 v2 形状一致，`protocol_version` 为字符串 `"3"`，`sequence` 为十进制字符串：

```json
{
  "protocol_version": "3",
  "event_id": "11111111-1111-4111-8111-111111111111:7",
  "task_id": "11111111-1111-4111-8111-111111111111",
  "sequence": "7",
  "task_revision": 4,
  "occurred_at": 1793174400000,
  "type": "task.completed",
  "data": {
    "status": "COMPLETED",
    "error": null,
    "links": {
      "self": "/api/v3/tasks/11111111-1111-4111-8111-111111111111",
      "result": "/api/v3/tasks/11111111-1111-4111-8111-111111111111/result",
      "events": "/api/v3/tasks/11111111-1111-4111-8111-111111111111/events",
      "websocket_events": "/api/v3/tasks/11111111-1111-4111-8111-111111111111/events/ws"
    }
  }
}
```

父状态事件为 `task.accepted/running/completed/failed/cancelled/expired`。节点事件为 `node.waiting/awaiting_input/dispatched/completed/failed/cancelled/expired/skipped`，数据包含节点 ID、状态、子任务 ID、协议版本、kind、round 和访问链接。新图的节点事件可含同样的 `source_path` 与 `skip_reason`，正常任务快照、持久事件及终态重连快照使用一致投影；条件跳过仍复用 `node.skipped`，也不包含 `skippedResult`；人工输入使用 `node.awaiting_input`，同样不包含请求和回答正文。节点状态反映协调器已确认的事实，不保证包含子任务内部的每个瞬时阶段。父流不复制模型文本、工具参数、规划器决策、业务引用或最终结果正文；完成后使用 `links.result` 获取已校验结果。

普通订阅通过 `Last-Event-ID` 恢复；需要处理完成确认时使用 `?consumer=food-progress` 注册固定消费组，再在业务事务提交后 ACK。consumer 规则、共享额度和清理保护与 v1/v2 相同；ACK 是可选的，不能以 `Last-Event-ID` 代替它。父 consumer 只确认父事件，不会确认任何子任务日志。父流不提供预览投影，`preview=true` 返回 400。

任务快照包含 `event_sequence`、`last_event_id`、`min_retained_sequence` 和 `events_expires_at`。默认按 `AGENT_API_EVENTS_RETENTION_MS` 在终态后保留 7 天，0 关闭自动清理；清理只处理事件，不删除任务、结果或幂等记录。已注册 consumer 的最小 ACK 限制可清理前缀。游标早于已删除水位返回 `410 EVENT_HISTORY_EXPIRED`，应查询父状态/结果并核对业务处理情况，不能靠重新执行任务补事件。

已经读到终态的订阅会结束；从终态后重连返回不带 ID 的 `task.snapshot`，正文为 `{"task": <白名单进度快照>}`。该快照不包含 `business_reference` 或结果正文。升级前的活动任务在下一次协调时可能生成带 ID、`data.baseline=true` 的持久 `task.snapshot`，只声明捕获时的状态；不伪造已错过的派发过程。旧终态没有日志时只返回当前非持久快照，GET 不写历史事件。

部署前先停止旧 Worker/协调器及任务写入，应用 V49 并统一升级参与角色，再恢复受理；旧版本写入者不会为状态变更写父事件，混跑不能保证日志完整。本轮没有自动部署或开启 v3。后台试运行仍使用原有轮询，新增流式接口供业务后端接入；HTTP / WebSocket 帧及 ACK 示例见[应用传输](application-api.md#应用-websocket-事件订阅)。

每应用活动父任务上限为 `min(64, client.maxPending)`，子任务仍受应用队列、Run 并发和租户配额限制。`maxTokens` 是 1–10000000 的保守 Run 预留上限，`allocated_tokens` 统计父已分配预算，不是供应商实际 Token 使用量或费用保证；活动执行期限 1–300 秒且不超过应用上限；人工图另有最长 7 天的显式等待预算和固定总期限。没有父任务 / 版本 / 幂等记录自动保留清理，也没有通过本接口删除版本、任意重置执行或编辑在途图。
