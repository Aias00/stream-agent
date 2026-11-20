# Stream Agent backend SDKs

本目录提供独立于中台部署包的服务端接入库。提供应用 API v1/v2 客户端原语，
供 Java、TypeScript 和 Python 业务后端使用。浏览器不应持有应用 API Key。

| 目录 | 制品 | 运行环境 |
| --- | --- | --- |
| [java/](java/README.md) | `org.streamagent:stream-agent-java-sdk:0.1.0` | Java 21+，不依赖 Spring、JPA 或指定 JSON 库 |
| [typescript/](typescript/README.md) | `@stream-agent/client@0.1.0` | Node.js 22+，ESM，发行包包含 JavaScript 与类型声明 |
| [python/](python/README.md) | `stream-agent-admission`（兼容既有包名） | Python 3.9+，标准库 HTTP/SSE 与容量/背压工具 |
| [conformance/](conformance/README.md) | 三种语言共用的 v2 平台用例；保留 Java/TS v1 用例 | 不访问真实模型或业务数据 |

三套库各自构建、测试和打包，不加入中台运行时依赖。首版采用本地固定制品接入，
不自动发布到公共 Maven/npm 仓库。业务工程保存制品及其校验信息，默认构建不得
依赖开发机的相邻 checkout、绝对路径、符号链接或 `mavenLocal()`。

## SDK 与业务边界

SDK 提供协议模型、任务与结果绑定校验、安全 HTTP 构造、有界 SSE 读取和恢复判定。
`OperationStore` 是业务持久存储适配接口；具体数据库、事务、执行租约、资源权限和
领域结果校验仍由接入工程管理。SDK 不创建业务表、不接管业务事务，也不存储凭据。

Interview 使用 Java SDK 的协议、HTTP/SSE 和操作存储接口，保留现有 JPA journal、
事件事务与重连调度；Food 使用 TypeScript SDK 的 `ensureTask` / `observe`，通过
Prisma 适配器提交领取回执、预览、游标和菜谱。两者保留原数据库记录，无须迁移或重新提交历史任务。
Java 首版提供可组合的传输与恢复原语，重试和 410 协调由宿主调度；TypeScript 的
`DurableOperations` 包含这些观察流程。两端共享协议契约，不要求应用编排 API 完全一致。

接入层须在首次请求前持久保存业务意图与幂等键，并冻结 origin、应用业务身份、
能力 ID/版本、结果 Schema 摘要及请求指纹。已有记录采用原冻结版本；不能用当前
默认配置改写未知提交或历史任务。API Key 属于运行凭据，同应用合法轮换不改变
业务意图和任务身份。

恢复遵守以下规则：

1. 尚无 task ID：只使用原幂等键与原请求重试创建，不重新分配业务意图。
2. 已有 task ID：查询或订阅原任务，不再次创建。
3. 成功终态：核对 task ID、能力版本、`VALIDATED` 和预期 Schema 摘要后，
   由业务校验并持久保存结果。
4. 失败、取消、过期终态：保留事实，不自动换 key 或版本重做。
5. 接收到 SSE 不等于持久消费。只有业务事务提交成功后，才能保存恢复游标并
   对外发布相应持久进度；业务 ACK 如需启用，由业务在处理完成后显式调用。
6. 事件历史过期时查询原任务及正式结果，不把缺失的预览重造为模型执行。

停止 SDK 观察、取消 HTTP 或关闭页面均不隐式取消已受理的服务端任务。
显式取消任务是独立业务命令。未知协议状态、绑定冲突和不支持的版本必须报错，
不能猜测成功或自动切换到其他 API 版本。

## 验证要求

两种语言的协议测试使用同一份 `conformance/v1.json`。各自的网络测试另外覆盖
响应大小、SSE 分片/UTF-8、截断、超时、取消和重定向；业务接入回归验证原有
owner、冻结版本、数据库事务、游标提交和领域校验继续生效。

公开协议的来源是 [v1 接入指南](../docs/application-api.md)和
[OpenAPI](../docs/api/openapi.json)。平台 HTTP 原语覆盖范围见 [Phase4 SDK 协议](platform.md)。这不表示覆盖
WebSocket、Webhook、自动业务 ACK 或任意数据库的完整持久存储实现。

## 应用持久会话（独立可选协议）

新增会话 HTTP/SSE 入口，保留原 Task 零历史协议和路径允许列表。TypeScript 提供 create/get/submit/cancel/close 及 openConversationEvents，Java AgentHttp 提供 conversationRequest/conversationEvents；均要求明确业务租户和用户。首版没有专用双向音频状态机，WS 命令及媒体格式见[应用会话指南](../docs/application-conversations.md)。不要用 Task 的结果/事件验证器解释 Conversation 数据。

会话增强接口（流式输入记录、业务操作、用户 Memory、预约/投递 ACK）由 `conversationRequest` 提供受限路径传输；不扩大旧 Task 请求入口。详见仓库 `docs/conversation-extensions.md`。音频 WebSocket 状态机与供应商桥接需要接入方实现。

## 公共执行准入与背压

中台 `/api/v1/capacity` 提供应用级只读容量快照，Task、Workflow、v3 和 WorkItem 派发复用公共 `ExecutionAdmission` 队列判断。Java `AgentHttp.capacity`／`ExecutionCapacity.parse`、TypeScript `client.capacity` 可读取并校验；它不是预留接口，Worker、租户、模型路由仍有独立资源约束。

Java `CapacityFeedback` 与 TypeScript HTTP 错误提供脱敏的原因、是否可重试及等待建议；存储等不可立即恢复的 429 不应触发盲目自动重试。TypeScript 仍受原最大尝试数和总超时限制，长等待交还宿主调度，并保留原幂等请求。

[Python admission helpers](python/README.md) 将通用高低水位、重试份额和容量冷却实现为宿主持久状态接口上的 `PressureGate`，PR 适配器只是 SQLite／事件计数适配器，不再维护这套算法的独立副本。该包不承担业务收件箱、GitHub 游标或结果验收，也不替代中台权威准入。


应用自动路由提供独立的 Java／TypeScript 传输入口，复用原有凭证、业务身份和有界 HTTP 行为。规则命中后返回标准 v3 Task ID；澄清结果不创建 Task。见 [规则路由协议](../docs/task-routing.md)。

Phase4 新增五组公开客户端与三语言共享传输验收，完整路由、请求形状、幂等/恢复/SSE 语义及已验证范围见 [Platform HTTP clients](platform.md)。Context content 使用当前控制器的完整正文导出；WorkItem list 支持游标分页。
