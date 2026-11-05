# 应用会话增强：流式识别、业务操作、用户记忆与预约

更新：2026-11-04。本页描述 WP3–WP6 的源码首版。功能随 `AGENT_API_CONVERSATIONS_ENABLED` 开启，具体能力还必须在发布契约中显式授权。默认不改变已有 Task 或旧版会话。真实 ASR 供应商、设备音频前端、业务数据库及实际提醒投递由适配器负责，不能把本地模拟验收视为已部署到生产。

## 平台与接入方分工

```mermaid
flowchart LR
    U[用户与设备] --> B[业务接入层
登录、业务 ACL、VAD、停播、设备投递]
    B -->|音频分片| WS[会话 WebSocket]
    WS --> I[持久输入轮次
状态、时长、最终转写]
    WS <-->|实时识别| ASR[部署方 ASR 适配器]
    I -->|final 只提交一次| R[原生 Session / Run / Worker]
    B -->|准备不可变操作| OP[操作身份与回执]
    R --> T[现有 ToolEngine / ToolLedger]
    T --> OP
    OP <-->|invoke / receipts| C[业务连接器
数据库幂等与真实业务结果]
    R <-->|授权召回与显式写入| M[用户记忆
版本、TTL、删除标记]
    B --> A[持久预约]
    A --> D[按序投递箱]
    D -->|重复拉取直到 ACK| B
    R -->|持久事件与模型输出| B
```

平台管理授权、执行与持久状态；业务适配器管理业务事实和外部效果。ASR 桥接和业务连接器的地址、凭据只存在部署配置，不能进入模型上下文。

## 发布时选择能力

创建新的 conversation publication 版本，增加：

```json
{
  "features": {
    "userMemory": true,
    "reminders": true,
    "businessConnections": ["tickets"]
  }
}
```

缺省为全部关闭。Agent 的 `allowedTools` 与部署 `agent.tools.allowed` 必须同时允许相关工具；写入还要求 `agent.tools.allow-writes=true`。原有发布版本不会因新增功能自动获得权限。HTTP 调用仍需 API Key、`X-Agent-Tenant`、`X-Agent-Subject`，业务后端负责验证实际用户登录与资源归属。中台不把这些头当作独立的用户登录凭证。

## WP3：实时 ASR

`StreamingAsr` 是独立 SPI，输入 PCM16 LE、单声道、16 kHz。新语音策略设 `recognition=STREAMING`；旧配置缺省 `BATCH`，仍在 `audio.end` 后由 Worker 整段识别。

流式模式：`audio.start(command_id)` 建立识别连接并返回 `input_id` → 每个 `audio.chunk(pcm_base64)` 立即送入识别服务 → `conversation.transcript.partial` 显示临时转写 → `audio.end(command_id)` 等待一个完整 final → 持久输入与原生文字 Run 在同一数据库事务中关联。Worker 不再对这个 Run 二次 ASR。

- partial 是临时展示，不进入持久事件日志，重连后不会重放；final 先在独立事务中保存到输入表并产生原生 `transcript.final` 事件（携带 input_id，尚无 Run 时省略 run_id），然后才尝试任务准入。
- `GET /api/v1/conversations/{id}/inputs/{input_id}` 返回状态、最终文字、关联 Run、输入字节数、音频时长与错误码。即使录音取消、识别失败或根本没有 Run，也保留输入尝试记录。
- `audio.end` ACK 丢失后用相同 command_id 重发可查询既有 Turn，不新建 Run；也可查询 input_id。队列满等临时故障保留 `FINALIZED` 转写和 `DISPATCH_PENDING`，不改报 ASR_FAILED。重连后可重发相同 audio.end，或 POST `/api/v1/conversations/{id}/inputs/{input_id}/submit`，Idempotency-Key 必须沿用原 audio.end 的 command_id；不传音频、不重复识别。并发提交仍只生成一个 Run。未提交录音在断网后取消，重连重新录制，不伪装为可续传音频。
- 每应用最多 4 个、每业务用户最多 1 个活动识别，每会话累计最多 512 次输入尝试；每片最多 4800 字节，总量和时间受语音策略约束。
- `audio.cancel`、连接断开、接管、鉴权失效和期限到达会关闭识别连接。恢复扫描将超期、尚未识别完成的记录标为 ABANDONED；已完成但尚未派发的 FINALIZED 输入可在原会话仍打开且未过期时重新提交，不受录音连接的旧 deadline 限制。关闭后的迟到识别句柄会立即释放。独立首响应、音频空闲与总期限不会无限等候；后台检查有约 5 秒粒度。
- `agent.input.asr` span 与最终 Run 关联；不采集隐藏推理或凭据。音频时长来自实际接受的 PCM 字节，供应商 token/价格未返回时保持未知，不虚构用量。
- 当前自动规则是超时取消，不是声学 VAD。静音检测、回声消除、设备停播和 Opus 转码由接入层负责；接入层可在检测到新说话时先停播、取消上一 Turn，再开始新录音。

