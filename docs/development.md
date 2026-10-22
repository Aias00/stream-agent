# 当前开发协议

输出重放与 Redis 设计见 [可靠输出日志](output-replay.md)。消息顺序、事务及恢复机制见 [消息顺序与重启恢复](reliability.md)。本次升级需要客户端与服务端同步更新，不再接受旧的无会话 / 无序号命令。

## 1. 会话与连接

`POST /api/sessions`：

```json
{"client_stream_id":"浏览器生成的 UUID"}
```

启用认证时先用 `GET /api/identity` 验证当前 `Authorization: Bearer <JWT>`，创建 Session 也使用该 JWT。返回 session_id、resume_token、client_stream_id 和 agent_id。客户端将它们保存到 IndexedDB，凭据只保存在本机，不放 URL。

连接 `/ws` 后第一条消息：

```json
{"type":"session.resume","session_id":"...","resume_token":"...","client_stream_id":"...","last_server_seq":0,"identity_token":"Bearer 当前有效JWT"}
```

启用认证时服务端同时校验当前 JWT 与 Session 所有者，刷新该所有者的权限；然后校验恢复凭据，递增 connection_epoch，按序补发历史；追上连接建立时的高水位后发送 session.ready，携带 expected_client_seq。之后客户端重发未确认命令。同一权限的重连会隔离旧连接而不取消任务；当前 JWT 缩小权限时沿身份刷新逻辑取消活动任务并 fence 旧输出。

`GET /api/sessions/{id}` 返回任务快照，Header 使用 `Authorization: Bearer <resume_token>` 和 `X-Client-Stream: <client_stream_id>`；启用认证还必须携带 `X-Identity-Token: Bearer <当前JWT>`。快照包含 server_seq、expected_client_seq 和最近 20 个任务；浏览器正常恢复使用事件重放。

`GET /api/sessions/{id}/runs/{run}/steps` 使用相同 Header，并要求 `runs:read`，返回该会话 / 任务的持久步骤：`step_key`、`status`、`started_at`、`finished_at`、`updated_at`。时间单位为 epoch ms，未结束的 `finished_at=0`。跨会话的 Run 不返回记录，不泄漏执行内部数据。

认证客户端只持有 resume_token 时不再放行。账号分区、退出及旧数据 owner 验证迁移见[多用户隔离](user-isolation.md)。

## 2. 持久命令

```json
{"type":"text.submit","command_id":"UUID","client_seq":1,"text":"你好"}
```

```json
{"type":"interrupt","command_id":"UUID","client_seq":2,"generation_id":"目标任务 UUID"}
```

```json
{"type":"run.retry","command_id":"UUID","client_seq":3,"run_id":"需要重新执行的旧任务 UUID"}
```

最近一次发送没有 ACK 时，必须使用原 ID、序号、内容重发。command.ack 返回 command_id、run_id、expected_client_seq；text 为 accepted 或 duplicate。持久接受成功后才返回 ACK。命令错误返回 command.nack，包括 sequence_gap、sequence_conflict、command_conflict、stale_connection 等原因及期望序号。

可安全处理的拒绝还携带原 command_id、当前 connection_epoch 和 `state.not_accepted=true`，表示 Runtime 已在失败事务之后重新检查该命令 ID 未持久化、序号仍未消费。仅当前连接、当前队首且序号完全匹配时，浏览器才允许用户显式修正文字或丢弃被拒绝命令；修正使用新 ID，保留该未消费序号。只有后续命令均明确从未发送时，丢弃操作才可前移其序号。旧数据发送状态不明、ACK 丢失或协议冲突均只保留原命令并重试确认，不自动删除或重编号。

文字为非空、最多 4000 UTF-16 code units；command_id 最多 64 字符。Session 固定一个输入流，序号从 1 连续递增。相同 command_id 修改内容会被拒绝，不能用来覆盖任务。

新文字、音频完成或 retry 都会取消该 Session 尚未完成的旧任务。interrupt 对已结束或不存在的目标不做操作，但命令本身仍按序接受。heartbeat 为非持久活性探测，不占序号。

## 3. 音频

上传流程：非持久 `audio.start` → PCM Binary 分片 → 持久 `audio.end` 命令。

```json
{"type":"audio.start"}
```

```json
{"type":"audio.end","command_id":"UUID","client_seq":4}
```

输入固定 16 kHz / PCM16 / little-endian / mono，建议 640 B / 20 ms，每消息最多 6400 B，单轮最多 960000 B。audio.start 重置当前连接的未提交音频；失败后重新上传整段。客户端结束录音时先将完整 PCM 与命令保存到 IndexedDB，服务端将 PCM 与 Run 同事务提交后确认。上传分片本身没有逐片可靠 ACK。

兼容模式封装 WAV 后调用 `/audio/transcriptions`，暂不产生 partial；模拟模式只返回字节数。

输出为 v2 的 72 B 网络字节序头 + PCM payload：

