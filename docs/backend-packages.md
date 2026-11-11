# 后端目录与角色边界

V53 源码新增[应用后端委派与连接登记](application-delegations.md)：按应用固定用户声明及授权范围，执行 / 人工回复复核失效；连接仅引用部署目录，尚未增加业务 HTTP / 写入适配器。当前运行服务仍是 V51。

后端仍是一个 Maven 工程、一个 Spring Boot JAR。运行时使用 `agent.deployment.role=all|gateway|runtime|worker` 选择角色；包名表达代码归属，`@EnabledRole` 和启动装配决定实际启用的组件。共享业务与基础设施组件可以被多个角色加载，不能仅根据包名推断 Bean 已被隔离。

```text
src/main/java/
├── db/migration/                       Flyway Java 迁移，保留发现路径
└── org/streamagent/
    ├── Application.java                Spring Boot 根扫描与测试发现入口
    ├── bootstrap/
    │   ├── ApplicationConfiguration    属性注册、调度与恢复迁移装配
    │   ├── deployment/                 角色条件、部署与 gRPC 配置、内部 RPC 认证
    │   └── rpc/GrpcTransport           gRPC 服务、客户端及生命周期的组合装配
    ├── gateway/
    │   ├── websocket/                  WebSocket 协议适配
    │   ├── http/                       会话、配置、业务指标、HTTP 数据库准入与异常响应
    │   ├── security/                   登录、SCIM、身份、配额及租户 HTTP 接口与过滤器
    │   ├── api/                        标准应用 API、接入管理与传输/错误协议
    │   ├── admin/                      管理后台 HTTP 入口
    │   └── context/                    知识、记忆和上下文 HTTP 入口
    ├── runtime/                        gRPC 会话服务、连接维护、检查点与租约释放
    ├── worker/
    │   ├── execution/                  RunWorker、NativeAgentRuntime、输出批处理、Outbox 投递
    │   ├── model/                      模型适配、模型装配、生成流水线与执行预算
    │   └── tools/                      工具执行、并发准入、MCP 与 Sandbox
    ├── domain/
    │   ├── security/                   身份、权限、组织、租户与账号业务规则
    │   ├── access/                     应用、API Key、能力版本及持久任务门面
    │   ├── admin/                      Agent 配置、审计与目录服务
    │   ├── context/                    上下文准备、检索、知识、记忆与预算
    │   ├── model/                      共享 Models 接口、消息、模型路由与发布执行快照
    │   ├── tools/                      共享工具配置
    │   └── execution/                  AgentRuntime、ExecutionContext、ProcessorPlan、生命周期 SPI 与装配
    └── infrastructure/
        ├── persistence/               DurableStore、工具调用账本 ToolLedger
        ├── execution/                 WorkerNotifications 提交后唤醒与跨角色 Redis 提示
        ├── output/                    输出日志、Redis、音频与对象存储
        ├── recovery/                  数据库恢复、音频迁移与回收工具
        ├── observability/             指标、追踪和脱敏诊断
        ├── rpc/                       GatewayRpcConnection、身份拒绝协议标记
        ├── validation/                本地有界 JSON Schema 校验
        ├── http/                      有界 HTTP 客户端
        └── transport/                 共享传输参数
```

## 依赖方向

`bootstrap` 组合不同角色。Gateway、Runtime、Worker 分别依赖共享业务与基础设施，彼此不直接引用实现。Gateway 通过 `GatewayRpcConnection` 获取 gRPC 通道，装配类负责通道生命周期；Gateway 不再直接依赖 `GrpcTransport`。Runtime 与 Worker 仍通过共享持久状态协作，不新增角色间直接调用。

模型消息与接口同时用于上下文准备和 Worker 执行，因此 `Models` 放在 `domain.model`；实际供应商实现和流水线属于 `worker.model`。OIDC 与工具调用共用的有界 HTTP 实现放在 `infrastructure.http`，避免登录业务依赖 Worker。工具历史既由 Worker 写入，也由 Gateway 查询，因此 `ToolLedger` 属于持久化基础设施；不确定写入结果的 `UncertainOutcome` 类型随账本维护，执行器与错误分类保持使用同一类型。

