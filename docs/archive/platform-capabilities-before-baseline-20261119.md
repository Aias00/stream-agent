> 历史资料：归档于2026-11-19，不代表当前实现或部署。当前说明见上级同名文档。

# Agent 中台能力总览与架构图

更新日期：2026-11-04。本文描述已提交源码的能力和边界；“支持”不等于默认开启或已完成生产容量验收。配置及协议以各专项文档为准。工作区未提交的成本核算、客户端交付观测等改动不计入本文已实现能力。V70 增加独立[应用持久会话与语音策略](application-conversations.md)，默认关闭；现有 v1/v2 Task 契约保持不变。

## 系统定位与职责

Stream Agent 是面向多业务应用的 Agent 能力中台，提供标准接入、统一执行、可靠流式交付及多租户治理，支持单 Agent、工作流和多 Agent 协作。Food、Interview、PR/Issue 审阅是接入方；业务对象、业务触发、业务验收及外部写入仍归业务工程。GitHub 的仓库、PR、Review 不进入中台通用领域模型。

```mermaid
flowchart TB
    subgraph Business[独立业务应用]
        Food[Food]
        Interview[Interview]
        Repo[PR / Issue 适配器]
    end
    subgraph Platform[Agent 中台：同一 JAR，可分角色部署]
        Gateway[Gateway：API Key / 身份 / 准入 / REST / SSE / WS]
        Governance[能力版本 / 定义治理 / 模型绑定 / 执行配置]
        Orchestrator[单 Agent / 固定工作流 / 动态多 Agent]
        Work[WorkItem：目标 / 输入 / 尝试 / 人工待办 / 恢复]
        Worker[Worker：SQL 领取 / 租约 / fencing / 取消]
        Context[上下文 / 应用 RAG / Memory / 资料引用]
        Models[模型协议适配 / 流式生成 / 用量]
        Tools[工具 / MCP / 受控 Sandbox]
        Runtime[Runtime：会话连接 / 顺序 / 重放]
    end
    SQL[(SQL 权威状态与持久事件)]
    Redis[(Redis：输出投影与唤醒提示)]
    OTEL[OpenTelemetry / Langfuse / Prometheus]
    Business --> Gateway
    Gateway --> Governance --> Orchestrator
    Gateway --> Work --> Orchestrator
    Orchestrator --> SQL
    SQL --> Worker
    Worker --> Context
    Worker --> Models
    Worker --> Tools
    Worker --> SQL
    SQL --> Runtime --> Gateway
    SQL --> Redis
    Redis -.可重建或丢失的提示.-> Worker
    Platform -.指标与链路.-> OTEL
```

SQL 是状态与事件权威；生产分角色部署使用共享数据库，H2 文件库适合单实例。Redis 不授予任务执行权；Kafka 是可选 Outbox 投递通道，不是所有任务的必经链路。应用 HTTP/SSE/WS 与原生会话协议的权限、事件和 ACK 不能混用。

## 已支持能力及入口

