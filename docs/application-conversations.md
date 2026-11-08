> WP3–WP6 已补源码首版，新增模式与限制以[会话增强指南](conversation-extensions.md)为准；下文的“首版”特指 WP1/WP2，旧配置行为保持不变。

# 应用持久会话与显式语音策略

源码首版：V70 `application_conversations`。这是独立的 Conversation 契约，复用原生 Session/Run、历史、工具台账与持久事件。新增能力默认关闭；数据库迁移不代表运行实例已启用。v1/v2 Task 零历史与旧语音行为不变。

[OpenAPI](api/conversations-openapi.json) · [六工作包与验收](conversation-platform-work-packages.md) · [后端示例](../examples/conversations/demo.py)

## 启用与范围

```dotenv
AGENT_AUTH_ENABLED=true
AGENT_API_ENABLED=true
AGENT_API_CONVERSATIONS_ENABLED=true
```

管理发布还需按[管理后台](admin-console.md)启用控制台和管理鉴权。生产使用 HTTPS；仅显式开发模式允许 `AGENT_API_ALLOW_INSECURE_LOOPBACK=true`。全部参与角色需要统一升级、使用相同功能开关、来源配置和数据库。H2 文件库不用于多进程共享。

首版支持文字多轮、整段语音输入、分句流式 TTS、会话历史、Session Memory 授权外观、取消、关闭、SSE/WS 重放与连接接管。管理配置已提供 API，尚无专用会话发布/语音策略表单。流式 ASR partial、独立用户证明、跨会话 Memory、外部业务写工具及通用设备提醒不在本版；对话暂不绑定应用 RAG 策略或 context_refs。

## 配置与发布

1. 创建专用 Agent，可设置 `historyTurns`，不改已有 Food/Interview Agent。首版对话工具只允许 `clock_now`、`math_calculate`、`memory_search`、`memory_put`；仍受部署工具允许列表与写开关约束。带生命周期处理器的 Agent 暂不允许发布为对话能力，不静默忽略处理器。
2. 真实模型先登记模型绑定和执行配置；`modelBindingId`、`executionProfileId` 引用既有模型目录。未选择模型绑定时继承 Agent 的 Provider 绑定；Agent 也未设置时使用部署默认 Provider 和模型。实际选中的绑定在发布时冻结，后续修改 Agent 不影响已发布会话版本。未选执行配置时冻结 120 秒活动轮次上限、90 秒生成上限和当前 Agent Token 参数；应用允许的单次任务期限必须容纳该配置。
3. 需要语音时先发布不可变的 SpeechPolicy；文本模式可不绑定。语音输出还要求部署设置 `AGENT_MODELS_TTS_ENABLED=true`，策略不能绕过全局关闭。ASR/TTS 分别引用模型绑定快照，地址和凭据仍只存在部署配置。首版媒体只支持 `openai-chat` 路由的兼容音频端点。
4. 发布 ConversationDefinition，并传 `expectedAgentRevision`，冻结 Agent、模型、执行及语音快照。相同 ID/版本不可覆盖，修改需新版本。
5. 应用和 Key 明确授权 `conversations:create`、`conversations:read`、`conversations:write`；现有 Key 不自动扩权。启用应用业务租户策略，然后通过独立的 conversation grant 授权能力。Task grants 与 conversation grants 分开，不改变旧目录和发布校验。

管理接口位于 `/api/admin/console/integrations`，使用管理登录 Cookie 与写请求 `X-CSRF-Token`，不是业务 API Key：

| 方法与后缀 | 用途 |
|---|---|
| `POST /conversation-capabilities?expectedAgentRevision=N` | 发布对话能力 |
| `GET /conversation-capabilities` | 最多返回 100 条定义与启用状态 |
| `PUT /conversation-capabilities/{id}/versions/{version}` | `{"enabled":false}` 停用或恢复 |
| `PUT /conversation-capabilities/{id}/versions/{version}/clients/{client}` | `{"enabled":true}` 授权应用，false 撤权 |
| `POST /speech-policies` | 发布语音策略，模型绑定需来自授权部署目录 |
| `GET /speech-policies` | 最多返回 100 条策略与启用状态 |
| `PUT /speech-policies/{id}/versions/{version}` | 启停语音策略 |

