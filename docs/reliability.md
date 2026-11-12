# 消息顺序、持久任务与重启恢复

任务恢复建议接口、字段含义和后续检查点边界见[任务恢复判断](task-recovery.md)。

逐次状态流转、执行尝试、事务保证和历史查询见[状态审计](task-state-audit.md)。

## 1. 实现范围与保证

本文对应当前代码的持久化协议。逐片输出、Redis Streams、音频缓存与播放 ACK 的新增细节见 [可靠输出重放](output-replay.md)。系统支持配置多个 Agent，每个 Session 固定绑定其中一个，每个 Run 仍由一个 Agent 执行。任务执行独立于 WebSocket：关闭页面或断线不会取消已接受的任务。Agent 配置与即时用户撤权的区别见[管理后台](admin-console.md)，模型能力和音频格式沿用架构方案。

保证成立的前提是客户端 IndexedDB 未被清除、服务端使用同一个可靠数据库、数据库提交和存储设备满足持久化配置。默认文件型 H2 使用 `WRITE_DELAY=0;MAX_COMPACT_TIME=60000`。MVStore 在同步写入及更新、删除后积累失效页，正常关闭时为自动压缩预留最多 60 秒；强杀不会触发关闭压缩。该参数只属于 H2 默认文件 URL，不修改 MySQL URL；生产 MySQL 需持久卷、备份及合适的事务日志刷盘策略。主机磁盘损毁不能仅靠应用重启恢复。

| 范围 | 已实现保证 | 不保证的内容 |
|---|---|---|
| 客户端命令 | 保存后发送；按 client_seq 接受；同 command_id 幂等 | 浏览器数据被主动清理后的未确认命令恢复 |
| ACK | 命令、任务 / 取消意图、事件及启用时的 Outbox 同事务提交后发送 | ACK 不代表模型执行完成 |
| 服务端事件 | Session 内连续 server_seq；最终结果和终态先落库再交付 | 供应商未提交到日志的输出恢复 |
| 断线 | 任务继续运行；重连补发持久事件 | 网络连接本身不断开 |
| 服务重启 | 安全的 CREATED 继续执行；准备模式允许且无模型预留 / 工具 / 输出的过期 RUNNING 有限次自动重排，其余进入 RECOVERY_REQUIRED | 恢复供应商的在途 ASR / LLM / TTS 解码器 |
| 执行隔离 | 单次抢占获胜者、租约续期、execution_epoch 条件写入 | 对未来外部写工具提供天然 exactly-once |
| Kafka | Outbox、ACK 后标记、失败重试、稳定 event_id | 消费者业务副作用自动幂等 |

默认运行是单应用实例：文件 H2 不能被多个独立进程同时打开。MySQL 可以共享任务和持久事件，输出已统一落日志并支持 Redis Streams，网关不再依赖进程内 LiveEvents。跨主机的音频正文还必须配置共享 AudioStorage；不能使用每个节点各自的本地目录。

## 2. 数据模型

迁移文件：`src/main/resources/db/migration/V1__durable_sessions.sql`，由 Flyway 执行。

| 表 | 关键字段及作用 |
|---|---|
| agent_session | session_id、token_hash、client_stream_id、client_seq、server_seq、connection_epoch |
| agent_command | command_id 全局唯一、(session_id, client_seq) 唯一、payload fingerprint、run_id |
| agent_run | 输入文本 / PCM、状态、最终输出、owner_id、execution_epoch、lease_until；Agent 通过所属 Session 固定绑定 |
| agent_step | ASR / LLM / TTS 的阶段状态；TTS 为聚合阶段，不存逐片音频 |
| agent_event | event_id、Session 连续序号、Protobuf 事件正文 |
| agent_outbox | 对应事件、published、attempts、available_at |

会话恢复凭据只存 SHA-256 摘要。客户端持有原始 resume_token；启用认证后，该凭据必须同时配合当前所有者的有效 JWT，访问还受持久身份、提交者权限上限及租户 / 用户阻断约束，见[身份与租户治理](security-tenancy.md)。凭据不放 URL，不通过日志输出。

