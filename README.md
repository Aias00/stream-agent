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

默认仅供本机开发，尚无登录或多租户授权。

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

- 真实 WebSocket / gRPC 双向网络链路，每条连接独立状态和多轮历史。
- 文字增量、最终结果、generation 取消；断连和打断会取消上游 HTTP 流。
- 最近 10 个完整轮次、最多 16000 字符上下文；只提交成功轮次，失败及取消不进入历史。
- AudioWorklet 采集 16 kHz PCM16，上传 20 ms 分片；结束录音后封装 WAV 请求 ASR。
- LLM 稳定分句后串行调用 TTS，PCM 帧携带 generation / segment / chunk / pts；浏览器排队播放，打断即清空。
- TTS 按音频时长节奏下发；HTTP 任意分块跨越 PCM sample 时重组，播放积压超过 2 秒终止本轮。
- 最近 256 个 request_id 连接内去重；输入 / 输出队列、消息、音频、模型回复均有上限；轮次总期限 90 秒。
- 不向页面暴露密钥、供应商错误正文或完整上游配置。

模拟模式不识别真实语音，也不产生服务端语音。页面可选的“浏览器朗读”仅作演示辅助，启用服务端 TTS 后会自动禁用。

## 验证与代码

```bash
# macOS Homebrew 的 Java 尚未加入 PATH 时
export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
mvn verify
node --check src/main/resources/static/app.js
node --check src/main/resources/static/pcm-worklet.js
java -jar target/stream-agent-0.1.0-SNAPSHOT.jar
```

集成测试使用真实 WS / gRPC 及本地 HTTP fixture，覆盖模拟链路、连接隔离、音频转写、SSE、分句 TTS、PCM 帧、历史、错误脱敏、截断流及 LLM / TTS 上游取消。浏览器麦克风权限、实际播放、识别准确率及供应商兼容性需要实际设备和凭据验证。GitHub Actions 执行构建和脚本语法检查。

| 路径 | 用途 |
|---|---|
| `src/main/proto/session.proto` | gRPC 双向流契约 |
| `src/main/java/org/streamagent/WebSocketConfig.java` | WS / gRPC 桥接和二进制音频头 |
| `src/main/java/org/streamagent/SessionRuntime.java` | 会话、历史、分句、背压和取消 |
| `src/main/java/org/streamagent/model/` | 模拟及兼容接口适配器 |
| `src/main/resources/static/` | 网页、采集和 PCM 播放 |

当前 ASR 是整段识别，还没有 partial、VAD 自动打断。数据库、Outbox / Kafka、断线历史恢复、工具与 RAG 也尚未实现。目标系统见[架构方案](docs/architecture.md)，当前协议见[开发协议](docs/development.md)。