对话发布示例：

```json
{"id":"chat","version":"1","agentId":"conversation-agent","modelBindingId":"chat-route","executionProfileId":"interactive","speechPolicyId":"voice","speechPolicyVersion":"1","lifetimeSeconds":3600}
```

纯文字 fake 示例可省略四个模型/语音引用字段，前提是运行节点模型模式确为 fake。完整策略字段见 OpenAPI 的 `SpeechPolicy`：

- `output` 为 `TEXT`、`AUDIO` 或 `TEXT_AND_AUDIO`；语音输出必须有 TTS 绑定；ASR 绑定可选，缺失则不接受语音输入。
- `asr` / `tts` 为冻结的 ModelBinding 数据（ID、revision、route、model 等）；不包含 URL 或密钥。运行时继续检查绑定启用与路由可用性，不改变冻结模型。
- 首版固定输入 PCM16 LE、单声道、16000Hz，输出 PCM16 LE、单声道、24000Hz。其他格式在发布时拒绝；显式媒体路由的 TTS 响应也检查 PCM 对应的媒体类型，拒绝 WAV/Opus/JSON 冒充裸 PCM。小智 Opus 转换由接入层完成。
- `voice` 与 `speed` 显式设置；`speed` 范围 0.25–4，还需供应商实际支持。
- `maxInputSeconds` 为 1–30，`maxOutputSeconds` 为 1–120。TTS 全轮 PCM 字节数累计限制，不按每个句子重置。
- `firstPacketSeconds`、`idleSeconds` 用于 TTS 等待请求数据的时限；下游背压暂停需求时不误计空闲。`totalSeconds` 是每次媒体调用总期限；整段 ASR 受总响应期限控制，暂无 partial/流式空闲语义。Run 的绝对轮次期限继续约束全部阶段，重连不延长。

旧结构化 Task 仍禁止隐式 TTS；新对话是普通文字契约，不能用它假称 JSON 预览已经过业务 Schema 验收。写工具不在首版开放，不因支持语音而获得业务写权限。

## 身份、创建与轮次

业务后端保管 Key，并在核验自身用户登录与资源 ACL 后附带：

```http
X-API-Key: <application key>
X-Agent-Tenant: household-1
X-Agent-Subject: user-1
```

三者决定归属；不提供空身份回退。中台不独立验证终端用户登录证明，也不把输入或模型返回的用户字段当成授权。

```http
POST /api/v1/conversations
Idempotency-Key: create-conversation-1
Content-Type: application/json

{"capability_id":"chat","capability_version":"1"}
```

返回 201 与 `id`、状态、能力版本、过期时间、事件水位及最近 20 条轮次摘要；不返回原生 Session ID 或恢复 token。摘要不携带所有轮次的完整回答，避免一次快照不断膨胀。

```http
POST /api/v1/conversations/{id}/turns
Idempotency-Key: input-1
Content-Type: application/json

{"text":"我喜欢茶，请记住当前对话。"}
```

返回 `turn_id`、`run_id`、当前 Run 状态及 `replayed`。相同身份和幂等键/正文返回原 Run，正文变化返回 409。新轮次遵循原生单输入流规则，受理时取消同会话旧的活动生成；并发重试不创建多份 Run。

- `GET /{id}`：恢复状态及轮次摘要。
- `GET /{id}/turns/{turnId}`：读取该轮原生状态与完整 `output_text`（AUDIO-only 策略不返回回答文本）、阶段时间及模型台账；未完成时不视为最终结果。模型台账不包含完整媒体用量，缺失实际 token 保持 null。
- `POST /{id}/turns/{turnId}/cancel`：只取消指定轮次；已终态不重复执行，不影响新轮次。
- `POST /{id}/close`：阻止新输入、取消活动执行并失效旧连接；可重复调用，按当前权限保留历史读取。

