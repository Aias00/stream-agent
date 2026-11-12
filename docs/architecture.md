# Agent 能力中台架构详解

当前能力与三张总体图见[Agent 中台能力总览](platform-capabilities.md)（2026-11-04）。本文保留角色和内部协议设计；第 3–9 节含目标方案，不应当作已发布接口。V68 已增加工作项技术恢复，V69 扩展报告存储；近期已补 Langfuse 任务名称及任务级输入输出引用。部署开关和历史验收分别以专项文档与[验收记录](validation.md)为准，不能以本文早期 V54 快照判断当前版本。

## 1. 目标与设计依据

面向多业务应用提供标准接入、统一执行、可靠流式交付与多租户治理。浏览器文字与语音工作空间是原生参考入口之一；业务后端可通过应用 API 调用 Agent、工作流或多 Agent 能力。Agent 按授权检索知识及调用工具。第 2 节描述当前工作区的实际架构；第 3–9 节保留后续交互、协议与运维设计，其中未实现能力不得作为部署契约。当前实现已包含模型兼容适配、持久任务、命令顺序和事件恢复。具体一致性协议见 [消息顺序与重启恢复](reliability.md)，逐片可靠交付与 Redis 设计见 [输出重放](output-replay.md)。性能目标仍需真实模型压测验证。

默认场景为中文网页助手或客服，单会话允许一个活动输入轮次，文字和语音共享历史；新输入可取消旧回复。第一阶段采用 ASR → LLM / 工具 → TTS 的级联架构，便于独立调试、供应商替换及故障降级。原生语音到语音模型作为后续适配方向。

参考本机 `/Users/aias/Work/resume` 的以下内容，路径用于在本机核对设计依据（来源文件不包含在本仓库中）：

| 来源 | 采用的依据 | 在本方案中的应用 |
|---|---|---|
| 网关方向简历（`resume/docs/resumes/刘宏宇-网关方向简历-20261008.md`），核心技术栈、ShenYu、Higress、IoT 网关章节 | Java / Netty、响应式背压、协议转换、多租户、模型代理、连接与回执管理 | Java 接入层、强类型内部协议、模型适配、会话隔离 |
| Agent 研发题库（`resume/docs/interview/刘宏宇-Agent研发面试题库-20260908.md`），错题 98、99、142–149、154，P7、D11、N47–N48 | gRPC 双向流、取消与半关闭区别、generation、音频序号、背压及事件恢复 | 流式协议、打断状态机、恢复契约 |
| Kafka 学习材料（`resume/docs/learning/20260812_技术学习题库与模拟评估.md`），K3–K17 | Partition 局部顺序、Outbox、业务幂等、Lag、重试 / DLT | 异步事件链路及可靠性设计 |
| 全双工语音来源快照（`resume/sources/nowcoder/863382141827022848_full_duplex_voice/content.md`） | ASR / LLM / TTS 级联、分句合成、非核心工作异步化 | 端到端流程参考 |

来源中的吞吐、延迟和业务收益未经本项目验证，不直接作为容量结论。快照中的 ASR / TTS 表述及示例代码需要校正：ASR 是语音转文字；TTS 是文字转语音；打断须取消订阅和推理；TTS 每次只提交尚未合成的稳定片段，避免重复朗读累计全文。

## 2. 总体架构与技术选择

当前采用同一 Java 21 / Spring Boot 工程、同一构建产物，通过 `agent.deployment.role=all|gateway|runtime|worker` 启用角色。Gateway 提供 HTTP / WebSocket 入口，Runtime 维护会话连接和重放，Worker 独立领取持久任务。三个角色可分别扩容；内置账号和企业 OIDC 可同时启用，绑定规则见[用户登录](user-login.md)与[OIDC 登录](oidc-login.md)。

