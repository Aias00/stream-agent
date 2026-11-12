# 面向多业务的通用 Agent 能力中台：架构边界与演进方向

更新日期：2026-10-28，按当前工作区源码核对。原分析基线为 2026-10-24、代码提交 `bb737fd`；当时关于“缺少服务端任务 API、模型绑定、结构化结果”的描述已过时，下文以当前实现为准，早期参考适配记录保留在末尾。

本文说明定位和内核边界，阶段目标以[中台实施总纲](agent-platform-plan.md)为准。`/api/v1` 保留[原协议](application-api.md)；默认关闭的 `/api/v2` 已支持只读工具及受控 Sandbox，实际契约见[P1 指南](agent-tasks.md)。P4 已实现兼容的[固定图工作流](workflows.md)和默认关闭的 [v3 三模式统一执行](executions.md)：不可变发布、单 Agent、预配置模板与有界动态协作。四类生命周期 SPI、声明式 Agent `processors` 和 `ExecutionContext` 已接入内核，并具备处理器目录、后台编辑、保存与发布预检及 runtime 支持检查；v3 统一定义已具备草稿、差异、预检发布和应用活动绑定 / 回滚；v3 静态图已补条件、子流程和持久人工输入；独立终端用户审批证明、业务外部写入及更多编排控制仍未实现。代码实现不等于部署或自动切换 Food 协议。

## 定位与验收标准

目标定位为“提供标准接入协议、具备可靠执行与治理能力的通用 Agent 能力中台”。业务系统通过应用凭据和版本化能力接入，保留自己的用户、业务数据与资源授权；中台负责执行治理、流式交付、取消、预算、审计及恢复。Food 是现有业务接入方，聊天/语音应用继续作为原生会话入口。

“通用”应通过不同业务的接入成本证明：新增业务主要增加能力配置和必要的工具/上下文适配，不为 Food 或下一个业务改一套专用传输协议；同一部署可运行隔离的业务 Agent。应用 API 已支持离开中台页面调用，P1 已开放显式授权的服务作用域只读工具，后续继续补交互和上下文的统一契约。无需为此立即拆微服务或发布独立 SDK，也不把任意工作流、调度和数据库适配作为第一阶段前提。

## 当前实际能力

- 单 Maven 工程、单 JAR，以 `all/gateway/runtime/worker` 运行，角色可独立部署。包边界已有静态检查，尚不是独立 SDK 或动态插件发行体系。
- Gateway 同时提供原生会话控制和应用 `/api/v1`。应用接入已有客户端/Key 管理、scope、精确能力版本授权、幂等任务提交、查询、取消、SSE / WebSocket 订阅、Schema 校验结果和 `business_reference`。应用任务在 `/api/v{1,2,3}/tasks/{id}/events/ws` 提供 Header API Key 鉴权的只读订阅，原生 `/ws` 使用独立 Session 协议。`ApiTasks` 是既有持久执行引擎的应用入口，不是另一套执行引擎。
- 部署角色 `runtime` 负责原生连接会话的顺序、绑定 epoch、续租、ACK 和重放；Worker 领取 SQL 中的持久 Run。SQL 数据库保存权威状态与事务边界，支持本地 H2 和 MySQL；Redis 保存可重建输出投影和通知，不承担执行授权或业务事实。
- 已有多 Agent 配置、模型绑定目录与执行配置目录。应用能力发布会冻结 Agent、可选 `processors` plan、输入/结果 Schema、模型绑定和执行配置；部署方维护路由端点及凭据。AgentRuntime 包装 native 模型/工具循环，使用 `ExecutionContext` 接收执行身份、取消、期限与复核回调；其他引擎、checkpoint 与交互恢复未实现。外部执行引擎协议与 pi 接入的设计草案见[执行引擎与 pi 接入方案](execution-engines-pi.md)。
- 独立默认关闭的[有界工作流](workflows.md)可组合已发布 v1/v2 能力：固定图、依赖与结果绑定、父预算/期限、持久子任务派发和取消传播。原始固定图接口不允许模型改图；v3 的 MULTI_AGENT 另行开放固定成员白名单内的有界动态委派。两者可引用受控 Sandbox，仍不提供人工等待、普通外部业务写入或定时执行。
- 原生执行具备上下文、模型与工具循环、文字和可选 TTS，已有 `Models`、`Retriever`、`ToolRegistry`、MCP、工具账本与预算。应用 v1 仍只开放零历史、无工具结构化生成。v2 冻结 serviceScoped 只读工具契约，另允许显式授权的 `sandbox_execute`：固定 digest 镜像、无外部网络/主机写入权限、受预算及清理约束。应用 RAG、Memory、通用 Skill、任意 MCP 与普通外部写工具仍未开放；processor 不能扩大这些权限。

