# Stream Agent

实时语音文字 Agent 的 Java 基础实现。浏览器 WebSocket → Java 网关 → gRPC 双向流 → 会话 Runtime，目前使用模拟模型，无需模型密钥即可验证协议和打断。

## 本地运行

依赖 Java 21、Maven 3.9+。首次构建需要下载 Maven Central 依赖。

```bash
./scripts/dev.sh
```

访问 <http://127.0.0.1:8080>，输入文字查看流式回复；生成过程中可打断或发送新输入。点击录音允许麦克风权限，结束后显示收到的 PCM 字节数。可选浏览器朗读最终回复。

```bash
# macOS Homebrew 的 Java 尚未加入 PATH 时
export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
mvn test
mvn package
java -jar target/stream-agent-0.1.0-SNAPSHOT.jar
```

HTTP 默认监听 `127.0.0.1:8080`，内部 gRPC 默认监听 `127.0.0.1:9090`。可用 `--server.port=8081 --agent.grpc.port=9091` 覆盖。默认仅供本机开发，无登录、持久存储或多租户授权，不应直接暴露公网。

## 已实现与边界

- 真实 WebSocket / gRPC 双向网络链路；每条连接独立会话状态。
- 模拟 LLM 定时增量输出；generation 标识、取消确认、新输入取消旧回复。
- AudioWorklet 采集 16 kHz / PCM16 little-endian / 单声道音频，20 ms 分片。
- 模拟 ASR 返回音频字节数，不识别实际语音；浏览器朗读是演示辅助，不是服务端 TTS。
- 消息大小、音频总量、RPC 待处理队列及 WS 下行队列有限制；慢消费者关闭，非完整生产 credit 机制。
- 最近 256 个文字 request_id 在当前连接内去重；断线自动重连，但不恢复活动任务及历史。
- 集成测试使用真实 HTTP WebSocket 和本机 gRPC，验证流式回复、取消后无输出、重复请求、音频路径和连接隔离。

尚未实现真实 ASR / LLM / TTS 适配、服务端音频输出、VAD 自动打断、数据库、Outbox / Kafka、持久恢复、工具与 RAG。这些按[架构方案](docs/architecture.md)的 P1–P4 推进。

## 代码入口

| 路径 | 用途 |
|---|---|
| `src/main/proto/session.proto` | gRPC 双向流契约 |
| `src/main/java/org/streamagent/WebSocketConfig.java` | WS → gRPC 桥接 |
| `src/main/java/org/streamagent/SessionRuntime.java` | 会话状态、模拟模型、取消 |
| `src/main/java/org/streamagent/GrpcTransport.java` | 内部 RPC 服务和通道生命周期 |
| `src/main/resources/static/` | 文字界面、麦克风采集、浏览器朗读 |

P0 WS 协议细节见[开发协议](docs/development.md)。架构方案描述目标系统，开发协议描述当前实际行为。