Gateway 同时提供 API Key 认证的[应用 v1](application-api.md)与默认关闭的[P1 / v2 受控工具任务](agent-tasks.md)：业务后端通过 REST 提交，通过 SSE 或应用 WebSocket 订阅持久事件，v2 支持已授权的服务作用域只读工具，以及额外显式启用的固定策略 Sandbox，并提供工具进度和 CAS 取消。两者复用持久 Run、Worker 和 native AgentRuntime，不要求原生 Session WebSocket。创建/安全重新排队事务提交后唤醒 Worker 扫描，SQL 领取与租约继续决定执行权。Sandbox 是基础能力中的受控工具，可复用于三种执行模式，不是第四种模式；镜像、资源和权限由部署策略及发布快照约束，见[沙箱接入](agent-tasks.md#发布-sandbox-能力)。v3 静态图已补[持久人工输入](executions.md#持久人工输入与等待恢复)：由业务后端代理回答、按节点恢复，不恢复中断模型对话。独立终端用户审批证明、外部业务写入和其他运行引擎仍见[中台后续计划](agent-platform-plan.md)。

v1/v2/v3 应用事件订阅可用固定 `consumer` 标识启用业务确认：事件与任务状态同事务写入数据库，序号在单任务内递增；业务后端提交自己的处理事务后，通过 REST 累计 ACK。Gateway 按持久化 `last_ack_seq` 重放，`Last-Event-ID` 不能替代 ACK。已注册消费组的未确认后缀不被保留期清理；注册前已经裁剪的历史仍返回 410。不同消费组独立确认，同一消费组的多实例需要自行协调顺序。该交付语义为至少一次，业务去重仍由接入方负责。

```mermaid
flowchart LR
    UI[浏览器 React / IndexedDB / AudioWorklet] <-->|WebSocket 控制与音频| GW[Gateway]
    UI -->|HTTP /api/sessions| GW
    B[业务后端] -->|API Key 和 REST /api/v1、v2、v3| GW
    GW -->|SSE / WebSocket 持久任务事件| B
    GW <-->|gRPC 双向流| RT[Session Runtime]
    GW --> DB[(MySQL 权威状态)]
    RT <--> DB
    WK[Worker] <-->|领取任务 / 租约 / 持久输出| DB
    WK -->|HTTP 模型适配| MODEL[ASR / LLM / TTS]
    WK --> TOOLS[工具 / MCP / Sandbox]
    WK --> CONTEXT[RAG / Memory / 可选摘要与 Skill]
    CONTEXT --> DB
    WK -->|输出异步投影| REDIS[(Redis Streams 缓存)]
    RT -->|输出重放读取| REDIS
    WK --> AUDIO[(共享卷或私有 S3 音频 Blob)]
    RT --> AUDIO
    DB --> RELAY[Outbox Relay]
    RELAY --> K[Kafka 可选业务事件]
```

| 层 | 当前实现 | 职责与边界 |
|---|---|---|
| 客户端 | React、TypeScript、AudioWorklet、IndexedDB | 音频采集与播放，持久发件箱、正文及连续输出游标；静态资源随 JAR 分发 |
| 接入 | Spring WebFlux / Reactor Netty、grpc-java | 原生 `/ws` 与 `/api/sessions`，应用 v1/v2/v3 REST / SSE / WebSocket，v3 统一三种执行模式；内部 RPC 支持服务密钥和 mTLS |
| 会话 | SessionRuntime、有界串行队列与共享维护调度 | 命令准入、连接 epoch、批量检查与续租、输出 ACK 与重放 |
| 执行 | RunWorker、虚拟线程、SQL 任务领取 | 持久任务独立于连接，执行 lease / epoch fencing；每 Worker 活动数有界 |
| 扩展 | LifecycleProcessor、ProcessorPlan、ExecutionContext | 上下文贡献、模型流包装、工具否决和结果接受；Agent 声明式配置、发布冻结及执行控制共用原内核 |
| 上下文 | ContextService、KnowledgeService、ApplicationKnowledge、ConversationHistory、Skills | Session 私有版本化 BM25、租户 ACL 共享检索及按外部能力冻结的应用检索策略；资料按应用 / 业务租户 / 用户隔离。另有显式 Memory、可选持久摘要与只读 Skill 内容快照，共用预算及来源审计 |
| 推理 | Models 接口、fake、CompatibleModels 与 RoutingModels | 应用能力可冻结独立模型绑定与执行配置；默认 Chat Completions，connect 可选适配 Responses / Anthropic / Gemini 的文本和函数工具流；WAV multipart 转写、PCM 语音合成仍走原兼容接口 |
| 数据 | MySQL / Flyway、Redis Streams、可选 Kafka | MySQL 保存事实、租约、配额、权限与 Outbox；Redis 保存可重建输出缓存 |
| 音频 | AudioStorage / AudioBlobs / S3AudioStorage | 内容寻址音频保存于共享卷或私有 S3；已补条件写入、校验和离线引用清理；在线 GC 与 S3 自动联合恢复待补 |
| 观测 | OpenTelemetry、Prometheus、Grafana | 连接、执行、数据库、缓存与异步事件的指标和追踪 |

H2 文件库仅供单实例；默认 URL 使用 `WRITE_DELAY=0;MAX_COMPACT_TIME=60000`。MVStore 在同步写入及更新、删除后会积累失效页，正常关闭时为自动压缩预留最多 60 秒；强杀不执行关闭压缩，MySQL URL 不受影响。分布式角色共享 MySQL 与音频存储。默认可选模式在 Redis 停机时通过有界数据库回源保持输出读取；启用 AGENT_REDIS_REQUIRED 时故障暂停实时准入、恢复后继续补发。Redis 投影原子发布输出通知，Runtime 合并唤醒、按序读取，并保留低频权限 / 输出对账；重启后由活跃投影与历史修复补齐；缓存 TTL 不删除数据库事实。Kafka 不参与任务领取或逐片输出交付，关闭它时默认也关闭 Outbox 写入，可靠事件日志与重放继续工作；历史待发记录可显式丢弃，见[可靠性说明](reliability.md#6-outbox-与-kafka)。输出音频已有[私有 S3 后端](audio-storage.md)；已提供[离线引用清理与隔离副本](audio-gc.md)；Kafka 归档 / 摘要 / 分析消费者、在线 GC 及 S3 自动联合恢复仍需后续实现。可选会话摘要在 Worker 上下文阶段执行，不依赖 Kafka 消费者。

### 模型与工具执行链路

Worker 为每个 Run 建立独立 AgentTools.Conversation 与 ModelPipeline。启用工具时，首个模型 SSE 请求同时承载文字回答或工具选择；无需工具的回答直接增量交付，不再额外先发一个规划请求。`ChatHttpTransport` 持有 HTTP、背压、帧与累计流预算、超时和取消；`ChatProtocol` 负责原生协议与内部消息的转换，每次订阅独立持有解码状态。connect 不拥有任务调度或额外网络生命周期。工具调用参数分片由适配器完整组装、校验且确认上游正常终止后，交给 ToolEngine 执行，将 assistant 调用与 tool 结果按 tool_call_id 写回有界上下文，再发下一轮流式请求。未支持的 thinking、签名历史和托管工具会明确失败；协议适配不代表这些能力可以无损互转。

模型只能选择当前用户 / Agent 已获授权的工具。每次执行仍经过服务端权限复核、共享数据库并发许可、调用台账、超时和执行 epoch fencing；工具结果不扩大权限。模型轮数、调用总数、上下文、token 和整轮期限共同约束循环。取消信号贯穿模型流和任务执行；不确定的外部写副作用保留 UNKNOWN，不自动重复。多轮共享同一个输出流水线，文字及音频片段序号和总量限制跨工具轮次累计。

### 上下文资产、质量评测与批量接入

私有知识以 Session 为边界，租户共享知识继续先检查 ACL。[版本化知识索引](knowledge-indexing.md)支持有界 UTF-8 纯文本 / Markdown 导入，保存原文、文档 revision 和 BM25 分块参数版本；替换及重建在 Session 事务内使用期望 revision 检查，并原子切换元数据与分块。引用保留实际命中的文档 / 索引版本和正文哈希。旧分块仅在可验证还原原文时重建；共享知识暂未增加同样的版本 API。当前没有 PDF / Office / OCR、Embedding 或向量库实现。

默认历史仍为成功对话的有界窗口。[滚动摘要](conversation-summaries.md)须显式启用，在同一 Session 内压缩较早的成功轮次并持久保存覆盖游标、来源哈希和版本，与最近完整对话共同受上下文预算限制。每个 Run 最多处理一批，模型调用受取消、期限、Token 预算及禁止工具调用约束，摘要写入复核执行 epoch。摘要属于不可信派生内容，不写入用户 Memory；普通摘要生成失败可保留窗口，取消或失去执行权不能被降级吞掉。`historyTurns=0` 时不读取、生成或注入摘要，应用 API 的零历史契约继续生效。

[Skill 内容包](skill-packages.md)兼容旧 JSON catalog，将 manifest、主指引和参考资料保存为 Worker 启动时加载的有界只读快照。原生 Session 仍需 Agent 绑定、`skill:<id>`、额外权限及工具可用性共同通过；ASR 后的有效问题按确定性关键词选择参考资料，首次曝光后冻结，内容及包装全部计入预算。内容包不执行脚本或扩展工具权限，当前外部应用 API 没有 `skill:*` 授权及发布绑定；新增文件不会自动让 Food 的应用任务取得 Skill。

[质量评测工具](quality-evaluation.md)提供固定语料、dev / holdout JSONL 样本和按数据 / 配置 / Git 版本绑定的 JSON / Markdown 报告。显式在线模式调用现有 Session 检索 API；离线模式读取导入观测或明确标记的合成样本。证据覆盖、拒答、失败及延迟分别统计，版本对比拒绝不兼容的数据和统计口径；合成命中不构成真实模型质量结论，在线 query-only 检索也不证明多轮生成能力。报告不自动改变发布、回滚或权限决策。

[批量执行工具](batch-execution.md)是现有应用任务 API 的客户端，逐项提交和查询已发布能力，复用 API Key、任务幂等与应用 / 业务租户配额。它不增加服务端 batch 协议、全批原子事务或新调度层；任务仍由原 Worker 领取，当前客户端只实现 v1，客户端中断后服务端任务继续按既有期限执行。v2 / v3 本身是否可用取决于部署开关和应用授权，本客户端尚未适配。

### 生命周期扩展、声明式 plan 与执行上下文

当前 `LifecycleProcessor` 已在原执行链路接入四类 SPI：`ContextContributor` 向 `ContextService` 提供受预算限制的参考资料；`ModelWrapper` 包装 native 每次模型流；`ToolPolicy` 在真实调用及缓存访问时追加否决检查；`ResultAcceptance` 在最终 Schema 校验与 fenced 完成事务之前决定是否接受候选结果。处理器不取得租户授权、工具效果账本或 Run 状态的控制权。

Agent 配置可保存有序的 `processors.bindings`（类型、ID、版本、配置），管理创建/更新和能力发布时均校验实现与配置。v1/v2 能力冻结完整 plan；v3 使用其冻结的叶子能力。旧配置不包含 plan 时维持原序列化与执行语义。执行来源审计记录 plan hash、版本、顺序、配置 hash；上下文贡献仅记内容 hash 和是否纳入，不复制正文。现有检索、Memory 与 Skill 仍由 `ContextService` 原路径组织，尚未全部改造成独立贡献器。

`RunWorker` 创建一次 `ExecutionContext`，包含 run/session、epoch、trace parent、取消、绝对期限和执行权复核回调；native runtime 接收它并保持同一预算及取消边界。该对象不提供持久状态写入接口。处理器实现来自可信 Spring Bean，部署白名单使用 `agent.execution.processors.allowed`；没有运行时任意 Java、URL 或脚本装载机制。可用配置、四种内置规则和管理 API 示例见[执行扩展与声明式装配](framework-architecture-direction.md#已落地的执行扩展与声明式装配)。

这三项是可配置扩展的基础。v3 统一定义另有[持久草稿、差异、预检发布与活动绑定回滚](execution-governance.md)，版本选择在新任务受理时冻结，不改写旧任务。v3 工作流已补条件与发布期静态子流程展开：最多 8 个展开节点、3 层引用，仍使用一个父任务、一套预算和事件序列；条件 false 持久记录已校验兜底结果，不调用模型或工具。V52 另补显式人工输入节点：持久请求与回答、独立等待预算、CAS / 幂等恢复及后台代理，见[持久人工输入](executions.md#持久人工输入与等待恢复)。独立用户审批证明、模型会话检查点、handoff、循环、运行时递归子流程和其他执行引擎仍待实现。具体定义、授权及最低迁移版本要求见[条件与子流程](executions.md#条件与子流程)。已有固定图与有界动态协作继续使用原父子任务状态机。

### 单区域企业部署约束

- 在线连接数、活动任务数及外部模型 / 工具并发分别限额。所有副本的 JDBC 池、回源额度和投影预算合计后，仍须为迁移、管理与故障处理留余量；进程级额度不会自动成为集群总额度。
- 租户连接与运行上限由数据库事务协调；候选按最近派发时间与创建顺序分页，过滤本节点不支持的工作后每租户选一个，并跳过已满额租户。现有机制尚未证明热点积压下的严格公平性或等待时间上界。
- 内置密码与 OIDC 均归入当前权限检查；组织角色、用户上限与身份授权取交集，撤权推进连接 fencing。Kubernetes 外部入口采用 Gateway API 的 `Gateway` / `HTTPRoute`，配置见[分布式部署](distributed-deployment.md)。生产 IdP、TLS / Gateway API 数据面、撤权压力及长期稳定性仍需目标环境验收。
- [万连接短时记录](capacity.md)包含双 Gateway / Runtime / Worker、fake 模型和 Redis 故障阶段；它不证明万路模型推理、跨主机高可用或生产延迟 SLA。
- [加密备份与隔离恢复](database-recovery.md)已提供校验和隔离闸门；生产恢复启用、PITR 及数据库 / 音频联合恢复仍需补齐。

当前架构的实现入口为 `DeploymentSettings`、`SessionController`、`SessionRuntime`、`RunWorker`、`DurableStore`、`OutputLog` 与 `TenantGovernance`。具体运行参数以 `application.properties`、部署清单和对应专项文档为准，以下设计预算不替代实际参数。

### 对外与内部协议的职责

- **REST 与 SSE**：应用任务使用 HTTPS + JSON 命令和 SSE 事件，API Key 留在业务后端；公开事件使用任务序号续传，结果经冻结 Schema 校验。v1 保持无工具、零历史生成；v2 支持服务作用域只读工具和固定 digest 策略的受控 Sandbox；v3 提供单 Agent、固定模板和有界动态协作，父日志与编排状态同事务提交，通过 SSE 发布生命周期和节点进度，节点文本 / 工具详情沿用 v1/v2 事件。各版本均可使用持久业务消费者 ACK。
- **WebSocket**：原生 `/ws` 提供浏览器双向音频、文字与控制消息，音频用 Binary。应用订阅位于 `/api/v{1,2,3}/tasks/{id}/events/ws`，升级前验证 API Key，复用 SSE 的持久源、游标、额度与背压约束；任务命令和 ACK 仍通过 HTTP。常见 gRPC-Web 不提供浏览器原生双向流能力，不能直接替代原生通道。详见[应用 WebSocket](application-api.md#应用-websocket-事件订阅)。
- **gRPC**：当前用于 Gateway 与 Runtime 的强类型双向流契约；Worker 经 HTTP 调用模型。未来独立 ASR / TTS 服务可另行引入 gRPC，需补充 IDL、实现与验收。内部流使用取消、状态码及流控。一个逻辑会话一条 Gateway–Runtime RPC；复用少量 ManagedChannel，通过实测调整 HTTP/2 stream 上限。
- **Kafka**：可选 Outbox Relay 投递已实现的业务事件；摘要、归档和分析消费者仍属后续设计。逐帧输入不经过 Kafka，逐片输出先写持久输出日志，再通过 Runtime / Gateway 交付；当前滚动会话摘要由 Worker 直接执行。

WS 在 TCP 丢包时存在队头阻塞。后续若面向移动弱网、需要抖动控制和媒体自适应，可将媒体迁到 WebRTC，保持会话及 Agent 协议语义稳定。

## 3. 后续交互设计：会话、轮次与完整流程

本节及以下协议示例保留目标设计。当前创建接口为 `POST /api/sessions`，返回 `session_id`、`resume_token`、`client_stream_id` 和 `agent_id`；浏览器通过 `/ws` 恢复握手，校验恢复凭据及启用认证后的当前身份。当前没有 `/v1/sessions/{id}/tickets` 接口。语音在结束录音后封装 WAV 转写，尚未提供服务端流式 ASR partial 或 VAD endpointing。模型和工具由 Worker 执行，任务输出先入可靠日志，再由 Runtime 读取并经 Gateway 交付。以下实时 ASR、短期票据等目标需单独实现后才能使用。

核心标识：`tenant_id`、`session_id`、`connection_epoch`、`turn_id`、`generation_id`、`event_id`、`trace_id`。租户从已验证身份派生，客户端字段仅供一致性检查。`connection_epoch` 防止旧连接继续写入，`generation_id` 标识一次可取消回复；两者作用不同。

1. 登录后 `POST /v1/sessions`，返回 session_id、WS 地址、支持的音频格式及短期单次票据。浏览器用同站安全 Cookie 或票据握手；原生浏览器 WS 不能任意设置 Authorization Header。票据若放查询参数，须短期、单次消费、绑定用户 / 会话并在代理日志脱敏。
2. Gateway 校验 Origin、身份、会话归属、配额，建立连接并获得新 connection_epoch；Runtime 根据持久状态接管会话。一个 session 默认只有一个有效连接。
3. 客户端协商音频格式后持续上传，Runtime 将音频传给 ASR。客户端 VAD 提供及时提示，服务端 VAD / endpointing 决定发言结束；提供手动提交作为兜底。
4. ASR partial 按 utterance_id 和 revision 替换显示，final 才提交用户历史。文字输入直接进入同一轮次入口，跳过 ASR。
5. Runtime 为 final 输入创建 generation，按需检索知识，流式调用 LLM。工具执行需经过服务端授权、参数校验及幂等保护。
6. 文本增量即时显示；分句器按标点、最小长度及等待上限输出稳定片段，TTS 分段合成并按 segment_seq 顺序播放。首期每个 generation 串行合成，避免并行完成顺序影响音频。
7. 最终消息、终态事件及 Outbox 在同一数据库事务写入，再发送对应持久事件通知；Kafka 消费者独立处理分析、摘要和归档。

```mermaid
sequenceDiagram
    participant C as 浏览器
    participant G as Gateway
    participant R as Runtime
    participant A as ASR
    participant M as LLM / 工具
    participant T as TTS
    C->>G: audio chunk / text.submit
    G->>R: 输入流
    R->>A: 音频流
    A-->>R: partial / final
    R-->>C: transcript 经 Gateway
    R->>M: 当前输入 + 有界上下文
    M-->>R: text delta / tool request
    R-->>C: text delta 经 Gateway
    R->>T: 稳定语义片段
    T-->>R: audio chunk
    R-->>C: audio 经 Gateway
    C->>C: 检测用户开始说话，立即停播
    C->>G: interrupt(generation_id)
    G->>R: interrupt
    R->>M: cancel
    R->>T: cancel
    R-->>C: generation.cancelled 经 Gateway
```

### 状态与打断

连接状态为 CONNECTING → ACTIVE → DISCONNECTED / CLOSED；用户输入为 IDLE → CAPTURING → FINALIZING；回复 generation 为 CREATED → GENERATING → COMPLETED / CANCELLED / FAILED。播放状态独立维护，因此用户采集与模型输出可以同时存在，不能用单一 LISTENING / SPEAKING 状态禁止全双工。

所有会话变更经过单会话串行 mailbox；阻塞存储、工具和 SDK 工作放入有界专用执行器，完成结果回到 mailbox。终态不可逆，终态写入携带 owner_epoch 条件，旧 owner 的回调不能覆盖新状态。

打断流程：客户端本地先停播并清空旧 generation 缓冲；服务端原子标记 CANCELLED、取消 LLM / TTS / 工具任务、清理尚未发送片段。所有迟到回调、二进制帧均按 generation 丢弃。返回 cancelled 代表取消已经接受，不能保证供应商立即停止计费。已提交的外部业务写操作可能无法取消，需查询结果或业务补偿。

历史分别记录 generated_text 与客户端确认的 played segment / 时间位置。被打断的消息保留 interrupted 标志，后续提示词标明实际播放进度；浏览器确认播放仅是近似观测，不能证明用户已听见。回声消除、耳机和服务端 VAD 策略共同避免助手声音触发自我打断。

## 4. 接口与协议契约

REST：`POST /v1/sessions` 创建；`GET /v1/sessions/{id}` 获取快照；`POST /v1/sessions/{id}/tickets` 获取重连票据；`DELETE /v1/sessions/{id}` 幂等结束并取消任务。所有接口验证租户及用户归属。

WS JSON 控制包示例（schema_version 必须协商，未知可选字段允许忽略）：

```json
{
  "schema_version": 1,
  "type": "text.submit",
  "session_id": "s_123",
  "connection_epoch": 7,
  "request_id": "req_456",
  "payload": {"text": "帮我查询订单状态"}
}
```

| 方向 | 事件 | 契约 |
|---|---|---|
| 上行 | session.start / session.resume | 协商格式，提交最后连续 durable_seq，携带播放进度 |
| 上行 | audio.start / audio.end | 明确 utterance_id、codec、sample_rate、channels；结束只关闭本次输入 |
| 上行 | text.submit / interrupt | request_id 去重；interrupt 指向 generation，重复调用返回同一结果 |
| 上行 | playback.ack / event.ack | 分别确认播放水位、持久事件连续游标，不能混用 |
| 双向 | heartbeat / flow.control | 活性探测及应用层 credit，和协议层 Ping / 流控分开 |
| 下行 | transcript.partial / transcript.final | partial 有 revision，final 有稳定消息 ID |
| 下行 | generation.started / text.delta / text.final | delta 带 generation 和序号；final 带完整文本以便恢复 |
| 下行 | tool.started / tool.completed | 仅返回允许公开的参数摘要与结果，不泄露凭据 |
| 下行 | generation.cancelled / generation.failed / generation.completed | 每个 generation 只有一个持久终态 |
| 下行 | session.snapshot / recovery.gap / error | 明确可恢复性、错误码和下一步；不静默跳过缺口 |

音频 Binary 消息使用固定头 + payload：`version:u8, kind:u8, flags:u16, generation_or_utterance_uuid:16B, segment_seq:u32, chunk_seq:u32, pts_ms:u64, payload_length:u32`，网络字节序，再追加 server_seq:u64、output_seq:u64 和 event_id:16B，共 72 字节，version=2。输入 kind 使用 utterance UUID，输出使用 generation UUID；session / epoch 绑定当前连接，不能跨 epoch 复用。验证长度、格式、序号和最大消息大小后才解码。单条 WS 应用消息对应一个协议包，WS 自身分片由协议栈重组。

首期输入 PCM16 单声道 16 kHz，20 ms 一片即 640 B；客户端用 AudioWorklet 重采样，不能假设 MediaRecorder 输出 PCM。输出采样率由 TTS 能力协商，播放器按实际采样率处理。后续加 Opus 时同时实现编解码和能力协商，不能只更改 codec 字段。

内部 IDL 设计：`SessionService.Connect(stream ClientEvent) returns (stream ServerEvent)`、`AsrService.Recognize(stream AudioInput) returns (stream Transcript)`。首期 TTS 使用 `Synthesize(TextSegment) returns (stream AudioChunk)`，每段 unary 输入、流式输出；只有供应商确实支持增量文本时再提供双向 `SynthesizeStream`。所有事件采用 Protobuf oneof，包含上述关联标识及错误语义。

gRPC 单 RPC 每个方向有序；异步任务完成、多个 RPC 及 ASR partial 修订仍需业务序号。每个 RPC 的写操作串行化。`onCompleted` 表示输入半关闭，ASR 可继续返回 final；取消通过客户端 cancel、服务端 Context / ServerCallStreamObserver 处理，不能把半关闭视为会话结束。

## 5. 背压、超时与资源边界

各缓冲必须同时限制字节数、消息数和最长驻留时间，不能用无界 Flux buffer 或无限线程池。初始参数只是调优起点：

| 环节 | 初始预算 | 超限动作 |
|---|---|---|
| 上行音频积压 | 200 ms 软阈值，1 s 硬上限 | 降低 credit；持续超限则明确 audio.overrun，终止当前 utterance 并提示重说 |
| Gateway 下行音频 | 500 ms 软阈值，2 s 硬上限 | 暂停取 TTS 数据，最终取消该 generation |
| 浏览器未播放音频 | 目标 100–300 ms，最大 2 s | ACK 上报水位，限制服务端发送；超限明确终止，不随意丢活动音频 |
| 未消费文本 / 事件 | 每会话 256 KiB 上限 | partial 合并、delta 可用快照替代；终态需持久保存，慢连接关闭后恢复 |
| 工具循环 | 默认最多 5 次调用、总预算 15 s | 返回明确失败或可解释的已有结果 |

Netty `isWritable` / 出站水位反映下行压力；`isReadable` 不是发送可写判断。gRPC 使用 `isReady` / onReady 和手动 request 控制接收，HTTP/2 窗口不能替代推理生产端的有界队列。若供应商不能暂停推理，适配器达到上限后主动取消。

客户端录音不能无限暂停后补发陈旧音频，超过时延预算应显式失败。应用 credit 单位为音频时长或字节，心跳、取消等控制消息使用预留控制额度；已进入 TCP 缓冲的音频不能被控制消息超越，因此更要限制积压。

初始业务超时：ASR final 等待 2 s、LLM 首 token 3 s、TTS 首片 2 s，generation 总时限 30 s；工具单次 5 s 且受总预算约束。交互 gRPC 长流采用会话级最大寿命及空闲超时，轮次另设独立 timer；不要对整条会话流套短 unary deadline。超时须取消上游、释放缓冲并记录终态。

## 6. Kafka、存储与一致性

推荐表：`session`、`turn`、`message`、`session_event`、`outbox`、`tool_execution`、`consumer_inbox`。`session_event` 在 session 内分配连续 durable_seq，和业务状态、outbox 同事务提交；对 `(session_id, durable_seq)`、`event_id`、`(tenant_id, request_id)` 设置适用的唯一约束。当前实现将 durable_seq 命名为 server_seq，文字增量和音频引用也进入可靠日志。ASR partial 的修订语义单独处理；业务 Kafka 采用独立 business_seq，逐片输出不进入业务 Outbox。

| Topic | Key | 消费组 | 内容与处理 |
|---|---|---|---|
| agent.session.events.v1 | tenant_id + session_id | archive / analytics / summary 各自独立 | final 消息、轮次终态、会话结束 |
| agent.tool.audit.v1 | tenant_id + session_id | audit | 工具执行摘要、授权及结果状态 |
| agent.archive.jobs.v1 | tenant_id + session_id | archive-worker | 对象引用及归档作业，无逐帧音频正文 |
| 各业务 retry / dlt Topic | 原 key | 对应恢复消费者 | 重试次数、原因、原 event_id 与审计信息 |

Gateway 不通过共享 Kafka consumer group 寻找目标连接：同组消息只交给某个消费者，不能保证它持有该 WS。实时返回使用已有 Gateway–Runtime gRPC；异步结果若需通知在线客户端，先持久写事件，由会话 owner 经直接通道推送，断线后用事件存储恢复。

`agent.outbox.enabled` 默认跟随 `agent.kafka.enabled`，关闭时不写业务 Outbox，历史未发记录也不阻塞输出保留期。`agent.outbox.discard-unpublished-when-disabled` 默认 false；仅显式设为 true 且 Outbox 关闭时，Worker 每 60 秒最多丢弃 1000 条历史未发记录。关闭期间的事件不会补建 Outbox，以后启用 Kafka 只投递重新启用后新建的事件；此前已存在且未清理的待发记录仍会投递。共享数据库的各角色应使用一致的 Outbox 配置。

Outbox Relay 在 Kafka ACK 后标记已发送；崩溃可能重复发送。生产者启用幂等及 `acks=all`，生产起点为副本 3、min ISR 2，配置需与所选 Broker / Java 客户端版本核对锁定。消费者完成业务事务及 inbox 去重后再提交 offset；对象写入采用稳定对象 key，外部调用采用幂等键及结果查询。Kafka 幂等生产或事务不能覆盖 MySQL 与外部服务。

保序要求按 session 局部定义。多 Relay 发布可能乱序，需按 key 串行调度并保持发送顺序，消费者仍依据 durable_seq 检测缺口。严格顺序消费者对失败 key 暂停处理、从事件存储补齐；不要求严格顺序的分析任务可使用 retry Topic。非阻塞重试会改变处理顺序，不能同时声称严格保序。

Kafka 故障时 Outbox 保留待发记录，实时链路继续，但需设置磁盘 / backlog 告警与准入上限。MySQL 无法提交可靠轮次状态时拒绝新轮次并给出可重试错误，避免向用户报告已可靠完成。

当前 Redis 保存可重建输出缓存；连接和执行租约、租户配额由 MySQL 协调。后续若引入 Redis 路由，需单独实现并验证，不能替代数据库 fencing。模型上下文从持久消息加摘要构建，限制 token 预算，保留必要工具调用 / 结果配对；向量库仅在首期场景确有知识检索时引入。

当前输出音频以内容寻址 Blob 保存到持久卷或私有 S3 并由事件引用，需随数据库保留；尚无 S3 录音归档与自动 Blob GC。以下为后续录音归档设计：采集侧将有序分片流写对象存储，Kafka 只传引用。归档失败有独立重试和缺段标记，不拖慢音频主链路。保留期初始建议：事件 7 天、文本 30 天，录音按业务同意策略单独配置；删除任务需覆盖 DB、对象、投影及保留期内的受限备份流程。

## 7. 断线恢复、路由与扩缩容

连接心跳起点为 15 s、45 s 未收到有效回应视为失活，代理 idle timeout 应大于探测窗口；浏览器后台节流需实测。当前连接续租与 fencing 使用 MySQL，不依赖 Redis 路由。未来引入 Redis 路由时，应使用带 owner token 的 TTL 租约，续租和删除做 compare-and-set。持久 owner_epoch 是写入 fencing，不能仅依赖 TTL 阻止双 owner。

重连步骤：重新鉴权 → 取得新 connection_epoch / owner_epoch → fencing 旧 owner → 读取会话状态及事件高水位 → 重放客户端 ACK 后的 durable_seq → 接续高水位之后的实时事件。客户端按 event_id 去重；实时订阅与历史读取衔接需在 Runtime 串行 mailbox 内建立屏障，避免切换窗口漏事件。

游标超出保留窗口时返回 recovery.gap 和带高水位的 snapshot。保留窗口内的文字增量和音频片段逐条重放，窗口之外明确恢复快照；运行进程存活时在途任务继续；执行进程重启后，过期 RUNNING 标记 RECOVERY_REQUIRED，显式重试创建新的 generation。音频可靠重放由输出日志提供；客户端从已保存但未播放的位置继续，刷新后遵循浏览器手动启用播放限制；未 final 的输入要求重新说。工具副作用重连后先查询原 tool_execution，禁止盲目重做。

Gateway 故障会断开物理连接；目标是重连后恢复业务状态。Runtime 故障不承诺恢复 ASR 解码器或在途模型状态。当前实现让已接受任务在连接失活后继续执行，历史和持久事件暂不自动清理。保留期与空闲会话回收需在引入游标过期及快照恢复后共同上线。

Gateway 按连接数、出站队列及带宽扩容；Runtime 按活动轮次、mailbox 等待、推理并发扩容；GPU 服务按实时因子、排队时间和显存扩容。Kubernetes drain 先停止接新连接，再等待现有会话自然完成；需要限时下线时发送重连提示并用游标恢复。会话固定 schema / prompt / model 配置版本，新会话灰度，避免热更新改变进行中的轮次。

## 8. Agent 与多租户边界

工具执行器只允许注册工具，执行前根据可信租户、用户和资源做授权；模型输出不具备授权效力。读工具可限次重试；写工具采用业务幂等键和显式确认策略，超时后先查询结果。单次 run 限制步数、token、工具并发和费用，防止循环。

RAG 按租户与文档 ACL 检索，检索结果作为不可信数据加入提示词；回答带引用，低置信度允许拒答。模型上下文按 session 隔离，禁止复用可变全局历史。面向客户端只输出业务事件和解释摘要，不暴露内部推理内容。

WSS / TLS、内部优先 mTLS；凭据存放密钥服务；音频、文本和工具参数默认不进入日志。租户配额同时覆盖在线连接、活动 ASR / TTS、LLM token、工具并发和音频带宽，并对等待队列公平调度。限制消息大小、音频格式、输入持续时长和最大会话寿命。

## 9. 性能预算与验收

以下均为待测工程目标，限定同地域、稳定网络、无工具及无 RAG 的标准中文场景。延迟从客户端测量，不能用服务端 write 完成代表已播放。

| 指标 | 初始目标 | 测量口径 |
|---|---|---|
| partial 转写可见延迟 | P95 ≤ 300 ms | 对齐录音中的已说片段到页面转写 |
| 文本首字延迟 | P95 ≤ 800 ms | text.submit 到首个可见文字 |
| 用户停说到首音 | P95 ≤ 1.5 s | 录音真实停说到 AudioWorklet 首音输出，包含 endpointing |
| 打断本地停播 | P95 ≤ 100 ms | 本地 speech-start / 手动打断到播放器清空 |
| 服务端取消接受 | P95 ≤ 300 ms | 网关收到 interrupt 到终态确认 |
| 业务恢复 | P95 ≤ 3 s | 网络恢复后开始重连到快照 / 历史可用 |

首音预算示例：endpointing 300 ms + ASR 收尾 150 ms + LLM 首段 500 ms + TTS 首片 250 ms + 网络 / 播放缓冲 200 ms = 1.4 s。组件 P95 相加不等于端到端 P95，实际验收以同一轮次实测为准；RAG、工具路径单独报告。

容量示例仅用于估算：16 kHz PCM16 输入 32 KB/s，24 kHz PCM16 输出 48 KB/s；100 个同时双向活跃语音会话约 8 MB/s payload，20 ms 分片时约 10,000 条音频消息 / s，未计协议、TLS 及内部转发。1,000 个连接若仅 10% 活跃，推理容量和全部活跃完全不同。每会话 2 s 双向音频队列理论约 160 KB，1,000 个约 160 MB，另有 Netty、gRPC、内核、TLS 及对象开销。

Kafka 初始 6 个分区作为开发压测起点，生产按峰值事件率、单分区实测吞吐、消费者处理能力和保留容量规划；同消费组并行上限受分区数限制，增加分区会改变 key 映射，应对有序事件采用迁移计划。

必须采集：连接 / 活跃推理数、ASR final 延迟、LLM TTFT、TTS 首片、客户端首音、取消后迟到帧、音频队列时长、credit 耗尽、gRPC Status / GOAWAY、WS 关闭原因、FD / direct memory / GC、Outbox 最老等待、Kafka Lag / ISR / 磁盘及各工具错误率。trace 贯穿 session / turn / generation / event；这些高基数字段写 trace / 日志，避免作为 Prometheus label。

## 10. 实施阶段与可交付物

推荐工程边界：`web/`、`gateway/`、`session-runtime/`、`model-adapters/`、`event-workers/`、`proto/`、`deploy/`。保持单仓库，先跑通一条纵向链路再拆部署。

| 阶段 | 交付 | 验收门槛 |
|---|---|---|
| P0 协议与模拟链路 | WS / gRPC IDL、错误码、浏览器录放、可控 Fake ASR / LLM / TTS | 双向 PCM 和文字跑通；能模拟延迟、取消和错误 |
| P1 真实语音文字闭环 | 各接入一家真实供应商、多轮历史、分句合成、打断 | 文字 / 语音共用历史；输出不重复；打断后旧音频不播放 |
| P2 可靠事件 | MySQL / Outbox / Kafka、游标重放、owner fencing | Kafka 停机不丢持久事件；重复消费无重复副作用；恢复无静默缺口 |
| P3 Agent 能力 | 一个只读业务工具、可选知识检索、写工具确认与幂等 | 工具循环有界、越权被拒、超时后可查询结果 |
| P4 生产验证 | 压测、故障注入、监控、灰度和运行手册 | 所选容量下满足延迟目标，内存有界，故障行为符合契约 |

正式开工默认选择：Java 21 + Netty / gRPC，PCM 首期，级联模型，单会话单 owner，Kafka 异步持久事件。供应商、部署环境、预算和实际并发待接入时锁定，不影响上述边界。

## 11. 开发验收清单

- [ ] 文字输入、实时转写、语音回复和连续多轮真实模型端到端可用。
- [ ] ASR partial 修订不重复追加；TTS 分句无重复全文、无片段乱序。
- [ ] 在 TTS 生成、网络发送和客户端缓冲三个阶段打断，旧 generation 均无法继续播放；上游任务确实收到取消。
- [ ] 慢客户端和慢模型持续运行时，所有队列、direct memory 和线程数保持上限；控制事件在规定延迟内处理。
- [ ] 断网重连、Gateway / Runtime 强制终止、旧 owner 迟到写入分别验证；事件恢复有序、无越权，音频缺口明确。
- [ ] Kafka 不可用、Relay ACK 后崩溃、消费者提交 offset 前崩溃：恢复后持久事件齐全、业务副作用幂等。
- [ ] 工具超时、写操作已成功但响应丢失、重复 request_id 不造成重复业务操作。
- [ ] 不同租户无法访问彼此的 session、事件、录音、检索内容或模型上下文；日志中无敏感正文和票据。
- [ ] 以真实音频和客户端播放时间戳完成目标并发压测，分别报告文本、语音、工具、RAG 路径的 P50 / P95 / P99 与资源成本。

本清单为目标系统的完整验收条件。当前一致性功能及测试证据见 [消息顺序与重启恢复](reliability.md)，未勾选项仍需按其范围完成验证。

## 当前连接治理实现

默认 all 模式同 JVM / loopback，也已支持 Gateway、Runtime、Worker 独立进程，共享数据库与输出日志。心跳、keepalive、流控和限额见 [连接治理](connection-governance.md)，mTLS、就绪、Compose / K8s 模板与故障语义见 [分布式部署](distributed-deployment.md)。执行 trace / 持久指标、RAG / Memory、受控工具 / MCP / 容器 Sandbox 均有代码、配置及相应验证，见 [实施计划](enterprise-roadmap.md)。前文实时 ASR partial、业务平台账号多租户、跨云容量和完整平台观测等目标条件仍需单独验收，不能将模板当作已在用户云上部署。

当前已落地的召回过滤 / 评测、只读重试和持久化 Run token 预留见 [执行控制说明](execution-controls.md)；租户金额配额仍属于后续设计。

JWT 身份、租户 / 用户绑定、权限工具裁剪、结果校验及用户上下文见 [身份与租户隔离](security-tenancy.md)。

租户治理在 Session 之上增加 tenant policy 锁、跨 Session 活跃任务上限和 UTC 日 / 月 token 预留；身份源可使用 HTTPS JWKS 的 RS256，Session 内只保存验证后的身份快照。管理员撤权会 fencing 连接和任务，并将未知副作用保留为 UNKNOWN。

已实现的[管理后台](admin-console.md)可配置多个 Agent，共用部署模型供应商、分别设置提示词、上下文 / token 预算与工具范围。Session 在创建时固定绑定 Agent，执行开始固定读取一次配置；用户服务端策略仍逐次与原始 JWT scope 取交集，Agent 访问撤权会即时取消并 fence 对应会话。后台使用独立 Cookie、Origin 与 CSRF 校验，默认关闭；另有[租户管理员委派](tenant-administration.md)，通过当前用户身份维护受限的组织成员和角色。内置密码与 OIDC 登录已接入；独立的[有界工作流 API](workflows.md)保留固定图调用；新增 [v3 统一执行](executions.md)以不可变版本发布单 Agent、固定工作流模板和限定成员 / 轮次 / 步骤 / 预算的动态协作。三者共用持久子任务及 Worker，父协调不占执行槽，独立顶层、全部传递子定义与基础授权取交集；可引用已授权的固定策略 Sandbox 基础能力，静态 WORKFLOW 已有持久人工输入，V53 支持可选的受信应用委派；应用外部业务写入仍未实现。

认证会话还要求当前登录 JWT 与 Session 所有者一致：HTTP 使用额外身份请求头，WebSocket / gRPC resume 携带身份凭证；仅恢复 token 不再放行。V12 保存 Run 提交者权限上限，Worker 对 Session / 用户策略与该上限取交集。浏览器在验证身份前不读取聊天分区，按账号保存历史与发件箱，退出清理内存并保留同账号可恢复数据，详见[多用户隔离](user-isolation.md)。

## 领域模型与状态归属

中台以六类聚合入口组织概念，不以数据库表数量或 Java 类数量定义业务模型。103 张迁移表包含日志、索引投影、关联、租约、配额与审计，并不代表 103 类业务对象；部分会计结构虽已迁移，其完整代码仍不是当前运行制品的一部分。

| 聚合入口 | 负责的生命周期 | 下属或关联对象 |
|---|---|---|
| 应用接入 | 应用身份、授权及资源配额 | Client、API Key、业务租户、Subject、委派 |
| 能力定义与发布 | 编辑、校验、发布版本与活动绑定 | AgentConfiguration、Capability、ExecutionDefinition、Binding |
| 持久工作 | 长期目标的输入、执行、反馈及人工等待 | WorkItem、WorkInput、WorkAttempt、Report、Attention、Wakeup |
| 对话 | 持久多轮交互与输入／输出轮次 | Conversation、Turn、Input、关联 Session |
| 执行 | 一次调用及其编排、底层运行与恢复 | Task／v3 Execution、Workflow、Node、NodeAttempt、Run、RunAttempt |
| 知识与资源 | 可授权、可引用、可保留／删除的上下文资源 | KnowledgeLibrary、Document、Chunk、ContextResource、ResourceSnapshot、Memory |

执行台账、工具调用、事件、消费者 ACK、用量、租约和审计是支撑模型。它们可以有独立记录和查询接口，但不因此成为新的业务目标或新的执行入口。

### 名称与身份边界

- **WorkItem** 是长期业务目标；输入、恢复或重新分析可以产生多次执行。PR／Issue 是业务实体，不能直接等同于一次 Task。
- **Task** 是 v1／v2 对外调用身份。**v3 Execution** 是统一对外执行入口；当前由 `agent_api_workflow` 承载其父状态，SINGLE_AGENT 也可以使用该技术结构。“Execution”在这里是领域总称，不新增一张与 Task／Workflow 重复的主表。
- **Workflow** 持有编排状态，协调器按依赖推进，等待子任务时不占一个模型 Worker。不同 Node 可以引用不同发布能力。
- **NodeAttempt** 表示某个节点的一次子 Task 尝试。技术重试可以创建新的 Task／Run，旧 Task ID 保留用于审计和成本汇总。
- **Run** 是 Worker 的实际运行身份。**RunAttempt** 表示同一个 Run 的执行 epoch／恢复尝试；不能与 NodeAttempt 或 WorkAttempt 混为一个计数。
- **Session** 是承载原生输入顺序、上下文、连接 epoch 和 Run 的基础结构。**Conversation** 增加应用归属、持久多轮及语音策略；原生 Session 可以独立存在，不能仅改名后把两者合表。
- **AgentConfiguration** 是可编辑配置；**Capability／ExecutionDefinition 的发布版本**是受理时冻结的执行契约。运行中的任务使用接受时的快照。
- **Memory** 存放会话摘要或授权的用户记忆；实时业务事实仍由业务库／工具提供，不能把业务数据库内容隐式合并成共享记忆。

```mermaid
flowchart LR
    WorkItem --> WorkInput --> WorkAttempt --> Task
    Capability[发布能力版本] --> Task
    Workflow[父执行／Workflow] --> Node --> NodeAttempt --> Task
    Conversation --> Session --> Run
    Task --> Run --> RunAttempt[Run epoch／恢复尝试]
    Run --> Calls[模型调用／工具调用]
    Run --> Events[持久事件与交付]
```

该图描述执行关联，不表示所有 Run 都有外部 Task，也不表示所有 Session 都必须创建 Conversation。

### 状态的唯一归属

| 状态 | 权威来源 | 其他位置的用途 |
|---|---|---|
| 任务／节点运行、重试、取消、期限与恢复 | 中台 Task、Workflow、Run 台账 | 业务仅保存执行引用和可重建的查询投影 |
| PR head、证据覆盖、审阅结论是否符合业务要求 | PR 业务适配器 | 中台只校验发布契约，不理解 GitHub 业务语义 |
| GitHub Review 是否实际提交 | 业务交付回执与 GitHub 对账 | Task COMPLETED、业务事件 DONE 均不能替代交付回执 |
| Session 顺序与连接 epoch | 中台 Session 持久状态 | Conversation 关联使用，不维护第二份连接权威状态 |
| 调用消耗与尝试身份 | 中台调用／运行台账 | 业务用量缓存用于查询汇总，缺失用量仍标记不完整 |

### PR 业务执行投影

`review_plans` 是业务证据计划；`review_nodes` 在旧链路中仍承载业务执行兼容状态，在平台链路中是中台节点的查询缓存。由持久的 `review_workflow_backend` 明确区分来源，不根据当前开关重新推断。

平台链路由 `review_execution_projection.py` 统一更新缓存：先校验父执行归属、输入分区覆盖、节点及尝试身份，拉取并完成业务结果校验，再在一个 SQLite 事务内写入全部节点、尝试引用及观察 revision。它不重建中台 DAG，不派发节点，不修改中台重试序号。

- 旧 revision 不回写；相同 revision 的执行内容变化会明确报冲突。
- 同一节点／尝试序号不能被替换为另一个 Task ID。
- 任意结果拉取失败或投影事务失败，保留上一份完整投影，不呈现半份新状态。
- 重复快照不重复更新投影；`observed_at` 表示最近接受的新 revision，不代表实时心跳。
- 业务状态接口暴露 `state_owner`、`is_projection`、`workflow_id`、`observed_revision` 和 `observed_at`，平台状态以对应中台 Workflow 为准。

本轮保留原数据库表名、Task API、已有事件和尝试记录，采用增量 `projection_json` 元数据。旧链路继续收敛，不能为减少表数而删除其历史或把执行状态迁回业务端。未来旧链路完全退出后，才能按留存策略清理兼容写入路径。

结果生成后的外部写入使用[任务交付工具授权](task-delivery-tools.md)，由 Agent 显式工具策略、任务接受时快照、应用／Key scope、工具契约与业务资源校验共同控制。它与推理循环内 ToolEngine 的执行位置不同，但同样不能由模型结果或业务自动提交开关隐式授予。旧 v1 任务不追授新权限。

工具目录、Agent 内嵌工具授权及管理页面见 [Agent 工具管理](agent-tool-management.md)。


## 应用任务自动路由

`domain.routing.RuleRouter` 是无模型、无存储依赖的有界规则选择器；`domain.access.TaskRouting` 负责应用授权、策略发布与活动绑定、持久回执，并在同一事务内调用 `ExecutionTasks.submitRouted`。管理端可发布规则、切换影子／活动模式和试跑。此模块不新增执行器、不修改业务适配器，也不改变原生会话的 Agent 归属。完整协议及边界见 [自动任务路由](task-routing.md)。


## Agent Provider 绑定

Agent 的 `providerBindingId` 选择 Provider＋模型组合。Provider 复用部署路由，持有端点、凭据、协议及默认模型；绑定目录仍复用 ExecutionCatalog。旧 modelBindingId 与旧目录协议保持兼容，不另建第二份连接数据。应用发布冻结接入身份和模型；缺少绑定时使用部署默认接入。见 [Provider 绑定与继承](agent-model-selection.md)。
