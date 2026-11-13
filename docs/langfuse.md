# Langfuse 接入

## 实现范围

框架沿用 Micrometer / OpenTelemetry，经 OTLP HTTP 向 Collector 导出，再由可选 Collector 配置转发 Langfuse。应用不依赖 Langfuse SDK，也不持有 Langfuse API 密钥。未选择 Langfuse 的 Compose override 时，原观测栈仍仅导出到本地 Tempo。

应用任务已补齐本工程内的受理、排队、Worker 执行、输出落库、SSE 交付与可选业务 ACK 关联。该关联不依赖 HTTP 连接一直在线。本机已在2026-11-02完成真实Langfuse部署和验收，见下文；其他环境需按配置部署并验证。

| 观测 | Langfuse 类型与字段 |
|---|---|
| agent.work.dispatch | span；工作项显式派发，HTTP parent随Run持久化，关联工作项/输入/任务 |
| agent.api.submit / agent.api.submit.replay | span；应用任务受理与幂等重放，关联 task / client / Run |
| agent.task.queue | 源头记录排队区间；Langfuse 仅保留 ERROR |
| agent.run | agent；Run、Session、execution epoch、Agent ID / revision |
| agent.model.request | generation；每次实际聊天、ASR、TTS 请求各自一个 span |
| agent.model.turn | chain；工具决策/回答轮次，不重复计为 generation |
| agent.tool.call | tool；工具名、调用 ID、状态与耗时，默认不导出参数或结果正文 |
| agent.stage.* | 源头记录阶段；Langfuse 仅保留 ERROR，LLM 轮次保留 agent.model.turn |
| agent.task.output | 源头记录一次执行尝试的输出写入汇总；Langfuse 仅保留 ERROR |
| agent.task.complete / agent.task.fail | 完成或失败的持久化调用；Langfuse 仅保留 ERROR 的 complete，保留 fail |
| agent.api.events | span；一次 SSE / WebSocket 订阅的 Publisher 交付区间与重放计数 |
| agent.api.ack | span；显式 consumer 的累计 ACK 请求及事务提交结果 |

Generation 字段使用 langfuse.observation.type、langfuse.observation.model.name、langfuse.observation.model.parameters、langfuse.observation.usage_details 和 completion_start_time。session.id 用于 Session 关联；Run ID、epoch、Agent ID / revision 同时放入 generation 的 langfuse.observation.metadata.*，便于按执行尝试查看。不会自动上传真实用户身份或租户名称。

Chat 的实际 token 来自 Provider 返回的合法整数 prompt_tokens / completion_tokens；没有 usage 时不报告用量，不把预算预留或估算作为实际消耗。ASR / TTS 当前只记录模型、耗时、首个结果时间和相应参数，没有供应商音频计费适配。chat 首个文本或工具调用片段记录 completion_start_time；ASR 为转写返回时刻，TTS 为首段音频到达时刻，三者不能混作文本首 token 指标。

Langfuse 成本展示依赖其模型/价格配置和实际用量，框架不直接计算费用。使用自定义模型别名需要在 Langfuse 配置价格映射；缓存 token、推理 token、音频用量和自定义价格尚未完整适配。不把 Agent revision 映射成 Langfuse 托管 Prompt version，也未接入评分、评测集或 Prompt 管理 API。

目前 fake 模型没有实际 Provider 请求，仍有 Agent / chain / 阶段观测，不伪造 generation 的供应商用量。独立实例化 CompatibleModels 的原两参数构造器保留兼容，默认不启用本次观测；框架 Spring 配置使用带 ModelObservations 的构造器。自定义 Models 实现需要在自身调用边界接入相同观测契约。

## 应用任务的工程内追踪契约

v1 / v2 创建任务时，在切换到数据库虚拟线程之前捕获 HTTP 的 Micrometer Observation parent；没有可用的服务端观察上下文时，才接受单个合法 W3C `traceparent` 作为观测父级。它不参与身份、scope、租户或任务归属判断。`agent.api.submit` 覆盖请求业务解析与校验，生成的 parent 随创建 Run 的 Command 同事务持久化；只有事务提交完成才记录 `api.committed=true`，回滚不计成功受理。

正常创建的关联关系如下。各阶段并非必须全部出现，例如不使用工具的任务没有 tool span，不订阅事件的任务没有 SSE span。

```mermaid
flowchart TD
    http[HTTP 服务端观察] --> submit[agent.api.submit]
    submit --> queue[agent.task.queue]
    submit --> run[agent.run · execution epoch]
    submit --> events[agent.api.events · 每次订阅]
    submit --> ack[agent.api.ack · 可选]
    run --> model[agent.model.turn / request]
    run --> tools[tool / retriever / 其他执行阶段]
    run --> output[agent.task.output · 聚合]
    run --> terminal[agent.task.complete / fail]
```

幂等重试可以产生新的入口 span，但不会重写原 Run 的持久 parent，也不会增加 Run。入口使用 `api.idempotent_replay=true` 和 `api.original_trace_id` 指向原任务，并在原 parent 下增加短时 `agent.api.submit.replay`，通过 `api.request_trace_id` 关联此次请求。失败的鉴权或未知任务不会读取、关联其他应用的任务 metadata。

