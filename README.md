# Stream Agent

面向多业务 Agent 接入的 Java 运行时：提供可靠会话、持久任务、流式输出、模型与工具调用，以及租户隔离和执行治理。当前以实时文字/语音应用作为参考入口，正通过不同业务示例验证框架边界；通用业务结果 API、按 Agent 的模型路由和人工审批仍在规划中。

默认 `fake` 模式无需模型密钥；真实模型通过 OpenAI 兼容的 Chat Completions、ASR、TTS 接口接入。前端使用 React、TypeScript、Vite、assistant-ui，构建后随 Java JAR 分发，无需额外 Node 服务。

## 当前能力与架构

后端为一个 Java21 / Spring Boot 工程、一个 JAR，可按 `all`、`gateway`、`runtime`、`worker` 角色运行并独立扩容：Gateway保留会话HTTP/WS入口，Runtime负责连接、顺序与重放，Worker领取持久任务并执行模型/工具。MySQL保存权威状态，Redis是可重建的输出投影，Kafka用于可选Outbox事件投递。

| 能力 | 当前实现与入口 |
|---|---|
| 会话与恢复 | client_seq / command_id去重、ACK、断线重放、连接epoch、租约与背压；[可靠性协议](docs/reliability.md) |
| 任务执行 | 持久Run、取消、execution epoch fencing、明确的中断恢复与重试语义；[执行控制](docs/execution-controls.md) |
| 模型与工具 | fake / OpenAI-compatible、受控工具循环、MCP及可选容器Sandbox；[工具接入](docs/tools-mcp-sandbox.md) |
| 上下文 | 私有及租户ACL共享知识、BM25、Memory、预算裁剪及来源审计；[RAG与Memory](docs/rag-memory.md) |
| 多租户与身份 | JWT/JWKS、内置账号、OIDC、组织角色、用户权限上限与资源配额；[身份与租户](docs/security-tenancy.md) |
| Agent与管理 | 持久化多个Agent的提示词/工具/预算、会话固定绑定、配置快照、CSRF和审计；[管理后台](docs/admin-console.md) |
| 观测与部署 | Prometheus / OpenTelemetry、Langfuse AI 观测、数据库与工具指标、Compose / Kubernetes模板；[观测](docs/observability.md)、[Langfuse 接入](docs/langfuse.md)、[分布式部署](docs/distributed-deployment.md) |

各Agent当前共用部署的模型供应商，部署凭据仅在服务端使用。管理后台、业务示例、MCP及Sandbox按配置显式开启；管理后台没有默认密码。账号同步、租户委派、恢复及存储的具体边界见文末专项文档。

源码职责与约束见[后端包边界](docs/backend-packages.md)，产品交互与前端开发见[前端说明](docs/frontend.md)，依赖归属见[开源许可](THIRD_PARTY_NOTICES.md)。

## 业务接入与模拟验证

新增业务通过现有工具注册接口和独立业务适配器接入，复用会话、Worker、权限、预算与账本。五份Agent配置和可运行的本地业务API位于 [`examples/business-reference/`](examples/business-reference/)，示例默认关闭。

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

当前业务及相关兼容回归 **71项通过，无失败、错误或跳过**。上面的分类命令只跑业务用例；包含原工具/Agent/MCP回归的完整命令、分类、预期和实际结果见[验证分类记录](docs/business-scenario-validation.md)。覆盖正常流程、权限隔离、并发幂等、故障恢复、输入边界、传输异常及取消/撤权，不替代真实业务联调。

业务端先登记 `operation_id`，模型仅引用已授权的操作；写前重新检查权限和任务状态，未知效果通过业务回执核对。`generation.completed`只代表执行结束，不能替代APPLIED业务回执；已发出的外部请求也不能靠取消保证回滚。完整步骤见[业务接入指南](docs/business-integration.md)。

业务 Skill 已支持[配置式定义与授权过滤](docs/skills.md)：按Agent绑定、Skill scope、额外权限和依赖工具可用性过滤后才装配到模型上下文；不授予底层工具权限，默认关闭。

框架入口另有[统一执行约束](docs/framework-execution-constraints.md)：部署上限不可被Agent配置放大，工具白名单/写开关和缓存访问均在执行侧复核，参数与迟到结果也受校验。

后续方向见[框架架构演进](docs/framework-architecture-direction.md)与[从工具接入到业务闭环](docs/framework-business-contract.md)：可信业务上下文、模型/连接器绑定、服务端调用与结构化结果分别验收，不把参考示例表述为完整工作流平台。

## 本地容量现状

**已验证单机10万长连接保持10分钟；尚未验证该连接规模下的完整业务处理能力。**