## 3. 客户端命令顺序

客户端以 IndexedDB 写入租约限制匿名存储或同一认证账号分区只允许一个写入者，安全上下文中优先同时持有 Web Locks；非 localhost 的 HTTP 页面在没有 Web Locks 时仍可使用文字流程。租约有效期 15 秒、每 2 秒续约，正常关闭时释放，异常退出后过期可接管。每个状态读写事务都检查租约归属和期限，旧页面失去租约后停止连接，不能继续覆盖新写入者的发件箱或游标。IndexedDB 同一个读写事务分配序号并写入发件箱。命令 ID 用 UUID v4，浏览器缺少 `crypto.randomUUID()` 时使用 `crypto.getRandomValues()` 生成；client_seq 从 1 递增。

页面刷新时，旧客户端永久停止后同步写入匹配 owner / epoch 的 localStorage 停止证明，补偿页面销毁时可能被中止的异步 IndexedDB 释放。新写入者仍须在 IndexedDB 事务内比对并更新租约；停止证明本身不能充当锁。无法记录证明且未释放时等待租约到期。客户端在创建 / 刷新会话的 HTTP 请求之前也校验写入权，避免旧页面等待登录后恢复时发出迟到的请求。

```json
{
  "type": "text.submit",
  "command_id": "0ce33cbd-70a9-4eec-8aa7-ea21771347f8",
  "client_seq": 42,
  "text": "查询订单"
}
```

Session 在创建时固定 client_stream_id，重连校验同一流。多设备并发写入同一 Session 暂不开放。

