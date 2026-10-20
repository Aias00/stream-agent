# P0 开发协议

这是当前运行代码的协议，尚未达到架构文档中的持久会话及生产音频协议。

## 连接与控制

连接 `ws://127.0.0.1:8080/ws`。每个 WS 对应一条内部 gRPC Connect RPC，不支持同会话重连恢复。浏览器同源检查仅适用于开发隔离，不替代身份认证。

上行 JSON 示例：

```json
{"type":"text.submit","request_id":"unique-request-id","text":"你好"}
```

```json
{"type":"interrupt","generation_id":"从 generation.started 事件获取"}
```

```json
{"type":"audio.end"}
```

```json
{"type":"heartbeat"}
```

下行字段为 `type`、`generation_id`、`seq`、`text`、`request_id`。事件类型包括 generation.started、text.delta、text.final、generation.completed、generation.cancelled、transcript.final、request.duplicate、error。seq 是当前回复的瞬时顺序标识，不是持久重放游标。收到 cancellation 确认后该 generation 不再输出。客户端本地打断后也需过滤确认前已在途的旧帧。

文字 request_id 必填，text 为 1–4000 UTF-16 code units；最近 256 个 request_id 在单连接内去重。重复输入返回 request.duplicate，不重放原回复。interrupt 对已结束或未知 generation 不做操作。

## 音频

P0 使用裸 PCM Binary 消息：16 kHz、PCM16、小端、单声道；建议每消息 640 B / 20 ms，消息最大 6400 B。发送 audio.end 后模拟 ASR 返回字节数，并触发模拟回复。单次输入最大 960000 B / 30 秒；超限丢弃本轮已缓冲字节计数并报告 error，客户端应停止采集。

当前没有架构文档中的 40 B 音频头、服务端 TTS 音频输出或 codec 协商。升级此协议必须增加版本协商，再同步升级客户端。

## 生命周期与限制

两分钟无上行消息触发超时；网页每 15 秒发送应用心跳。断开 WS 会取消内部 RPC 并停止模拟任务。出站队列最多 128 个事件，输入 Runtime 待处理队列最多 128 项，达到上限终止连接，而非无限积压。

Runtime 为每条连接分配一个串行调度线程。这是便于验证取消和顺序的 P0 实现；高连接数部署前需改为共享、有界的分片调度，并增加全局连接准入。

## 验证

`mvn test` 启动随机 HTTP / gRPC 端口，使用 JDK WebSocket 客户端执行端到端测试。前端脚本可用 `node --check src/main/resources/static/app.js` 和 `node --check src/main/resources/static/pcm-worklet.js` 检查语法。麦克风权限、实际采样及浏览器朗读还需浏览器人工验证。