Worker 从持久 parent 建立 `agent.run`，每次领取使用独立 `execution.epoch`。`agent.task.queue` 使用数据库时间记录最近一次进入 CREATED 到领取的区间，因此自动重新排队可与初次排队区分。它是领取后补记的耗时观测，不是排队中的实时计数；尚未领取或领取前就取消的任务不会因此出现 queue span。任务数量和恢复结果仍以 SQL 台账为准。

输出与交付分层记录：

| 观测边界 | 可据此判断的事实与限制 |
|---|---|
| `agent.task.output` | 同一执行尝试最多一个聚合 span，从首个输出写入尝试持续到执行结束。`output.write_attempts`、`output.committed_writes`、`output.failed_writes` 记录写入次数，首末 sequence 标记观察到的持久水位。span 墙钟耗时包含写入之间的等待；`output.database_duration_ms` 才是 Store 输出调用的累计耗时，不包含 Blob 外部存储时间。 |
| `agent.task.complete / fail` | 观察终态持久化调用。`task.persistence.applied` 依据写入后的 epoch 与状态核对，区分生效、被 fencing 拒绝和无法核实；`task.run_status`、`execution.epoch_matches`、`result.validation` 标明读取到的结果。结果校验 INVALID 会标记 ERROR。不能只凭 span 名称或方法正常返回推断业务成功，SQL 审计仍是最终依据。 |
| `agent.api.events` | 每次订阅一个 span，`delivery_boundary=publisher`；汇总已向响应 Publisher 交接的持久事件数量、首末 sequence、首次事件耗时和关闭原因。`events.replayed` 以订阅建立时水位区分历史事件；心跳、无序号快照与传输错误帧不计持久事件数。它不证明 Netty 写完成、浏览器收到或业务处理完成。 |
| `agent.api.ack` | 只在应用调用显式 consumer 的 ACK 接口时出现。`ack.sequence` 为请求的累计确认水位，`ack.advanced` 表示是否推进；`ack.outcome=committed` 以最外层事务完成为准，重复 ACK 可提交但不推进。客户端断开、SSE 交付或 `Last-Event-ID` 均不自动生成业务 ACK。 |

