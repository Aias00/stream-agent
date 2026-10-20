# Stream Agent

实时语音文字 Agent 的 Java 实现：浏览器 WebSocket → Java 网关 → gRPC 双向流 → 会话 Runtime → 可替换模型接口。支持无密钥模拟模式，以及 OpenAI 兼容的流式 Chat Completions、语音转写和语音合成。

## 本地运行

依赖 Java 21、Maven 3.9+。首次构建需要下载 Maven Central 依赖。

```bash
./scripts/dev.sh
```

访问 <http://127.0.0.1:8080>。输入文字查看流式回复，生成中可打断；点击录音允许麦克风权限，结束后发送识别。默认模拟模式，不调用外部接口。状态栏显示当前模式。

HTTP 默认仅监听 `127.0.0.1:8080`，内部 gRPC 仅监听 `127.0.0.1:9090`。端口被占用时：

```bash
./scripts/dev.sh -Dspring-boot.run.arguments="--server.port=18080 --agent.grpc.port=19090"
```

默认仅供本机开发；会话以恢复凭据校验，还未接入账号和多租户授权。首次启动由 Flyway 建表，文件数据库保存在 `data/`。请保留该目录以便重启恢复。

## 接入 OpenAI 兼容服务

```bash
cp .env.example .env
# 编辑 .env，填入本机密钥、接口地址和供应商支持的模型名。
./scripts/dev.sh
```

`.env` 已从 Git 排除，启动脚本会加载它。也可以直接设置同名环境变量后启动。修改配置需重启服务。使用打包 JAR 时需自行导出环境变量，JAR 不自动读取 `.env`。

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

## 已实现

- 真实 WebSocket / gRPC 双向网络链路；持久 Session、Run、Step、Event，任务执行独立于连接。
- 文字增量、最终结果、generation 取消；打断取消上游 HTTP 流，断连则继续执行已接受任务。
- 从数据库恢复最近 10 个成功轮次、最多 16000 字符上下文；失败及取消不进入历史。
- AudioWorklet 采集 16 kHz PCM16，上传 20 ms 分片；结束录音后封装 WAV 请求 ASR。
- LLM 稳定分句后串行调用 TTS，PCM 帧携带 generation / segment / chunk / pts；浏览器排队播放，打断即清空。
- TTS 按音频时长节奏下发；HTTP 任意分块跨越 PCM sample 时重组，播放积压超过 2 秒终止本轮。
- IndexedDB 发件箱、client_seq、持久 command_id 去重；ACK 丢失原样重发，输入缺口和内容冲突明确拒绝。
- 事务内分配 server_seq，界面状态与游标原子保存；刷新及断线补发持久事件。
- Worker 租约和 execution_epoch 隔离旧执行者；CREATED 重启后继续，过期 RUNNING 标记为需要显式重试。
- 同事务 Outbox，可选 Kafka relay，Broker ACK 后标记、失败重试；输入 / 输出及模型处理均有上限。
- 不向页面暴露密钥、供应商错误正文或完整上游配置。

模拟模式不识别真实语音，也不产生服务端语音。真实 TTS 使用页面的“启用语音播放”授权播放；重连不会重播旧音频。

## 验证与代码

```bash
# macOS Homebrew 的 Java 尚未加入 PATH 时
export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
mvn verify
node --check src/main/resources/static/app.js
node --check src/main/resources/static/pcm-worklet.js
node --check src/main/resources/static/durable-client.js
npm ci
npx playwright install chromium
npm run test:browser
java -jar target/stream-agent-0.1.0-SNAPSHOT.jar
```

集成测试使用真实 WS / gRPC 和 HTTP 模型 fixture；额外覆盖并发命令、事务回滚、任务抢占、旧执行者隔离、独立 JVM 强杀与文件数据库重开。Outbox 测试启动真实嵌入式 KRaft Kafka，模拟 ACK 后状态标记失败。Chromium 测试覆盖 IndexedDB、丢 ACK、浏览器刷新、服务重启和离线命令。

CI 还启动 MySQL 8.4，运行同一套 Store 一致性用例。真实供应商语音质量、实际麦克风及性能指标仍需真实设备和凭据验证。

## 持久化与重启恢复

默认使用文件型 H2，无需额外服务。可配置 MySQL：

```bash
export AGENT_DB_URL=jdbc:mysql://127.0.0.1:3306/stream_agent
export AGENT_DB_USER=stream_agent
export AGENT_DB_PASSWORD='本机数据库密码'
./scripts/dev.sh
```

需提前创建空数据库并授予建表及读写权限。Flyway 自动迁移。H2 文件用于单实例；共享 MySQL 的多实例部署还需要补齐跨节点瞬时音频 / delta 路由。

可选启用 Kafka：

```bash
export AGENT_KAFKA_ENABLED=true
export AGENT_KAFKA_BOOTSTRAP_SERVERS=localhost:9092
./scripts/dev.sh
```

Topic 默认为 `agent.session.events.v1`，按生产环境策略提前创建。关闭 Kafka 不影响数据库任务恢复，Outbox 留存待发记录。数据保留期清理器尚未实现，需要监控数据库占用。

浏览器首次创建 Session 并保存恢复凭据；同源只允许一个标签页写入。未确认命令保存在 IndexedDB，重连原样重发。已接受任务在断线后继续执行。服务重启后，中断的模型任务会进入 `RECOVERY_REQUIRED`，页面提供“重新执行（新任务）”；此操作创建新 generation，不伪装为续接旧流。

完整事务边界、状态机、重放与故障矩阵见 [消息顺序与重启恢复](docs/reliability.md)。

| 路径 | 用途 |
|---|---|
| `src/main/proto/session.proto` | gRPC 双向流契约 |
| `src/main/java/org/streamagent/WebSocketConfig.java` | WS / gRPC 桥接和二进制音频头 |
| `src/main/java/org/streamagent/SessionRuntime.java` | 连接绑定、命令提交、持久事件补发 |
| `src/main/java/org/streamagent/durable/` | 事务、任务 Worker、执行隔离、Outbox relay |
| `src/main/java/org/streamagent/model/` | 模拟及兼容接口适配器 |
| `src/main/resources/static/` | IndexedDB 客户端、采集和 PCM 播放 |

当前 ASR 是整段识别，还没有 partial、VAD 自动打断。工具与 RAG、保留窗口过期后的快照切换、账号多租户、跨节点瞬时推流尚未实现。目标系统见[架构方案](docs/architecture.md)，当前协议见[开发协议](docs/development.md)。