依据：[角色与包边界](backend-packages.md)、[现有架构](architecture.md)、[工具与MCP](tools-mcp-sandbox.md)。

## 影响业务适配的主要边界

| 范围 | 源码事实 | 面向多业务的缺口 |
|---|---|---|
| 业务入口 | 原生 Session、应用 v1 生成与 v2 工具/Sandbox 任务并存；v2 有工具进度及 CAS 取消 | v3 已有业务后端代理的持久人工输入；V53 已有受信应用后端委派与连接登记；独立用户证明、普通外部业务写入与受控资源适配器尚未实现 |
| Agent 定义 | AgentConfiguration、处理器目录与后台有序编辑、保存/发布预检和能力快照；工具契约和 processor 引用均随发布冻结 | v3 已有持久草稿、差异、预检及活动版本回滚；原生 Agent / v1/v2 配置仍沿用现有保存与发布流程 |
| 模型 | `RoutingModels` 按已发布的模型绑定选择部署路由，凭据仍由部署管理 | `Models` 仍将 chat/ASR/TTS 放在同一接口；模型调用能力与完整 Agent 执行能力需要区分 |
| 上下文 | `ContextService` 组织身份、历史、RAG、Memory 和 Skill，并接受受预算约束的 ContextContributor | 内置检索、Memory、Skill 尚未全部拆成贡献器；业务连接与资源授权不能由 `business_reference` 自动推导 |
| 工具 | 原生 ToolRegistry 与账本；v1 禁止工具，v2 开放服务作用域只读工具和受控 Sandbox；ToolPolicy 仅能否决调用 | 连接凭据、普通外部写入授权与最终用户审批分阶段处理 |
| 执行与协议 | 单 Run 的 AgentRuntime；v1/v2 单任务复用 SQL 领取；v3 单 Agent / 固定模板 / 有界动态协作统一发布调用并复用持久子任务 | 人工等待/恢复、无界动态图与定时调度尚未实现 |
| 权限 | 应用 Key/scope/能力授权与原生租户、组织、Agent/工具权限并存 | 外部任务需要冻结权限上限并复核当前撤权；V53 已固定受信应用委派范围；业务对象级 ACL 由接入后端验证，独立用户证明仍待补齐 |
| 存储 | DurableStore 管理会话、任务、输出和事务，ToolLedger 管工具效果，domain 仍直接使用 JDBC | 新运行适配不能绕过内核改状态；交互和编排必须持久化，不能依赖单进程回调 |

关键源码（均位于 `src/main/java/org/streamagent/`）：`domain/access/ApiAccess.java`、`domain/access/ApiTasks.java`、`domain/access/ApiTaskEvents.java`、`domain/admin/ExecutionCatalog.java`、`domain/admin/AgentConfiguration.java`、`domain/security/SessionSecurity.java`、`worker/model/RoutingModels.java`、`domain/model/Models.java`、`domain/context/ContextService.java`、`worker/tools/AgentTools.java`、`worker/tools/ToolEngine.java`、`worker/execution/RunWorker.java`、`infrastructure/persistence/ToolLedger.java`。

## 已落地的执行扩展与声明式装配