### 已提供的桥接适配器

内置 `WebSocketStreamingAsr` 实现部署方控制的 `asr.v1` 协议，**不是某一家供应商的原生接口**。供应商实现可替换 SPI，或提供此协议的桥接服务。发布只选模型路由名，不接受业务传入 URL/Key。

```yaml
agent:
  speech:
    streaming:
      routes:
        media:
          url: wss://your-asr-bridge.example/asr
          api-key: ${ASR_BRIDGE_KEY}
```

部署中 `media` 也应是已登记且启用的模型绑定路由，所有参与鉴权的角色须部署一致的路由声明；连接建立在 Gateway。仅允许 WSS 或回环 WS，禁止重定向和 URL 内凭据。

桥接协议：Authorization Bearer；首帧 JSON `{"type":"asr.start","protocol":"asr.v1","input_id":"...","model":"...","sample_rate":16000,"format":"pcm_s16le","channels":1,"max_seconds":30}`；随后二进制 PCM；结束帧 `{"type":"asr.end"}`。桥接返回 JSON `asr.partial` / `asr.final`，`text` 必须是完整临时文本/完整最终文本，而非追加增量；final 只在 end 后返回。单消息最多 16384 字符、整条连接最多 1024 个消息，转写最多 4000 字符。取消通过关闭连接通知桥接释放上游。

## WP4：受控业务连接与稳定回执

保留原 `ManagedConnections` 只读边界，新增独立业务连接契约。部署方登记目标、凭据环境变量、允许应用/资源、操作版本以及输入/输出 JSON Schema。业务请求与模型不能指定任意 URL、授权头或凭据。

配置示例见 [business-connections.yml](../examples/conversations/business-connections.yml)。专用管理 API：

`PUT /api/admin/console/integrations/conversation-business-connections/{connection}/clients/{client}`，请求 `{"revision":0,"enabled":true,"resources":["ticket:42"]}`。管理 Cookie 与 CSRF 规则沿用现有控制台。授权持久保存并检查版本，撤销或修改授权会取消相关活动 Run、使旧连接失效；已发送到业务端的写入可能继续完成，必须按回执核对而不能假称撤销；Worker 每次输出复验授权。没有对应授权不能创建使用该连接的会话。

业务后端先调用：

`POST /api/v1/conversations/{id}/operations`，附 Idempotency-Key：

```json
{"connection_id":"tickets","operation":"note","resource_ref":"ticket:42","parameters":{"note":"已核查"}}
```

返回 `operation_id`、`request_hash`、状态。相同应用/租户/用户下的重试沿用原 ID，参数变化返回冲突；参数和操作一旦准备完成，模型只能选择 operation_id，不能修改它。任务文字应引用这个 ID，并明确授权动作。未经后端准备的动作不能执行。新执行要求原准备会话仍打开且未过期；关闭或过期后不再发起该操作，但已发生效果的回执仍可由相同授权用户在新会话核对。