| 领域 | 当前能力 | 启用和边界 | 详细说明 |
|---|---|---|---|
| 应用接入 | API Key、能力授权、幂等提交、结构化结果 | Key 标识应用；业务租户与用户由受信后端声明，不等于用户登录凭证 | [应用 API](application-api.md)、[业务身份](application-business-tenants.md) |
| 应用持久会话 | 应用/用户归属、冻结对话能力、多轮 Session、整段 ASR、显式 TTS、SSE/双向 WS、Session Memory 授权外观 | 独立开关与授权；另有[实时识别/业务操作/用户记忆/预约](conversation-extensions.md)首版，真实供应商和设备、专用 SDK 音频状态机待补 | [应用会话](application-conversations.md) |
| 可靠交付 | 持久事件、单任务递增 seq、SSE/WS 续传、可选消费组业务 ACK | Last-Event-ID 不是业务处理成功证明；未启用消费组不强制 ACK | [接入协议](application-api.md)、[输出重放](output-replay.md) |
| 三种执行模式 | 单 Agent、版本化工作流、受约束动态多 Agent | v3 及动态协作分别有开关，默认关闭；不允许任意递归自治 | [执行模式](executions.md) |
| 工作流 | 输入绑定、确定性条件、发布期静态子流程、持久人工输入 | 非任意代码流程引擎；循环、运行时递归子流程尚未实现 | [执行模式与限制](executions.md) |
| 长期工作 | WorkItem、持久输入归属、尝试关联、报告、人工待办、预约、技术恢复 | WorkItem 不是自动无限运行的 Agent；后继执行仍需显式授权 | [工作项](work-items.md)、[恢复设计](opensuperagent-adoption.md) |
| 定义治理 | 草稿、差异、预检发布、版本冻结、活动绑定及回滚 | 新任务选择版本；不改写已受理任务快照 | [定义治理](execution-governance.md) |
| 执行扩展 | 类型化生命周期扩展、声明式处理器、ExecutionContext | 可信部署代码与白名单；不热加载业务提交的 Java/脚本 | [架构演进](framework-architecture-direction.md) |
| 模型接入 | Chat Completions 及受支持的其他协议转换、流式调用、模型路由与执行配置 | 供应商协议能力有差异；不承诺隐藏推理或所有消息跨协议无损转换 | [模型绑定](application-api.md#模型绑定与执行配置) |
| 工具执行 | 有界工具循环、独立超时及受约束重试、MCP、Sandbox | 副作用未知不得盲目重做；Sandbox 需显式配置与容器环境 | [执行约束](framework-execution-constraints.md)、[工具与沙箱](tools-mcp-sandbox.md) |
| 上下文与 RAG | 应用知识库、不可变检索策略版本、BM25、身份过滤、Memory、裁剪与来源审计 | 不是通用向量数据库；应用 RAG、任务材料与原生知识授权分别校验 | [应用 RAG](application-rag.md)、[上下文资源](context-resources.md) |
| 版本化资源与源码证据 | 共享只读 Git 对象缓存、不可变版本快照、任务独立引用及有界浏览工具 | 仓库选择与 PR 版本属于业务；不自动 clone/fetch，不提供可写 checkout、构建工作区或 Sandbox 挂载 | [版本化资源](versioned-resources.md)、[业务源码证据流程](repo-triage-business-flow.md) |
| 并发与恢复 | 活动任务上限、分层配额、事务后唤醒、空位补位、扫描兜底、租约与 epoch fencing | 连接容量不等于模型吞吐；外部副作用不承诺 exactly-once | [高并发](high-concurrency.md)、[并发隔离](concurrency-isolation.md) |
| 管理与身份 | 管理后台、试运行、内置账号、JWT/JWKS、OIDC、组织角色与审计 | 功能按部署配置开启；没有默认管理密码 | [后台](admin-console.md)、[身份与租户](security-tenancy.md) |
| 可观测 | 分阶段时延、模型响应边界与 TTFT、工具/任务链路、实际用量、Langfuse | 未知 usage 不算零；完整定价、重试成本与客户端交付统计不能视为已完成闭环 | [指标](observability.md)、[Langfuse](langfuse.md) |
| SDK 与部署 | Java/TS 服务端 SDK、Compose、Gateway API 与分角色部署模板 | 模板存在不代表目标环境已验收；生产数据库及工具环境需要单独回归 | [SDK](../sdk/README.md)、[部署](distributed-deployment.md) |

## 一次任务的执行与交付

```mermaid
sequenceDiagram
    participant B as 业务后端
    participant G as Gateway
    participant D as SQL
    participant W as Worker
    participant M as 模型与工具
    participant L as Langfuse / 指标
    B->>G: API Key、业务身份、能力版本、输入、幂等键
    G->>G: 授权、配额、发布契约与输入校验
    G->>D: 事务提交 Task / Run / 持久事件
    G-->>B: 任务 ID
    G-->>W: 提交后唤醒提示
    W->>D: SQL 原子领取、租约及 execution epoch
    W->>W: 构建上下文、RAG、执行策略
    loop 受限推理与工具循环
        W->>M: 模型流式请求或受控工具调用
        M-->>W: 文本片段、工具结果、实际 usage
        W->>D: fencing 校验后持久化输出事件
        W-->>L: 阶段、调用、错误、用量与证据引用
    end
    W->>D: 结果校验、终态和最终事件
    B->>G: SSE / WS 订阅或重连
    G->>D: 读取授权范围内持久事件
    G-->>B: 按 seq 推送增量及终态
    opt 启用持久消费组
        B->>B: 完成业务处理事务
        B->>G: 累计业务 ACK
        G->>D: 推进 last_ack_seq
    end
```

持久化、网络可写、客户端收到、业务处理完成是四种不同边界。服务端 TTFT 也不等于浏览器实际显示首字的耗时。下游背压不应成为无界内存队列；断线后依靠授权重放恢复。取消、撤权、期限与任务尝试的执行权需要贯穿模型和工具调用。

## 长期工作、技术恢复与业务分工

```mermaid
flowchart TD
    Input[业务事件或后续输入] --> Adapter[业务侧鉴权、去重、关联与任务描述]
    Adapter --> Work[中台 WorkItem / 持久输入]
    Work --> Attempt[授权后创建 Task / Run 尝试]
    Attempt --> Result{结果类型}
    Result -->|正常完成| Business[业务侧验收候选结果]
    Result -->|需要真实业务信息| Human[持久人工待办与授权回答]
    Human --> Work
    Result -->|可重试技术失败| Recovery[持久恢复状态与后继输入]
    Recovery --> Backoff[业务或运维决定退避与续办]
    Backoff --> Attempt
    Result -->|副作用未知| Reconcile[查询外部事实并对账]
    Reconcile --> Backoff
    Business --> Action[业务侧动作授权、幂等投递及可信回执]
```

技术错误不能伪装成业务否决，也不能伪装成需要用户补充信息。Schema 校验通过不等于业务结论正确。GitHub 定时扫描、Webhook 配置、分片审阅、Review 发布和合并检查属于适配器；它们不是中台通用定时任务服务。当前本机业务主扫描配置为一小时；源码默认值与历史审查快照不代表该运行配置，具体命令及调度项见[业务示例](../examples/repo-triage/README.md)。

## Langfuse 的展示与正文边界

- 新运行记录支持显式任务名称；业务适配器通过 `business_reference.trace_name` 提供，中台无名称时使用能力与版本。Langfuse v4 events_only 的运行 Observation 使用该名称，固定阶段由 `agent.operation.name=agent.run` 识别；指标维度仍固定。
- 任务级 Input/Output 为 `reference_only`：任务引用、能力版本、步骤及持久终态/结果校验，不是模型原文。
- 模型 generation 已接入正文脱敏扩展，默认 `AGENT_AI_CONTENT_MODE=off`。开启 `redacted` 必须提供 `AiContentSanitizer` Bean；当前没有内置生产脱敏器，仅改环境变量会导致启动失败。
- 脱敏后默认导出 2,000、最多 16,000 个 UTF-16 字符；模型回答原文累计超过 16,000 时整段省略。因此尚不支持任意长度完整正文观测。隐藏推理与音频二进制不上传。
- 成功且无工作量的后台恢复扫描会被 Collector 过滤；异常、实际恢复及带任务关联的记录保留。历史噪声不自动删除，历史任务名称和正文不自动补写。

## 仍需增强和验收的内容

按优先级、实现差距和建议验收整理的完整分析见[中台定位与能力缺口](platform-gap-analysis.md)。当前交付主线按[六工作包](conversation-platform-work-packages.md)推进应用持久会话与显式语音配置，再做流式 ASR 和受控业务连接；WP1–WP6 均已有源码首版，供应商/设备接入和目标环境验证仍需分别验收。WorkItem 到 v2/v3 的覆盖保留为独立增强，不是首期前置。

| 事项 | 当前结论 |
|---|---|
| 正文观测 | 补生产脱敏规则、长正文受控存储、访问权限与保留期；目前只具备可配置扩展机制 |
| 成本与交付 | 进一步汇总全部尝试的已知成本、明确价格与缺失率，并补客户端接收/显示与成功任务成本口径；工作区草稿不等于发布能力 |
| 通用持续触发 | 通用 Source/Subscription 自动派发仍为规划；不能把 GitHub 业务调度器视为已实现平台调度服务 |
| 动作与审批 | 完善统一产物、版本绑定审批、动作授权和外部副作用对账；人工输入不是完整审批体系 |
| 协作表达力 | handoff、循环、运行时递归子流程和模型会话检查点恢复仍未实现 |
| 生产验证 | 多机故障、真实模型并发、目标数据库与 Sandbox、备份恢复及保留期需各自验收；长连接测试不替代业务吞吐验收 |

## 文档和图的阅读顺序

1. 本文：当前能力、三张总体图及明确边界。
2. [README](../README.md)：配置入口、启动方式和专项文档目录。
3. [架构详解](architecture.md)：角色和内部协议；其中后续设计章节不等于已实现。
4. [中台实施计划](agent-platform-plan.md)、[持续工作路线](continuous-agent-roadmap.md)：目标架构与分阶段规划。
5. [PR/Issue 业务流程图](repo-triage-business-flow.md)：业务与中台分工的完整示例。
6. [Langfuse](langfuse.md)、[观测指标](observability.md)、[验收记录](validation.md)：具体字段、口径与有日期的验证证据。

仓库内 Mermaid 是可版本化的说明图。`.archify/` 下独立 HTML 是按代码快照生成的展示产物，不会随源码自动刷新，不能作为当前部署状态来源。历史验收和审查记录保留当时结论，不覆盖成今天的状态。