`domain.execution.LifecycleProcessor` 定义四类可信扩展，由 `ExecutionProcessors` 按 Agent plan 装配到既有执行链路。未配置 plan 的旧 Agent 保持原行为和序列化格式。

| 类型与 SPI | 当前执行位置 | 内置实现与配置 |
|---|---|---|
| `CONTEXT` / `ContextContributor` | `ContextService` 合并上下文；贡献标记为不可信参考数据，预算不足时省略并记录 | `context.static@1`：`{"text":"业务参考资料"}` |
| `MODEL` / `ModelWrapper` | `AgentTools` 的每次模型流；不接管供应商连接、重试或任务状态 | `model.output-limit@1`：`{"max_characters":4000}` |
| `TOOL_POLICY` / `ToolPolicy` | `ToolEngine` 调用检查及缓存结果访问；只能否决，不能赋权 | `tool.deny@1`：`{"tools":["memory_put"]}` |
| `RESULT` / `ResultAcceptance` | Worker 持久化成功终态之前；原结果 Schema 与 fencing 仍必须通过 | `result.required-fields@1`：`{"fields":["answer"]}` |

### Agent 配置与发布示例

以下是可提交给 `POST /api/admin/console/agents` 的完整 Agent JSON。使用现有管理登录与 CSRF 机制；更新时先读取 Agent，再携带当前 `revision` 向 `PUT /api/admin/console/agents/{id}` 提交。此例无工具、零历史，可发布 v1 的结构化能力，结果 Schema 应声明 `answer` 字段。

```json
{
  "id": "menu_generator",
  "revision": 0,
  "name": "菜单生成",
  "systemPrompt": "依据输入生成 JSON，包含 answer 字段。",
  "enabled": true,
  "contextMaxCharacters": 16000,
  "historyTurns": 0,
  "ragTopK": 1,
  "maxInputTokens": 8000,
  "maxOutputTokens": 1024,
  "maxRunTokens": 32000,
  "allowedTools": [],
  "maxToolCalls": 4,
  "maxToolRetries": 1,
  "updatedAt": 0,
  "processors": {
    "bindings": [
      {"kind": "CONTEXT", "id": "context.static", "version": "1", "config": {"text": "本服务业务域：食品菜单管理。"}},
      {"kind": "MODEL", "id": "model.output-limit", "version": "1", "config": {"max_characters": 4000}},
      {"kind": "TOOL_POLICY", "id": "tool.deny", "version": "1", "config": {"tools": ["memory_put"]}},
      {"kind": "RESULT", "id": "result.required-fields", "version": "1", "config": {"fields": ["answer"]}}
    ]
  }
}
```

plan 最多 16 个 binding，同一个 `id@version` 不重复。列表顺序决定同类处理器的装配顺序，阶段顺序由执行内核固定；MODEL 按列表顺序嵌套包装，靠前者在外层。后台 Agent 编辑页支持添加、删除、上下移动和配置编辑；四个内置实现有专用表单，其他已部署实现用 JSON 编辑器。保存与发布都会检查类型、`id@version` 和配置；未知版本、缺少实现及无效配置会被拒绝。`allowedTools` 仍单独决定工具上限，`tool.deny` 不会授予或安装任何工具。外部应用提交任务时不能携带 plan、实现类或部署参数。

管理目录 `GET /api/admin/console/execution-processors` 只列当前管理节点已注册且获部署白名单允许的处理器，包含 `id`、`version`、`kind`、`description` 与可选 `configSchema`。目录元数据在注册时固定，读取不执行处理器回调；外部实现可不提供 Schema，不能据此推断它无配置约束。目录失败或版本缺失时，页面保留已有计划，不自动换成其他实现。

保存前可将完整 Agent JSON 提交到 `POST /api/admin/console/agents/validate`，检查配置、处理器和当前 revision，并返回计划 hash 与条数。页面在涉及处理器的保存前调用它，最终保存仍重做校验与 revision 检查。仅将现有 Agent 从启用改为停用、其他配置不变时，即使本节点已失去某个处理器或工具，也允许通过当前 revision 停用；重新启用或修改其他内容不享受此例外。

