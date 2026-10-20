# 当前开发协议

本文描述运行代码；生产目标、持久恢复及后续流式 ASR 见架构方案。

## 连接与控制

连接 `ws://127.0.0.1:8080/ws`。每个 WS 对应一条内部 gRPC Connect RPC。会话历史保存在当前连接内，断线会取消运行且清空历史。浏览器同源检查仅用于开发，不替代身份认证。

上行 JSON：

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

下行 JSON 字段：`type`、`generation_id`、`seq`、`text`、`request_id`。事件包括 generation.started、text.delta、text.final、generation.completed、generation.cancelled、generation.failed、transcript.final、request.duplicate、error。

文字或音频提交后先发 generation.started；音频再发 transcript.final，然后输出回复。seq 是当前 generation 的瞬时顺序标识，不是持久游标。收到取消确认后该 generation 不再输出；客户端本地打断还须过滤确认前在途的旧帧并清空播放队列。

文字 request_id 必填，text 为 1–4000 UTF-16 code units。最近 256 个 ID 连接内去重，重复输入返回 request.duplicate，不重放旧输出。interrupt 对已结束或未知 generation 不做操作。新文字输入取消在途识别 / 回复，并清空尚未提交的音频。

## 音频输入与输出

上行仍为裸 PCM Binary：16 kHz、PCM16、小端、单声道；建议 640 B / 20 ms，单消息最大 6400 B，单轮最大 960000 B / 30 秒。结束录音后发 audio.end。超限后整轮丢弃直到 audio.end，避免把剩余片段作为完整语音识别。

compatible 模式将输入封装 WAV，上传 `/audio/transcriptions`，不产生 partial。fake 模式只返回字节数。

下行音频为 40 B 网络字节序头 + PCM payload：

| 字段 | 宽度 | 含义 |
|---|---|---|
| version / kind / flags | u8 / u8 / u16 | 当前 1 / 2 / 0 |
| generation UUID | 16 B | 过期 generation 不得播放 |
| segment_seq / chunk_seq | u32 / u32 | 句段序号；chunk 在每段重新从 0 编号 |
| pts_ms | u64 | 当前 generation 内累计音频时间 |
| payload_length | u32 | 紧随头部的 PCM 字节数 |

PCM 固定为 little-endian / mono / 24000 Hz，单帧最多 4800 B。一个 WS 应用消息对应一帧。HTTP TTS 返回奇数字节分块时跨块补齐 sample；最终仍有残缺 sample 则失败。供应商必须确实提供该 PCM 格式，不能把 MP3 字节直接当 PCM 播放。

服务端分句规则为中文 / 英文终止标点、分号、换行或最多 120 UTF-16 code units，末尾文本统一 flush。每次只提交未合成文本，串行合成确保顺序。按音频时长节奏发送，用浏览器 2 秒队列上限兜底；尚非完整播放 ACK / credit 闭环。

`GET /api/config` 仅返回 mode、server_tts、audio_sample_rate，不返回凭据及 Base URL。

## 模型接口和故障

SSE 支持 `choices[0].delta.content` 与 `[DONE]` / `finish_reason=stop`。未收到正常结束标记、上游 HTTP 错误或截断均产生 generation.failed；不自动重试已输出部分内容的请求。上游错误正文不透传客户端。

ASR 超时 20 秒、chat / TTS 无响应超时 15 秒，输出停滞 60 秒，整轮总时限 90 秒。TTS 错误会使整轮失败，客户端清空剩余音频。已输出的字幕仍可见，但失败轮次不写入下一轮上下文。

只在 generation.completed 前提交完整 user / assistant 对；最多保留 10 轮，且合计最多 16000 字符。超大单轮不保留。取消 / 失败的部分内容不进入历史，客户端播放状态尚不回写上下文。

## 资源及验证

两分钟无上行触发超时，网页每 15 秒发心跳。WS 输出队列 128 项、Runtime 待处理队列 128 项，超限终止连接。模型响应逐项处理；回复最多 16000 字符，音频总量最多 120 秒，同时受 90 秒轮次期限约束。每连接仍使用一个串行调度线程，高连接数部署前需要共享分片调度和全局准入。

`mvn verify` 使用随机端口执行模拟模式及兼容模式的真实网络集成测试。兼容模式测试服务返回合成 SSE / PCM 数据，不代表真实供应商或语音质量已经验证。浏览器实际录音、权限与播放仍需人工验证。
