# Stream Agent

实时语音与文字 Agent 的架构设计项目。

完整方案见 [实时语音文字 Agent 架构方案](docs/architecture.md)，包含 WebSocket、gRPC、Kafka 的职责、协议、打断与恢复机制、技术选型、实施阶段和验收条件。

当前交付为架构方案，尚未实现服务或接入真实模型。默认采用 Java 服务端、浏览器客户端及可替换的 ASR / LLM / TTS 供应商。