默认每应用最多 128 个未过期打开会话，每业务用户最多 8 个（可配置 `agent.api.conversations.max-open-per-subject`，范围 1–128）；每会话最多 512 轮。会话寿命 60 秒–24 小时，轮次另有不延长的绝对期限。到期扫描取消活动执行；会话过期不代表历史自动删除。

Key 轮换后，同应用、同业务身份且具备所需 scope 的有效新 Key 可继续原会话。撤销旧 Key 会拒绝其后续命令与订阅，不取消已经受理且应用仍有权执行的任务；应用/能力/工具权限撤销则阻止后续执行及迟到提交。已经传给客户端的数据不能远程收回。

## SSE 与双向 WS

```http
GET /api/v1/conversations/{id}/events
Last-Event-ID: <conversation-id>:<seq>
Accept: text/event-stream
```

游标属于会话，不能使用 Task 游标。历史过期返回 410，超过高水位或格式错误返回 400。事件复用原生持久日志，事务提交后通过既有通知通道唤醒订阅，通知丢失仍有 SQL 周期读取兜底；输出字段白名单投影；不会导出内部凭据或隐藏推理。SSE 支持独立只读观察者，不接管输入连接；关闭订阅不取消 Run。

常见事件：`run.created`、`generation.started`、`text.delta`、`transcript.final`、`audio.chunk`、`generation.completed`、失败/取消/恢复及工具阶段事件。数据携带 `conversation_id` 和 seq，以及关联存在时的 `run_id` / `turn_id`；流式 ASR 的 final 可以先于 Run 提交，此时携带 `input_id`。Agent/工具事件另有白名单 `processing` 投影，不透传工具参数与原始结果。允许文字输出时，小结果在完成事件中内联；较大结果通过 `result_ref` 指向同一授权下的 Turn 结果接口，并提供 `output_text_included=false`。这只限制事件的重复拷贝，不截断持久回答正文；客户端读取结果时须设置足够的有界 HTTP 响应预算。失败事件仅提供阶段信号，不透传供应商错误正文。`conversation.snapshot` 是状态快照。首版对话不支持 Task 消费组业务 ACK；不得把 `Last-Event-ID` 或播放 ACK 当业务处理成功证明。

`WS /api/v1/conversations/{id}/stream` 使用相同身份请求头，可带 `Last-Event-ID`，拒绝 URL 参数和凭据子协议。浏览器原生 WebSocket 无法安全持有应用 Key，请通过受信业务后端连接。首版 SDK 提供 HTTP/SSE，WS 按本节消息规范接入后端 WebSocket 库；Java/TS SDK 尚无专用双向音频状态机。

每个输入帧为 JSON 文本；单帧上限 32768 字节，解码正文至多 16000 UTF-16 单元。音频通过 `pcm_base64` 承载，不接受任意裸二进制。

| type | 字段与行为 |
|---|---|
| `text.submit` | `command_id`、`text`；等价幂等提交轮次 |
| `audio.start` | 开始本地有界录音缓冲，必须已发布 ASR |
| `audio.chunk` | `pcm_base64`；解码后每帧 1–4800 字节且样本对齐，总量/时长受语音策略限制 |
| `audio.end` | `command_id`；完成整段提交，Worker 后续执行 ASR；重发已受理 command 可查询原轮次回执 |
| `audio.cancel` | 丢弃未提交录音，不创建 Run，不调用识别供应商 |
| `turn.cancel` | `turn_id`；取消指定轮次 |
| `events.ack` | `seq`；确认本连接已接收的持久事件，用于原生播放确认前置，非业务 ACK |
| `audio.played` | `run_id`、`output_seq`；按原生规则确认已接收的音频进度 |

服务端帧为 `{event,id?,data?}`，命令回执事件为 `conversation.command.accepted`，`data.result.turn` 包含轮次回执。`audio.chunk` 数据包含 base64 PCM、格式、采样率、声道、segment/chunk seq、PTS 和 output seq。接入层按当前 run/turn 隔离播放，取消时主动清空设备旧播放队列；服务端不能撤回已缓存音频。