`domain.tools.ToolCatalog` 提供共享工具元数据、调用上下文和资源授权契约；`ArgumentsValidator`、`ResultValidator` 与 `ToolFailure` 同属共享工具业务。Worker 的 `ToolRegistry` 实现目录并持有执行适配器，管理目录和业务连接不直接依赖 Worker。`infrastructure.persistence.DatabaseWork` 提供数据库工作准入接口，Gateway 的 `DatabaseTasks` 保留有界执行、HTTP 拒绝响应和指标。路由建议依赖该共享接口。`RoutedIncidentMaintenance` 位于 `domain.access`，继续仅在 Gateway / all 调度事件收集与路由推进，不改变执行角色。

模型连接继续由 Worker 持有。`domain.model.ModelSettings` 保存部署默认及命名路由的 `protocol` / `providerProfile` 和全局流预算；`ExecutionSelection` 只冻结路由别名、模型名称及执行配置。`worker.model.ChatHttpTransport` 统一管理 HTTP、原始 SSE 帧与累计字节/事件预算、首响应/空闲超时和取消；`ChatProtocol` 只转换请求和事件，不创建第二套订阅或重试生命周期。默认 Chat Completions 保留直接适配，connect 用于其他明确选择的文本协议和 DeepSeek profile，不能绕过工具授权、Worker 期限或最终结果校验。ASR/TTS 仍走原兼容媒体接口。配置与限制见[模型绑定与执行配置](application-api.md#模型绑定与执行配置)。

`domain.execution.LifecycleProcessor` 提供四类扩展，`ProcessorPlan` 保存有序的类型 / ID / 版本 / 配置，`ExecutionProcessors` 校验部署白名单并建立执行 scope。`ContextContributor` 在 `domain.context.ContextService` 接入；`ModelWrapper` 在 `worker.tools.AgentTools` 包装每次模型流；`ToolPolicy` 在 `ToolEngine` 的调用和缓存检查中接入；`ResultAcceptance` 在 `RunWorker` 完成事务前执行。工具和结果扩展只增加限制，不能替代原授权、账本或 Schema 校验。

`AgentConfiguration.Configuration.processors` 是可空管理字段；创建、CAS 更新和 `ApiAccess` 发布均检查 plan，新 v1/v2 能力快照保留它。缺省字段的旧 JSON 与构造方式保持兼容。运行来源审计保存 plan/config hash、版本、顺序和贡献内容 hash；Agent 定义本身仍持久保存配置正文。示例见[声明式装配](framework-architecture-direction.md#agent-配置与发布示例)。

`ExecutionContext` 是执行器共用的 run/session、epoch、追踪、取消、期限与执行权复核契约，Worker 保持事务及状态所有权。新增处理器通过可信 Spring Bean 随服务构建，再由 `agent.execution.processors.allowed` 选择，不支持远程 URL、脚本或任意 Java 的运行时热装载。`domain.execution.ExecutionCapabilities` 只表达本节点可执行性；Worker 适配器负责安装情况及缓存健康判断，不能将本机不兼容解释为持久授权撤销。

v3 持久草稿、版本差异、预检发布和活动绑定回滚已实现，见[定义治理](execution-governance.md)。工作流条件与发布期静态子流程展开也已补入源码：`WorkflowPlan` 承载有界谓词，`CompiledWorkflow` 静态展开输入上下文与叶节点，`ExecutionDefinitions` 冻结展开图及传递定义，`ApiWorkflows` 持久记录条件跳过结果；`ExecutionEventJournal` / `ExecutionTaskEvents` 仅投影来源与跳过原因，不发布结果正文。持久交互 / handoff、循环、运行时递归子流程以及将 Skill / 检索 / Memory 全部拆成贡献器仍未实现；源码变化不代表本机部署或 v3 开关已开启。

`domain` 当前表示共享业务归属，不代表已完成纯领域模型或数据库端口抽取：其中仍有直接 JDBC、Spring 和基础设施依赖。`DurableStore` 也仍聚合会话、任务与输出操作；这一轮没有拆分其事务与锁边界。后续可按连接、任务、输出逐步引入接口，再评估 Maven 多模块。

## 角色启用

业务 HTTP Controller 统一位于 `gateway`，并声明 `@EnabledRole("gateway")`。会话 / 任务指标 Controller 此前未限定角色，本次收紧到 Gateway；HTTP 数据库准入与数据库异常响应组件也随 Gateway 启用。Runtime / Worker 的 Actuator 健康与 Prometheus 观测入口继续由原配置控制。

共享业务服务仍可按职责声明角色条件。例如 `domain.security.OidcLogin` 仅供 Gateway 登录使用；`infrastructure.observability.LoginCleanupMetrics` 仅在 Worker 启用。目录归属与实例角色不是一一对应关系，不能将整个身份或上下文包都限制为单一角色。

仅分包本身保留 `all` 模式、配置属性名、RPC / WebSocket 协议和原数据库结构；后续稳定性修复新增的 V32 迁移见下节。内部 RPC 认证、TLS、连接池大小、租约、权限校验与任务 fencing 逻辑不因分包改变。根 `Application` 保留原类名，确保打包入口、组件扫描和现有 Spring Boot 集成测试发现路径连续；具体配置迁入 `bootstrap.ApplicationConfiguration`。

恢复命令脚本已同步 `org.streamagent.infrastructure.recovery.*` 的类名。包内辅助方法的单元测试跟随对应包迁移，其他集成测试保留根测试包以复用现有夹具。

## 稳定性与后台任务修复

- Worker 逐任务隔离续租、状态复核和取消异常；一次数据库错误不再跳过整批任务。停机在 finally 中关闭任务接收并清理执行器；不会中断正在 JDBC 中执行的线程。
- trace 查询、追踪初始化和模型执行共用异常边界。失败状态仍由原有权限、租约和执行 epoch 校验决定；失败状态暂时无法持久化时保留脱敏诊断，继续使用租约过期恢复，不自动重试供应商请求。
- gRPC 在创建 Runtime 前校验远程绑定、Gateway target 和 TLS 材料；启动过程中任何后续失败都回收已创建的通道、服务端和 Runtime。
- `TaskMetrics` 使用 V32 的 `agent_task_metrics_snapshot` 单行协调表。Worker / all 通过短事务竞争 30 秒采集租约，提交事务后执行聚合，再以租约 token 和过期时间校验发布；失效的旧采集者不能覆盖新快照。每条聚合 SQL 设置 3 秒查询超时，具体执行依赖 JDBC 驱动支持；聚合期间不持有协调行锁。采集失败保留上一份完整快照并退避，进程崩溃则等待租约过期接管。
- 各角色以 `agent.metrics.refresh-ms`（默认 5000，允许 100–60000）读取共享快照；只有 Worker / all 发起聚合。该设置也控制成功采集及失败退避间隔。一个实例先发布、其他实例下次读取，因此副本之间存在刷新延迟；没有可用 Worker 时不再刷新，现有快照过期告警继续生效。会话 / 管理 HTTP 查询仍按请求权限读取数据库，不使用全局快照代替授权查询。
- 过期 Run 恢复从 `poll()` 独立到定时任务，默认每秒一次、每批最多 32 个、250ms 工作预算，分别由 `agent.worker.recovery-ms`、`recovery-batch`、`recovery-budget-ms` 控制。会话锁使用 SKIP LOCKED，保持 session → run 锁顺序；预算限制继续接收恢复操作，不能强制终止已发出的 JDBC 调用。处理结果仍为 RECOVERY_REQUIRED，用户显式重试语义不变。
- 实际 `Models` 客户端与 `ModelBudget` 仅在 Worker / all 创建；Gateway 的 `/api/config` 从共享 `ModelSettings` 返回模式和 TTS 配置，无需构造供应商客户端。各角色的公开模式配置仍应一致，供应商凭据仅需注入 Worker，分布式 Compose 模板也已将 API Key 从共享环境移到 Worker。

V32 会在应用启动迁移时创建共享指标快照表，不改写现有业务记录。本次仅修改代码，没有在当前机器应用迁移或升级运行服务。

## 后续并发与恢复边界修复

续租改用独立定时器和有界执行器，默认并发 4，可通过 `agent.worker.renew-concurrency` 调整为 1–32。队列最多为 max-active，每个 Run 最多一个排队或执行中的续租操作，按上次成功续租时间优先提交。停止时清除尚未开始的续租操作，不中断正在执行的 JDBC。此机制减少慢任务及共享调度池的相互阻塞，不能保证数据库故障时仍成功续租；原连接池、执行租约和 fencing 校验保持不变。

恢复扫描使用每实例的 lease_until / run_id 游标。跳过被锁会话时也推进游标，扫描到尾部后回到起点，避免固定首批阻塞后面的过期任务。游标只负责扫描进度，恢复更新仍检查实际状态与数据库时间。

指标 JSON 解析失败时保留本地上一份有效快照，Worker 仍可争抢租约并生成新快照；未知新增字段允许读取。数据库读取错误和协调行缺失仍明确失败，不当作可忽略的缓存格式错误。

模型用量通过不可变的 input / output 对一次发布。完成任务前 `ModelBudget.Scope.finish()` 冻结 Ticket 并保存未持久化的版本；数据库写入成功后才记录该版本，失败可重试。关闭时不重复写入已保存的版本，冻结后的迟到回调不再改变结算。写入要求独立提交，避免外层事务回滚后误将内存版本视为已落库。异常退出仍在关闭阶段冻结并尝试保存最后收到的完整用量。

## 停机、恢复进度与用量补偿

Worker 领取任务使用单轮准入标记，生命周期锁只保护短暂的状态切换和任务提交，不包围数据库调用。停止从进入 close 时开始计算排空期限，先关闭准入，再在期限内等待活动任务和正在进行的领取。超过期限不等待或中断慢 SQL；迟到的已提交 claim 不启动模型，保留其原租约，交给现有 RECOVERY_REQUIRED 流程恢复。不会自动重做供应商请求。

恢复扫描将候选查询与处理预算分开：候选查询遵循现有连接 / SQL 超时；拿到候选后才开始默认 250ms 的处理预算，非空批次至少尝试一个候选，随后受预算和批次数量限制。这保证慢查询不会让处理循环始终为零，但不是整个方法的硬性 250ms 截止。

用量关闭时即使落库失败，仍分别记录供应商是否返回 usage、actual token 指标及 `agent.model.usage.persistence{outcome="write_error"}`。未保存的冻结用量交给 Worker 角色的 ModelUsageRetries：单实例最多 1024 条（含正在重试的条目）、单线程独立调度、每轮最多 16 条，每条最多额外重试 3 次。重试只幂等更新原 call_id / run_id 的用量，不重新运行模型或工具。队满、重试耗尽、记录缺失、关闭时未完成均有独立 outcome 或脱敏日志，成功记录 recovered；供应商未返回数据仍单独记录 usage.missing。

补偿队列保存在内存中，进程崩溃或关闭可能丢失未保存用量，不提供跨重启的精确用量保证。原有持久化预留预算不因此退还或绕过。ModelUsageRetries 的生命周期阶段低于 Worker，正常关闭时先允许 Worker 完成结算和入队，再停止补偿调度；不通过中断 JDBC 强行清空队列。

## 静态约束与验证

执行 `python3 scripts/check-backend-packages.py` 检查目录与 package 一致、旧包引用、根包边界、角色间直接引用，业务 HTTP Controller 的位置和角色声明，以及 Worker 托管组件的角色声明。CI 已增加同一检查。它是源码静态约束，不替代 Java 编译、依赖分析或运行时角色验收。

包重构阶段仅执行源码约束、编译与脚本语法检查；后续应用 API 与 SSE 已按授权执行隔离回归，结果见[接入文档](application-api.md)。分角色部署和容量验收仍需按对应部署文档验证。

应用 SSE 由 `gateway.api.ApiEventStreams` 管理订阅生命周期，所有 JDBC 通过有界 `DatabaseTasks` 执行。`domain.access.ApiTaskEvents` 只投影白名单事件：公共日志与原生输出处于同一事务，执行状态仍由原 Run 引擎维护。观察连接不调用原生 attach，不改变连接 epoch；取消观察不会取消任务。公共日志、连接租约和最终结果均由数据库保存，预览不会替代最终结果校验。

V42 增加 `agent_api_event_consumer` 保存任务内消费组及累计业务 ACK。`ApiTaskEvents` 在任务行锁内协调注册、取页水位、确认与清理；清理最多推进到所有消费组的最小 ACK，避免重连和清理竞态。`delivered_seq` 仅表示已取出供发送的水位，不证明网络送达；`last_ack_seq` 才是业务后端明确确认的处理位置。Gateway 的 v1/v2 Controller 提供查询与 ACK，严格正文解析由 `ApiEventAcknowledgement` 共用。Redis 通知和短期 SSE 租约均不保存消费进度。

有界工作流由 `gateway.api.WorkflowApiController` 提供独立 HTTP 契约，`domain.access.ApiWorkflows` 负责固定图、能力快照、父状态、子任务派发关系与取消回执。子任务仍通过现有应用任务和 `DurableStore` 执行，父等待不占模型执行槽；HTTP 查询不驱动调度。图限制、结果绑定及原子派发属于领域层，角色调度和提交后提示只负责及时扫描，不能绕过当前授权、数据库事务或子任务预算。接口及配置见[工作流指南](workflows.md)。

统一执行由 `gateway.api.ExecutionApiController` 承载 v3，`ExecutionAdminController` 承载独立管理发布 / 授权；HTTP 层只做安全入口、严格有界 JSON 和协议转换。`domain.access.ExecutionDefinitions` 冻结三模式定义与全部基础能力，维护独立 CAS 授权并取当前授权交集；`ExecutionTasks` 统一受理、幂等、结果及取消，静态模式委托 `ApiWorkflows`，动态由 `DynamicWorkflowEngine` 与 `DynamicProtocol` 推进受限规划器 / 成员决策。TASK 节点通过现有子任务与 Run 执行；HUMAN_INPUT 节点由 `ExecutionInteractions` 保存请求、回答与独立命令回执，不创建 Run。协调器保存总期限、活动期限和等待起点，回答与节点恢复遵循同一父事务；`ExecutionEventJournal` 与父/节点状态同事务追加白名单进度，`ExecutionTaskEvents` 提供 v3 父级读取、ACK 与保留清理。`TaskEventSource` 统一父/叶子读取接口，`ApiEventStreams` 和 `ApplicationTaskWebSockets` 分别适配 SSE / WebSocket，`ApiStreamLeases` 统一各版本、传输的订阅额度；TASK 节点详情继续沿用 v1/v2，人工输入使用 v3 交互详情和回答端点。详见[统一执行指南](executions.md)。

`ExecutionGovernanceController` 提供管理员草稿与活动绑定 API，统一使用管理身份、Origin / CSRF 和 `ApiProblems` 错误映射。`ExecutionDefinitionDrafts` 管理草稿 CAS、无写入预检、差异及原子发布，复用 `ExecutionDefinitions.prepare` 的冻结校验；`ExecutionBindings` 在应用事务中维护版本选择与历史。`ExecutionTasks` 先检查幂等，再解析新请求的绑定，之后继续使用原不可变定义与执行路径。详见[定义治理](execution-governance.md)。