- `business_read`：只执行准备好的读操作。网络故障、429/5xx 返回可重试错误，沿用原 operation_id 进入现有工具退避重试；不套用写入 UNKNOWN 的禁止重发规则。读取有独立的持久 owner/短租约，进程退出后可在租约过期时恢复，迟到结果不能覆盖新 owner。
- `business_apply`：只执行准备好的写操作；先将 PREPARED 转为 IN_FLIGHT，再进行外部调用。多个 Run 同时执行同一操作，最多一个进入实际调用。
- `business_receipt`：写入 UNKNOWN / IN_FLIGHT 后查询效果，不重新执行写入。只读操作的重试仍使用 business_read。已确认的终态直接返回持久回执。
- `GET /api/v1/conversations/{id}/operations/{operation_id}` 查询本地状态与已验证回执。相同用户的新会话只有在同样授权该连接时才可接续核对。

连接器接收 `/invoke` 和 `/receipts/query` 的 JSON POST。请求含 operation_id、request_hash、operation、version、resource_ref，invoke 另含 parameters；认证为部署凭据 Bearer，并带 X-Agent-App/Tenant/Subject；Idempotency-Key 固定为 operation_id。连接器必须独立执行业务资源 ACL、持久幂等及查询，不得仅凭模型的文字认为动作已授权。

响应：`{"operation_id":"...","request_hash":"...","status":"APPLIED","receipt_id":"...","result":{...}}`。状态允许 APPLIED/REJECTED/UNKNOWN/PREPARED；APPLIED 必须有非空 receipt_id，result 必须通过冻结输出 Schema。ID 或摘要不匹配、超时或写入响应丢失均不能当成功。HTTP 不重定向，响应最多 32768 字节、单次最多 5 秒且不能超过工具剩余时间。只读操作可按工具策略有限重试，写操作只发送一次；取消 Run 不撤销业务写入，重启后遗留的 IN_FLIGHT 也必须查询核对。每会话最多准备 128 个操作。

下文 `/conversations/...` 均相对于 `/api/v1`。

## WP5：用户级记忆

独立表按 **应用＋业务租户＋业务用户** 隔离，既不改原 Session Memory 的归属，也不自动迁移历史记录。

- GET `/conversations/{id}/user-memory`：列出未过期事实。
- GET `/conversations/{id}/user-memory/{key}`：读取版本或删除标记，便于其他设备继续版本检查。
- PUT 同一路径：`{"text":"喜欢清淡口味","expected_version":0,"ttl_seconds":2592000}`。0 创建，更新要求当前版本；并发更新有一个成功，其余 409。HTTP 与 Worker 工具路径使用同一持久用户作用域锁，跨 Session 写入不会突破 128 条有效事实/512 个 key 的限额。
- DELETE 同一路径：`?expected_version=N`；返回新版本。删除清空正文并留下版本标记，防止旧写入恢复已删除记忆。
- TTL 缺省 30 天，范围 1 秒–365 天。到期不再召回，清理器清空正文；每用户最多 128 条有效事实，累计最多 512 个 key（含版本标记）。不无限累计模型摘要。
- `user_memory_search` / `user_memory_put` 提供工具入口；上下文 Memory 召回会在相同字符预算内合并授权的用户事实，记录来源，不扩大上下文限额。

用户事实仍是可能过期的参考数据，不能代替业务数据库当前状态或资源权限。

## WP6：通用预约与确认投递

新增独立预约/投递箱，不依赖 WorkItem，也不改动现有 WorkWakeups。首版以会话作为授权入口和资源命名空间，预约一经接受可在会话关闭后到期投递，仍检查当前应用/能力授权；没有引入跨应用的调度管理平台。

- POST `/conversations/{id}/reminders`，附幂等键：`{"text":"喝水","recipient_ref":"device:one","due_at":毫秒时间戳,"expires_at":投递截止毫秒}`。
- GET `/conversations/{id}/reminders/{reminder_id}` 查状态；POST `.../{reminder_id}/cancel` 取消。
- GET `/conversations/{id}/deliveries` 按单会话递增 delivery_seq 返回尚未确认且未过期的持久事件，最多 32 条。**同一事件在 ACK 前重复返回**。
- POST `/conversations/{id}/deliveries/{delivery_id}/ack`，幂等确认消费。跨用户查询、取消和 ACK 均被拒绝。

