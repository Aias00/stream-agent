# Langfuse 接入

## 实现范围

框架沿用 Micrometer / OpenTelemetry，经 OTLP HTTP 向 Collector 导出，再由可选 Collector 配置转发 Langfuse。应用不依赖 Langfuse SDK，也不持有 Langfuse API 密钥。未选择 Langfuse 的 Compose override 时，原观测栈仍仅导出到本地 Tempo。

| 观测 | Langfuse 类型与字段 |
|---|---|
| agent.run | agent；Run、Session、execution epoch、Agent ID / revision |
| agent.model.request | generation；每次实际聊天、ASR、TTS 请求各自一个 span |
| agent.model.turn | chain；工具决策/回答轮次，不重复计为 generation |
| agent.tool.call | tool；工具名、调用 ID、状态与耗时，默认不导出参数或结果正文 |
| agent.stage.rag | retriever；检索命中数，正文仍默认关闭 |

Generation 字段使用 langfuse.observation.type、langfuse.observation.model.name、langfuse.observation.model.parameters、langfuse.observation.usage_details 和 completion_start_time。session.id 用于 Session 关联；Run ID、epoch、Agent ID / revision 同时放入 generation 的 langfuse.observation.metadata.*，便于按执行尝试查看。不会自动上传真实用户身份或租户名称。

Chat 的实际 token 来自 Provider 返回的合法整数 prompt_tokens / completion_tokens；没有 usage 时不报告用量，不把预算预留或估算作为实际消耗。ASR / TTS 当前只记录模型、耗时、首个结果时间和相应参数，没有供应商音频计费适配。chat 首个文本或工具调用片段记录 completion_start_time；ASR 为转写返回时刻，TTS 为首段音频到达时刻，三者不能混作文本首 token 指标。

Langfuse 成本展示依赖其模型/价格配置和实际用量，框架不直接计算费用。使用自定义模型别名需要在 Langfuse 配置价格映射；缓存 token、推理 token、音频用量和自定义价格尚未完整适配。不把 Agent revision 映射成 Langfuse 托管 Prompt version，也未接入评分、评测集或 Prompt 管理 API。

目前 fake 模型没有实际 Provider 请求，仍有 Agent / chain / 阶段观测，不伪造 generation 的供应商用量。独立实例化 CompatibleModels 的原两参数构造器保留兼容，默认不启用本次观测；框架 Spring 配置使用带 ModelObservations 的构造器。自定义 Models 实现需要在自身调用边界接入相同观测契约。

## 配置与部署

应用端：

```dotenv
AGENT_TRACING_EXPORT_ENABLED=true
AGENT_TRACING_ENDPOINT=http://127.0.0.1:4318/v1/traces
AGENT_TRACING_SAMPLE_RATE=1.0
AGENT_MODELS_PROVIDER=openai-compatible
AGENT_AI_CONTENT_MODE=off
AGENT_AI_MAX_CONTENT_CHARACTERS=2000
```

应用在容器中时，Collector 地址应使用可达的内部服务名，例如 http://collector:4318/v1/traces，不能使用应用容器自己的 127.0.0.1。AGENT_MODELS_PROVIDER 只标记 Provider，不改变路由、模型选择或鉴权。

Collector 端准备 LANGFUSE_OTLP_ENDPOINT 和 LANGFUSE_AUTH：

- LANGFUSE_OTLP_ENDPOINT 是选定地域或自托管实例的 OTLP **基础地址**，以 /api/public/otel 结束；Collector 的 otlphttp exporter 自动追加 /v1/traces。
- LANGFUSE_AUTH 是 public key、冒号、secret key 拼接后整体的 Base64，值本身不含 Basic 前缀。将其放在受保护的环境或 secret 配置中，不写入仓库或日志。Base64 不是加密。
- override 还需要原 Compose 要求的 GRAFANA_ADMIN_PASSWORD。密钥已设置后运行下列命令，不要输出完整 docker compose config 正文，以免打印展开的密钥。

```sh
docker compose -f deploy/observability/compose.yml \
  -f deploy/observability/compose.langfuse.yml config --quiet

docker compose -f deploy/observability/compose.yml \
  -f deploy/observability/compose.langfuse.yml up -d
```

