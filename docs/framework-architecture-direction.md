# 面向多业务的通用 Agent 框架：架构分析与演进方向

分析基线：2026-10-24，代码提交`bb737fd`。本文为源码分析和设计建议，新增接口、运行模式及验收场景均未实现，不作为现有API契约。

## 定位与验收标准

目标建议定位为“具备可靠运行时的业务 Agent 开发框架”。接入方提供业务能力、上下文和权限映射，框架统一负责执行治理、流式交付、取消、预算、审计及恢复。现有聊天/语音应用可以成为参考实现。

“通用”应通过不同业务的接入成本证明：新增一个业务主要增加适配模块及Agent配置，不修改Gateway、SessionRuntime或RunWorker核心；同一部署可运行隔离的业务Agent；离开现有页面也有明确调用与结果契约。暂不将目标扩展为任意任务调度器、工作流引擎或完全可替换的数据库平台。

## 当前实际能力

- 单Maven工程、单JAR，以all/gateway/runtime/worker运行，角色可独立扩容。包边界已有静态检查，尚不是独立SDK或插件发行体系。
- Gateway提供会话控制API、WebSocket、身份及管理入口，Runtime负责顺序、epoch、续租、ACK和重放，Worker经MySQL领取持久任务。保留Gateway会话API，符合现有选择，无须为了通用化再次迁移。
- MySQL保存权威状态和事务边界；Redis是可重建输出投影/通知，不是业务事实来源。可靠性、取消、fencing、输出重放、预算和工具账本适合作为框架内核保留。
- 已有多Agent配置、Models、Retriever、ToolRegistry及MCP等替换或注册入口。多Agent主要差异仍是prompt、工具白名单和预算，不是独立模型路由或业务执行策略。
- 当前执行主线仍为输入/ASR→上下文→模型与工具循环→文字/可选TTS输出，协议围绕会话和text/audio命令。

依据：[角色与包边界](backend-packages.md)、[现有架构](architecture.md)、[工具与MCP](tools-mcp-sandbox.md)。

## 影响业务适配的主要边界

| 范围 | 源码事实 | 面向多业务的缺口 |
|---|---|---|
| 业务入口 | SessionController接收client_stream_id和agent_id，命令协议围绕文字/音频 | 订单、工单、客户等业务对象关联、服务端调用和结构化结果尚无统一接入契约 |
| Agent定义 | AgentConfiguration有版本、prompt、工具和预算 | 缺少模型绑定、上下文来源组合、输入/结果schema与执行策略绑定 |
| 模型 | ModelConfiguration全局装配一个Models，fake/compatible二选一 | 多Agent/租户无法独立选择Provider；chat、ASR、TTS接口绑定在一起，缺少能力声明 |
| 上下文 | ContextService固定组织身份、历史、RAG、Memory，并含Stream Agent身份文案 | 新业务上下文往往要改核心；session/user/tenant之外的业务作用域尚未定义 |
| 工具 | ToolRegistry可register，支持schema、读写标志、鉴权与台账 | 默认工具直接在注册表构造器装配；业务工具包、连接器配置、版本与按Agent选择的接入惯例尚不完整 |
| 执行与协议 | RunWorker固定主链路；proto/WS命令种类固定 | 结构化返回、长任务等待、人工批准和服务端触发需要显式扩展边界；不是增加一个prompt就能覆盖 |
| 权限 | 有租户、组织、scope、Agent及工具权限，鉴权链直接依赖现有表 | 业务对象级授权、业务凭据委派和接入已有IAM的映射需单独约定 |
| 存储 | DurableStore聚合会话、任务、输出；domain仍直接依赖JDBC | 内核与适配模块若共用内部实现类型，发布插件/SDK时会暴露事务和数据库细节 |

关键源码：`gateway/http/SessionController.java`、`domain/admin/AgentConfiguration.java`、`worker/model/ModelConfiguration.java`、`domain/model/Models.java`、`domain/context/ContextService.java`、`worker/tools/ToolRegistry.java`、`worker/execution/RunWorker.java`、`main/proto/session.proto`。

## 建议保留的结构

```mermaid
flowchart TB
    B[业务接入模块：知识问答、工单、订单助手]
    A[Agent定义：模型绑定、工具集合、上下文、输入输出及预算]
    X[扩展接口：模型Provider、工具提供者、上下文来源、身份映射]
    K[可靠执行内核：Run、租约、取消、fencing、事件、预算与审计]
    G[Gateway会话API与协议接入]
    R[Runtime连接、顺序与重放]
    W[Worker执行]
    D[(默认MySQL权威存储 / Redis输出投影)]
    B --> A
    B --> X
    A --> K
    X --> K
    K --> G
    K --> R
    K --> W
    G --> D
    R --> D
    W --> D
```

图描述建议的职责归属，不表示要新建一套Runtime替换现有角色，也不要求立刻拆Maven模块或微服务。

## 第一批应稳定的业务接入契约