环境为M4 Pro14核/48GiB宿主、24GiB Linux VM，4 Gateway / 2 Runtime / 2 Worker，MySQL、Redis及压测客户端运行在同一隔离Linux网络，模型为fake。

| 验证项 | 结果 |
|---|---|
| 100000在线连接保持600秒 | 通过 |
| 10万在线后的300秒活动任务 | 未通过；约7.5秒后Worker获取JDBC连接超时 |
| 该规模的100次跨节点重连 | 未完成验收 |
| 10万并发模型请求、长期生产稳定性 | 未验证 |

[本轮报告](docs/local-100k-linux-24g-4gw-20261024.md)、[Worker排查](docs/local-worker-pool-investigation-20261024.md)记录了首次JDBC错误及后续收尾OOM，两者不能倒推为同一原因。此前5万/6万/8万轮次和跨OS TCP路径诊断继续保留，统一见[容量结论与历史记录](docs/capacity.md)、[Linux压测汇总](docs/local-linux-capacity-20261024.md)。原始现场与数据库备份保留在本机，不随源码提交。

从零开始隔离环境、分档负载、验收和数据保留见[本地压测手册](docs/local-load-testing.md)。在线连接、活动Run、模型/工具并发分别计量；工具集群/租户/工具名并发默认32/4/8，扩容不会扩大共享额度，见[并发准入](docs/tools-mcp-sandbox.md#跨-worker-并发准入)。

![Stream Agent 浏览器工作空间](docs/images/frontend-workspace.png)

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

使用真实模型时，在本机 `.env` 配置接口地址、密钥和模型名，并将 `AGENT_MODELS_MODE` 改为 `compatible`，再执行同一条启动命令。端口冲突时使用 `AGENT_HTTP_PORT=18080 docker compose up -d --build --wait`。中间件仅在容器网络开放；旧版 H2 历史不会自动迁入 MySQL，原卷仍保留。完整配置、旧数据回退和备份说明见 [Docker 本地部署](docs/docker-local.md)。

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

默认仅供本机匿名开发，会话使用恢复凭据校验。启用认证后支持 JWT / JWKS、租户与用户绑定、当前登录用户校验、浏览器账号分区、资源权限和租户配额，配置见[身份与租户治理](docs/security-tenancy.md)；可启用[内置账号密码](docs/user-login.md)，具体生产 SSO 身份源仍需接入。首次启动由 Flyway 建表，文件数据库保存在 `data/`。请保留该目录以便重启恢复。

需要管理页面时，按[首次启用](docs/admin-console.md#首次启用)设置 `AGENT_ADMIN_CONSOLE_ENABLED=true` 和至少 32 字节的私有 `AGENT_ADMIN_KEY`，重建容器或重启裸 Java 后打开 `/admin/`。默认使用 Secure Cookie，HTTPS 代理需配置准确的 `AGENT_ADMIN_PUBLIC_ORIGIN`；本机 HTTP 开发才显式设置 `AGENT_ADMIN_COOKIE_SECURE=false`。用户权限功能还需开启 JWT 认证。

## 通过 Tailscale IP 访问文字页面

文字聊天支持直接访问 `http://100.81.82.84/`，无需域名解析或 hosts 映射。服务仍可仅监听本机，由 Tailscale 将 HTTP 入口转发到 `127.0.0.1:18080`；配置方法见 [IP 入口与浏览器兼容](docs/connection-governance.md#ip-入口与浏览器兼容)。IP 入口仅供 tailnet 内使用。

非 localhost 的 HTTP 页面使用 IndexedDB 写入租约保持单标签页写入，文字提交、刷新恢复、断线补发均可用。浏览器在此类页面禁止麦克风采集，因此录音按钮禁用；需要录音时使用原有 HTTPS 域名入口。文字模式不需要麦克风权限。

会话列表保存在当前浏览器的 IndexedDB；启用认证时先登录再打开对应账号分区，退出会清理页面身份和内容，重新登录原账号可恢复未确认消息，详见[多用户隔离](docs/user-isolation.md)。新建后可切回旧会话，刷新恢复最后选中的对话。切走后已接受的任务继续执行，切回后补齐输出；未确认消息留在各自会话中，切回后继续发送。列表不提供跨设备同步，清除网站数据会移除本地目录和恢复凭据。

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
| `AGENT_MODELS_BASE_URL` | API 前缀，例如 `https://your-provider.example/v1`，不要包含具体 endpoint |
| `AGENT_MODELS_API_KEY` | 服务端 Bearer 凭据；本地无鉴权服务可留空 |
| `AGENT_MODELS_CHAT_MODEL` | compatible 模式必填，流式文字模型 |
| `AGENT_MODELS_ASR_MODEL` | 使用录音识别时必填 |
| `AGENT_MODELS_TTS_ENABLED` | `true` 启用服务端语音，默认 `false` |
| `AGENT_MODELS_TTS_MODEL` | 启用 TTS 时必填 |
| `AGENT_MODELS_VOICE` | 音色 ID，默认 `alloy`，按供应商能力修改 |

兼容契约：`POST /chat/completions` 接收 SSE；`POST /audio/transcriptions` 接收 WAV multipart；`POST /audio/speech` 接收 JSON，并返回 PCM16 little-endian / mono / 24000 Hz 字节流。“兼容 Chat Completions”不自动表示供应商支持两个音频接口；仅文字时可不配置 ASR / TTS。接口适配已经通过本地 HTTP fixture 测试，尚未使用付费供应商凭据验证。

后端、浏览器、单机 Docker 和多实例部署均有自动化验收，实际结果与边界见 [验收记录](docs/validation.md)。

## 已实现

- 真实 WebSocket / gRPC 双向网络链路；持久 Session、Run、Step、Event，任务执行独立于连接。
- 文字增量、最终结果、generation 取消；打断取消上游 HTTP 流，断连则继续执行已接受任务。
- 从数据库恢复成功历史，与 RAG / Memory 共用默认 16000 字符上下文预算；失败及取消不进入历史。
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
- Session 私有及租户 ACL 共享的 BM25 知识召回、版本化 Memory、TTL / 删除、有界上下文及来源审计。
- 默认关闭的受控工具循环、MCP HTTP 客户端、可选 Python 容器 Sandbox；调用台账与结果不确定性处理。
- 不向页面暴露密钥、供应商错误正文或完整上游配置。
- 多个可配置 Agent、固定 Session 绑定与执行配置快照；管理会话、CSRF、审计、用户 JWT 权限上限与 Agent 访问范围。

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
npm run test:browser
java -jar target/stream-agent-0.1.0-SNAPSHOT.jar
```

集成测试使用真实 WS / gRPC 和 HTTP 模型 fixture；额外覆盖并发命令、事务回滚、任务抢占、旧执行者隔离、独立 JVM 强杀与文件数据库重开。Outbox 测试启动真实嵌入式 KRaft Kafka，模拟 ACK 后状态标记失败。Chromium 测试覆盖 IndexedDB、丢 ACK、浏览器刷新、服务重启和离线命令。

CI 还启动 MySQL 8.4 和 Redis，运行 Store 一致性、缓存缺口 / 失效回源及音频重放用例。真实供应商语音质量、实际麦克风及性能指标仍需真实设备和凭据验证。

## 持久化与重启恢复

直接用 `./scripts/dev.sh` / JAR 启动时默认使用文件型 H2，无需额外服务；根目录 Docker Compose 默认使用容器中的 MySQL、Redis 和 Kafka。裸 Java 启动可配置 MySQL：

```bash
export AGENT_DB_URL=jdbc:mysql://127.0.0.1:3306/stream_agent
export AGENT_DB_USER=stream_agent
export AGENT_DB_PASSWORD='本机数据库密码'
./scripts/dev.sh
```

需提前创建空数据库并授予建表及读写权限。Flyway 自动迁移。H2 文件用于单实例；跨节点部署需共享 MySQL 与 AudioStorage；Redis Streams 加速输出读取，不依赖原进程内推送。

可选启用 Kafka：

```bash
export AGENT_KAFKA_ENABLED=true
export AGENT_KAFKA_BOOTSTRAP_SERVERS=localhost:9092
./scripts/dev.sh
```

Topic 默认为 `agent.session.events.v1`，按生产环境策略提前创建。关闭 Kafka 不影响数据库任务恢复，Outbox 留存待发记录。可靠事件默认不清理；可选清理只删除已接收、已终止且满足播放 / Outbox 确认条件的连续前缀。已提供[停写窗口下的音频孤儿回收](docs/audio-gc.md)；在线GC仍未实现，需要监控磁盘占用。

浏览器首次创建 Session 并保存恢复凭据；匿名模式同源只允许一个标签页写入；认证模式按已验证账号限制写入者。未确认命令保存在 IndexedDB，重连原样重发。已接受任务在断线后继续执行。服务重启后，中断的模型任务会进入 `RECOVERY_REQUIRED`，页面提供“重新执行（新任务）”；此操作创建新 generation，不伪装为续接旧流。

Redis 可选配置：

```bash
export AGENT_REDIS_ENABLED=true
export AGENT_REDIS_HOST=127.0.0.1
export AGENT_REDIS_PORT=6379
./scripts/dev.sh
```

默认 `AGENT_AUDIO_BLOB_DIR=./data/audio`，该目录和数据库都需要保留。默认使用本地 / 共享持久卷，可显式切换[私有 S3 后端](docs/audio-storage.md)。Redis 可停止或清空，可靠日志仍在数据库中。`AGENT_OUTPUT_RETENTION_MS=0` 默认不清理，Redis 自身的 TTL 不影响可靠日志。

详见 [输出重放与 Redis Streams](docs/output-replay.md)。完整事务边界、状态机、重放与故障矩阵见 [消息顺序与重启恢复](docs/reliability.md)；逐次状态流转、执行尝试和恢复谱系见 [任务状态审计](docs/task-state-audit.md)。

| 路径 | 用途 |
|---|---|
| `src/main/proto/session.proto` | gRPC 双向流契约 |
| `src/main/java/org/streamagent/gateway/websocket/WebSocketConfig.java` | WS / gRPC 桥接和二进制音频头 |
| `src/main/java/org/streamagent/runtime/SessionRuntime.java` | 连接绑定、命令提交、持久事件补发 |
| `src/main/java/org/streamagent/infrastructure/persistence/` | 持久状态、事务及工具账本 |
| `src/main/java/org/streamagent/worker/execution/` | Worker执行、租约及Outbox投递 |
| `src/main/java/org/streamagent/worker/model/` | 模拟及兼容接口适配器 |
| `src/main/java/org/streamagent/gateway/admin/` | 管理HTTP入口、登录及CSRF |
| `src/main/java/org/streamagent/domain/admin/` | Agent配置、目录与审计 |
| `src/main/java/org/streamagent/worker/tools/examples/` | 默认关闭的业务参考适配器 |
| `frontend/` | React / assistant-ui 工作空间、消息与任务视图 |
| `src/main/resources/static/` | UI 控制器、IndexedDB 客户端、采集和 PCM 播放 |

当前 ASR 是整段识别，还没有 partial、VAD 自动打断。已实现工具 / MCP / 可选容器沙箱、Session 隔离的 RAG 与 Memory；已支持外部 JWT、内置账号、OIDC 授权码登录、组织角色、租户成员 / 角色 / 普通账号 / 共享知识库管理委派和 Session 资源隔离；已支持[本地账号一次性邀请](docs/account-invitations.md)，由管理员自行交付链接；邀请邮件投递、自助找回密码、生产目录生命周期联调与 S3 自动联合恢复仍待补齐；已补默认关闭的 [SCIM Users 同步](docs/scim-provisioning.md)，支持明确 subject 绑定的账号增停用、查询和 PATCH；已有可选的[身份源后台退出](docs/oidc-backchannel-logout.md)，不等同于 SCIM 或全局 SSO 退出；已有[停写窗口下的音频孤儿回收](docs/audio-gc.md)，在线 GC 和隔离副本最终销毁仍待补齐。目标系统见[架构方案](docs/architecture.md)，当前协议见[开发协议](docs/development.md)。

连接存活和背压已补齐：双向心跳、gRPC keepalive、手动流控、32 条 ACK 窗口、连接 / 队列 / 命令限额和重连退避。配置及验证边界见 [连接治理](docs/connection-governance.md)。

企业级演进的执行顺序见 [实施计划](docs/enterprise-roadmap.md)。执行 trace、持久任务指标、Prometheus 与观测栈配置见 [可观测性](docs/observability.md)；全局任务汇总默认关闭，启用需配置管理密钥。

分布式运行支持 all / gateway / runtime / worker 角色，内部 RPC 可启用 mTLS。源码镜像、Compose、多副本 Kubernetes 模板及故障语义见 [分布式部署](docs/distributed-deployment.md)。

私有知识与长期记忆按 Session 持久化；另有[租户共享知识库与 ACL 撤权](docs/shared-knowledge.md)，管理入口位于全局后台的组织页面，也可显式委派到聊天页的租户管理。Worker 支持中英文 BM25 召回、有界上下文及来源追溯。API、配额、TTL 和能力边界见 [RAG 与 Memory](docs/rag-memory.md)。

受控工具规划、持久调用台账、MCP Streamable HTTP 与可选 Python 容器沙箱见 [工具 / MCP / Sandbox](docs/tools-mcp-sandbox.md)。这些执行能力默认关闭，按服务器允许列表和预算开启；不会授予模型任意宿主执行权限。

召回质量评测、只读工具重试及持久 token 预算的参数和边界见 [执行控制说明](docs/execution-controls.md)。

JWT 身份、租户 / 用户绑定、权限工具裁剪、结果校验及用户上下文见 [身份与租户隔离](docs/security-tenancy.md)。

数据库与本地音频可使用[加密备份和隔离恢复工具](docs/database-recovery.md)，支持内容指纹、音频引用、旧运行状态隔离与恢复缓存命名空间。当前不自动开放恢复库或执行生产切换。