前端支持在当前浏览器保存多个 Session。活动镜像、各会话归档和列表元数据在同一写入租约事务中提交；原有单会话数据自动登记到列表。每个会话独立维护恢复凭据、发件箱、输入序号、输出游标及音频缓存。切换先暂停发送、关闭旧连接并等待在途事件落盘，再激活目标快照；旧连接回调不能覆盖目标会话。切换不发送 interrupt，服务端已接受的旧任务继续执行，切回后重放输出并重试该会话的未确认命令。尚未提交给服务端的命令在原会话内等待切回；完整使用及迁移边界见 [多会话管理](frontend.md#多会话管理)。

服务端在事务内 SELECT Session FOR UPDATE，再判断：

1. connection_epoch 不是最新值：拒绝旧连接。
2. command_id 已存在：检查 Session、序号和指纹；全部相同才返回原 run_id。
3. client_seq 大于期望值：sequence_gap，不接受、不推进。
4. client_seq 小于期望值但没有匹配命令：sequence_conflict。
5. 正好是期望值：执行命令并推进输入游标。

指纹覆盖类型、文本、目标 run、音频字节；相同 ID 换内容会被拒绝。音频指纹不依赖 WS 分片边界。

```mermaid
sequenceDiagram
    participant C as 浏览器
    participant I as IndexedDB
    participant S as 服务端
    participant D as 数据库
    C->>I: 同事务保存 command + client_seq
    C->>S: 发送命令
    S->>D: 锁 Session，校验 epoch / seq / fingerprint
    S->>D: 命令 + Run / 取消意图 + Event + Outbox（启用时）+ 游标
    D-->>S: COMMIT
    S-->>C: command.ack
    C->>I: 删除对应未确认命令
    Note over C,S: ACK 丢失则保留命令，重连后原样重发
```

浏览器逐条等待 ACK，不丢弃未确认命令；ACK 超时主动重连后重发。协议冲突会暂停发件箱并显示原因，不能跳过未知序号。数据库拒绝 / 故障时不返回接受 ACK。

可修正的拒绝另有明确证明：Runtime 退出失败事务后，在 Session 锁内检查连接 epoch、下一序号和 command_id 未落库，仅在安全拒绝原因下返回带 command_id、expected_client_seq 和 `state.not_accepted=true` 的 NACK。这个证明不适用于 ACK 超时、协议冲突或旧连接；客户端不能把“没收到 ACK”当作没有执行。普通文字在进入发件箱前先校验空白和长度；新文字使用服务端的 supersede 行为，无需先发送一个需要 runs:cancel 的 interrupt。

浏览器提供显式修正和丢弃入口；只有当前连接的队首拒绝证明有效时才能操作。修正新建命令 ID 并复用未消费序号，丢弃仅可前移明确从未发送的后续命令，旧数据未知状态不能直接重编号。权限 / 配额不足可原样重试，协议冲突只保留并核对。详细边界及回归映射见 [审阅修复](review-fixes.md)。

文本可离线写发件箱。录音采集暂存在内存，结束时将完整 PCM 和命令原子保存到 IndexedDB，再发送 audio.start、PCM 分片、audio.end。上传断开后从整段重新上传；audio.start 清空连接上的未提交片段，避免累加重复数据。录音尚未结束时页面崩溃，其内存录音无法恢复。

## 4. 任务状态与 Worker

```mermaid
stateDiagram-v2
    [*] --> CREATED: 命令提交
    CREATED --> RUNNING: Worker 抢占并递增 epoch
    CREATED --> CANCELLED: 新输入或 interrupt
    RUNNING --> COMPLETED: 最终结果事务提交
    RUNNING --> FAILED: 模型错误或超时
    RUNNING --> CANCELLED: 取消意图提交
    RUNNING --> RECOVERY_REQUIRED: 租约过期
    RUNNING --> CREATED: 准备模式允许且无模型/工具/输出，恢复次数未满
    RECOVERY_REQUIRED --> [*]
    COMPLETED --> [*]
    FAILED --> [*]
    CANCELLED --> [*]
```

重试不会把旧终态改回 RUNNING，而是接受一个新的 run.retry 命令并创建新的 run_id / generation。失败、取消及恢复待处理的任务允许显式重试。已有成功 ASR 文本会复用，避免重复识别；否则复用持久 PCM。新 Run 可能再次调用模型并产生费用，也可能再次执行旧任务已完成的工具副作用；必须先检查模型与工具台账并使用服务方幂等能力，不能把 retry 当作跨服务 exactly-once。

Worker 默认每 100 ms 扫描 CREATED，本实例最多 16 个活动任务，使用虚拟线程执行。抢占、完成与恢复统一按 Session 行锁顺序执行，避免多个 Worker 同时提交同一 Session 的终态。RUNNING 默认租约 10 秒，每 2 秒续期；时间由数据库 CURRENT_TIMESTAMP(3) 提供。

每次阶段更新、转写落库、最终完成或失败，都必须匹配 RUNNING、owner_id、execution_epoch 和未过期租约。取消和恢复会递增 epoch。旧进程即使恢复执行，也无法写入结果。收到 interrupt 后先持久化取消意图，Worker 定时和输出边界检查执行权。ASR、工具规划和最终模型流共享协作取消信号；取消会解除 HTTP 订阅并唤醒等待中的 Worker，释放执行槽，不中断 JDBC 线程。已进入的同步 MCP / Sandbox 调用仍遵循各自的有界超时与结果 fencing；关闭本地 HTTP 订阅也不代表供应商已撤销远端处理或费用。

服务停止时保留在途任务记录，不将其误报为完成。Worker 启动后立即异步扫描，并持续定时检查。V61 在预算与扩展执行前持久写入 `PREPARING`，纯文本和已声明安全的内置执行链才能标为 `REPLAYABLE`；尚未进入准备的任务为 `UNSTARTED`。只有后两种模式且整个 Run 无模型预留、工具台账、已提交输出并未耗尽恢复次数时，才失效旧 epoch 并自动重排同一 Run。已有模型准入记录即使尚未收到输出，也不自动重做。其余任务及未完成阶段标为 RECOVERY_REQUIRED，并写入 run.recovery_required 事件，保留现场等待核对；旧 token 预留不会清除。自动重排默认最多 2 次，可通过 AGENT_WORKER_RECOVERY_MAX_RESTARTS 配置或设为 0 关闭。

尚未执行的音频任务可以首次运行；进入音频准备后则保守阻断自动重排，不因转写文本已经保存而放开。升级前已运行或已被重排的旧任务缺少准备证明，V61 迁移标为 `UNKNOWN`，不得直接领取重跑。完整模式、升级和扩展声明边界见[任务恢复](task-recovery.md)。

CREATED 与输入在同一事务提交，因此“已 ACK 但尚未开始”的任务可以由重启后的 Worker 接着执行。运行中的供应商请求无法精确续接，页面提供“重新执行（新任务）”。

## 5. 服务端事件与重连

连接第一条控制消息必须为：

```json
{
  "type": "session.resume",
  "session_id": "会话 UUID",
  "resume_token": "创建会话时取得的凭据",
  "client_stream_id": "创建会话时固定的客户端流 ID",
  "last_server_seq": 108,
  "identity_token": "启用认证时填写当前有效的 Bearer JWT"
}
```

服务端校验凭据、当前 JWT 所有者和游标，锁 Session 并增加 connection_epoch，旧连接随后被拒绝。新连接从 last_server_seq + 1 按数据库顺序读事件；追上连接建立时的事件高水位后返回 session.ready。其后的持久事件继续轮询交付，因此历史查询和实时订阅之间不存在丢失窗口。

持久事件包含：session_id、run_id / generation_id、event_id、server_seq、type、text。客户端严格应用最高连续序号；将界面状态和游标在同一 IndexedDB 事务保存。重放重复事件跳过，发现缺口则从已提交游标重连补发，不推进到更大的序号。

server_seq 来自事务内 Session 行计数器，与事件一起回滚，不使用可能因回滚产生缺口的自增 ID。output_seq 是 generation 内输出顺序，business_seq 是业务 Kafka 顺序，三者不可混用。

run.created、generation.started、transcript.final、text.final、终态及恢复状态持久化。text.delta 也进入事件日志；PCM 正文进入持久 Blob 存储，事件保存引用和校验信息。所有交付从统一输出日志按序读取，已完成任务的片段同样可以补发。客户端保存音频后才 ACK 接收；播放游标独立维护，刷新后可继续未播放音频，已播放或主动放弃的片段不重复调度。

默认保留全部事件。可配置保留期仅清理已确认的连续前缀；音频还须已播放或主动放弃，启用的业务 Outbox 须已投递；Outbox 关闭时历史待发记录不阻塞保留清理。客户端低于 retention floor 时收到 recovery.gap 和一致性快照，页面明确提示；Redis 缓存失效则回源数据库。授权 GET /api/sessions/{id} 也可查询状态快照。

## 6. Outbox 与 Kafka

业务事件在 `agent.outbox.enabled=true` 时同事务生成 Outbox 行，`text.delta` / `audio.chunk` 只进入可靠事件日志。该开关默认跟随 `agent.kafka.enabled`；关闭 Kafka 时默认不再新增 Outbox，事件恢复仍正常。可独立保持 Outbox 开启以等待后续投递，此时待发记录仍阻塞输出保留清理。

`agent.outbox.discard-unpublished-when-disabled` 默认 false。仅当 Outbox 关闭且显式开启此选项时，Worker 每 60 秒最多删除 1000 条未发布 Outbox 行，并记录删除数与 `agent.outbox.discarded` 计数；不删除已发布行或可靠事件。Outbox 开启时该选项无效。关闭 Outbox 后，普通输出保留任务仍可按原有 ACK、终态与播放条件删除事件前缀及对应 Outbox 行，与此选项无关。

环境变量为 `AGENT_OUTBOX_ENABLED`、`AGENT_OUTBOX_DISCARD_UNPUBLISHED_WHEN_DISABLED`。共享数据库的各角色须配置一致。关闭期间的事件不会补建 Outbox，之后启用 Kafka 只投递重新启用后产生的事件；历史已存在、未丢弃且未被保留清理的待发记录仍会投递。

启用 relay 后：

1. 选取每个 Session 最早未确认、已到重试时间的事件。
2. 用 session_id 作 Kafka key，event_id / server_seq 写入正文。
3. 生产者启用幂等与 acks=all；Broker ACK 后才标记 published。
4. 发送失败或状态标记失败，5 秒后重试，后续同 Session 事件等待前序确认。

Broker ACK 后进程退出可能造成重复投递，event_id 保持不变。多 relay 或网络超时还可能导致迟到重复，消费者必须按 event_id 去重、按连续 business_seq 检测业务事件缺口，不能把 Kafka Offset 当浏览器恢复游标。现阶段没有业务消费者 / Inbox、死信后台及运维补偿界面；这些是消费方落地时的必要工作。

## 7. 验证与运维边界

| 测试 | 验证范围 |
|---|---|
| DurableStoreTest | 顺序 / 冲突 / 指纹；事务回滚；并发去重与抢占；旧连接及旧执行者 fencing；音频持久化 |
| TransportIntegrationTest | 真实 WS / gRPC，断连任务继续、事件补发、会话隔离 |
| RestartRecoveryTest | 独立 JVM 强杀、文件数据库重开、原命令重发、显式重试、新 generation、游标补发 |
| CompatibleTransportIntegrationTest | HTTP 模型契约、PCM、历史、LLM / TTS 取消 |
| OutboxRelayTest | 真实嵌入式 KRaft Kafka，模拟 Broker ACK 后标记失败，稳定 event_id 重投 |
| tests/recovery.spec.js | Chromium、IndexedDB、刷新、丢 ACK、服务端强杀、离线发件箱、单标签页写入 |

CI 使用 MySQL 8.4 额外执行同一套 Store 一致性测试；本地没有 MYSQL_TEST_URL 时仅运行 H2 分支。数据库备份恢复、磁盘满、长时间积压与跨主机共享 AudioStorage 部署还需上线前演练。

保留期清理默认关闭；启用后只清理符合确认条件的事件前缀。Blob GC 尚未实现，PCM 文件仍会持续占用空间。投产前需补齐对象回收、完整会话删除与容量监控。客户端 IndexedDB 同样不能把清除浏览器数据当成安全的常规恢复操作。

## 连接治理补充

[连接治理](connection-governance.md) 描述当前心跳、keepalive、手动流控、资源预算及重连行为。心跳不替代 event.ack；慢客户端或超额连接被关闭后，任务仍执行，已提交输出从可靠日志重放。ConnectionGovernanceTest 覆盖真实 WS / gRPC 的 ACK 窗口、慢消费者恢复、心跳、空闲、连接限额及命令限流；Chromium 增加保持连接打开但丢弃服务端消息的故障测试。

## 任务观测与汇总

V3 将 traceparent、任务生命周期时间、输出字符 / 字节数与状态写在同一持久任务记录中；输出计数在受 epoch fencing 的事务内更新，重放不累加。ObservabilityIntegrationTest 验证跨 Gateway / Runtime / Worker 的 trace 关联及鉴权，TaskMetricsStoreTest 在 H2 / MySQL 上检查回滚、旧执行者写入拒绝和重试后的汇总。Prometheus 共享数据库快照须按副本取 max；具体语义见 [可观测性](observability.md)。

## 工具执行的恢复边界

工具开始前写调用台账，结果提交受 Run epoch 约束；任务取消或租约丢失后在途调用为 UNKNOWN，不静默重复外部写。进度进入同一可靠 Session 日志，同一 Run 的等价写参数可复用结果。显式 retry 是新 Run，不保证跨 Run 外部副作用去重；协议和验证见 [工具执行](tools-mcp-sandbox.md)。
