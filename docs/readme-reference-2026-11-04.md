# README 详细说明历史快照（2026-11-04）

本页保存首页精简前的技术说明、配置和历史验收，避免原说明丢失。其中版本、部署地址、任务数量与开关描述是历史快照，不代表当前运行状态。当前能力以[中台总览](platform-capabilities.md)为准，部署操作以各专项指南为准。

---

# Stream Agent

面向多业务 Agent 接入的 Java 运行时：提供可靠会话、持久任务、流式输出、模型与工具调用，以及租户隔离和执行治理。当前以实时文字/语音应用作为参考入口，通过不同业务示例验证框架边界；可选的应用 API 已支持独立模型绑定和执行配置、v2 只读工具与受控 Sandbox 任务，以及统一发布和调用的单 Agent、预配置工作流、动态多 Agent 三种执行模式。v3 静态工作流已补入持久人工输入，并支持[受信应用后端委派与连接登记](../docs/application-delegations.md)；独立用户登录证明、外部业务写适配器和 A2A 仍在规划中。

默认 `fake` 模式无需模型密钥；真实模型默认通过兼容的 Chat Completions、ASR、TTS 接口接入，文本和函数工具流也可选择 Responses / Anthropic / Gemini 协议适配。前端使用 React、TypeScript、Vite、assistant-ui，构建后随 Java JAR 分发，无需额外 Node 服务。

## 当前能力与架构

完整能力清单、总体架构、任务执行与持续工作三张图，以及已实现/配置启用/待增强的边界，见[Agent 中台能力总览](../docs/platform-capabilities.md)（2026-11-04 更新）。

多任务的上下文、输出和重连游标隔离，以及共享插件的并发要求，见[并发隔离与回归](../docs/concurrency-isolation.md)。

应用 API 支持[业务租户与用户分层配额](../docs/application-business-tenants.md)：受信后端声明通用身份，任务、流重放及工作流派生保持同一归属，应用总配额之下分别控制排队、执行、请求和 Token。Food 已有按家庭及用户适配的代码；启用需协调升级中台与 Food。

后端为一个 Java21 / Spring Boot 工程、一个 JAR，可按 `all`、`gateway`、`runtime`、`worker` 角色运行并独立扩容：Gateway提供会话HTTP/WS及应用HTTP/SSE/WebSocket入口，Runtime负责连接、顺序与重放，Worker领取持久任务并执行模型/工具。MySQL保存权威状态，Redis是可重建的输出投影，Kafka用于可选Outbox事件投递。