保存 Agent 后，通过 `POST /api/admin/console/integrations/capabilities` 发布 v1，或通过 `POST /api/admin/console/integrations/agent-capabilities` 发布带工具契约的 v2；请求格式分别见[应用 API](application-api.md)与[v2 指南](agent-tasks.md)。发布冻结 plan 及 Agent 配置，后续 Agent 更新不会改变旧能力或已接受任务；需要新行为时发布新能力版本，并显式更新应用授权及调用版本。v3 模板或团队引用基础能力版本，也需发布新的父定义才能采用更新后的叶子版本。

两个发布接口分别提供同正文的 `/validate` POST 路径。发布预检读取已保存的 Agent，检查输入/结果 Schema、工具与模型配置、处理器引用和明确的契约冲突；例如 `result.required-fields` 要求的顶层非空字段被结果 Schema 禁止时，返回 `422 PROCESSOR_PUBLICATION_INCOMPATIBLE`。预检返回 `agentRevision` 与计划 hash；页面在正式发布的查询参数中携带 `expectedAgentRevision`，防止检查后悄悄冻结另一个 Agent 修订。版本不符返回 `409 AGENT_REVISION_CONFLICT`。该参数可选，保持旧发布客户端与冻结 JSON 格式兼容；客户端草稿不是发布权威，预检也不预留能力版本。

