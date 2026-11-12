# Stream Agent

**面向多业务应用的 Agent 能力中台。**

提供标准接入、统一执行、可靠流式交付及多租户治理，支持单 Agent、工作流和多 Agent 协作。Food、面试应用、PR / Issue 审阅等业务通过独立后端接入，共用模型、工具和知识库；持久工作项支持后续输入、人工回答与受控续办。

[快速启动](#快速启动) · [业务流程](#业务如何接入) · [能力总览](docs/platform-capabilities.md) · [建设重点](docs/conversation-platform-work-packages.md) · [接入协议](docs/application-api.md) · [PR 审阅示例](examples/repo-triage/README.md)

![Stream Agent 浏览器工作空间](docs/images/frontend-workspace.png)

## 业务如何接入

业务提交目标和资料，中台负责执行并持续返回进度；业务拿到校验后的结果，再按自己的规则落库或执行外部动作。

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/diagrams/architecture-dark.svg" />
  <img src="docs/diagrams/architecture-light.svg" alt="Stream Agent 业务接入与中台架构" width="100%" />
</picture>

| 场景 | Agent 做什么 | 业务保留什么 |
|---|---|---|
| Food | 根据业务输入生成结构化内容，使用获授权的资料 | 家庭与用户、菜单数据、页面和业务校验 |
| Interview | 简历分析及面试辅助，持续展示生成过程 | 账号、个人空间、简历和面试记录 |
| PR / Issue | 分诊、单 Agent 整体审阅、证据分析、澄清与后续跟进 | GitHub 采集、触发、Review 发布和回执对账 |

业务场景由独立应用或适配器实现。中台不内置菜单、简历或 PR 领域实体；接入方通过自己的后端保管 API Key。

## 从发现 PR 到交付审阅

已提供独立的 [GitHub 业务适配器与审阅页面](examples/repo-triage/README.md)：采集 PR / Issue、冻结证据、由单 Agent 整体审阅、核验结论并发布 Review。大 PR 在同一任务内分页读取固定版本 diff 和关联源码，不默认拆分子任务。下图为审阅任务复用的通用执行链路。

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/diagrams/workflow-dark.svg" />
  <img src="docs/diagrams/workflow-light.svg" alt="任务执行、流式交付与技术恢复" width="100%" />
</picture>

明确通过可发布 `APPROVE`，确认阻断问题可发布 `REQUEST_CHANGES`，证据不足发布 `COMMENT`；技术错误进入恢复流程。自动发布须显式开启并具备仓库权限，GitHub 写凭证留在业务侧。详见[完整业务流程图](docs/repo-triage-business-flow.md)。

图由 Archify 生成。更多图、技术恢复状态及可下载交互版见[架构图集](docs/diagrams/README.md)；图的源码依据为 `8653fb8`，当前新增能力及配置边界见[中台总览](docs/platform-capabilities.md)。

## 核心能力

| 能力 | 能获得什么 |
|---|---|
| **Agent Provider 配置** | 每个 Agent 可选择专用 Provider＋模型，未配置时继承部署默认接入；发布版本冻结实际选择。[绑定与继承](docs/agent-model-selection.md) |
| **自动任务路由** | 显式目标、规则快速路径、影子评估与持久幂等派发，复用三种执行模式。[规则与接入](docs/task-routing.md) |
| **账号级历史同步** | 同账号跨设备、多 Channel 同步聊天；连接、确认和播放独立，选择会话即可发送，保留本机待确认消息。[接口与边界](docs/account-history.md) |
| **应用多轮与语音** | 独立对话能力、应用身份下的持久 Session、显式 ASR/TTS、SSE/双向 WS；[接入指南](docs/application-conversations.md)与[流式 ASR/业务回执/用户记忆/预约](docs/conversation-extensions.md)，默认关闭 |
| **三种执行方式** | 单 Agent 快速响应、固定工作流、受约束动态多 Agent；支持条件、静态子流程与持久人工输入 |
| **可靠执行与交付** | SQL 持久任务、租约与执行隔离、取消、恢复、SSE / WebSocket 重放及可选业务 ACK |
| **业务隔离与治理** | 应用 API Key、业务租户与用户配额、版本化能力发布、模型绑定及执行配置 |
| **工具与知识** | 受控工具循环、MCP、可选 Sandbox、按业务授权的 RAG、Memory 与不可变资料引用 |
| **持续跟进** | WorkItem、后续输入、尝试记录、人工待办、预约与技术恢复 |
| **可观测与管理** | 管理后台试运行、执行进度、分阶段时延与 TTFT、实际用量、Langfuse 调用链 |

上述能力按配置启用。v2/v3、动态协作和 Sandbox 默认关闭；模型正文观测默认关闭，需提供脱敏器。通用事件自动派发、任意递归协作和可写源码工作区尚未实现。具体支持范围见[能力总览与架构图](docs/platform-capabilities.md)。

## 快速启动

### Docker 快速启动

安装 Docker 与 Compose v2，在仓库根目录运行：

```bash
docker compose up -d --build --wait
```

打开 **http://127.0.0.1:8080/**，即可体验文字流式对话。默认 `fake` 模型，无需模型密钥；Compose 会启动应用、MySQL、Redis 和 Kafka，首次构建需要下载依赖。

```bash
docker compose logs -f app
docker compose down
```

普通停止保留命名卷。管理后台和外部应用接入需单独配置，见 [Docker 部署指南](docs/docker-local.md)。

### 本地运行

需要 Java 21、Maven 3.9+；构建自动准备前端工具链，React 前端随 JAR 分发。

```bash
./scripts/dev.sh
```

同样访问 http://127.0.0.1:8080/。开发配置使用 `data/` 保存文件数据库，启动命令与测试说明见[开发指南](docs/development.md)。

### 接入 OpenAI 兼容服务

新环境可从 `.env.example` 复制为本机 `.env`，填写以下配置后重启；已有 `.env` 时直接编辑，保留原有设置。

```dotenv
AGENT_MODELS_MODE=compatible
AGENT_MODELS_BASE_URL=https://your-provider.example/v1
AGENT_MODELS_API_KEY=your-private-key
AGENT_MODELS_CHAT_MODEL=your-model
```

密钥只配置在服务端。支持 Chat Completions，以及受支持的 Responses / Anthropic / Gemini 协议适配；普通打包 JAR 不自动加载 `.env`。详细协议和配置见[模型接入说明](docs/application-api.md#模型绑定与执行配置)。

## 标准应用 API 接入

**登记应用 → 发布能力 → 颁发 API Key → 提交任务 → 订阅进度 → 获取结果。**

- 业务通过 HTTPS + JSON 调用能力 ID 和版本，可选用 [Java / TypeScript SDK](sdk/README.md)。
- SSE / WebSocket 返回授权范围内的持久事件；重连按游标恢复，需要业务消费保证时启用 ACK。
- 模型密钥、工具权限与能力定义由中台管理；业务身份、数据归属和最终业务动作由接入方维护。

从[应用接入指南](docs/application-api.md)开始；工具任务见 [v2](docs/agent-tasks.md)，三种执行模式见 [v3](docs/executions.md)，持续工作见 [WorkItem](docs/work-items.md)。这些示例需要登记、授权和功能开关，默认聊天启动不会自动接通业务应用。

## 架构与文档

一个 Java 21 / Spring Boot 工程、同一 JAR，可运行 `all` 或拆为 Gateway、Runtime、Worker 角色。SQL 保存权威状态，Redis 提供可重建投影和唤醒提示，Kafka 用于可选 Outbox 投递。`AGENT_OUTBOX_ENABLED` 默认跟随 Kafka 开关；关闭时不新增 Outbox，也不让历史待发记录阻塞输出保留期。历史未发记录的显式丢弃开关及重新启用边界见[Outbox 与 Kafka](docs/reliability.md#6-outbox-与-kafka)。

| 想了解什么 | 从这里开始 |
|---|---|
| 整体能力、架构图与实现边界 | [中台总览](docs/platform-capabilities.md) · [架构详解](docs/architecture.md) |
| 业务接入与协议 | [应用 API](docs/application-api.md) · [SDK](sdk/README.md) · [OpenAPI](docs/api/openapi.json) |
| Agent、工作流、多 Agent 与扩展 | [执行模式](docs/executions.md) · [定义治理](docs/execution-governance.md) · [工具管理](docs/agent-tool-management.md) · [扩展点](docs/framework-architecture-direction.md) |
| 知识、资料与源码证据 | [应用 RAG](docs/application-rag.md) · [上下文资源](docs/context-resources.md) · [版本化资源](docs/versioned-resources.md) |
| 安全、并发与故障恢复 | [身份与租户](docs/security-tenancy.md) · [高并发](docs/high-concurrency.md) · [恢复边界](docs/task-recovery.md) |
| 后台、观测与部署 | [管理后台](docs/admin-console.md) · [Langfuse](docs/langfuse.md) · [指标](docs/observability.md) · [分布式部署](docs/distributed-deployment.md) |
| 验证证据与未来方向 | [验收记录](docs/validation.md) · [容量验证](docs/capacity.md) · [演进计划](docs/continuous-agent-roadmap.md) |

已验证单机 **10 万长连接保持 10 分钟**，不代表同规模业务吞吐或模型并发已验收；完整业务处理、跨节点恢复和生产稳定性仍需按目标环境验证。

首页精简前的配置细节与历史记录保留在[详细说明快照](docs/readme-reference-2026-11-04.md)，依赖归属见[第三方声明](THIRD_PARTY_NOTICES.md)。