1. **可信调用上下文**：沿用tenant/user/session/run关联，新增受约束的business reference和业务参数。身份、scope及允许Agent来自服务端验证，客户端metadata不能自行授予权限。框架权限与业务资源ACL取交集。
2. **工具/业务适配**：先沿用现有register与Invoker，按业务模块集中注册工具、输入/结果schema、超时和副作用属性；执行继续经过统一权限、预算、账本和fencing。只有多个实现证明需要后，再固定独立ToolProvider接口与版本契约。
3. **可组合上下文来源**：从现有ContextService中抽取小型ContextContributor契约，每个来源返回有边界的内容与来源信息；统一裁剪、优先级、期限和敏感数据处理。业务查询及资源ACL留在适配模块，不能仅由模型判断授权。
4. **模型绑定与能力**：部署管理Provider连接配置与凭据引用，Agent选择允许的model binding；先支持两个可独立选择的聊天模型绑定，再根据真实第二种协议拆分Chat/ASR/TTS能力。OpenAI兼容的多个endpoint不等于支持所有Provider。结构化输出、工具调用及媒体能力需显式声明，不兼容时明确拒绝。
5. **输入与结果**：现有text/audio命令继续兼容；业务通过受校验的schema表达结构化输入/结果。稳定外层保留命令ID、幂等键、版本和追踪，业务扩展使用注册类型及命名空间，避免把所有协议改为任意JSON。浏览器之外的任务提交/查询或订阅接口，按首个服务端接入场景实现。

运行配置需要可追踪：现有Agent策略在执行开始复制，Context审计已记录agent_revision。未来模型绑定、工具包版本和业务配置也应记录本次实际选用版本；新任务配置变更不应意外改变运行中任务。授权撤销仍应实时生效，不能被配置快照冻结。

## 可靠性边界不能因通用化而变弱

- 新业务工具仍不能承诺外部写exactly-once；应向业务传递幂等键，明确超时后的UNKNOWN、人工核对与重试语义。MCP只是传输协议，不自动提供业务授权、幂等或事务。
- 业务系统拥有自己的表与资源权限。不要把业务表塞进DurableStore，也不要让工具实现直接更新框架run/session表；必要的生命周期能力通过窄接口调用。
- 审批/人工接管确有需求时，需要持久WAITING状态、可鉴权的恢复命令、过期与版本校验；不能用一个等待中的线程或仅修改prompt模拟。当前未实现这一通用契约。
- 对外事件可复用已有Outbox机制建立经授权的业务订阅适配，不能将Kafka可选投递误当作现成的任意Webhook平台。
- 会话内历史隔离、跨用户/业务对象隔离、错误参数拒绝、撤权、取消及写入UNKNOWN均应成为业务插件的契约测试。

## 建议执行顺序与停止条件

**第一阶段：两个纵向参考业务。** 一个只读知识问答，一个包含外部业务查询及受控写入的工单/订单助手。第二个用确定性mock业务API验证接口、资源ACL和幂等，明确标注并非真实生产业务验收。两者共用同一内核，仅业务配置/适配模块不同；能在测试中证明新增第二业务不用修改核心才算达到目标。

**第二阶段：按证据抽取扩展接口。** 将已重复出现的工具注册、上下文贡献和模型绑定变成稳定API；补Agent输入/结果schema、可信业务上下文和清晰的接入指南。接口需要有限、可验证；暂不引入动态插件加载、复杂DSL或任意DAG。

**第三阶段：补不同交互形态。** 针对真实需要增加服务端触发任务、结构化输出；人工审批、后台长任务或媒体输入按业务需求分别验收。保持现有聊天/语音为默认执行策略，只有第二种执行策略真正需要时才引入执行策略接口。

**贯穿以上阶段：治理与容量。** 分别统计在线连接、活动Run、模型/工具并发、等待队列与数据库访问；业务插件声明资源期限和并发预算。继续排查Worker/JDBC瓶颈，不用“10万在线”承诺通用业务吞吐。当前仅10万连接600秒通过，活动阶段失败，[结论](capacity.md)保持不变。

## 当前不优先做

- 为通用而把每个服务都抽象成接口，或一次拆出十余个模块。
- 在尚无业务验证前实现完整工作流引擎、多Agent编排及可视化流程平台。
- 把数据库事务/fencing搬到Redis，或仅通过Gateway去数据库化解决业务可扩展性。
- 继续只堆连接数，或将所有Provider、所有存储适配列为首批实现目标。

优先验收“接入第二个不同业务是否只改适配模块”，再用明确的兼容性与资源预算维护框架能力。

## 第一阶段落地记录

已增加默认关闭的FAQ与工单外部API参考适配器、可运行的本地模拟业务服务和两份Agent配置，见[业务接入指南](business-integration.md)。复用现有ToolRegistry注册口，未修改Gateway/Runtime/Worker核心、数据库迁移或会话协议。当前已证明这两个业务可在同一内核运行，工具/主体/资源授权、schema、幂等与不确定写入、取消和撤销会话有契约测试；32项相关Java测试通过，未跳过。业务API与规划模型为fixture，尚未完成真实业务联调；上下文贡献、模型绑定、结构化协议和人工审批仍为后续阶段。

第一阶段后的进一步分析见[从工具接入到业务闭环](framework-business-contract.md)：重点补充执行完成与业务成功、Run之外的操作级幂等、可信业务引用、Agent能力绑定和服务端调用边界。该文为后续设计，尚未实现新增契约。

业务闭环的下一小步已在工单参考适配中实现：可信业务服务预登记不可变操作、SQLite保存操作与回执、跨Run/重启核对和去重，已应用操作不重复发送写请求。35项相关Java回归通过，无跳过。通用框架业务结果API、能力绑定和审批仍待实现，细节见[业务接入指南](business-integration.md)。

参考场景进一步覆盖资源分配、通知入队与配额扣减，并增加输入/传输异常、并发冲突、重启恢复和业务拒绝验证。分类、测试入口、实际结果及未测范围统一维护于[业务验证分类记录](business-scenario-validation.md)，不以本地模拟替代生产验收。