数据库事务保证多实例扫描只创建一条 delivery；重启、消费者断连后仍可拉取。消费者以 delivery_id 幂等处理，再 ACK。ACK 只表示消费者完成处理，不等于设备已响铃/已播放；实际设备选择、投递、免打扰、重复提醒和“延后十分钟”属于业务适配器。取消已被消费者取走的数据不能撤回已经发生的提醒。

每应用最多 128 个活动预约；预约时间最多未来 7 天，投递窗口最长 24 小时。到期扫描最多 32 条/轮，过期取消投递，撤权标记 BLOCKED；后台不会绕过授权调用模型，也不会自动选择任意设备或发外部请求。单条撤权（包括 Agent 停用）转为 BLOCKED；其他异常逐条隔离，保存 last_error 并延后 60 秒重试，避免最早的一条失败记录阻塞其他业务。

## SDK 与验收边界

TypeScript `conversationRequest(method,path,identity,options)` 和 Java `conversationRequest` 覆盖上述受限路径；旧 Task allowlist 保持原样。TS 另有 `submitConversationInput`，Java 可用同一 conversationRequest POST 路径提交已持久化的输入，附原 audio.end 幂等键。写入正文使用原幂等键；记忆更新的版本冲突应读取当前版本后由业务决定，不能盲目覆盖。音频 WS 状态机和供应商桥接仍需按协议实现，尚无专用浏览器设备 SDK。

本地验收覆盖真实 Gateway WebSocket → ASR 桥接 WebSocket → partial/final → 持久输入 → 单个 Run、取消/接管，以及 HTTP 模拟业务写入响应丢失 → 新 Run 查回执、跨用户隔离、版本冲突、持久撤权和预约重放 ACK。未完成真实 ASR 供应商/设备音频质量、真实业务连接器、多机故障和万级连接容量验收。

## 本轮验证记录

2026-11-04：隔离工作树全库回归 1921 项，0 失败、0 错误、42 跳过。最后的 9 组专项回归 44 项全部通过，覆盖最后修改的严格 JSON 解码、真实 Gateway/ASR 双 WebSocket、等待 final 时断连释放、业务连接持久撤权、记忆版本冲突和提醒 ACK。Java SDK 59 项、TypeScript SDK 65 项通过；服务包构建成功。OpenAPI 共 26 个路径，内部引用及本文本地链接已校验。

本轮没有重启服务或自动发布能力；现网继续使用原配置。新会话能力默认关闭，实际应用还需发布新能力版本、配置供应商/业务连接器并授权。尚未进行真实供应商识别质量、真实设备开播/提醒到达、多机故障或生产容量验收。


## 六项审查修复

本轮增量迁移为 V74。预约逐条隔离故障；识别连接覆盖建连期间的断开；ASR final 独立保存并支持有授权的幂等重提；长回答完成事件使用有界内联或结果引用；读操作恢复有限重试、写操作继续禁止未知效果重发；跨 Session 用户记忆使用共享数据库作用域锁和当前读限额。

回归额外覆盖真实 WebSocket 建连期间断开、排队满后跨连接提交同一 final、只读调用通过真实 ToolEngine 退避成功、读取租约恢复、预约异常退避和 Worker 并发限额。运行服务未在本轮自动重启；真实供应商/设备与多机容量边界保持上文说明。

修复验收（2026-11-04）：全库回归 1932 项，0 失败/错误、42 跳过；相关 9 组回归 66 项通过，其中最后的 3 组并发/恢复回归 21 项通过。Java SDK 59 项、TypeScript SDK 66 项通过。新增回归见 `ConversationRecoveryRegressionTest`，HTTP 验证额外覆盖输入跨用户拒绝、原幂等键校验与重复提交同一 Run。全库回归与最后的小范围验证分别运行，跳过项不计为生产验收；本轮没有验证真实 MySQL 故障、多机负载或真实 ASR 供应商。