Agent 与发布预检均不执行模型、工具或 Sandbox，不创建任务、不保存配置或发布能力，也不写操作审计。配置检查不能证明全部 Schema 组合可满足、自定义插件全部语义正确或兼容 Worker 在线。真正发布和执行仍分别重做各自的权限、版本与资源检查；操作步骤见[管理后台](admin-console.md#执行处理器与保存前检查)。

新发布的基础能力分别冻结业务 `systemPrompt` 与宿主生成的 `protocolInstructions`。管理端的 8,000 字符指令限制不再被内部 Schema 提示占用；发布前检查固定内容与至少 1,000 字符余量能否放入有效上下文预算，超出返回 `422 PUBLICATION_CONTEXT_EXCEEDED`。执行时通过 `ExecutionSelection` 将协议提示交给 `ContextService`，与输入、身份及技能共同计入原有字符和 Token 预算。旧定义缺少该字段时按原冻结指令执行，不重复追加；v3 引用基础能力也保留这份快照。升级全部相关 Worker 后再发布采用该字段的新能力版本。

运行来源审计记录 plan fingerprint、每个 binding 的类型、ID、版本、顺序和 `config_sha256`，上下文贡献另记录内容 SHA-256 与是否纳入。审计不复制贡献正文；配置正文仍保存在受管理的 Agent 定义及发布快照中。v3 统一定义已补入[草稿、差异、预检及应用版本绑定](execution-governance.md)，没有外部代码热装载或自动灰度发布。

### 可信扩展与执行器上下文

新增处理器须实现对应 `LifecycleProcessor` 子接口，作为可信 Spring Bean 随服务构建部署，并将 `id@version` 加入 `agent.execution.processors.allowed` / `AGENT_EXECUTION_PROCESSORS_ALLOWED`。默认白名单为 `context.static@1,model.output-limit@1,tool.deny@1,result.required-fields@1`。这是代码部署加声明式选择，不支持运行时装载任意 Java、远程 URL 或脚本作为 processor，也没有外部热插件市场。受控 Sandbox 是另一个经过授权的工具边界，不能由 processor 配置绕过。

扩展可通过 `description()`、`configSchema()` 提供静态管理元数据，不能包含凭据或部署端点。服务端始终调用实现的 `validate(config)`；可选的 `validatePublication(config, publication)` 用于纯配置兼容检查，其输入是结果 Schema、授权工具集合与协议 runtime 描述，不是在线执行上下文。自定义实现必须保持这些校验无副作用，不能把预检变成真实调用。

`ExecutionContext` 为一次执行提供 run/session ID、epoch、trace parent、取消信号、绝对期限及当前执行权复核回调。Worker 在上下文准备、native 模型/工具循环与结果接受阶段使用同一 scope；NativeAgentRuntime 适配器校验 Run 身份及执行权。它不把数据库状态控制、权限签发或重试所有权交给扩展。

`CONTEXT` 与 `RESULT` 由宿主 Worker 执行；`MODEL` 与 `TOOL_POLICY` 依赖执行器接入对应调用链。`AgentRuntime.supportedProcessorKinds()` 默认不声明任何执行器处理器，NativeAgentRuntime 显式支持四类；仅安装处理器 Bean 不会自动赋予其他引擎这项能力。Worker 领取 API 任务前检查本机实现与实际 runtime，执行时又在 ASR / 上下文准备前、打开 runtime 前复核，防止处理器规则被静默跳过。

公开 v1/v2 的执行契约仍固定为 `native@1`，Gateway 描述的是该协议契约，不是所有 Worker 引擎的实时清单。API 任务只由明确满足该契约、所需模型控制能力及处理器种类的 Worker 领取；不兼容节点跳过，任务继续受原期限约束并等待兼容节点。原生会话允许受信任的自定义 runtime，但尚未增加按 runtime 能力选择原生候选任务的路由；不支持其处理器计划时，会在启动 ASR / 模型前拒绝执行。这个边界不表示已有其他引擎接入、自动引擎切换或完整版本治理。

处理器须遵守传入期限，工具前置策略可能在准入、缓存访问和执行复核时重复调用，必须可重复且不能产生业务副作用。模型源只允许订阅一次，wrapper 不能私自重试或重复订阅；scope 结束会拒绝迟到订阅并取消在途模型流。处理器 Bean 属于部署生命周期，不得把单次 Run 的可变状态放入共享字段，也不得在返回后留下未受管控的后台任务。可信 Java 扩展不是隔离沙箱，宿主不能安全强杀任意阻塞的 Java 回调。

并发是 SPI 的默认调用方式：同一 `LifecycleProcessor` Bean 和工具 `Invoker` 可以同时服务多个应用、会话与 Run，`validate` / `validatePublication` 也可能与执行并发。每次调用的用户、消息列表、凭据、计数器和取消状态必须保存在调用局部变量中。`MODEL` 的响应计数、拼接器等可变状态应在 `Flux.defer` 内按订阅创建，不能将模型流 `cache/share/replay` 后供其他任务复用；异步回调通过显式传入的 `ExecutionContext` 关联身份，不从 Worker 的 ThreadLocal 推断当前用户。作用域只能由所属 Worker 调用或关闭，宿主退出时清理线程状态；不得把 scope 缓存到共享 Bean 中。

工具回调的参数按只读输入处理，远程模型返回的 tool-call ID 只在所属运行内有意义；相关状态须至少使用 Run 身份归属。多步外部调用在每一步前使用 `Invocation.checkActive()`，并在完成、异常和取消时释放资源。白名单只决定能否装配可信代码，不能证明插件线程安全；接入前需通过[并发隔离回归](concurrency-isolation.md)，共享处理器的计数隔离、单流取消及线程复用清理由 `ProcessorConcurrencyTest` 验证。

仍待后续实现：发布审批与自动质量评估；独立终端用户审批证明和 handoff；循环与运行时递归子流程节点；将现有 Skill、检索与 Memory 全面拆分为贡献器；其他 AgentRuntime 引擎及安全 checkpoint/continuation。当前的有界动态成员委派不等于通用条件循环或任意 handoff。

## 建议保留的结构

```mermaid
flowchart TB
    B[Food及其他业务客户端]
    G[Gateway：应用API及原生会话入口]
    A[应用领域：身份、能力版本、任务与结果]
    R[runtime部署角色：原生连接顺序、ACK与重放]
    D[(SQL权威状态、执行租约、事件与工具账本)]
    W[RunWorker：领取、续租、取消和fencing]
    X[AgentRuntime：native执行及能力描述]
    M[模型、已授权工具、上下文适配]
    B --> G
    G --> A
    G --> R
    A --> D
    R --> D
    W --> D
    W --> X
    X --> M
```

图中的 `AgentRuntime` 已实现 native 执行包装，与现有 `runtime/SessionRuntime` 部署角色不同。前者描述一个 Agent 如何执行、返回事件以及支持哪些控制能力；后者解决原生连接和会话协议。新增接口没有创建第二套任务调度、数据库事实或服务身份。

`RunWorker` 保留领取/续租、执行 epoch、取消传播、预算作用域与输出落库边界；native runtime 承接现有模型/工具循环，经受控事件或回调返回结果。运行适配器不能自行写 Run 状态、绕过 ToolLedger 执行工具或直接向客户端宣布成功。`Models` 继续是底层模型调用接口；P1 不要求接入 Claude Code、Codex 等完整外部引擎，也不声明尚未实现的暂停、恢复或插话能力。

## 在现有契约上补齐的边界

1. **可信调用上下文**：沿用应用、租户、session/run 关联和已受约束的 `business_reference`。身份、scope、允许的能力及工具由服务端授权；业务引用只作关联，不证明用户身份、资源所有权或写权限。V53 已有受信应用后端委派与连接引用登记，受控外部调用适配器仍待补齐；Food 继续负责家庭权限和菜谱落库。
2. **外部工具授权**：保留 v1 的无工具语义。P1 的 v2 工具任务需显式发布新能力版本并授权应用，工具集合、Schema/契约版本与预算构成执行快照。实际可执行集合取快照上限、当前应用授权、部署白名单和工具可用性之交集；授权增加不扩大已受理任务，撤权仍在调用前、并发准入后及多步适配的下一次外部请求前复核。不能仅删除 `ApiAccess.register` 的限制，也不能给所有服务身份增加通配工具权限。只读不等于可任意访问网络或业务数据：调用方不能提交任意 MCP 端点、模型路由、工具清单、脚本或凭据来扩大能力，资源 ACL 仍由服务端校验。
3. **工具进度与最终结果**：继续使用 `ToolEngine` 和 `ToolLedger`，对外只投影经过白名单处理的工具名称/调用标识/阶段/结果状态，不直接透传工具参数、完整返回、凭据或内部错误。P1 已分离 v2 的中间预览与最终无工具调用轮次，避免把过程说明拼进最终 JSON；原生聊天和 v1 保持兼容。最终结果仍经 Schema 校验，在同一 fenced 完成事务内落库并发布终态；工具成功不等于整项任务业务成功。
4. **运行能力描述**：业务能力目录回答“允许调用什么业务能力”；native `AgentRuntime` 描述回答“当前执行器真实支持哪些操作”。模型绑定、路由和执行预算继续复用现有目录；工具调用、结构化结果、媒体、恢复和交互能力按实际实现声明，未知或未接通不能视为支持。协议 adapter 不得以静默降级绕过权限或必需能力。
5. **上下文与产物**：原生 RAG/Memory/Skill 机制继续保留。P1 复用部署预置的只读业务适配器及服务凭据，仅访问应用获授的服务级数据或预登记资源，不自动开放知识库、长期记忆、动态连接配置或用户委派。P2 建立连接与用户范围，P3 再开放可组合上下文、产物引用和 Skill 生命周期，明确所有者、授权、版本、来源及保留策略，统一裁剪与敏感数据处理。

运行配置需要可追踪：应用 v1 已在能力发布/任务受理时保存定义快照，Context 审计记录 Agent、模型绑定与执行配置版本。v2 在此基础上增加工具与运行契约版本，而不是恢复时重新采用最新配置。原生会话执行与应用任务快照的现有区别需保留；新接口不能悄悄改变旧任务的路由或预算。

## 可靠性边界不能因通用化而变弱

- **租约只证明执行权，不证明外部效果。** V61 在预算和扩展执行前持久标记准备边界；只有尚未进入准备，或纯文本且实际执行链明确可重放，同时整个 Run 没有模型预留、工具台账、提交输出且恢复次数未满时，才可自动重排。已经获准的模型请求即使没有输出，也不能通过换 epoch 宣称安全重做。`ToolLedger` 记录工具身份和状态，丢失执行权或外部效果不明时保留 `UNKNOWN`，先核对，不盲目重试；历史缺少准备证明的执行同样保守停止。
- **控制取消不等于回滚业务。** 本地数据库写可在 fenced 事务内受保护，外部写必须由业务服务提供操作级幂等与回执查询。后续 P2 的受控写入仍不能承诺任意外部服务 exactly-once；MCP 传输和人工批准均不自动提供业务事务保证。
- **等待须有持久恢复点。** P2 才设计新的交互状态及响应契约：interaction ID、版本、期望输入 Schema、期限、授权主体、逻辑 continuation 和效果账本必须能持久恢复。进入等待和发布事件原子完成，释放执行槽位；回复先幂等落库，再领取新 epoch 继续。重复/失效 interaction 的回复及旧 epoch 的执行回调不得推进新执行，等待时继续受任务总期限约束。没有安全 continuation 的 runtime 应明确不支持该能力，不能从头重跑有工具效果的任务。
- **编排沿用同一执行内核。** 已实现的固定图工作流持久保存依赖、能力快照和子任务派发关系；父等待不占 Worker 执行槽。子任务授权受父快照与当前执行权限限制，预算、截止时间、取消传播和幂等派发见[工作流契约](workflows.md)。v3 已有受限动态成员委派，静态 WORKFLOW 另支持持久人工输入；任意动态图、模型对话交互及外部业务写入编排仍需后续设计。业务 planner/reviewer 角色不等于 `gateway/runtime/worker` 部署角色。
- **业务数据与内核状态分属不同责任。** 业务系统维护自己的表和资源 ACL；工具不能直接更新中台 run/session 表。必要控制通过领域接口进入，读取接口不得触发执行，SSE/WebSocket 都消费同一持久事件序列。已有可选 Kafka 投递不等于任意 Webhook 平台。
- **终态、等待、展示状态不能混用。** 当前应用结果以验证通过为成功前提。未来审批、运行活性、归档/已读信息应分别表达，不能由页面收起、连接断开或 runtime 退出推导业务完成。

## 分阶段实施与验收门槛

阶段编号与[中台总纲](agent-platform-plan.md)一致；P0/P1、受控 Sandbox 以及 P4 的固定图/有界动态协作子集已落地，其余能力仍有各自前置依赖。`agent_task` 使用 `/api/v2/tasks`，兼容工作流使用 `/api/v2/workflows`，三模式统一调用使用 `/api/v3/tasks`；未来人工等待/资源状态继续按草案评审，现有 `/api/v1` 及 Food 接入保持原契约。

| 阶段 | 范围与依赖 | 验收门槛 |
|---|---|---|
| P0：契约评审（已完成） | 架构、v2 草案、权限与副作用语义、阶段依赖 | 已实现与规划能力分开，后续提案不进入实际 OpenAPI |
| P1：授权工具任务（已实现，默认关闭） | native 执行、只读工具及受控 Sandbox 快照、脱敏进度、最终轮次与 `AgentRuntime` 描述 | v1 兼容；授权、结果分离、撤权/取消及重放回归；真实业务与发布另行验收 |
| P2：持久交互与受控写入 | 先完成可恢复 continuation、连接与用户范围、操作级幂等及核对，再开放等待/回复与受控写入 | 等待不占执行槽位；重启后能恢复交互；重复/过期/越权回复被拒或幂等处理；写入超时保留不确定状态，不能自动重复副作用 |
| P3：上下文、产物与 Skill 生命周期 | 依赖 P2 的资源所有者与连接授权；补引用、版本、保留及清理 | 跨应用/用户资源隔离；撤权后不能继续读取；结果与产物来源可追踪；Skill 发布/升级/撤销不扩大旧任务权限 |
| P4：编排、调度与附加传输 | 固定图和有界动态协作已实现，可引用受控 Sandbox；通用条件/循环/子流程、定时及涉及交互/资源/外部写入的编排仍待补齐 | 持久派发、父子预算及取消闭环；迟到完成不覆盖终态；重启不重复创建子任务；新传输复用原授权和事件事实 |

P1 已补无工具结构化生成回归，并通过两个隔离业务的真实 HTTP/SSE、Worker 与确定性模型夹具验证只读工具调用。验证包括能力/工具快照不会随配置增加而扩权、等待并发许可期间撤权、缓存工具结果也要重新授权、恶意工具参数/结果、完成与取消竞争、错误事件脱敏，以及 H2/MySQL 下旧 worker 被 fencing。真实业务联调与 mock 回归分开记账；不以测试夹具证明生产连接或外部系统已接入。

贯穿以上阶段分别统计在线连接、活动 Run、模型/工具并发、等待交互、队列与 SQL 压力。连接容量不等于业务吞吐；历史“10 万连接 600 秒通过、活动阶段失败”的范围不能用作工具任务或多 Agent 的容量承诺。实际结论与目标环境验收以[容量记录](capacity.md)为准。

## 当前不优先做

- 为通用而把每个服务都抽象成接口，或一次拆出十余个模块。
- 将已实现的固定图能力扩张为任意工作流引擎、动态规划或可视化流程平台，而缺少相应业务证据与交互/副作用契约。
- 把数据库事务/fencing搬到Redis，或仅通过Gateway去数据库化解决业务可扩展性。
- 继续只堆连接数，或将所有Provider、所有存储适配列为首批实现目标。

优先验收“接入第二个不同业务是否只改适配模块”，再用明确的兼容性与资源预算维护框架能力。

## 历史参考适配落地记录

以下保留原 2026-10-24 分析基线之后的参考适配记录，整理日期为 2026-10-27。旧文中的“第一阶段”是当时的本地适配验证，不能作为本轮 P1 的验收证据；测试数量为历史结果，并非本轮重新执行。

此前已增加默认关闭的 FAQ 与工单外部 API 参考适配器、可运行的本地模拟业务服务和两份 Agent 配置，见[业务接入指南](business-integration.md)。复用 ToolRegistry 注册口，在当次实现中未修改 Gateway/Runtime/Worker 核心、数据库迁移或会话协议。两个业务可在同一原生内核运行，工具/主体/资源授权、Schema、幂等与不确定写入、取消和撤销会话有契约测试；当时 32 项相关 Java 测试通过，未跳过。业务 API 与规划模型为 fixture，不构成外部应用工具任务或真实生产业务验收。

当时的进一步分析见[从工具接入到业务闭环](framework-business-contract.md)，其中执行完成与业务成功、Run 之外的操作级幂等和可信业务引用仍有参考价值。其关于尚缺服务端调用、能力绑定和结构化结果的历史判断，需按本文当前能力和[应用 API 契约](application-api.md)理解；不能据旧记录认定这些能力仍未实现。

后续工单参考适配增加可信业务服务预登记不可变操作、SQLite 保存操作与回执、跨 Run/重启核对和去重，已应用操作不重复发送写请求；当时 35 项相关 Java 回归通过，无跳过。这证明了操作级幂等的参考路径，但未将受控外部写入或审批开放给应用 v1，细节见[业务接入指南](business-integration.md)。

参考场景进一步覆盖资源分配、通知入队与配额扣减，并增加输入/传输异常、并发冲突、重启恢复和业务拒绝验证。分类、测试入口、实际结果及未测范围统一维护于[业务验证分类记录](business-scenario-validation.md)，不以本地模拟替代生产验收。