新双向连接接管旧连接；旧连接后续输入、读取和续租被 epoch 拒绝。HTTP 提交轮次也视为输入流接管，因此活跃 WS 客户端优先在同一个连接上提交，避免 HTTP/WS 混用导致连接替换。断线丢弃尚未提交录音；已受理轮次及事件按 ID/游标查询恢复。

连接采用既有有界流传输、数据库读取预算和慢写保护，订阅最长约 300 秒后重连。新逻辑轮次按应用/用户请求限额及排队资源检查，不因长连接绕过 HTTP 准入。音频分片不逐片创建模型任务。

## Session Memory

`GET /{id}/memory`、`PUT /{id}/memory/{key}`、`DELETE /{id}/memory/{key}` 复用现有 Session Memory。读取要求冻结 Agent 允许 `memory_search`，修改要求 `memory_put` 且部署允许该写工具。PUT 正文为 `{"text":"...","ttl_seconds":3600}`；版本和保留语义沿用 MemoryService，不宣称 CAS 用户记忆。

原生 Session Memory 不迁移、不跨会话合并；业务实时状态仍从业务库查询。仅有历史策略不意味着 Agent 自动把所有对话写成事实记忆。

## SDK、示例和验证边界

TypeScript `StreamAgentClient` 新增 `createConversation`、`getConversation`、`submitConversationTurn`、`getConversationTurn`、`cancelConversationTurn`、`closeConversation`、`openConversationEvents`。Java `AgentHttp` 新增 `conversationRequest` 与 `conversationEvents`。复用原来有界 HTTP/SSE 与同源凭据限制，Task 路径允许列表保持原样；不要用 Task 的 `validateTask` / `validateEvent` 校验 Conversation 帧。

```bash
# 在业务后端设置 STREAM_AGENT_API_KEY；应用、策略和授权须先配置。
python3 examples/conversations/demo.py \
  --origin http://127.0.0.1:18080 --allow-insecure-loopback \
  --tenant household-1 --subject user-1 \
  --capability chat --version 1 --request-key conversation-demo-1 \
  '我喜欢茶。' '我刚才说我喜欢什么？'
```

示例不会自动启用服务或颁发凭据。重复操作保留原 request-key；使用 `--conversation` 可继续已有会话。fake 模式验证协议与记录，不代表真实模型对话质量。

时延分别结合原生阶段审计、模型响应边界、TTS 首包和接入层设备计时核对；跨设备时钟不可直接相减。`audio.played` 仅保存播放进度，当前没有新增设备实际开播时延采集接口；未上报的设备时延保持未知。链路新增 conversation/turn 引用，调用及用量仍归原 Run，不新增硬预算。WP3–WP6 的独立增强见[会话增强指南](conversation-extensions.md)；真实供应商与设备端验收仍需接入方环境验证。

### 首版连接容量边界

事件连接复用现有流租约：每应用最多 8 条、每 Gateway 最多 128 条；事件通知监听上限为 128。打开会话数与活动连接数不是同一配额，本版尚未验证万级对话连接。HTTP 多轮输入按服务端接受顺序接管，请客户端串行提交；单条 WebSocket 内按命令顺序处理。

### 本轮验证记录（2026-11-04）

- 隔离工作树全量后端回归：1909 项，0 失败、0 错误、42 跳过；跳过项不计为通过验收。
- 最后修改后的 9 组专项回归：41 项全部通过，覆盖会话 HTTP、真实 WebSocket 传输、身份隔离、幂等、撤权、调度及语音策略。
- Java SDK：59 项全部通过；TypeScript SDK：64 项全部通过。
- OpenAPI 15 个路径及内部引用、Python 示例语法通过静态检查。
- 语音使用本地 HTTP 模拟服务验证路由、音色和语速；未完成真实供应商、设备播放及生产负载验收。
- 本轮未升级运行服务，功能默认关闭。后台仅提供管理 API，尚无专用配置表单；实时流式 ASR、跨会话用户 Memory 和业务写连接器不在本轮交付范围。