| 能力 | 当前实现与入口 |
|---|---|
| 应用接入 | API Key、能力版本、结构化任务、SSE / WebSocket 续传、持久消费组与业务 ACK、配额；[v1 接入](../docs/application-api.md)、[v1 OpenAPI](../docs/api/openapi.json) |
| 服务端 SDK | 独立 Java / TypeScript 库：v1 绑定校验、有界 HTTP/SSE、持久操作适配与恢复判定；[SDK 与业务边界](../sdk/README.md) |
| 外部参考资料 | API Key 与业务身份隔离的不可变文本资源、v1/v2/v3 冻结引用、执行预算与来源审计；[上下文资源协议](../docs/context-resources.md) |
| 应用 Agent 任务 | 默认关闭的 v2、服务作用域只读工具与受控 Sandbox、契约快照、工具进度、最终结果分离及 CAS 取消；[P1 指南](../docs/agent-tasks.md)、[v2 OpenAPI](../docs/api/agent-tasks-openapi.json) |
| 统一执行模式 | 默认关闭的 v3：单 Agent、版本化工作流模板、受约束的动态多 Agent；统一发布、独立应用授权与调用、持久父级进度与可选 ACK；[三模式指南](../docs/executions.md)、[v3 OpenAPI](../docs/api/executions-openapi.json) |
| 定义治理 | v3 持久草稿、版本差异、预检发布、应用活动版本绑定与 CAS 回滚；[使用说明](../docs/execution-governance.md)、[管理 OpenAPI](../docs/api/execution-governance-openapi.json) |
| 后台试运行 | 选择应用、现有凭证 ID 和能力版本，执行三种模式，查看节点 / 结果、历史记录及取消；[使用说明](../docs/executions.md#后台试运行)、[管理接口](../docs/api/execution-trials-openapi.json) |
| 应用 Sandbox | 发布带冻结沙箱策略的 v2 基础能力，供单 Agent、工作流、多 Agent 成员及后台试运行使用；固定 digest 镜像、权限与预算复验、取消清理；[接入说明](../docs/tools-mcp-sandbox.md#sandbox) |
| 固定图兼容接口 | v2 固定能力依赖图、持久子任务、输入绑定、预算与取消传播；[工作流指南](../docs/workflows.md)、[工作流 OpenAPI](../docs/api/workflows-openapi.json) |
| 会话与恢复 | client_seq / command_id去重、ACK、断线重放、连接epoch、租约与背压；[可靠性协议](../docs/reliability.md) |
| 任务执行 | 持久Run、取消、execution epoch fencing、明确的中断恢复与重试语义；[执行控制](../docs/execution-controls.md) |
| 模型与工具 | fake / Chat Completions / Responses / Anthropic / Gemini、受控工具循环、MCP及可选容器Sandbox；[模型协议](../docs/application-api.md#模型绑定与执行配置)、[工具接入](../docs/tools-mcp-sandbox.md) |
| 执行扩展 | 四类生命周期 SPI、后台处理器配置、发布预检与版本冻结、`ExecutionContext`；[可用规则与配置示例](../docs/framework-architecture-direction.md#已落地的执行扩展与声明式装配) |
| 上下文 | 私有及租户ACL共享知识、BM25、Memory、预算裁剪及来源审计；[RAG与Memory](../docs/rag-memory.md) |
| 知识版本 | Session 私有文本 / Markdown 导入、原文保存、CAS 替换与重建、版本化引用；[知识索引](../docs/knowledge-indexing.md) |
| 会话摘要 | 默认关闭的持久滚动摘要，与最近完整对话共用预算；`historyTurns=0` 不读取或生成摘要；[配置与边界](../docs/conversation-summaries.md) |
| Skill 内容包 | 原生认证 Session 的只读内容快照、授权过滤和按问题选择参考资料；外部应用尚无 `skill:*` 契约；[内容包指南](../docs/skill-packages.md) |
| 质量评测 | 固定 dev / holdout 样本、检索或离线观测报告、兼容性校验后版本对比；合成数据仅验证工具；[评测指南](../docs/quality-evaluation.md) |
| 批量调用 | 基于已有应用 API 的客户端工具，逐项复用任务权限、幂等和配额；[批量执行](../docs/batch-execution.md) |
| 多租户与身份 | JWT/JWKS、内置账号、OIDC、组织角色、用户权限上限与资源配额；[身份与租户](../docs/security-tenancy.md) |
| Agent与管理 | 持久化多个Agent的提示词/工具/预算、会话固定绑定、配置快照、CSRF和审计；[管理后台](../docs/admin-console.md) |
| 观测与部署 | Prometheus / OpenTelemetry、Langfuse 工程内任务与 AI 观测、数据库与工具指标、Compose / Kubernetes模板；[观测](../docs/observability.md)、[Langfuse 接入](../docs/langfuse.md)、[分布式部署](../docs/distributed-deployment.md) |

应用能力可按发布版本独立绑定模型路由和执行配置，普通聊天使用部署默认模型；供应商凭据仅在服务端使用。管理后台、业务示例、MCP及Sandbox按配置显式开启；管理后台没有默认密码。账号同步、租户委派、恢复及存储的具体边界见文末专项文档。

源码职责与约束见[后端包边界](../docs/backend-packages.md)，产品交互与前端开发见[前端说明](../docs/frontend.md)，依赖归属见[开源许可](../THIRD_PARTY_NOTICES.md)。

中台职责、实施顺序与验收标准见 [Agent 能力中台架构与实施计划](../docs/agent-platform-plan.md)。v1/v2 基础能力继续兼容，新的 `/api/v3/tasks` 以能力 ID、版本和输入选择已发布的执行模式；接入方无需提交图或成员配置。v3 静态工作流支持[持久人工输入](../docs/executions.md#持久人工输入与等待恢复)；[协议演进草案](../docs/api/agent-task-proposal.md)中的独立终端用户证明、业务写工具、模型会话检查点、递归委派、定时调度、Webhook 及 A2A 适配仍未实现。

`AGENT_API_EXECUTIONS_ENABLED` 开启统一入口，动态协作另需 `AGENT_API_MULTI_AGENT_ENABLED`；两者默认关闭。v3 工作流支持确定性条件和发布期静态子流程展开，最多 3 层引用、8 个展开节点，共享根预算、最多 4 并发及 300 秒活动执行预算；条件 false 使用发布时校验的兜底结果而不创建叶任务。动态协作最多 8 轮规划、32 个总步骤、4 个并发子任务，并受到总 Token 和期限限制。旧 `AGENT_API_WORKFLOWS_ENABLED` 仅控制 v2 原始图入口。条件 / 子流程要求至少 V51，并须统一升级全部角色再发布新定义；安装新版不自动启用统一执行入口。见[协议与限制](../docs/executions.md#条件与子流程)和[升级说明](../docs/distributed-deployment.md#条件与静态子流程升级)。

v3 `WORKFLOW` 可声明 `humanInput` 节点和独立的 `maxWaitSeconds`（最多 7 天），请求及回答持久保存；仅纯人工等待暂停活动计时，不占 Worker 名额。回答通过 `tasks:respond` 与 `tasks:read` 双权限、请求摘要、CAS 和幂等校验，后台试运行可查看并提交 JSON 回答。人工输入要求至少 V52 和显式开启 v3。该能力恢复的是图节点进度，原生模型对话仍未支持持久检查点。

## 标准应用 API 接入

Java / TypeScript 业务后端可使用[独立 v1 SDK](../sdk/README.md)，统一绑定校验、有界流读取与持久恢复规则。Interview 和 Food 已分别接入并更新本机后端，旧任务、身份、能力版本和幂等键保持；构建与部署证据见 [SDK 接入验收](../docs/validation.md#2026-10-29-java-与-typescript-sdk-及业务接入)。

业务后端通过 HTTPS + JSON + `X-API-Key` 调用版本化能力，提交任务取得 task ID，再领取通过 JSON Schema 校验的结构化结果。v3 根任务提供状态、结果、CAS 取消及持久父级进度事件；三种模式均可通过 SSE 或 WebSocket 观察节点派发与终态，并选择持久业务 ACK。v1/v2 事件保留生成预览与工具进度，父流只聚合状态、节点和结果链接，文本预览仍从子任务读取。所有版本均支持 `Last-Event-ID` 重放；只有校验成功的结果可进入业务处理。应用 WebSocket 位于 `/api/v{1,2,3}/tasks/{id}/events/ws`，使用业务后端保管的 API Key；原生 `/ws` 与 gRPC 继续提供独立的文字/语音 Session 协议。

需要向任务提供简历、文档或业务状态时，先通过 `/api/v1/context-resources` 上传受控文本，再在 v1/v2/v3 创建请求携带 `context_refs`。最多 4 项、合计 64000 个 Unicode 码点 / 256 KiB，原 input 的 4000 个 UTF-16 代码单元限制不变；需显式授权 `context:write` / `context:read`。引用按应用与精确业务身份隔离，v3 子任务继承父绑定，不授予原生知识库、Skill 或工具权限。V59 增加默认关闭的正文保留策略：未绑定资源及全部引用已安全终态的资源可分批回收，先以 dry-run 查看候选；运行中、人工等待、待恢复及仍持租约的任务继续保留正文。V65 支持原作用域导出归档及安全终态后的显式正文释放；元数据、引用与上传幂等回执不占在线名额；V66 支持按应用设置有限的证据历史保留期，到期一并清理，结论和消耗记录保留。配置、预算与升级要求见[上下文资源协议](../docs/context-resources.md)。

需要可靠业务消费时，v1/v2/v3 均可用 `GET /tasks/{id}/events?consumer=food` 注册固定消费组；业务事务与事件去重记录提交后，再 `POST /tasks/{id}/consumers/food/ack`，正文为 `{"event_id":"<task-id>:<seq>"}`。重连从数据库确认位置补推，`Last-Event-ID` 不会代替业务 ACK；已注册消费组的未确认事件会阻止过期清理。必须在历史裁剪前注册，消费者不会自动失效。重复交付需要业务端幂等处理，详见[持久业务消费与 ACK](../docs/application-api.md#持久业务消费与-ack)及 [Python 示例](../examples/api/README.md)。

以下步骤保留 v1 结构化生成接入；Food 当前调用不变。

1. 为应用 API 实例设置 `AGENT_API_ENABLED=true`、`AGENT_AUTH_ENABLED=true`，并单独启用[管理后台](../docs/admin-console.md#首次启用)。Gateway、Runtime、Worker 使用一致开关；两套 Compose 已透传，Kubernetes 在 `agent-config` 中配置。纯应用接入可不配置外部 JWT。
2. 在后台创建无工具、零历史的专用 Agent，发布含输入/结果 Schema 的能力版本，可选择模型绑定和执行配置；发布内容冻结，修改需新版本。
3. 在“接入应用”登记业务应用，设置能力授权、scope、队列/并发/请求/Token 配额，再签发有期限的 Key。多个 Key 共用应用配额；Key 明文只展示一次，由业务后端保管。

后台支持应用启停、Key 轮换与撤销、历史 Key 分页、最近任务及累计用量。Key 列表首页完整展示有效 Key；公共能力目录返回应用已授权且启用的版本。应用身份、Key 和执行租户使用统一 ID，业务用户及资源权限仍由接入方检查。

任务创建或安全重新排队提交后立即唤醒 Worker 扫描，释放执行槽位时继续补位；分角色部署可使用 Redis 提示，保留启动和周期扫描，SQL 领取与租约仍决定唯一执行。首段文本直接进入持久化，事件提交后唤醒 SSE 订阅；分角色部署可通过 Redis 通知 Gateway，保留 250ms SQL 轮询兜底。执行配置分别控制首个上游 SSE 帧与后续流式空闲时限，兼容旧配置快照；模型与 TTS 读取在下游背压暂停时不误计上游空闲超时，生成总期限仍持续计时。模型首文本、首文本持久化和 SSE 交付分别提供耗时直方图，见[首响应观测](../docs/observability.md#首文本与-sse-交付延迟)。

应用 SSE / WebSocket 按 UTF-8 字节分页，并限制编码帧、待完成网络写入及写入停滞；关闭慢订阅不会取消任务。V40 为公共事件增加保留水位：v2 默认在终态后保留 7 天，v1 默认不自动清理；V49 的 v3 父事件沿用 7 天保留配置。历史终态首次登记截止时获得完整宽限期；已清理的旧游标返回 `410 EVENT_HISTORY_EXPIRED`，任务、结果、幂等和原生审计仍保留。配置及恢复步骤见[事件读取与保留](../docs/application-api.md#sse-字节预算与事件保留)。

内部租户前缀 `api:`、`api-control:` 不对原生用户开放；历史重名会明确拒绝配置覆盖。已接受任务可在能力停用后按原幂等键查询原任务，仍需有效 Key 与权限，不重复执行。

完整步骤、传输与配额限制见[接入协议](../docs/application-api.md)，接口契约见 [OpenAPI](../docs/api/openapi.json)，Food 和通用文本能力配置及 Python HTTP/SSE 客户端见 [`examples/api/`](../examples/api/)。v1 覆盖无工具结构化生成；只读工具和受控 Sandbox 使用独立的 [v2 接口](../docs/agent-tasks.md)，额外设置 `AGENT_API_AGENT_TASKS_ENABLED=true`，通过管理 API 发布冻结的服务作用域工具契约，Sandbox 还需显式启用其应用策略。现有 MCP/用户工具不会自动开放，后台暂无工具契约专用表单。Webhook、OAuth 客户端授权及 A2A 适配仍待实现。

本机统一为一个中台实例：浏览器及远程客户端通过 Tailscale HTTPS 入口 `https://aiass-mac-mini.tail73d4c.ts.net` 访问，同机业务后端通过 `http://127.0.0.1:18080` 接入同一中台和数据库。网页使用账号登录，业务应用使用各自的 API Key。最近确认中台部署为 `20261030-021208-application-rag`、数据库 V62；应用知识库及版本化检索策略已部署，见[配置与接入](../docs/application-rag.md)和[验收](../docs/validation.md#2026-10-30-应用知识库与版本化检索策略)。执行准备门禁与崩溃恢复保护已部署，存在模型准入或未证明安全的准备效果时不自动从头重跑。共享模型容量治理与正文自动回收仍关闭，见[本轮验收](../docs/validation.md#2026-10-29-执行准备门禁与模型准入后的崩溃恢复)；新发布协议明确枚举值及字段边界，历史能力定义继续冻结。Food 使用家庭 / 用户两级身份与配额，并固定校验已知能力版本的 Schema 摘要。Interview 使用本地账号、个人空间和持久 SSE 预览，新简历分析选择能力版本 `interview.resume.analyze@2`，其余六类及历史任务保留 `@1`；仍通过 v1 任务接口接入。Interview 后端为 `127.0.0.1:8082`、前端为 `127.0.0.1:5176`，独立 PostgreSQL、Redis 和对象存储不与 Food 共享。本轮补齐 Worker 路由准入、服务身份数据库时钟及带鉴权的 gRPC 就绪探测，Interview 补齐并发状态保护、评估补投和页面恢复，见[本轮修复与部署](../docs/validation.md#2026-10-29-worker-路由准入任务时钟与-rpc-就绪修复)。此前修复及验收见[简历结果契约修复](../docs/validation.md#2026-10-29-简历结果契约与版本恢复修复)，账号隔离见[流式接入验收](../docs/validation.md#2026-10-29-interview-账号隔离与流式接入)。

V55–V58 迁移已应用，可选能力仍由运行开关控制；当前 v2 / v3、动态协作及工具仍关闭。中台本机及 HTTPS 健康检查、37 条 Food 历史任务保留、Interview 结果摘要与业务操作关联证据见[V58 部署与面试联调](../docs/validation.md#2026-10-29-v58-部署与面试业务真实联调)。历史 SSE / WebSocket 重放证据保留于[V54 部署记录](../docs/validation.md#2026-10-28-v54-与-food-业务租户接入部署)。旧 `18081` 实例已退役，Food 的启停脚本不再部署或启动中台；早期合并过程见[统一部署历史](../docs/application-api.md#本机统一部署)。

## 业务接入与模拟验证

需要 Agent 调用业务工具时，通过现有工具注册接口和独立业务适配器接入，复用会话、Worker、权限、预算与账本。五份Agent配置和可运行的本地业务API位于 [`examples/business-reference/`](../examples/business-reference/)，示例默认关闭。

| 参考场景 | 验证的业务语义 |
|---|---|
| FAQ查询 | 只读、租户隔离、来源及结果schema校验 |
| 工单备注 | 业务端预登记不可变操作，跨Run/重启核对、去重；写后断连保留UNKNOWN |
| 资源分配 | 同一名额并发竞争只有一个成功者，明确返回业务拒绝 |
| 通知入队 | 重复提交不重复入队；QUEUED不等于已送达 |
| 配额扣减 | 并发不超扣、不出现负数，支持恰好扣完及余额不足的明确拒绝 |

模拟入口需要Java21、Maven和Python3；测试启动独立H2、随机端口HTTP/WS/gRPC及SQLite业务服务，不需要真实模型、MySQL或Redis：

```bash
JAVA_TOOL_OPTIONS=-Duser.timezone=UTC mvn -B -Dfrontend.skip=true \
  '-Dgroups=business-reference | business-scenarios' test
```

这是确定性规划模型与本地业务API的自动化模拟，不会发送真实通知。生产 `fake` 模型只返回模拟文字，不会主动调用业务工具；手工业务演示需使用支持工具调用的兼容模型。

当前业务及相关兼容回归 **71项通过，无失败、错误或跳过**。上面的分类命令只跑业务用例；包含原工具/Agent/MCP回归的完整命令、分类、预期和实际结果见[验证分类记录](../docs/business-scenario-validation.md)。覆盖正常流程、权限隔离、并发幂等、故障恢复、输入边界、传输异常及取消/撤权，不替代真实业务联调。

业务端先登记 `operation_id`，模型仅引用已授权的操作；写前重新检查权限和任务状态，未知效果通过业务回执核对。`generation.completed`只代表执行结束，不能替代APPLIED业务回执；已发出的外部请求也不能靠取消保证回滚。完整步骤见[业务接入指南](../docs/business-integration.md)。

业务 Skill 已支持[配置式定义与授权过滤](../docs/skills.md)：按 Agent 绑定、Skill scope、额外权限和依赖工具可用性过滤后才装配到模型上下文；不授予底层工具权限，默认关闭。新增[内容包](../docs/skill-packages.md)兼容原 JSON catalog，可将指引和参考资料分开维护，由 Worker 启动时加载；当前适用于原生认证 Session，外部应用 API 尚无 `skill:*` 授权与发布绑定。

Agent 可在后台“执行处理器”中添加规则、编辑配置并调整顺序，也可通过管理 API 配置 `processors.bindings`。内置规则为 `context.static@1`、`model.output-limit@1`、`tool.deny@1` 和 `result.required-fields@1`，分别用于上下文贡献、模型流包装、工具否决及结果接受。保存前预检配置；发布能力时检查可判定的结果契约冲突，并用 `expectedAgentRevision` 防止预检后的 Agent 改动被意外发布。新版本冻结 plan，已接受任务继续使用原快照。处理器目录暂不可用时保留草稿，已撤下的规则仍允许在配置不变的前提下停用 Agent。操作见[管理控制台](../docs/admin-console.md)，完整 JSON 见[配置示例](../docs/framework-architecture-direction.md#agent-配置与发布示例)。

运行来源审计记录版本、顺序及配置/内容 hash；`ExecutionContext` 提供执行身份、取消、期限和执行权复核。自定义 Runtime 必须显式声明并实现模型包装、工具策略扩展点；不兼容的 API 任务留给兼容 Worker，普通会话在模型调用前拒绝执行。公开 v1/v2 能力仍使用 `native@1` 契约。

新增处理器须作为可信 Spring Bean 随服务部署，并加入 `AGENT_EXECUTION_PROCESSORS_ALLOWED` 白名单；外部应用不能提交任意 Java、URL 或脚本来热加载处理器。v3 已补齐持久草稿、版本差异、预检发布和应用活动版本切换 / 回滚；工作流条件和发布期静态子流程展开已补入源码；独立终端用户审批证明、模型会话恢复与 handoff、循环、运行时递归子流程、Skill/检索/Memory 的完整贡献器拆分仍在后续范围。

框架入口另有[统一执行约束](../docs/framework-execution-constraints.md)：部署上限不可被Agent配置放大，工具白名单/写开关和缓存访问均在执行侧复核，参数与迟到结果也受校验。

应用能力已有模型绑定、服务端调用、只读工具和受控 Sandbox、结构化结果及三种执行模式；v3 定义治理已有草稿与版本选择闭环；后续重点是发布审批 / 自动质量评估、业务资源与连接授权、持久交互，见[中台实施计划](../docs/agent-platform-plan.md)。[框架架构演进](../docs/framework-architecture-direction.md)说明实现边界，[业务闭环复盘](../docs/framework-business-contract.md)保留操作幂等与可信回执的设计依据。

[持久工作项与人工待办](../docs/work-items.md)提供 P1 显式协调闭环：输入归属与退回路由、v1 执行关联、结构化报告、人工回答及结束续办，默认关闭；[工作项 OpenAPI](../docs/api/work-items-openapi.json)。
[版本化资源与任务隔离](../docs/versioned-resources.md)：通用资源来源、固定版本快照和任务绑定，首版提供共享 Git 对象库的离线只读连接器；PR 监听与分诊保留在独立业务示例。

[PR / Issue 收集与处理示例](../examples/repo-triage/README.md)：独立业务适配器采集 GitHub，使用标准工作项完成分诊、PR 初评、人工澄清和建议验收。 支持一键登记、私有凭证配置和定时调度；[结构化 SSE 执行过程与运行保护](../docs/execution-progress.md)。

持续工作、后续输入路由、产物验收与业务动作的分阶段增强计划见[持续 Agent 中台方案](../docs/continuous-agent-roadmap.md)；该文档为待实施设计。

## 本地容量现状

高并发分层、调度、配额、背压和已验证边界见[高并发处理说明](../docs/high-concurrency.md)。动态团队的规划、派发、结果交换与恢复边界见[多 Agent 协作机制](../docs/multi-agent-collaboration.md)。

**已验证单机10万长连接保持10分钟；尚未验证该连接规模下的完整业务处理能力。**

环境为M4 Pro14核/48GiB宿主、24GiB Linux VM，4 Gateway / 2 Runtime / 2 Worker，MySQL、Redis及压测客户端运行在同一隔离Linux网络，模型为fake。

| 验证项 | 结果 |
|---|---|
| 100000在线连接保持600秒 | 通过 |
| 10万在线后的300秒活动任务 | 未通过；约7.5秒后Worker获取JDBC连接超时 |
| 该规模的100次跨节点重连 | 未完成验收 |
| 10万并发模型请求、长期生产稳定性 | 未验证 |

[本轮报告](../docs/load-results/local-100k-linux-24g-4gw-20261024.md)、[Worker排查](../docs/load-results/local-worker-pool-investigation-20261024.md)记录了首次JDBC错误及后续收尾OOM，两者不能倒推为同一原因。此前5万/6万/8万轮次和跨OS TCP路径诊断继续保留，统一见[容量结论与历史记录](../docs/capacity.md)、[Linux压测汇总](../docs/load-results/local-linux-capacity-20261024.md)。原始现场与数据库备份保留在本机，不随源码提交。

从零开始隔离环境、分档负载、验收和数据保留见[本地压测手册](../docs/local-load-testing.md)。在线连接、活动Run、模型/工具并发分别计量；工具集群/租户/工具名并发默认32/4/8，扩容不会扩大共享额度，见[并发准入](../docs/tools-mcp-sandbox.md#跨-worker-并发准入)。

V55 补充了[模型路由共享容量](../docs/model-capacity.md)：同一上游额度组跨 Worker、应用及路由共享聊天并发、固定分钟 RPM 和 TPM 预留；每轮流结束后归还并发，工具执行期间不占名额。默认关闭，启用前须统一升级 Worker 并核对持久策略；ASR/TTS 不在本轮范围。实现已随本机 V58 发布部署，共享容量开关仍保持关闭。

V62 增加[应用知识库与检索策略](../docs/application-rag.md)：为不同业务和 Agent 绑定不可变的 BM25 策略版本，按应用、业务租户或用户过滤资料。支持 v1/v2 及三种 v3 执行模式的叶子能力；知识管理通过后台 API，能力发布表单可填写绑定。停用或撤权会终止依赖的活动任务，原生知识权限与任务材料引用仍独立。

V60 进一步支持安全的模型容量持久等待：尚无模型预留、工具、输出或原始音频效果的任务可回到同一队列，保留 task ID、幂等与 pending 配额并释放执行名额。并发不足最早 1 秒重试，分钟额度不足等下一窗口；首次等待至多 60 秒，并与原生成预算、API deadline 取较早期限，重试不延长。自定义处理器与不能证明可重放的扩展不自动等待；已执行模型或工具的任务保持明确失败。迁移、升级要求和错误码见[模型容量](../docs/model-capacity.md)。

V61 把执行准备边界持久保存：进入预算或扩展前先标为 PREPARING，只有纯文本且实际内置执行链明确可重放时才标为 REPLAYABLE。租约过期后，尚未执行或可重放的任务还必须没有模型预留、工具及输出才允许有界重排；已获准调用模型，即使没有任何输出，也进入 RECOVERY_REQUIRED。旧执行记录缺少证明时保守停止，外部应用继续收到原 task 的 FAILED，SDK 不自动新建任务。详见[恢复边界与升级](../docs/task-recovery.md)。

![Stream Agent 浏览器工作空间](../docs/images/frontend-workspace.png)

## Docker 快速启动

本机只需 Docker Desktop（或 Docker Engine + Compose v2），无需安装 Java、Maven、Node.js 或数据库。在仓库根目录执行：

```bash
docker compose up -d --build --wait
```

打开 <http://127.0.0.1:8080/>。默认一起启动应用、MySQL 8.4、Redis 7.4 和 Kafka 3.9.1，模型为 `fake`，无需 API Key。应用实际使用 MySQL 持久化任务、Redis Streams 缓存输出、Kafka 投递 Outbox 业务事件；`kafka-init` 创建 topic 后退出。数据库、缓存、Kafka 日志及音频使用各自命名卷，停止、重启和普通重建都会保留。首次构建会下载镜像和 Maven 依赖，之后复用构建缓存。

```bash
docker compose logs -f app
docker compose down
```

使用真实模型时，在本机 `.env` 配置接口地址、密钥和模型名，并将 `AGENT_MODELS_MODE` 改为 `compatible`，再执行同一条启动命令。端口冲突时使用 `AGENT_HTTP_PORT=18080 docker compose up -d --build --wait`。中间件仅在容器网络开放；旧版 H2 历史不会自动迁入 MySQL，原卷仍保留。完整配置、旧数据回退和备份说明见 [Docker 本地部署](../docs/docker-local.md)。

## 本地运行

依赖 Java 21、Maven 3.9+。首次构建自动下载隔离的 Node / npm 工具链及 Maven、前端依赖；本机无需另装 Node。

```bash
./scripts/dev.sh
```

启动脚本默认将文件描述符上限设为 65535（`AGENT_NOFILE_LIMIT` 可覆盖），macOS 额外设置 `-XX:-MaxFDLimit`，避免当前 JDK 将其重置为 10240；实际值以 `process_files_max_files` 指标为准。

访问 <http://127.0.0.1:8080>。输入文字查看流式回复，生成中可打断；点击录音允许麦克风权限，结束后发送识别。默认模拟模式，不调用外部接口。状态栏显示当前模式。

HTTP 默认仅监听 `127.0.0.1:8080`，内部 gRPC 仅监听 `127.0.0.1:9090`。端口被占用时：

```bash
./scripts/dev.sh -Dspring-boot.run.arguments="--server.port=18080 --agent.grpc.port=19090"
```

默认仅供本机匿名开发，会话使用恢复凭据校验。启用认证后支持 JWT / JWKS、租户与用户绑定、当前登录用户校验、浏览器账号分区、资源权限和租户配额，配置见[身份与租户治理](../docs/security-tenancy.md)；可启用[内置账号密码](../docs/user-login.md)，具体生产 SSO 身份源仍需接入。首次启动由 Flyway 建表，文件数据库保存在 `data/`。请保留该目录以便重启恢复。

需要管理页面时，按[首次启用](../docs/admin-console.md#首次启用)设置 `AGENT_ADMIN_CONSOLE_ENABLED=true` 和至少 32 字节的私有 `AGENT_ADMIN_KEY`，重建容器或重启裸 Java 后打开 `/admin/`。默认使用 Secure Cookie，HTTPS 代理需配置准确的 `AGENT_ADMIN_PUBLIC_ORIGIN`；本机 HTTP 开发才显式设置 `AGENT_ADMIN_COOKIE_SECURE=false`。用户权限功能还需开启 JWT 认证。

## 通过 Tailscale IP 访问文字页面

文字聊天支持通过本机 Tailscale IPv4 访问，无需域名解析或 hosts 映射。先用 `tailscale ip -4` 查询地址，再替换下面的占位值直接监听该地址：

```bash
./scripts/dev.sh -Dspring-boot.run.arguments="--server.address=<本机 Tailscale IPv4> --server.port=18080 --agent.grpc.port=19090"
```

打开 `http://<本机 Tailscale IPv4>:18080/`。也可保持服务仅监听本机，再配置 Tailscale 转发到 `127.0.0.1:18080`；见 [IP 入口与浏览器兼容](../docs/connection-governance.md#ip-入口与浏览器兼容)。IP 入口仅供 tailnet 内使用。应用 API 的 HTTP 开发例外仅允许 loopback，Tailscale 地址仍需 HTTPS。

非 localhost 的 HTTP 页面使用 IndexedDB 写入租约保持单标签页写入，文字提交、刷新恢复、断线补发均可用。浏览器在此类页面禁止麦克风采集，因此录音按钮禁用；需要录音时使用原有 HTTPS 域名入口。文字模式不需要麦克风权限。

会话列表保存在当前浏览器的 IndexedDB；启用认证时先登录再打开对应账号分区，退出会清理页面身份和内容，重新登录原账号可恢复未确认消息，详见[多用户隔离](../docs/user-isolation.md)。新建后可切回旧会话，刷新恢复最后选中的对话。切走后已接受的任务继续执行，切回后补齐输出；未确认消息留在各自会话中，切回后继续发送。列表不提供跨设备同步，清除网站数据会移除本地目录和恢复凭据。

IP HTTP 与域名 HTTPS 属于不同 Origin，各自保存独立的本地会话和发件箱。切换入口不会自动迁移原页面的历史；继续使用原入口仍可恢复其会话。

## 接入 OpenAI 兼容服务

```bash
cp .env.example .env
# 编辑 .env，填入本机密钥、接口地址和供应商支持的模型名。
./scripts/dev.sh
```

`.env` 已从 Git 排除，启动脚本会加载它。也可以直接设置同名环境变量后启动。修改配置需重启服务。使用打包 JAR 时需自行导出环境变量，JAR 不自动读取 `.env`。

切换到兼容模式后，模型上下文只使用记录了 `compatible` 来源的历史轮次。模拟轮次及旧版未记录模式的轮次仍保留在聊天记录中，但不再发送给真实模型；新产生的真实对话会正常延续上下文。

| 环境变量 | 用途 |
|---|---|
| `AGENT_MODELS_MODE` | `fake`（默认）或 `compatible` |
| `AGENT_MODELS_PROTOCOL` | `openai-chat`（默认）、`openai-responses`、`anthropic` 或 `gemini`；明确选择上游协议 |
| `AGENT_MODELS_PROVIDER_PROFILE` | `none`（默认）或 `deepseek-chat`；后者仅用于 `openai-chat`，显式关闭 thinking |
| `AGENT_MODELS_BASE_URL` | API 前缀；Chat/Responses、Anthropic 使用 `/v1`，Gemini 使用 `/v1beta`，不要包含具体 endpoint |
| `AGENT_MODELS_API_KEY` | 服务端供应商凭据，由所选协议设置认证头；本地无鉴权服务可留空 |
| `AGENT_MODELS_PROVIDER` | 观测标签，不用于推断协议或供应商行为 |
| `AGENT_MODELS_CHAT_MODEL` | compatible 模式必填，流式文字模型 |
| `AGENT_MODELS_ASR_MODEL` | 使用录音识别时必填 |
| `AGENT_MODELS_TTS_ENABLED` | `true` 启用服务端语音，默认 `false` |
| `AGENT_MODELS_TTS_MODEL` | 启用 TTS 时必填 |
| `AGENT_MODELS_VOICE` | 音色 ID，默认 `alloy`，按供应商能力修改 |
| `AGENT_MODELS_MAX_SSE_EVENT_BYTES` | 单个原始 SSE 事件上限，默认 262144 字节，范围 16384–1048576 |
| `AGENT_MODELS_MAX_STREAM_BYTES` | 每次模型请求累计原始响应上限，默认 4194304 字节，范围 16384–67108864 |
| `AGENT_MODELS_MAX_STREAM_EVENTS` | 每次模型请求完整 SSE 事件数上限，默认 8192，范围 16–65536，包含心跳和非文本事件 |

默认 `openai-chat + none` 保持直接调用 Chat Completions，现有 Magpie `/v1` 与模型路由分组不变。其他协议及 `deepseek-chat` 使用 connect 0.1.0 转换普通文本和函数工具调用；HTTP、SSE 解码、超时、累计预算与取消仍由本工程持有。协议或 profile 不支持会拒绝配置；未支持的消息内容和响应能力会报错，不静默切换供应商。完整 thinking、带签名的历史、托管工具等不保证能跨协议转换，具体边界见[模型绑定与执行配置](../docs/application-api.md#模型绑定与执行配置)。

ASR/TTS 继续使用原兼容接口：`POST /audio/transcriptions` 接收 WAV multipart；`POST /audio/speech` 接收 JSON，并返回 PCM16 little-endian / mono / 24000 Hz 字节流。它们只允许部署默认协议为 `openai-chat`，配置非 Chat 默认协议同时启用 ASR/TTS 会被拒绝；需要语音时保留 Chat 默认路由，把其他文本协议配置为命名路由。“兼容 Chat Completions”也不自动表示供应商支持音频接口；仅文字时可不配置 ASR/TTS。自动化 HTTP fixture 验证不代表已经使用各供应商真实凭据联调。

后端、浏览器、单机 Docker 和多实例部署均有自动化验收，实际结果与边界见 [验收记录](../docs/validation.md)。

## 已实现

- 真实 WebSocket / gRPC 双向网络链路；持久 Session、Run、Step、Event，任务执行独立于连接。
- 文字增量、最终结果、generation 取消；打断取消上游 HTTP 流，断连则继续执行已接受任务。
- 从数据库恢复成功历史，可显式启用持久滚动摘要，与 RAG / Memory 共用默认 16000 字符上下文预算；失败及取消不进入历史，零历史配置不启用摘要。
- AudioWorklet 采集 16 kHz PCM16，上传 20 ms 分片；结束录音后封装 WAV 请求 ASR。
- LLM 稳定分句后串行调用 TTS，PCM 帧携带 generation / segment / chunk / pts；浏览器排队播放，打断即清空。
- TTS 按音频时长节奏生产；HTTP 任意分块跨越 PCM sample 时重组，客户端约 1 秒窗口调度，积压正文保存在 IndexedDB。
- IndexedDB 发件箱、client_seq、持久 command_id 去重；ACK 丢失原样重发，输入缺口和内容冲突明确拒绝。
- 所有文字 / 音频输出先入可靠日志；事务内分配 server_seq / output_seq，界面、音频正文与游标在 IndexedDB 原子保存，刷新及断线补发。
- Redis Streams 作为可重建重放缓存，缺项、过期或故障时回源数据库，支持网关跨节点读取。
- Worker 租约和 execution_epoch 隔离旧执行者；CREATED 重启后继续，过期 RUNNING 标记为需要显式重试。
- 同事务 Outbox，可选 Kafka relay，Broker ACK 后标记、失败重试；输入 / 输出及模型处理均有上限。
- Gateway / Runtime / Worker 可独立部署，内部 RPC 支持 mTLS、服务密钥、负载均衡和就绪检查。
- 持久 trace context、阶段追踪、数据库权威任务 / 工具汇总、Prometheus / Tempo / Grafana 配置与实际采集验证。
- Session 私有及租户 ACL 共享的 BM25 知识召回；私有文本导入、文档替换及索引重建带版本控制；版本化 Memory、TTL / 删除、有界上下文及来源审计。
- 默认关闭的受控工具循环、MCP HTTP 客户端、可选 Python 容器 Sandbox；调用台账与结果不确定性处理。
- 不向页面暴露密钥、供应商错误正文或完整上游配置。
- 多个可配置 Agent、固定 Session 绑定与执行配置快照；管理会话、CSRF、审计、用户 JWT 权限上限与 Agent 访问范围。
- 生命周期四类 SPI、声明式 processor plan、发布冻结与来源摘要审计；执行器使用统一取消、期限及 fencing 复核上下文。

模拟模式不识别真实语音，也不产生服务端语音。真实 TTS 使用页面的“启用语音播放”授权播放；未播放音频会保留，刷新后点击启用可继续；已播放片段不会自动重播。

## 验证与代码

```bash
# macOS Homebrew 的 Java 尚未加入 PATH 时
export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
mvn verify
node --check src/main/resources/static/chat-controller.js
node --check src/main/resources/static/pcm-worklet.js
node --check src/main/resources/static/durable-client.js
npm ci
npx playwright install chromium
npm run test:node
npm run test:admin
npm run test:browser
java -jar target/stream-agent-0.1.0-SNAPSHOT.jar
```

集成测试使用真实 WS / gRPC 和 HTTP 模型 fixture；额外覆盖并发命令、事务回滚、任务抢占、旧执行者隔离、独立 JVM 强杀与文件数据库重开。Outbox 测试启动真实嵌入式 KRaft Kafka，模拟 ACK 后状态标记失败。Chromium 测试覆盖 IndexedDB、丢 ACK、浏览器刷新、服务重启和离线命令。

CI 还启动 MySQL 8.4 和 Redis，运行 Store 一致性、缓存缺口 / 失效回源及音频重放用例。真实供应商语音质量、实际麦克风及性能指标仍需真实设备和凭据验证。

2026-10-29 最新代码全量回归为 **1,687 项，1,647 通过、40 项环境跳过，零失败/错误**；该构建已部署为 V58，并完成 Interview 七类能力、八个真实任务及完成后重启幂等回放验收。证据和验证边界见[面试业务联调记录](../docs/validation.md#2026-10-29-v58-部署与面试业务真实联调)。以下为各阶段历史验收，版本和开关描述对应当时状态。

2026-10-28 持久人工输入完整 `clean verify` 通过：**1501 项中 1462 项通过、39 项环境跳过，零失败、零错误**；完整管理后台浏览器回归 **68/68** 通过。覆盖人工节点、回答幂等 / 权限 / 取消竞争、等待计时恢复、V51 → V52 迁移及 SSE / WebSocket / ACK；前端与 JAR 构建通过。当轮尚未部署或重启，运行实例为 V51，v3 关闭。详情见[人工输入验收记录](../docs/validation.md#2026-10-28-持久人工输入与节点恢复)。

2026-10-28 条件与静态子流程完整 `clean verify` 通过：**1466 项中 1425 项通过、41 项跳过，零失败、零错误**；其中 2 项 Redis 场景已随后补跑通过，剩余 34 项 MySQL 与 5 项 Docker 场景未执行。完整管理后台浏览器回归 **64/64** 通过。覆盖条件分支、嵌套输入、冻结与传递授权、V50 → V51 迁移及 SSE / WebSocket / ACK；前端与 JAR 构建通过。随后合入的 Worker 文本输出与服务身份鉴权优化另通过 124 项定向回归；包含这些优化的最新包已部署并重启，运行实例升级至 V51，v3 仍关闭。详情见[最新验收记录](../docs/validation.md#2026-10-28-条件节点与静态子流程)。

2026-10-28 定义治理完整 `clean verify` 通过：**1445 项中 1406 项通过、39 项环境跳过，零失败、零错误**；完整管理后台浏览器回归 **63/63** 通过。覆盖草稿预检 / 发布、应用活动版本切换 / 回滚、旧幂等兼容和 V49 → V50 迁移；前端与 JAR 构建通过。相同构建已部署到本机统一实例，运行库由 V38 升至 V50，v3 仍保持关闭；使用新选择器还需显式启用对应入口。详情见[定义治理验收记录](../docs/validation.md#2026-10-28-统一执行定义治理)。

2026-10-28 父级进度与应用 WebSocket 的完整 `clean verify` 通过：**1418 项中 1379 项通过、39 项环境跳过，零失败、零错误**；另有 Python 客户端 **11/11** 通过。覆盖三模式真实 HTTP → Worker → SSE / ACK / WebSocket、V48 → V49 迁移、鉴权与订阅生命周期；相关实现已随定义治理新版部署，v3 仍未启用。分角色部署升级前须停止旧父任务写入者并统一升级各角色。详情见[父事件验收记录](../docs/validation.md#2026-10-28-统一执行父事件与应用-websocket)。

应用 API 深度审查修复最终通过 **385 项定向后端回归、5 项浏览器回归、4 项部署配置检查**，修正旧迁移夹具并重跑后，最终失败、错误、跳过均为 0；前端生产构建、JAR 打包及后端包边界检查通过。覆盖 H2/MySQL 历史身份与配额保护、原生与应用身份隔离、幂等重放、到期恢复竞争、管理页草稿保护、SSE 和既有传输链路；复现命令见[回归记录](../docs/application-api.md#深度审查修复回归)。这些测试不代表生产代理、分角色集群或容量验收。

随后完成的首响应优化通过 **235 项定向后端回归、6 项浏览器回归**，覆盖 H2/MySQL、真实 Redis 通知 / 回退及真实 HTTP 模型超时；前端构建与 JAR 打包通过，详见[首响应优化回归](../docs/application-api.md#首响应优化回归)。本轮构建已部署到本机统一实例，就绪检查通过；实际首文本延迟仍待新的业务调用观测。

2026-10-27 完整审查修复已通过 `mvn verify`：**949 项中 912 项通过、37 项跳过，无失败或错误**；前端与脚本另有 **54 项通过**，生产前端和 JAR 构建成功。修复覆盖流控路径匹配、撤权状态一致性、工具期限、取消音频、管理目录分页、Ingress 和 CI；新增 V41 能力协议索引。该轮代码回归阶段没有部署，后续修复已包含在本机 2026-10-28 发布中；MySQL / Docker Sandbox 与目标容量未验收。详见[完整审查修复回归](../docs/application-api.md#完整审查修复回归2026-10-27)。

## 持久化与重启恢复

直接用 `./scripts/dev.sh` / JAR 启动时默认使用文件型 H2，无需额外服务；根目录 Docker Compose 默认使用容器中的 MySQL、Redis 和 Kafka。裸 Java 启动可配置 MySQL：

```bash
export AGENT_DB_URL=jdbc:mysql://127.0.0.1:3306/stream_agent
export AGENT_DB_USER=stream_agent
export AGENT_DB_PASSWORD='本机数据库密码'
./scripts/dev.sh
```

需提前创建空数据库并授予建表及读写权限。Flyway 自动迁移。H2 文件用于单实例；跨节点部署需共享 MySQL 与 AudioStorage；Redis Streams 加速输出读取，不依赖原进程内推送。

应用、Key 摘要与有效期、能力快照、幂等记录、任务结果和 SSE 日志均保存在数据库。启用应用 API 的实例应使用固定的持久数据库目录；运行配置和私有凭据也需持久保存，避免放在 `/tmp`。升级前备份数据库与音频；使用 JAR 时先复制到独立发布目录再启动，避免后续构建覆盖运行包。启动后检查 `/actuator/health/readiness` 返回 `UP`，并使用有效应用 Key 验证能力目录；聊天页面可用不代表应用 API 已启用。本机运行方式见[统一部署记录](../docs/application-api.md#本机统一部署)。

可选启用 Kafka：

```bash
export AGENT_KAFKA_ENABLED=true
export AGENT_KAFKA_BOOTSTRAP_SERVERS=localhost:9092
./scripts/dev.sh
```

Topic 默认为 `agent.session.events.v1`，按生产环境策略提前创建。关闭 Kafka 不影响数据库任务恢复，Outbox 留存待发记录。可靠事件默认不清理；可选清理只删除已接收、已终止且满足播放 / Outbox 确认条件的连续前缀。已提供[停写窗口下的音频孤儿回收](../docs/audio-gc.md)；在线GC仍未实现，需要监控磁盘占用。

浏览器首次创建 Session 并保存恢复凭据；匿名模式同源只允许一个标签页写入；认证模式按已验证账号限制写入者。未确认命令保存在 IndexedDB，重连原样重发。已接受任务在断线后继续执行。服务重启后，已获准调用模型的中断任务即使没有输出也会进入 `RECOVERY_REQUIRED`，页面提供“重新执行（新任务）”；此操作创建新 generation，可能再次调用模型并计费，不伪装为续接旧流，涉及工具操作须先核对结果。

Redis 可选配置：

```bash
export AGENT_REDIS_ENABLED=true
export AGENT_REDIS_HOST=127.0.0.1
export AGENT_REDIS_PORT=6379
./scripts/dev.sh
```

默认 `AGENT_AUDIO_BLOB_DIR=./data/audio`，该目录和数据库都需要保留。默认使用本地 / 共享持久卷，可显式切换[私有 S3 后端](../docs/audio-storage.md)。Redis 可停止或清空，可靠日志仍在数据库中。`AGENT_OUTPUT_RETENTION_MS=0` 默认不清理，Redis 自身的 TTL 不影响可靠日志。

详见 [输出重放与 Redis Streams](../docs/output-replay.md)。完整事务边界、状态机、重放与故障矩阵见 [消息顺序与重启恢复](../docs/reliability.md)；逐次状态流转、执行尝试和恢复谱系见 [任务状态审计](../docs/task-state-audit.md)。

| 路径 | 用途 |
|---|---|
| `src/main/proto/session.proto` | gRPC 双向流契约 |
| `src/main/java/org/streamagent/gateway/websocket/WebSocketConfig.java` | WS / gRPC 桥接和二进制音频头 |
| `src/main/java/org/streamagent/runtime/SessionRuntime.java` | 连接绑定、命令提交、持久事件补发 |
| `src/main/java/org/streamagent/infrastructure/persistence/` | 持久状态、事务及工具账本 |
| `src/main/java/org/streamagent/worker/execution/` | Worker执行、租约及Outbox投递 |
| `src/main/java/org/streamagent/worker/model/` | 模拟及兼容接口适配器 |
| `src/main/java/org/streamagent/gateway/admin/` | 管理HTTP入口、登录及CSRF |
| `src/main/java/org/streamagent/gateway/api/` | 应用HTTP/SSE、接入管理和错误协议 |
| `src/main/java/org/streamagent/domain/access/` | 应用、Key、能力版本、持久任务及公共事件 |
| `src/main/java/org/streamagent/domain/admin/` | Agent配置、目录与审计 |
| `src/main/java/org/streamagent/worker/tools/examples/` | 默认关闭的业务参考适配器 |
| `frontend/` | React / assistant-ui 工作空间、消息与任务视图 |
| `src/main/resources/static/` | UI 控制器、IndexedDB 客户端、采集和 PCM 播放 |

当前 ASR 是整段识别，还没有 partial、VAD 自动打断。已实现工具 / MCP / 可选容器沙箱、Session 隔离的 RAG 与 Memory；已支持外部 JWT、内置账号、OIDC 授权码登录、组织角色、租户成员 / 角色 / 普通账号 / 共享知识库管理委派和 Session 资源隔离；已支持[本地账号一次性邀请](../docs/account-invitations.md)，由管理员自行交付链接；邀请邮件投递、自助找回密码、生产目录生命周期联调与 S3 自动联合恢复仍待补齐；已补默认关闭的 [SCIM Users 同步](../docs/scim-provisioning.md)，支持明确 subject 绑定的账号增停用、查询和 PATCH；已有可选的[身份源后台退出](../docs/oidc-backchannel-logout.md)，不等同于 SCIM 或全局 SSO 退出；已有[停写窗口下的音频孤儿回收](../docs/audio-gc.md)，在线 GC 和隔离副本最终销毁仍待补齐。目标系统见[架构方案](../docs/architecture.md)，当前协议见[开发协议](../docs/development.md)。

原生连接使用双向心跳、gRPC keepalive、手动流控和重连退避。Runtime 对已发送但未收到业务 ACK 的持久输出同时限制 32 条与默认 4 MiB，并为 gRPC 持续不就绪设置独立超时；Gateway 对 WebSocket 实际编码帧、未完成网络写入及写入停滞单独设限。关闭慢连接只结束交付与观察 RPC，已受理任务继续执行，客户端按持久游标恢复。各层字节口径、配置及验证边界见[连接治理](../docs/connection-governance.md)。

企业级演进的执行顺序见 [实施计划](../docs/enterprise-roadmap.md)。执行 trace、持久任务指标、Prometheus 与观测栈配置见 [可观测性](../docs/observability.md)；全局任务汇总默认关闭，启用需配置管理密钥。

应用任务 trace 已覆盖本工程内的受理、排队、Worker / 模型 / 工具、聚合输出落库、SSE 订阅及可选业务 ACK，可按 `task_id` metadata 关联；幂等重放保留原任务 parent。SSE 观测止于 Publisher 交付，ACK 观测以数据库事务提交为准；它们不能代替任务台账，也不包含 Food、Magpie 或远端 MCP 的内部处理。导出默认关闭；本机中台入口为 https://agent.aias.eu.org/admin/，Langfuse 入口为 https://fuse.aias.eu.org；通过独立Cloudflare Tunnel转发。本机已显式启用Langfuse 4.72.0并验收真实HTTP→工作项派发→Worker→模型→SSE链路，可按work_id/task_id查找。模型正文保持关闭；历史spans不自动补回。完整字段、旧任务限制和 OTLP 配置见[任务追踪契约](../docs/langfuse.md#应用任务的工程内追踪契约)。

分布式运行支持 all / gateway / runtime / worker 角色，内部 RPC 可启用 mTLS。Kubernetes 公共入口已迁移到 Gateway API（Envoy Gateway 参考实现），统一承载 HTTPS、SSE 与 WebSocket，SCIM 通过可选 HTTPRoute 接入；保留路由白名单、转发头清洗和网络隔离。源码镜像、Compose、安装迁移步骤及验证边界见 [分布式部署](../docs/distributed-deployment.md#kubernetes-模板)。

私有知识与长期记忆按 Session 持久化；另有[租户共享知识库与 ACL 撤权](../docs/shared-knowledge.md)，管理入口位于全局后台的组织页面，也可显式委派到聊天页的租户管理。Worker 支持中英文 BM25 召回、有界上下文及来源追溯。API、配额、TTL 和能力边界见 [RAG 与 Memory](../docs/rag-memory.md)。

受控工具规划、持久调用台账、MCP Streamable HTTP 与可选 Python 容器沙箱见 [工具 / MCP / Sandbox](../docs/tools-mcp-sandbox.md)。这些执行能力默认关闭，按服务器允许列表和预算开启；不会授予模型任意宿主执行权限。

固定样本、证据覆盖、拒答与失败统计及版本对比见[质量评测](../docs/quality-evaluation.md)；报告不会自动发布或回滚能力，离线合成命中不能证明真实模型质量。旧召回标签评测、只读工具重试及持久 token 预算继续见[执行控制说明](../docs/execution-controls.md)。

JWT 身份、租户 / 用户绑定、权限工具裁剪、结果校验及用户上下文见 [身份与租户隔离](../docs/security-tenancy.md)。

数据库与本地音频可使用[加密备份和隔离恢复工具](../docs/database-recovery.md)，支持内容指纹、音频引用、旧运行状态隔离与恢复缓存命名空间。当前不自动开放恢复库或执行生产切换。


PR / Issue 审阅业务页面已独立部署在 [Review Desk](https://agent.aias.eu.org/reviews/)，支持查看分析、实时过程、token 用量和自动提交 Review。它使用独立业务登录，不使用中台管理密钥；部署、鉴权及能力边界见 [审阅业务说明](../examples/repo-triage/README.md#审阅业务页面)。

持久预约复查、事件谱系与结果回执修复见 [Agent Autoloop 参考改造](../docs/agent-autoloop-adoption.md)。

端到端业务链路与职责划分见 [PR / Issue Agent 完整业务流程图](../docs/repo-triage-business-flow.md)。

完整长正文审阅见 [v6 接入说明](../examples/repo-triage/README.md#v6完整审阅正文与展示折叠)；CI 持久预约接入见 [业务适配器说明](../examples/repo-triage/README.md#持久-ci-预约复查)；近期真实执行、修复效果与统计边界见 [执行审查记录](../docs/repo-triage-execution-audit-2026-11-03.md)。

分阶段耗时、尾延迟、完整成本与日志治理的统一口径见 [Agent 可观测口径](../docs/agent-observability-contract.md)。

长正文版本的部署、历史兼容、两次真实调用和完整开销边界见 [PR 审阅 v6 验证](../docs/repo-triage-v6-validation.md)。