SSE 取消或慢连接关闭只结束该订阅观测，不取消持久任务。ACK 是应用对固定 preview 投影中累计业务处理完成的声明；平台不会验证 Food 菜单是否已经更新。`delivered_seq` 仍是数据库读取供发送的水位，也不是网络收妥证明。可靠消费、同 consumer 多实例协调与保留保护见[持久业务消费与 ACK](application-api.md#持久业务消费与-ack)。

### 三种执行模式的关联

统一 v3 的入口为 `agent.execution.submit`，固定图 v2 为 `agent.workflow.submit`；父状态投影使用 `agent.workflow.finish`。父任务持久保存 trace parent，各规划器和成员经 `agent.workflow.dispatch` 创建普通子任务，再进入上述 Run、模型、工具与输出链路。协调器等待期间没有占用 Worker 的父 Run。

按父任务 ID 查询 `workflow.id` 或 Langfuse metadata `workflow_id`，再按 `workflow.node_id` 查看各节点。子 Run 的观测同时包含 `execution.mode`、`workflow.node_kind` 和 `workflow.round`；动态规划节点为 `PLANNER`，成员为 `DELEGATE`，静态节点为 `TASK`。这些关联属性不包含业务输入、结果、规划决策或系统提示词。父任务 ID 与子任务 `api.task_id` 不同；v3 父级事件与可选 ACK 已关联持久 parent，使用 `agent.api.events` / `agent.api.ack`；`delivery.transport=sse|websocket` 区分传输，`delivery_boundary=publisher` 不表示网络或业务完成。子任务仍保留各自订阅与 ACK 观测。

三模式的本地 HTTP → Worker → 模拟供应商 SSE 回归验证了共同 trace、节点数量与内容关闭时的属性隐私；这不表示已验收真实 Langfuse UI 或真实供应商质量。执行契约及限额见[统一执行能力](executions.md)。

### 按 task_id 查询

已关联且通过授权的应用任务 span 带有 `api.task_id`、`api.client_id`、`api.protocol_version`、`run.id`、`session.id`；Worker 阶段还带有执行 epoch。公共关联信息通过 `ExecutionTelemetry` 的受控 metadata scope，以及异步模型请求显式保存的上下文传入子 span，覆盖模型 generation、工具、RAG 等工程内阶段，而不只标注顶层 `agent.run`。

Langfuse 侧可按 trace metadata 的 `task_id` 查找任务，再按 observation metadata 的 `task_id`、`run_id`、`execution_epoch` 检查执行尝试；对应 OTLP 属性为 `langfuse.trace.metadata.task_id` 与 `langfuse.observation.metadata.*`。原始属性 `api.task_id` 也可在支持属性搜索的追踪后端使用。没有解析出任务、鉴权拒绝或仅通用 HTTP 的 span 不保证带有这些 metadata。界面查询入口与最终字段展示应在所用 Langfuse 版本联调确认。

[有界工作流](workflows.md)的多个子任务共享一条 workflow trace；应以 `workflow_id` 查询整图，用 `workflow.node_id` 或 observation metadata 的 `workflow_node_id` 区分节点。工程属性包括 `workflow.id`、`workflow.node_id`，Langfuse 对应 `langfuse.observation.metadata.workflow_id`、`langfuse.observation.metadata.workflow_node_id`。同一 trace 的 `task_id` 不唯一，顶层单值 task metadata 不能代表全部子任务，应结合各 observation 的 `task_id` 与持久节点表核对。

任务、Run 和应用 ID 只作为 span / 日志关联字段，不增加 Prometheus 指标标签；API Key、幂等键、`business_reference`、consumer 名称和正文不进入这些任务观测。正文仍受下文独立的采集与脱敏配置约束。

旧任务若没有持久 `trace_parent`，无法自动还原受理时不存在的 trace；升级后的观察可以记录 task metadata，但不能补回旧父子链和历史 spans。本次新增的 `TaskTelemetry` 边界捕获观测查询和埋点异常，避免干扰业务流程；这不代表既有全部埋点已具备同样的异常隔离。抽样、进程退出、Collector 队列满与网络故障都可能造成缺失：span 不是可靠审计、业务队列、事件日志或 ACK 账本。

这里覆盖的是本工程内部的执行与调用边界，没有修改 Food，也没有把 trace 自动贯穿到 Magpie、上游供应商或 MCP 服务内部。本工程已有的 MCP / Sandbox 调用 span 只说明本地调用过程，不表示远端内部处理已被追踪。

## 配置与部署

应用端：

```dotenv
AGENT_TRACING_EXPORT_ENABLED=true
AGENT_TRACING_ENDPOINT=http://127.0.0.1:4318/v1/traces
AGENT_TRACING_SAMPLE_RATE=1.0
AGENT_TRACING_SCHEDULED_TASKS=false
AGENT_MODELS_PROVIDER=openai-compatible
AGENT_AI_CONTENT_MODE=off
AGENT_AI_MAX_CONTENT_CHARACTERS=2000
```

应用在容器中时，Collector 地址应使用可达的内部服务名，例如 http://collector:4318/v1/traces，不能使用应用容器自己的 127.0.0.1。AGENT_MODELS_PROVIDER 只标记 Provider，不改变路由、模型选择或鉴权。

AGENT_TRACING_SAMPLE_RATE 保持 1.0，采样由 Collector 统一决定；应用提前丢弃的错误和慢链路无法恢复。`management.observations.enable.tasks.scheduled.execution=${AGENT_TRACING_SCHEDULED_TASKS:false}` 关闭 Spring 定时 wrapper 观测（包括其计时指标），显式 `agent.*`、`worker.recovery.scan` 等观测继续产生。Worker 使用受理时随 Run 持久化的 trace parent，独立于定时 wrapper 的上下文。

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

Collector 同时导出 Tempo 和 Langfuse，队列和重试有上限；Langfuse 不可用不会改变 MySQL 的任务状态或恢复事实，但进程崩溃、队列满、重试耗尽和抽样都可能造成观测丢失。Trace 不是审计或计费的可靠存储。Langfuse 出口仅接收 stream-agent 的执行与任务关联 span、错误，并应用下文的尾部采样；Tempo 出口保留收到的完整数据。

## 独立本机实例（已验收）

自包含模板为 `deploy/observability/compose.langfuse-local.yml`，Collector配置为`collector.langfuse-local.yml`，变量说明见`langfuse-local.env.example`。基于[官方Docker Compose部署](https://langfuse.com/self-hosting/deployment/docker-compose)及[Headless初始化](https://langfuse.com/self-hosting/administration/headless-initialization)，独立运行Web、Worker、Postgres、ClickHouse、Redis、MinIO和Collector。不会复用业务数据库或业务凭证。当前已验证Langfuse **4.72.0 / ARM64**；实际镜像摘要在`langfuse-local.images.json`，本机私有环境中已固定这些摘要。

先用密码管理器或`secrets.token_hex(32)`生成各项独立随机值，写入权限0600的私有env文件；ENCRYPTION_KEY是64位hex，LANGFUSE_AUTH是项目公钥、冒号、私钥整体Base64。首次初始化的组织、项目、登录账号及项目Key在重启时复用，不能通过重生成密钥替代备份。不要输出展开后的Compose配置或原始浏览器错误日志。

```bash
docker --context colima-otel compose \
  --env-file /private/langfuse.env \
  -f deploy/observability/compose.langfuse-local.yml config --quiet

docker --context colima-otel compose \
  --env-file /private/langfuse.env \
  -f deploy/observability/compose.langfuse-local.yml up -d
```

模板仅将Web3100、Collector4318及对象存储9190绑定127.0.0.1，数据库不发布主机端口。LANGFUSE_PUBLIC_URL必须与实际浏览器入口一致；本机额外用独立Tailscale HTTPS9443代理Web，不修改原443/8080/8443入口。媒体上传未在本次验收范围内，模板的本机9190媒体URL不适用于远程浏览器。当前重点是工程内执行元数据，模型正文off。

本机虚拟机为独立`colima-otel`，4CPU/6GiB、容器数据盘30GiB，状态及磁盘位于外置运行目录。原`colima-interview`保持运行。Mac重启后若VM未运行，应先启动它；容器restart策略不等于VM自动启动：

```bash
COLIMA_HOME=/Volumes/data/.stream-agent-runtime/observability/colima \
COLIMA_CACHE_HOME=/Volumes/data/.stream-agent-runtime/observability/cache \
colima start --profile otel --activate=false
```

当前规范Web入口为`https://fuse.aias.eu.org`（最初通过Tailscale9443验收），项目`stream-agent-local`；登录信息在本机权限0600的`~/Library/Application Support/stream-agent/langfuse/login.json`，不写入Git或文档。项目API密钥仅在Langfuse和Collector环境中，中台只持Collector地址。

本次真实联调修复两项问题：WorkItem派发缺少跨数据库线程的HTTP parent；正常模型流完成后的重入dispose被误记为模型取消。现在优先从Reactor Observation捕获parent，合法W3C头作为兜底；事务提交后保留Run parent。Worker、模型及工具通过`work_id / work_input_id / work_attempt_id`关联，重复派发不替换旧parent。仅在协议完成校验后标记模型完成，真实中断和错误仍保留原状态。

验收trace `210a634c1b454b20846b56e724df9aca` 包含21个观测，HTTP→work.dispatch→queue/run→generation→output/complete与SSE同trace，模型类型GENERATION、状态DEFAULT、实际用量1881 tokens；正文为空，密钥扫描通过。该验收使用合成材料，未调用GitHub写操作。首次探针用于定位断链，第二次在修复后验证；两条Task均成功且显式结束工作项，没有把旧Task重新执行或修改历史trace。

浏览器实际渲染了链路树并保存截图；本机自动化Chromium直连现有Tailscale443和新9443均被网络关闭，渲染验收通过Playwright API transport代理完成。原生HTTPS客户端的登录、页面和API另已通过，不能将此归因于新Langfuse服务。验收时原始浏览器错误日志包含过临时会话，已更换NEXTAUTH_SECRET、验证旧会话失效并清理日志；项目API密钥保持不变。

旧任务没有导出的历史spans不会补回；升级后订阅旧任务可产生新的交付span，不能据此宣称补齐历史执行。SSE订阅取消标记只表示该订阅结束，不等同于任务取消。观测数据不替代SQL审计；本机Compose是演示部署，不宣称高可用或完整备份策略。

## Cloudflare Tunnel 公网入口

本机使用独立的 `stream-agent-platform` Tunnel，不修改既有业务 Tunnel：

| 域名 | 本机服务 | 页面 |
|---|---|---|
| `agent.aias.eu.org/reviews/` | `http://127.0.0.1:18082` | 独立 PR / Issue 审阅业务页面 |
| `agent.aias.eu.org` | `http://127.0.0.1:18080` | `https://agent.aias.eu.org/admin/` |
| `fuse.aias.eu.org` | `http://127.0.0.1:3100` | `https://fuse.aias.eu.org` |

配置模板见 [cloudflared 配置](../deploy/cloudflared/config.example.yml)。本机私有配置为 `~/.cloudflared/stream-agent/config.yml`，LaunchAgent 为 `org.streamagent.cloudflared`；凭证 JSON 不入库。Tunnel 随用户登录启动，服务本身须已启动；Langfuse VM 不因 Tunnel 配置而自动启动。DNS 由 `cloudflared tunnel route dns TUNNEL_UUID HOSTNAME` 创建，无需开放路由器入站端口。

中台 `AGENT_ADMIN_PUBLIC_ORIGIN`、`AGENT_LOGIN_PUBLIC_ORIGIN` 已切到 `https://agent.aias.eu.org`，网关允许的 Origin 增加此域名。旧 Tailscale 地址仍能到达服务，但管理和用户登录应使用新的规范域名，避免 Origin 校验拒绝。API Key 和业务身份头规则不变。

Langfuse `LANGFUSE_PUBLIC_URL` / `NEXTAUTH_URL` 使用 `https://fuse.aias.eu.org`，Web 与 Worker 一并应用；`LANGFUSE_AUTH_DISABLE_SIGNUP=true` 禁止公开注册，已有账号继续登录，登录凭证文件路径保持不变。模型仍经本地 Collector 导出，项目密钥不交给浏览器，正文采集仍关闭。对象存储9190和Collector4318没有公网映射，媒体上传仍不属于此次验收范围。

Cloudflare 本区的 Browser Integrity Check 会拒绝默认 Python-urllib User-Agent（HTTP403/1010）；适配器使用明确的 `stream-agent-repo-triage/1` 标识，不关闭整个域的安全策略。API、SSE 仍需应用鉴权；订阅长连接应保留原有重连与游标逻辑。

参考：[Cloudflare Tunnel 配置](https://developers.cloudflare.com/cloudflare-one/networks/connectors/cloudflare-tunnel/do-more-with-tunnels/local-management/configuration-file/)、[Langfuse 公开URL](https://langfuse.com/self-hosting/configuration)、[账号注册控制](https://langfuse.com/self-hosting/security/authentication-and-sso)。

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
2. 用无敏感内容的应用任务验证源头 submit → queue / run → generation / tool / retriever，以及 output、SSE 和可选 ACK；Langfuse 按白名单、精简和采样规则查看保留的边界，按 task_id 检查 Run、Session 和执行 epoch 的关联。
3. 对照 MySQL 用量记录与 Langfuse generation usage，区分缺失用量和零用量；核对自定义模型价格。
4. 验证幂等重试、事务回滚、取消、Provider 失败、多轮工具、自动重做和采样，确认原任务 parent 不被替换，没有重复 generation 计费观测或原文泄漏。
5. 分别核对 SSE Publisher 交付、应用业务事务和 ACK 提交；断线重连应产生新订阅 span，不能把交付数量直接视为已处理数量。

本地测试使用隔离 H2、HTTP/WS、本地模拟 Provider 和 OpenTelemetry SpanProcessor：验证 ASR/Chat/异步 TTS 关联、实际 token、正文关闭/脱敏/超限/失败、Provider 错误、取消及现有权限/预算行为。Collector YAML 和 Compose 合并配置通过静态校验；首版仅用本地模拟链路；后续本机真实Langfuse/Collector/UI验收见上节。其他环境的价格、容量与生产导出可靠性仍需单独联调。

测试分类：ModelObservationsTest 为内容/用量/生命周期单元测试；LangfuseObservabilityIntegrationTest 为本地真实链路语义验证；ApiTaskSubmissionTracingTest、ApiTaskTracingTest 覆盖 API 受理、幂等、事务与跨线程 parent；事件、ACK 与 Worker 观测测试覆盖其各自生命周期。CompatibleTransportIntegrationTest、CompatibleToolPlanningTest、ModelUsagePublicationTest 继续验证传输、工具轮次和用量兼容；其他 Agent / Skill / 预算回归验证既有约束。

最新构建与回归结果统一记录在[验证记录](validation.md)。本地测试和配置静态校验不代表真实 Langfuse 服务已联通、运行实例已升级或新版本容量已验收。

基础指标和恢复审计继续由 [可观测性](observability.md) 与[任务状态审计](task-state-audit.md)承担。

## 独立 Task 的业务关联

外部应用可在现有 `business_reference` 中显式传入两个可选标识：

```json
{
  "correlation_id": "review-event-123",
  "step_id": "part-0"
}
```

标识只接受 1–128 个 ASCII 字母、数字和 `_.:-`，不要放入凭证、用户信息或正文。未传入或不符合格式时，不创建业务分组；不改变任务执行、授权、请求幂等及结果校验。平台不会导出其余任意 `business_reference` 字段，也不会把这些高基数标识作为指标标签。

Run 执行阶段及其模型等显式子观测中会包含：

| 属性 | 含义 |
|---|---|
| `business.correlation_id` / metadata `business_correlation_id` | 业务方指定的执行组 |
| `business.step_id` / metadata `business_step_id` | 当前任务步骤 |
| `langfuse.session.id` | 持久应用身份、租户、主体和关联 ID 的 SHA-256 分组标识 |

不同租户或主体即使使用相同关联 ID，也不会归入同一 Langfuse session。这个分组不是授权边界：Langfuse 项目的访问仍由该服务自身的权限配置管理。业务分组用于查找多条独立 Task Trace，不伪造父子调用关系；受理 HTTP span 不保证已携带业务分组，实际执行阶段为本轮保证的边界。Langfuse session/metadata 属性遵循[官方 OTEL 映射](https://langfuse.com/integrations/native/opentelemetry#important-propagating-trace-attributes-to-all-spans)。

Repo Triage 在新审阅事件的各分片和最终任务中使用同一关联 ID；步骤为 `part-*`、汇总节点名或 `final`。原有未决派发意图保留原始请求，不为了补埋点更换幂等请求内容。复用的历史分片保留原 Task 和原 session，通过业务库中的 `reused_from`、Task ID 查找，不能当作新一轮又发生了一次模型调用。历史任务不回填虚构的 Trace。

## Langfuse 过滤与采样

两份 Collector 模板使用相同的 Langfuse 处理顺序：`memory_limiter` → 错误状态同步 → 白名单 → `tail_sampling` → 阶段精简 → `batch`。双出口模板的 Tempo 管道只有 `memory_limiter` 与 `batch`，不应用这些导出规则。

白名单只接受 `service.name == "stream-agent"`，且名称以 `agent.` 开头、带 `api.task_id` / `run.id` / `session.id` 中任意一个属性，或 OTEL 状态为 ERROR。缺少服务名和其他服务全部丢弃，包括 Langfuse 自身的 worker/web。成功定时任务、GET/HEAD/OPTIONS、轮询 POST 与 Redis `evalsha/get/set` 没有上述关联时不会进入 Langfuse；带任务标识或 ERROR 的同名 span 仍遵循白名单。显式应用错误已有 `langfuse.observation.level=ERROR`，Collector 仅对 stream-agent 将其同步为 OTEL ERROR，避免错误链路被当作成功抽样；WARNING 不转换。

选项 C 在采样决定后丢弃非 ERROR 的 `agent.stage.*`、`agent.task.queue`、`agent.task.output`、`agent.task.complete`，即使它们带任务标识。错误版本保留，LLM 成功轮次由 `agent.model.turn` 表达，模型请求与工具调用继续保留。阶段/排队区间先参与慢链路判断，再被精简。应用仍记录全部显式执行 span；`ExecutionTelemetry.Scope.finish()` 直接写入 `agent.operation.duration`，`WorkerObservations` 直接写入 `agent.worker.phase` Prometheus 直方图，均不依赖 Collector 是否导出 span。

采样以 trace ID 为单位，多策略取并集：决策窗口内出现 ERROR 的链路、最早 start 到最晚 end 达到阈值的慢链路全部保留，其他链路按 20% 概率保留。这里的“全部”指通过白名单及选项 C 精简后的 span。同一 trace 的数据必须发往同一 Collector；多实例需按 trace ID 路由。Compose 已把以下变量传给 Collector，两份模板均可直接覆盖：

| 变量 | 默认值 | 含义 |
|---|---|---|
| `LANGFUSE_SAMPLE_PERCENTAGE` | `20` | 快速成功 trace 的采样百分比，0–100 |
| `LANGFUSE_SLOW_TRACE_MS` | `30000` | 慢链路阈值，毫秒 |
| `LANGFUSE_DECISION_WAIT` | `75m` | 从第一个 span 到达开始的决策等待时间 |

采用 [Collector 0.123.0 tail sampling 配置](https://github.com/open-telemetry/opentelemetry-collector-contrib/blob/v0.123.0/processor/tailsamplingprocessor/README.md)及[同版本配置定义](https://github.com/open-telemetry/opentelemetry-collector-contrib/blob/v0.123.0/processor/tailsamplingprocessor/config.go)：`num_traces=512`，`expected_new_traces_per_sec=1`（分配提示，不是吞吐限制），保留/丢弃 LRU 决策缓存分别为 8192/32768，均超过活动 trace 容量一个数量级。两种缓存均开启，使长任务的迟到 span 在缓存命中时跟随原决定，不会重新抽签；这两个缓存没有 TTL，也不持久化。

75 分钟覆盖当前最长 3600 秒生成执行及 15 分钟余量，新 trace 也因此延迟约 75 分钟导出。无界排队、多次重试、恢复执行和长连接可能超出窗口。决定后的迟到 ERROR 或慢 span **不会推翻已缓存的丢弃决定**；缓存淘汰或 Collector 重启后也不能保证原决定。应按实际排队与端到端时长调整窗口；若要求任意迟到错误都能还原完整历史，需要先落完整 trace 数据再进行离线选择。尾部缓存和 SDK/batch 中的数据都不在持久导出队列的恢复保证内。

192 MiB 容器上保留 `memory_limiter` 硬阈值 128 MiB、spike 32 MiB（软阈值 96 MiB），为堆外/运行时预留 64 MiB。以 11-12 的 385 条 Agent trace/日计，75 分钟平均约 20 条活动 trace，512 容量约有 25 倍余量；按每条 40 span、每 span 2 KiB 的规划假设，满活动容量约 40 MiB span 数据，决策缓存另按每项约 128 B 预留约 5 MiB。实际对象、正文、其他任务标识 trace、双出口队列与批次会增加内存；这是容量起点，不是内存上界或压力实测。内存限制器会拒绝新输入，活动 trace 满时 tail sampler 会提前淘汰，均可能丢失链路。

运行时应监测 `otelcol_processor_tail_sampling_sampling_trace_dropped_too_early`、`sampling_trace_removal_age`、`sampling_late_span_age`、策略采样计数及 Collector 内存/拒绝数量。若 removal age 接近决策窗口，需重新评估容量与窗口；不能直接把 512 和长等待用于更高吞吐。配置和采样实现依据同版本[概率策略源码](https://github.com/open-telemetry/opentelemetry-collector-contrib/blob/v0.123.0/processor/tailsamplingprocessor/internal/sampling/probabilistic.go)，使用 trace ID 的 FNV-1a 哈希。

`scripts/verify-langfuse-noise.py --static` 无需凭据，读取两份模板的实际 OTTL 表达式，用受限语法模拟白名单、精简、错误/慢链路与按 trace 采样，并验证迟到 span 跟随已有决定。它是静态模拟，不能替代 Collector 的语法和运行验证。合成 span 均带布尔 `test.synthetic=true`，不会调用模型或工具，也不打印认证值。

有同版本 Collector 时，在独立实例用 JSON 文件 exporter 替换 Langfuse 出口，保留上述处理器，把 `LANGFUSE_DECISION_WAIT=1s`，监听测试专用端口，并运行：

```sh
python3 scripts/verify-langfuse-noise.py \
  --otlp-url http://127.0.0.1:14318 \
  --export-file /tmp/sa-ci-langfuse-spans.json \
  --late-delay 4 --timeout 10
```

文件必须可由验证脚本读取；`--late-delay` 需大于测试决策窗口和 1 秒评估周期。也可用 `--langfuse-url` 配合受保护环境中的 `LANGFUSE_AUTH` 检查实际实例；这会写入合成观测，应使用专用项目。脚本会比对 span ID、拒绝集合及整条 trace 的采样结果，并等待完整验证窗口，检查迟到的错误导出。

按 11-12 `q4.out` 的名称构成，15350 个 Agent span 减去 `2583 + 3×434 + 434 + 419 + 399 = 5137` 个阶段/排队/输出/完成 span，快速成功假设下采样前约 **10213/日**，20% 后期望约 **2043/日**（约 6.13 万/30 日）。ERROR 阶段需加回；任务关联的非 Agent span 也需加上。若精简后总数为 B，错误/慢 trace 中的保留 span 总数为 H，期望日量为 `0.2×B + 0.8×H`。q4 没有状态、任务属性和 trace 延迟交叉分布，无法从名称表给出错误/慢链路修正后的精确值，也不能把 385 条 trace 的随机结果视为稳定的逐日 20%。

## 导出持久队列与本地告警

三个 Collector 模板均配置 `file_storage/exports`、`fsync: true` 和独立 `collector-queue` 卷。Compose 的一次性 `collector-init` 为非 root Collector 初始化卷权限。可重试的导出错误采用无固定截止时间的退避重试；队列上限仍为 256 个请求批次，填满后拒绝入队，不能据此承诺零丢失。双出口模板分别保存 Tempo、Langfuse 的队列。实现依据 [file storage](https://github.com/open-telemetry/opentelemetry-collector-contrib/blob/v0.123.0/extension/storage/filestorage/README.md) 与 [exporter persistent queue](https://github.com/open-telemetry/opentelemetry-collector/blob/v0.123.0/exporter/exporterhelper/README.md)。

保证边界是已写入 Collector 持久队列的记录可跨 Collector 重启恢复。SDK 内存队列、Collector tail_sampling 的 trace/决策缓存、batch processor 中尚未入队的记录、磁盘损坏、永久 HTTP 拒绝、队列满及人工删除卷仍会造成缺失。重试可能重复交付同一 span ID，不是业务 exactly-once 或用量账本。`docker compose down -v` 会删除队列卷，应避免把它当作常规重启。

自包含 Langfuse 模板在 `127.0.0.1:18888/metrics` 暴露 Collector 指标；基础 Compose 中 Prometheus 通过 `collector:8888` 访问。平台绑定宿主 loopback 时，使用 `prometheus-host.yml` 原生运行：

```sh
prometheus --config.file=deploy/observability/prometheus-host.yml \
  --web.listen-address=127.0.0.1:9095 \
  --storage.tsdb.path=/path/to/prometheus-data \
  --storage.tsdb.retention.time=7d --storage.tsdb.retention.size=512MB
```

本机已通过独立 `org.streamagent.prometheus` launchd 服务运行，配置和数据位于用户 Application Support 的 `stream-agent/prometheus`，入口 `http://127.0.0.1:9095`。已加载 23 条规则，包含 Collector 抓取不可用、队列超过 70%、入队失败、导出停滞、模型首正文 P95 超过 20 秒和新发生的缺失 usage。告警可在本机 Prometheus 的 Alerts 页面查看；没有配置外部 Alertmanager 或消息接收人，不会自动发送邮件或聊天消息。

规则验证：

```sh
promtool check rules deploy/observability/alerts.yml
promtool test rules deploy/observability/alerts.test.yml
```

隔离故障回归使用单独容器与卷，模拟接收端不可达、队列有数据时 SIGKILL、重建 Collector，然后核对 Langfuse 实际收妥记录。设置 `LANGFUSE_AUTH` 环境变量后运行；该测试使用 `service.name=stream-agent`、`test.synthetic=true` 的 ERROR 合成 span，经过实际白名单/错误采样规则；测试实例仅将决策等待缩短至 1 秒，不修改过滤规则或断言。容器/卷使用 `sa-ci-` 前缀且禁止拉取镜像，测试完成清理。不调用模型、不写 GitHub：

```sh
python3 deploy/observability/verify_queue.py \
  --docker-context colima-otel --network stream-agent-langfuse_default
```

该检查要求 4 条 span 全部在强制终止后补发成功；不覆盖磁盘故障、SDK 在发送前崩溃或 tail sampling 决策前尚在内存的 span。当前过滤与采样配置的运行验证结果应以实际测试输出为准。

## 模型等待阶段

模型请求新增只记录时间的 metadata：`response_headers_ms`、`response_first_frame_ms`、`response_first_text_ms`；Prometheus 对应 `agent_model_response_latency_seconds_{bucket,count,sum}`，标签 `stage=headers|first_frame|first_text`。每次请求每个边界最多记录一次，空文本、仅工具输出及未发生的边界不伪造首正文样本。时间从请求观测开始计，采用单调时钟；首帧指解码出的完整 SSE 帧，不是 TCP 首字节，也不是客户端收到正文。

先看响应头是否迟到，再看首帧与首正文之间的间隔；首正文之后继续使用 `first_text_to_commit` 和 SSE Publisher 交付指标检查中台写入与下游交付。2026-11-03 对 Issue #8174 的实际恢复调用分别约为 3.51、4.45、15.49 秒，说明上游已开始发帧后，正文仍需等待。它是单次样本，不证明整体 P95 已改善，也没有调整 free 路由分组或启用付费模型。


## 结果修复与预约复查观测

V67 的结果修复使用 `agent.result.repair` span，模型子调用带 `model_purpose=result_repair`。候选原文仅存在受控数据库，不加入 Trace metadata；`repair.mode / repair.attempt / repair.status` 区分规范化、模型修复和拒绝。业务 Task 的既有完成/失败及用量事实仍是依据。

`agent_work_wakeup_total{outcome=fired|blocked|failed}` 记录到期处理；预期的身份/期限/深度阻塞和数据库等运行失败分开统计。`task work-wakeup-maintenance.scan` 定时 wrapper 默认不产生观测；显式执行观测继续产生，Langfuse 按上述规则选择导出。新增 `AgentWorkWakeupFailures` 与 `AgentResultRepairFailed` 告警，详见 [参考改造](agent-autoloop-adoption.md)。

## 分阶段与完整成本口径

统一定义及现状缺口见 [Agent 可观测口径](agent-observability-contract.md)。新增完整 Context span、首内容后的 provider 生成时长和 SSE 服务器 write promise 时长；服务端发送完成不等于客户端接收或业务 ACK。看板按阶段展示 P50/P95/P99 与采样量，不使用总平均值代替尾延迟。执行及 Worker 阶段有限桶扩展到 5 分钟，历史样本不回填。

结果修复的精确尝试结果现在使用 `operation=agent.result.repair.attempt`，对应告警已更新；原 `operation=agent.result.repair` 的通用 Span 计数仍存在，不能把两组相加。Task usage 的 complete 指 token 报告完整，不指缓存定价、工具费用或总货币成本完整；未知组成项不能计为零。隐藏推理不纳入观测内容，用户/会话/任务标识不作为指标标签。

## 任务名称和输入输出展示

指标 operation 仍为固定阶段，模型 Span 保持 `agent.model.request`；Langfuse v4 events_only 不提供旧版 Trace 名称展示，运行 Observation 使用任务名称，并通过 `agent.operation.name=agent.run` 保留阶段标识；新任务可在 `business_reference.trace_name` 显式传入可公开任务名（最多 128 个 UTF-16 字符，拒绝控制字符），未提供时 Trace 名称使用 `capability_id@version`。`step_id` 标识业务分片；可选字符串 `attempt` 为业务尝试次数，执行 epoch 与 Work attempt ID 继续独立记录。名称不进入指标标签，也不从提示词或任意业务字段推断。

`agent.run` 的 Trace/Observation 输入输出提供 `reference_only` 结构化信封：输入列出 task/run、能力版本和步骤，输出列出持久执行状态、结果校验状态及 epoch 是否匹配。它们不代表模型正文；原始任务结果仍从授权 Task API 获取。模型 generation 继续使用 `off/redacted` 正文策略；关闭时 metadata 显式记录 `content_omitted_reason=capture_disabled`，脱敏器拒绝时记录 `sanitizer_declined`。空正文不能被解释为模型没有生成内容。

只影响升级后产生的观测，不回写历史 Trace。Repo triage 为新分片及新最终任务附加仓库与编号名称；已有冻结请求和历史发送意图保持原始指纹，防止升级后幂等冲突。


### Built-in redacted input/output capture

Opt in with `AGENT_AI_CONTENT_MODE=redacted`, `AGENT_AI_CONTENT_SANITIZER=builtin`
and `AGENT_AI_MAX_CONTENT_CHARACTERS=16000`. Other deployments remain off by default.
The built-in sanitizer removes common credential fields, bearer/provider token
patterns, private-key blocks, email addresses and explicit reasoning fields/tags.
It sanitizes nested JSON messages and JSON-encoded tool arguments before truncation.
This is a baseline, not a guarantee that arbitrary business PII can be detected;
use an application sanitizer for stricter policy (do not enable builtin alongside it).

Task Agent observations now capture the Run input and final persisted output,
subject to sanitization and the current execution epoch. Empty/incomplete outcomes
retain the existing reference/status envelope. Per-request model generations capture
sanitized message lists and responses through the existing ModelObservations path.
`ai.content.*.truncated` and omission reasons distinguish incomplete capture. The
model streaming collector still omits an output exceeding 16000 characters rather
than redacting an unsafe partial secret. This trace-only bound does not limit answers.
Task-level final output is sanitized in full (maximum sanitizer input 2 million
characters), then bounded for export. Audio binaries and hidden provider reasoning
are not collected. Previously captured traces are not backfilled.

Input/output in Langfuse contains business content even after credential redaction;
access and retention follow the configured Langfuse project policy. Enable only for
operators permitted to inspect the corresponding tasks.

修改 Collector 配置后需重启或重载 Collector；仅修改挂载文件不会改变正在运行的处理链。白名单和采样只影响后续写入，历史数据不会清除。HTTP 指标继续产生；定时 wrapper 指标随源头观测一起关闭。