模板面向 Langfuse v4，携带 x-langfuse-ingestion-version: 4。使用其他版本应先核对其 OTLP 接口和 header 支持；本次没有验证旧版本。参考 [Langfuse 官方 OpenTelemetry 接入说明](https://langfuse.com/integrations/native/opentelemetry)。

Collector 同时导出 Tempo 和 Langfuse，队列和重试有上限；Langfuse 不可用不会改变 MySQL 的任务状态或恢复事实，但进程崩溃、队列满、重试耗尽和抽样都可能造成观测丢失。Trace 不是审计或计费的可靠存储。当前模板会转发收到的其他应用 Trace；如需只保留 AI spans，应按部署需求增加过滤和容量规划。

## 正文采集与脱敏

默认 off，不构建输入正文属性，也不累计输出正文。可选择 redacted，但必须提供一个应用级 AiContentSanitizer Bean；缺失时启动失败，禁止静默回退到原文采集。

```java
@Bean
AiContentSanitizer aiContentSanitizer() {
    // 示例仅展示拒绝上传正文；实际业务应接入自己的脱敏规则。
    return (direction, content) -> null;
}
```

配置 AGENT_AI_CONTENT_MODE=redacted 后，sanitizer 接收 input/output 和文本，返回可导出内容，返回 null 表示省略。聊天输入为消息列表 JSON，可能包含系统提示词、历史消息、工具参数和工具结果，业务实现必须覆盖这些内容。sanitizer 必须线程安全、快速、无外部副作用；异步 TTS 不一定运行在原 Worker 线程。

先对完整内容脱敏，再按 AGENT_AI_MAX_CONTENT_CHARACTERS 截断（默认 2000，范围 256–16000）。不先截断原文再脱敏，以免切断敏感字段导致漏检。聊天输出原文最多累计 16000 个 UTF-16 字符，超过则整段省略；sanitizer 抛异常时也省略，并记录固定原因，不上传异常 message。音频二进制从不放进 Trace。脱敏器质量由业务负责，通用框架不承诺自动识别全部隐私数据。

Provider 错误只导出固定状态说明和既有结构化诊断，错误响应正文不上传；取消标 WARNING，失败标 ERROR。关闭观测或脱敏器失败不会放宽工具、Skill、身份或预算限制。

## 接入验收与限制

1. 检查应用和 Collector 的网络、鉴权与项目地域；确认 Collector 无持续导出错误。
2. 用无敏感内容的测试 Run 验证 agent → generation / tool / retriever，以及 Session 和执行 epoch 的关联。
3. 对照 MySQL 用量记录与 Langfuse generation usage，区分缺失用量和零用量；核对自定义模型价格。
4. 验证取消、Provider 失败、多轮工具、自动重做和采样，确认没有重复 generation 计费观测或原文泄漏。

本地测试使用隔离 H2、HTTP/WS、本地模拟 Provider 和 OpenTelemetry SpanProcessor：验证 ASR/Chat/异步 TTS 关联、实际 token、正文关闭/脱敏/超限/失败、Provider 错误、取消及现有权限/预算行为。Collector YAML 和 Compose 合并配置通过静态校验；没有把数据发送到真实 Langfuse，也未运行新的 Collector 容器或验收 Langfuse UI。跨产品最终展示、价格、生产导出可靠性仍需在目标环境联调。

测试分类：ModelObservationsTest 为内容/用量/生命周期单元测试；LangfuseObservabilityIntegrationTest 为本地真实链路语义验证；CompatibleTransportIntegrationTest、CompatibleToolPlanningTest、ModelUsagePublicationTest 覆盖传输、工具轮次和用量兼容；其他 Agent / Skill / 预算回归验证既有约束。

本次共 76 个不同用例通过，无失败、错误或跳过；140 个生产 Java 源文件的包边界检查、git diff --check 和 Collector Compose 合并配置校验通过。该结果不代表真实 Langfuse 服务已联通或新版本容量已验收。

基础指标和恢复审计继续由 [可观测性](observability.md) 与[任务状态审计](task-state-audit.md)承担。
