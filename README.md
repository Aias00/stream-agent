# Stream Agent

实时语音文字 Agent 的 Java 实现：浏览器 WebSocket → Java 网关 → gRPC 双向流 → 会话 Runtime → 可替换模型接口。支持无密钥模拟模式，以及 OpenAI 兼容的流式 Chat Completions、语音转写和语音合成。

前端使用 React、TypeScript、Vite 和 assistant-ui，提供新建对话、历史切换、本地重命名、流式 Markdown 聊天、任务记录、失败重试和恢复提示；详情展示实际执行步骤、Token 用量、工具记录和 RAG 来源。页面继续复用原持久客户端，构建后随 Java JAR 提供，无需额外 Node 服务。开发与协议适配见 [前端说明](docs/frontend.md)，第三方归属见 [开源许可说明](THIRD_PARTY_NOTICES.md)。

新增独立[管理后台](docs/admin-console.md)：配置多个 Agent 的提示词、工具和预算，管理租户配额、用户权限上限与允许的 Agent，查看操作审计。后台默认关闭；需配置本机生成的私有管理密钥后启用，没有默认密码。每个对话固定绑定一个 Agent，各 Agent 共用部署的模型供应商，运行中的任务保持自己的执行配置。

后台现可配置[组织成员与角色](docs/security-tenancy.md#组织成员与角色)，按租户分配 scope 与 Agent 范围。角色授权与已验证身份、逐用户上限取交集；停用成员或改变角色授权会取消相关任务并隔离旧连接。可先配置成员后启用校验，或在完成配置后开启 `AGENT_ORGANIZATION_REQUIRE_MANAGED=true` 拒绝未知租户。支持[内置账号密码](docs/user-login.md)与[企业 OIDC 登录](docs/oidc-login.md)，两种入口可明确绑定同一应用账号；目标生产身份源仍需配置与验收。

可选 [SCIM Users 同步](docs/scim-provisioning.md)默认关闭，使用独立租户凭据和显式 OIDC subject 扩展，支持账号新建、增停用、删除、分页查询及原子 PATCH。同步服务只能维护自己创建的普通账号，不接管已有手工账号；目标企业目录的字段映射与批量同步仍需联调。

支持[租户管理员委派](docs/tenant-administration.md)：全局管理员分别指定成员、角色、账号、已有密码重置和审计能力及授权上限。受委派成员只能维护范围内的普通用户，管理员及其关联角色受保护；创建 / 重置强制改密，受共享限流和事务复核约束。企业绑定、配额和再次委派仍由全局后台管理。

连接维护已改为有界批量检查与续租，空闲连接跳过事件读取。M4 Pro 本机隔离 MySQL / Redis、认证及 fake 模型部署完成 [5 万连接短时验证](docs/local-50k-pool-fix.md)；配置、历史实测与验收边界见[连接容量验证](docs/capacity.md)。生产多副本与长期稳定性仍需目标环境验收。

本地从零开始的环境隔离、分档压测、验收与清理步骤见[本地压测操作手册](docs/local-load-testing.md)。

后端按 Gateway、Runtime、Worker、共享业务与基础设施分包，入口、依赖约束及代码位置见[后端目录与角色边界](docs/backend-packages.md)。

后续 [10 万连接压测](docs/local-100k-results-20261023.md)未通过。已修复压测器遗漏服务端心跳探针回复的缺陷；按页面协议及默认 15 秒主动心跳重测，完成 6 万 / 120 秒，最高采样 64703 时出现缓存超时与不可用保护。旧实验最高采样 8 万，不能当作稳定容量或峰值；各轮现场及数据库备份均已保留。

[缓存隔离修复后复测](docs/local-100k-cache-isolation-20261024.md)完成 6 万 / 120 秒，最高采样 61993 时因续租 SQL 超时停止，10 万仍未通过；[1 万功能回归](docs/local-10k-cache-isolation-20261024.md)覆盖任务、重连与 Redis 停机恢复。两轮现场与备份均保留。

此前原生服务复测完成 **8 万连接保持 180 秒**，10 万仍未通过；各轮最高采样为 96216。增加至 8 Gateway / 4 Runtime 后仍因心跳链路超时失败，不能把采样峰值当作稳定容量。详见[最新容量结论](docs/capacity.md#最新容量结论2026-10-24-utc)及[扩展拓扑报告](docs/local-100k-expanded-roles-20261024.md)。

进一步[诊断对照](docs/local-tcp-path-diagnosis-20261024.md)已在无业务依赖的纯 TCP 测试中复现容器/VM 到 Mac 的传输退化；具体底层组件尚未确认，现阶段不能据此判定服务或机器的绝对容量上限。

[全 Linux 容器复测](docs/local-linux-capacity-20261024.md)：24GiB VM、4 Gateway / 2 Runtime / 2 Worker已完成 **10万连接保持600秒**；随后活动阶段Worker获取JDBC连接超时，整轮未通过，任务与重连仍待验收。现场、数据库及可取得的转储均保留。

工具调用受数据库共享的集群、租户及工具名并发许可约束，Worker 扩容不扩大统一配置的额度；默认分别为 32 / 4 / 8。满额时有界失败，只读重试在退避期间释放许可，写调用不自动重试，见[工具并发准入](docs/tools-mcp-sandbox.md#跨-worker-并发准入)。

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

Topic 默认为 `agent.session.events.v1`，按生产环境策略提前创建。关闭 Kafka 不影响数据库任务恢复，Outbox 留存待发记录。可靠事件默认不清理；可选清理只删除已接收、已终止且满足播放 / Outbox 确认条件的连续前缀。Blob GC 仍未实现，需要监控磁盘占用。

浏览器首次创建 Session 并保存恢复凭据；匿名模式同源只允许一个标签页写入；认证模式按已验证账号限制写入者。未确认命令保存在 IndexedDB，重连原样重发。已接受任务在断线后继续执行。服务重启后，中断的模型任务会进入 `RECOVERY_REQUIRED`，页面提供“重新执行（新任务）”；此操作创建新 generation，不伪装为续接旧流。

Redis 可选配置：

```bash
export AGENT_REDIS_ENABLED=true
export AGENT_REDIS_HOST=127.0.0.1
export AGENT_REDIS_PORT=6379
./scripts/dev.sh
```

默认 `AGENT_AUDIO_BLOB_DIR=./data/audio`，该目录和数据库都需要保留。默认使用本地 / 共享持久卷，可显式切换[私有 S3 后端](docs/audio-storage.md)。Redis 可停止或清空，可靠日志仍在数据库中。`AGENT_OUTPUT_RETENTION_MS=0` 默认不清理，Redis 自身的 TTL 不影响可靠日志。

详见 [输出重放与 Redis Streams](docs/output-replay.md)。完整事务边界、状态机、重放与故障矩阵见 [消息顺序与重启恢复](docs/reliability.md)。

| 路径 | 用途 |
|---|---|
| `src/main/proto/session.proto` | gRPC 双向流契约 |
| `src/main/java/org/streamagent/WebSocketConfig.java` | WS / gRPC 桥接和二进制音频头 |
| `src/main/java/org/streamagent/SessionRuntime.java` | 连接绑定、命令提交、持久事件补发 |
| `src/main/java/org/streamagent/durable/` | 事务、任务 Worker、执行隔离、Outbox relay |
| `src/main/java/org/streamagent/model/` | 模拟及兼容接口适配器 |
| `src/main/java/org/streamagent/admin/` | Agent 配置、管理登录 / CSRF、目录与审计 |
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