| 字段 | 宽度 | 当前定义 |
|---|---|---|
| version / kind / flags | u8 / u8 / u16 | 2 / 2 / 0 |
| generation UUID | 16 B | 必须匹配当前播放任务 |
| segment_seq / chunk_seq | u32 / u32 | 片段序号；chunk 每段从 0 开始 |
| pts_ms | u64 | 当前 generation 累计音频时间 |
| payload_length | u32 | PCM 字节数 |
| server_seq / output_seq | u64 / u64 | Session 交付游标 / generation 输出序号 |
| event_id | 16 B UUID | 重放时保持不变 |

输出 PCM16 little-endian / mono / 24000 Hz，单帧最多 4800 B。HTTP 任意分块跨越 sample 时会补齐；结束仍有残缺 sample 则失败。分句按标点或 120 字符触发，串行合成并按音频时长节奏发送。客户端保存后发送 event.ack，网关窗口为 32 条未确认事件；播放调度窗口约 1 秒，剩余音频保存在 IndexedDB。

音频正文先保存 Blob 后写入可靠日志，重连补发尚未接收的帧。已接收但未播放的帧从 IndexedDB 恢复；刷新后需要用户点击启用音频。主动停止不会误报为已经播放。

## 4. 事件

JSON 公共字段：type、session_id、run_id / generation_id、event_id、server_seq、output_seq、business_seq、seq、text、command_id、connection_epoch。seq 为兼容字段，逐片输出与 output_seq 一致；server_seq 为持久 Session 连续游标，business_seq 为 Kafka 业务事件连续序号。

持久事件：run.created、generation.started、transcript.final、text.final、generation.completed / cancelled / failed、run.recovery_required。text.delta 和音频也是可靠日志内容，带有 server_seq / output_seq；控制包的 server_seq 为 0。

客户端把事件应用和游标保存放入一个 IndexedDB 事务，重复事件跳过，缺口重新连接补发。默认不清理可靠日志。启用保留期后仅清理已确认前缀，过期游标收到 recovery.gap 快照。run.recovery_required 表示在途任务租约过期，不能精确续流；run.retry 会创建新任务。

确认包：`{"type":"event.ack","server_seq":108}`；正常播放完成：`{"type":"playback.ack","generation_id":"...","output_seq":12}`；主动放弃播放：`{"type":"playback.ack","generation_id":"...","discarded":true}`。确认包不占命令序号。服务端校验连接 epoch 和确认上界，播放与丢弃分开记录。

`GET /api/config` 返回 mode、server_tts、audio_sample_rate、audio_protocol_version 、replay_enabled 和 transport 连接参数，不返回模型密钥或 Base URL。

## 5. 模型、资源与验证

模型兼容契约仍为 Chat Completions SSE、WAV transcription multipart、PCM speech。截断流、HTTP 错误、超时会使任务失败，供应商错误正文不传到页面。模型阶段、最终历史和任务状态已落库；只从成功任务重建模型上下文。

WS / RPC 显式队列默认 128 项 / 4 MiB；Worker 本实例最多 16 个活动任务，回复最多 16000 字符、音频最多 120 秒。生成阶段总时限 90 秒，ASR 另有 25 秒上限。网页每 15 秒经 Runtime 探测心跳，45 秒无匹配 pong 重连；Runtime 在会话就绪后也每 15 秒下发 `heartbeat.ping`，网页通过消息回调立即回应，避免后台定时器节流造成误断线。服务端上行空闲超时仍为 45 秒，事件 ACK 30 秒无进展关闭。gRPC 配置 30 秒 keepalive / 10 秒响应超时，双向手动流控。连接限额、命令令牌桶和指数退避见 [连接治理](connection-governance.md)。慢连接可以断开并补发持久事件，不再用断连取消任务。

运行 `mvn verify`，以及 `npm ci && npx playwright install chromium && npm run test:browser`。CI 使用 MySQL 服务执行 Store 契约，并运行真实嵌入式 Kafka 和 Chromium 恢复测试；具体测试证据见 reliability.md。

## 6. 可观测性

新增 `/api/sessions/{id}/metrics` 会话指标接口与受管理密钥保护的 `/api/admin/tasks/summary`。Actuator 提供 health / prometheus，V3 迁移保存 traceparent 与任务时间和输出量。配置、指标聚合规则和本机观测栈见 [可观测性](observability.md)。

## 7. RAG 与 Memory

V4 增加 Session 隔离的知识文档 / 分块、长期事实与 Run context provenance。Worker 自动在 LLM 前构建有界上下文；文档与记忆读写使用会话凭证。协议、配额、TTL 与删除语义见 [RAG 与 Memory](rag-memory.md)。

## 8. 工具执行

工具默认关闭；启用后在同一条流式 Chat Completions 请求中自动选择回答或工具调用。无需工具只发一次请求；需要工具则收齐并校验调用参数，按服务端允许列表执行，将结果回填后继续流式回答。V5 保存调用台账，工具进度进入可靠事件日志。MCP 和容器 Sandbox 的开启条件、协议子集及副作用边界见 [工具 / MCP / Sandbox](tools-mcp-sandbox.md)。
