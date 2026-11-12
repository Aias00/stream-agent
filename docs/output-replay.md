# 可靠输出日志与 Redis Streams 重放设计

## 1. 目标与边界

在客户端断线、切换网关或应用重启后，已可靠记录的文字增量和音频片段仍可恢复。允许重复传输，客户端按稳定 ID 幂等保存和应用。供应商已经生成、但尚未提交到可靠日志的输出，不在交付保证内；中断的模型请求仍遵循显式重试策略。

所有输出均先入可靠日志，再交付客户端，不能只在发现离线时缓存。数据库是恢复依据，Redis Streams 是可重建的近期重放缓存及跨节点共享读取层。默认可选模式在 Redis 宕机、清空或过期时回退数据库；必需模式在 Redis 故障时暂停实时准入，缓存缺项但 Redis 可用时仍可有界回源，不以 Redis 单副本 / AOF everysec 作为唯一持久保证。

## 2. 数据路径

```mermaid
flowchart LR
    W[Worker] --> B[音频不可变 Blob 存储]
    W --> D[事务输出日志：事件 + 连续游标]
    D --> R[Redis Streams 投影]
    D --> G[Gateway 缺口回源]
    R --> G
    G --> C[客户端 IndexedDB]
    C --> A[接收 ACK / 播放 ACK]
```

文字增量直接作为数据库事件保存。音频正文先写 Blob 存储、校验并完成持久化，再将引用、SHA-256、长度、片段时间和序号写入数据库。默认提供文件型不可变 Blob 实现，目录必须使用共享持久卷；另有[私有 S3 后端](audio-storage.md)，使用条件写入和内容校验。跨主机部署需一致的共享存储配置。

Blob 写入成功而数据库事务回滚可能产生孤儿文件，但不能产生指向未落盘文件的已提交事件。初版不自动回收 Blob，避免与在途写入或未确认引用竞争；后续引用扫描 GC 独立实施。

## 3. 序号与事务

继续使用 Session 的 server_seq 作为全局连续交付游标；每个 generation 另有 output_seq，覆盖文字 / 音频输出。event_id、output_seq、segment_seq、chunk_seq 在重放时不改变。

Worker 持有有效 owner / execution_epoch，事务内锁 Session，递增 output_seq 与 server_seq，写入事件后提交。数据库未确认时不推送。任务终态和最终文本也在同一条 Session 日志中，重放已完成任务的片段不能再以 RUNNING 状态过滤。

逐片输出不进入业务 Kafka Outbox；任务、最终结果等业务事件继续通过原 Outbox 投递。业务事件另有连续 business_seq，不能再要求 Kafka 正文的 server_seq 连续，因为后者包含未进入 Kafka 的音频与文字片段。这样 Kafka 保留业务审计职责，不承担音频实时传输。

## 4. Redis Streams

每个 Session 使用独立 Stream，ID 为 `<server_seq>-0`。投影器按数据库序号写入，重复写入幂等；Stream 正文为事件元数据，音频正文仍由 Blob 引用读取。 Lua 按十进制序号长度及字典序比较 ID，不转为浮点数，避免超过 2^53 后相邻序号被误判为重复。真实 Redis 回归覆盖十进制进位、2^53 边界和 Long.MAX_VALUE 附近的连续写入，以及旧序号 / 重复序号不覆盖已存正文。

Gateway 读取时验证从客户端游标之后开始连续。默认可选模式在缺项、缓存失效、Redis 故障或解码失败时有界回源数据库。必需模式不在 Redis 异常时回源，避免故障流量冲击数据库；Redis 可达但缺项 / 校验失败仍可恢复 SQL 中的已提交输出。历史与实时使用同一读取路径，不再依赖进程内 Pub/Sub。因此 Worker 与 Gateway 分属不同进程时也能读取相同输出日志。

Redis 可配置 TTL / MAXLEN，因为它只缓存副本；这些配置不允许裁剪可靠数据库中的未确认消息。投影失败不阻塞 Worker，恢复后继续投影。

V22 将 Session 主键空间划分为 16 个不重叠范围，所有 Worker 通过数据库短租约领取一批分片工作。游标持久化，完成后立即释放租约，加入的新节点可领取后续工作；崩溃节点的分片在租约到期后接管。完成事务锁定协调行后重新读取数据库时间，旧 token / 过期租约不能提交游标。Redis 请求不占用协调事务。

每次领取最多处理配置数量的会话和每会话事件数，并检查单调时间工作预算。预算不是正在执行的 JDBC / Redis 调用超时；超时调用可能越过租约，游标提交会被拒绝，后续允许幂等重放。单会话部分补齐后可先扫描其他会话，后续扫描按 Redis 尾序号继续。失败会话让出当前批次并持久化共享指数退避，其他分片仍可工作。

投影按 Redis 目标地址和有效 key 前缀的摘要隔离；恢复分支也独立。相同目标的地址别名可能形成不同协调范围，运维需统一连接配置。保留清理有独立的数据库范围与分片游标；各 Worker 必须使用相同保留策略。没有跨节点输出通知或活跃 Session 队列，历史规模仍会影响完整扫描延迟。

## 5. 客户端确认与音频恢复

事件接收后，客户端在同一 IndexedDB 事务内保存内容、音频正文和连续 server_seq，再发送 event.ack。服务端只接受当前 connection_epoch、且不超过该连接已发送游标的确认。ACK 丢失允许重发，不能以服务端 write 成功替代客户端确认。

二进制音频协议升级为 v2：在原 40 字节头后增加 server_seq、output_seq、event_id，正文从第 72 字节开始。客户端保存成功后才推进游标。旧 v1 客户端需要同步升级。

音频有两个独立进度：

- 接收游标：证明正文已经保存到客户端，可用于交付去重。
- 播放游标：记录当前 generation 最高连续已播放的音频 output_seq；只在对应音频源正常结束时确认，手动停止不得误报已播放。

刷新 / 重连后优先播放 IndexedDB 中尚未播放的音频，再接续新片段。浏览器自动播放受限时提示用户点击启用；不能在未播放时丢弃缓存。播放采用有界调度窗口，积压音频保留在 IndexedDB，不无限创建 WebAudio 节点。

取消任务或点击停止 / 提交新输入时，可显式发送 discarded=true 放弃旧音频；服务端独立记录放弃意图，不能将其假记为“已播放”。被主动放弃的片段不再进入本机播放缓存，可靠日志仍按保留策略处理。任务完成不意味着最后一片音频已经播放完。设备崩溃可能造成最后一片重复播放，不能承诺声音物理上的 exactly-once。

## 6. 保留与缺口

默认不自动删除可靠日志。可选清理只删除超过保留期的连续前缀，而且必须满足客户端已确认、任务已终止、启用时相关业务 Outbox 已投递；音频还需已播放或被明确取消。未确认记录不会因 TTL 被删除。`agent.outbox.enabled=false` 时，历史待发 Outbox 不阻塞清理，其对应行随事件前缀一起删除；ACK、终态与播放条件仍然生效。

Session 保存 retention floor。客户端游标早于 floor 时发送 recovery.gap 与一致性快照，页面明确提示历史逐片输出已超出保留期；客户端保存快照和新游标后继续。禁止静默跳过缺口。Redis 缓存过期无需触发此分支，直接数据库回源即可。

## 7. 验收

1. 断线期间产生的每个文字片段与音频片段重连后均能读取，完成任务同样可重放。
2. ACK 丢失 / 重复交付不会重复追加文字或重复保存音频。
3. 服务端重启后仍可读取已提交输出；客户端刷新后仍保留未播放音频。
4. Redis 清空、停止或缺项时，数据库回源结果与原始日志一致。
5. 两个读取实例使用同一数据库及 Redis，可以取得相同序号和正文。
6. 未确认输出不能被保留期清理；过期游标明确返回 recovery.gap。
7. 音频 Blob 丢失或校验不符时明确失败，不推进客户端游标、不假装交付成功。

## 8. 当前实现与配置

- `AudioStorage` 定义保存 / 校验读取接口，`AudioBlobs` 提供本地 / 共享持久卷实现，`S3AudioStorage` 提供私有对象存储实现；Blob GC 与 S3 联合恢复仍待补齐。
- `DurableStore.output` 对每个输出分配事务序号，`OutputLog` 统一读缓存或数据库，旧进程内 LiveEvents 已移除。
- Runtime 定时重放复用批量连接检查得到的高水位：追平后跳过缓存及事件表，有差额时按已知高水位读取；缓存缺项或故障仍回源数据库。已有三参数读取接口保留原行为，连接检查结果的年龄限制见[连接容量验证](capacity.md)。
- `RedisOutputCache` 使用 Lua 保证 Stream ID 单调写入，保存正文 SHA-256；损坏缓存触发数据库回源。
- Gateway 对每个连接最多发送 32 条未确认事件，接收 ACK 后继续，避免补发无限积压。
- IndexedDB v2 同事务保存音频正文、界面数据与接收游标。本机未播放音频预算为 16 MB，达到上限明确暂停 / 重连，数据库未确认消息保留。
- WebAudio 调度窗口约 1 秒；已结束但尚未保存播放进度的片段不会再次调度。刷新需重新点击启用音频，这是浏览器自动播放限制。

配置：`AGENT_REDIS_ENABLED`（默认 false）、`AGENT_REDIS_HOST/PORT/PASSWORD`、`AGENT_REDIS_PREFIX`、`AGENT_REDIS_CACHE_ENTRIES`（默认 10000）、`AGENT_REDIS_CACHE_TTL_SECONDS`（默认 86400）、`AGENT_AUDIO_BLOB_DIR`（默认 data/audio）、`AGENT_OUTPUT_RETENTION_MS`（默认 0，不清理）。`AGENT_OUTBOX_ENABLED` 默认跟随 Kafka 开关，启用时业务 Outbox 仍须已发布才可清理前缀。`AGENT_OUTBOX_DISCARD_UNPUBLISHED_WHEN_DISABLED` 默认 false，显式开启且 Outbox 关闭时每 60 秒最多丢弃 1000 条历史未发记录，不删除可靠事件。关闭期间的事件不会在重新启用 Kafka 后补发；此前未清理的待发记录仍可投递。详见[Outbox 与 Kafka](reliability.md#6-outbox-与-kafka)。

后台维护参数在裸 Java 与两套 Compose 中均可覆盖：

| 环境变量 | 默认值 | 含义 |
|---|---|---|
| `AGENT_OUTPUT_MAINTENANCE_SESSION_BATCH` | 64 | 每轮最多维护的会话数，范围 1–1024 |
| `AGENT_OUTPUT_PROJECTION_EVENT_BATCH` | 128 | 单会话事件上限及每批预留上限，范围 1–1024 |
| `AGENT_OUTPUT_PROJECTION_DELAY_MS` | 100 | 完成本轮投影后等待时间 |
| `AGENT_OUTPUT_CLEANUP_DELAY_MS` | 60000 | 完成本轮保留清理后等待时间 |

每次调度最多领取一个分片页，清理每会话仍最多检查 128 条前缀事件。两种维护只在 worker/all 角色执行；保留期为 0 时跳过清理。完整扫描至少需要各分片页数（每个空分片也占一轮）之和，再加调度间隔、处理时间和退避；应按实际保留窗口与历史规模调整清理间隔。16 个分片限制同一范围最多 16 批并行工作。维护游标不替代数据库事实，也不改变客户端交付游标。

| 共享维护环境变量 | 默认值（ms） | 含义 |
|---|---:|---|
| `AGENT_OUTPUT_MAINTENANCE_LEASE_MS` | 10000 | 分片租约，1000–60000 |
| `AGENT_OUTPUT_MAINTENANCE_WORK_BUDGET_MS` | 2000 | 批次工作预算，25 至租约一半 |
| `AGENT_OUTPUT_MAINTENANCE_IDLE_BACKOFF_MS` | 1000 | 分片扫描到尾后等待 |
| `AGENT_OUTPUT_MAINTENANCE_FAILURE_BACKOFF_MS` | 1000 | 首次失败等待，随后指数增加 |
| `AGENT_OUTPUT_MAINTENANCE_MAX_FAILURE_BACKOFF_MS` | 30000 | 失败等待上限 |

以上参数在裸 Java、两套 Compose 和 Kubernetes ConfigMap 提供配置。V22 从空游标创建协调行，不修改既有 Session / Run；恢复工具验证备份内容后清空维护游标与租约，防止继承旧运行状态。

V2 数据库迁移保留既有 Session / Run；二进制协议变为 v2，浏览器必须同步刷新。默认 H2 单进程使用；MySQL + Redis 的跨节点部署还要求共享 AudioStorage，不能让各节点使用互不可见的本地磁盘。

对应测试为 OutputStoreTest、OutputReplayIntegrationTest、RedisReplayTest 与 Chromium output-audio.spec.js；它们补充原有强杀重启、命令去重和 Kafka 测试。真实供应商语音质量、跨主机共享存储部署与容量仍需实际验证。

## 9. Redis 故障与输出回源准入

每个应用进程共用一个 `CacheAccess`。它限制同时进行的 Redis 输出命令，连续命令异常达到阈值后进入冷却；冷却结束只放行一个命令探测，失败则指数延长冷却，成功恢复正常访问。状态带代次，旧请求迟到的成功不能提前关闭新熔断，旧失败也不能重新打开已恢复的熔断。并发满额直接跳过缓存，不计为服务故障；数据缺项 / 内容校验失败只影响当前读取，不作为 Redis 服务故障。熔断不替代客户端命令 / 连接超时，已经发出的 I/O 仍由客户端处理。在途计数只覆盖本进程尚未返回的调用，不能证明超时命令已在 Redis 远端取消；迟到投影仍依靠不可变事件序号与幂等写入保证安全。

输出数据库读取共用 `OutputReadAdmission`：并发上限和令牌桶同时满足才访问数据库，无等待队列。三参数读取的高水位查询也在额度内，单次获准读取最多执行高水位与事件两条查询；Runtime 已有高水位时只查事件。完整缓存批次直接返回，已追平的连接直接跳过输出读取。Redis 关闭、故障或缓存冷启动时均应用准入，避免故障路径绕过保护。

额度不足抛出内部延后信号，Runtime 保留当前连接、交付游标与 ACK 状态，按配置延迟附加不足 25% 抖动重试。它不发送空的成功结果、不推进事件序号，也不会仅因额度不足关闭连接。再次维护仍复核身份、连接 fencing 与检查点有效期；等待期间撤权会关闭旧连接，不能因曾获准读取而继续交付。普通数据库异常继续走既有故障处理。

| 环境变量 | 默认值 | 含义 |
|---|---:|---|
| `AGENT_OUTPUT_RESILIENCE_CACHE_FAILURE_THRESHOLD` | 3 | 连续命令异常阈值 |
| `AGENT_OUTPUT_RESILIENCE_CACHE_MAX_CONCURRENT` | 16 | Redis 输出命令在途上限 |
| `AGENT_OUTPUT_RESILIENCE_CACHE_OPEN_MS` | 1000 | 首次冷却时间 |
| `AGENT_OUTPUT_RESILIENCE_CACHE_MAX_OPEN_MS` | 30000 | 失败探测冷却上限 |
| `AGENT_OUTPUT_RESILIENCE_FALLBACK_MAX_CONCURRENT` | 8 | 数据库输出读取在途上限 |
| `AGENT_OUTPUT_RESILIENCE_FALLBACK_READS_PER_SECOND` | 500 | 持续输出读取准入速率，非 SQL 总 QPS |
| `AGENT_OUTPUT_RESILIENCE_FALLBACK_BURST` | 64 | 初始 / 累积令牌上限 |
| `AGENT_OUTPUT_RESILIENCE_RETRY_DELAY_MS` | 100 | 额度不足时重试基础延迟 |

裸 Java、两套 Compose 与 Kubernetes ConfigMap 均提供覆盖。以上限制为**每进程**，增加 Runtime 副本会增加集群总额度和总恢复探测数；需结合所有副本、数据库连接池、Worker 与连接检查查询共同预算。该准入不覆盖连接元数据检查、业务 HTTP 查询、Worker 输出写入或缓存投影，也不提供严格的租户公平排队或总数据库 QPS 上限。正在执行的数据库调用不会因额度变化被取消。

指标使用固定维度：`agent.output.cache.inflight`、`agent.output.cache.open`（包括探测状态），`agent.output.cache.requests{outcome=attempted|success|error|busy|bypassed}`，`agent.output.fallback.inflight`、`agent.output.fallback.requests{outcome=admitted|deferred}`。读取额度不足并非数据丢失；应结合延后比例、重放滞后、连接检查耗时与数据库连接池等待调整预算。指标不带用户、租户、Session 或 Redis 地址标签。

`OutputResilienceTest` 验证单探测、迟到回调隔离、退避恢复、并发 / 速率上限及数据库高水位受控；`RedisRecoveryTest` 启停独立真实 Redis 并校验回源和恢复；`RuntimeCheckpointTest` 验证延后后连续交付及等待期间撤权；`OutputFallbackIntegrationTest` 在真实 HTTP / WS / gRPC 和 H2 中用低额度验证两个连接的完整交付。原生 Redis 故障 fixture 使用 `REDIS_TEST_BIN`，默认从 PATH 找 `redis-server`，不停止共享 Redis 服务。

## 10. 缓存投影与重建限速

`ProjectionRate` 为每个 Worker 进程提供独立写入尝试令牌桶：`AGENT_OUTPUT_PROJECTION_RATE_EVENTS_PER_SECOND` 默认 2000，范围 1–1000000；`AGENT_OUTPUT_PROJECTION_RATE_BURST` 默认 256，范围 1–100000。裸 Java、两套 Compose 与 Kubernetes ConfigMap 均可覆盖。

每次投影先预留不超过 `AGENT_OUTPUT_PROJECTION_EVENT_BATCH` 的额度，该额度在本批全部会话间共享。单会话事件查询上限同时受剩余额度限制；没有额度时不领取分片、不读取 Session 页。空分片、没有待补事件、预算到期及领取失败均退回未使用部分；每次 `cache.put` 前消耗一个额度，失败、客户端超时和幂等空写仍计费，不能靠失败重试绕过限速。一次预留只能退还一次。

额度耗尽后不推进到尚未触及的会话。已部分补齐的会话仍按原轮转方式让出机会，后续扫描从 Redis 尾序号继续；维护游标不代表所有输出已经补齐。剩余事件仍可从数据库读取。保留清理有独立游标，不占写缓存额度。

Redis 熔断冷却、单探测在途或缓存并发已满时，投影在领取数据库分片前暂停；冷却结束可重新尝试，不会因为仅看到 open 状态而永久停留。检查与随后 I/O 之间仍存在竞争窗口，迟到故障继续通过共享分片退避和执行预算处理。

该预算控制进程内预留与写入尝试，不保证 Redis 远端逐秒精确 QPS，也不取消已经发出的命令。实际吞吐还受调度间隔、每批事件上限、扫描周期、租约预算与 Redis 延迟约束。多个 Worker 的额度与突发相加，重启恢复初始突发；它不限制尾序号 / 缓存读取、全部 SQL 或其他 Redis 客户端，也不是租户公平排队。

`agent.output.projection.budget{outcome="attempted"|"limited"}` 分别记录写入尝试数、无可用预留额度的投影轮数；不能相加当作事件总量。Prometheus 名为 `agent_output_projection_budget_total`。应结合熔断、数据库回源、交付滞后和 Redis CPU / 带宽调整所有 Worker 的合计预算。

`ProjectionRateTest` 覆盖并发关闭只退还一次、写入收费、空 / 失败领取退额、额度不足不扫描 / 不越过未触及会话，以及故障写入不立即重试。`RedisRecoveryTest` 使用 10 次 / 秒、突发 1 的投影预算，在独立真实 Redis 停机前及重启后均通过实际投影补齐全部事件；不再直接预填缓存。全量验收见[验收记录](validation.md)。活跃会话索引 / 变更通知与目标规模重建压力仍待完成。

## 11. 活跃会话投影与历史修复双通道

V23 新增 `agent_output_projection_scope`、注册互斥行与 `agent_output_active`。每个 Worker 在首次合格投影轮登记其 Redis 目标 / 有效前缀摘要。事件写入在原 Session 事务中以一条 `INSERT ... SELECT ... ON DUPLICATE KEY UPDATE` 向已登记目标合并 `(scope, session)` 的最高待投影序号；多次输出不追加无界通知。事件事务失败时登记也回滚，生产 `append` 拒绝无事务调用。

登记使用当前数据库写语句读取缓存目标，而不是先把目标列表缓存在进程或旧事务快照中。专项验证覆盖 MySQL 8.4 的默认隔离级别与 H2：即使事件事务先建立旧视图、缓存目标随后提交，该输出仍登记到新目标。没有用自增 ID 水位跳过已处理记录，较晚提交的另一 Session 不会因此漏登记。

活跃领取按目标、到期时间与 Session ID 的索引选择，使用 `FOR UPDATE SKIP LOCKED` 及短租约；每次最多处理一个 Session 的有界事件批次。Redis I/O 不占协调事务。完成时重新锁定队列行、取得数据库时间，复核 token / 租约及**当前**目标序号：处理期间又有输出时保留后续工作，已完全追上才删除；新输出也可在删除后重新插入。失败使用共享指数退避，新输出不重置退避；正常未追平至少让出 100ms。过期执行者不能提交或清除接管者的工作。

`AGENT_OUTPUT_ACTIVE_REPAIR_EVERY` 默认 10，范围 1–1000：每 N 个有额度且缓存可尝试的投影轮，预留一轮给原 16 分片历史修复，其余轮处理活跃队列。N=1 为仅修复模式，可用于诊断；此时活跃提示继续合并并保留。空闲活跃轮不会改为完整历史扫描。进程间队列与修复游标共享，轮次策略为进程本地；所有通道仍使用同一进程写入预算。

历史修复不能移除：V23 升级前的数据、新缓存目标登记前的输出、缓存 TTL / 清空，以及混合版本滚动升级中的旧写入器，都可能没有活跃提示。它负责逐步发现这些数据。活跃队列是可重建工作提示，不是用户事件、交付 ACK 或权限事实，不承诺恢复 Redis 内部历史缺项；读取仍逐批校验并可回源。

目标登记最多 **8 个**，注册互斥行使并发登记不会突破上限。同一目标幂等登记；超过上限停止该目标投影并报错，可靠输出与数据库回源仍保留。统一地址别名与前缀，避免无意义的目标增殖。每个已登记目标最多为每个 Session 保留一行提示，废弃目标仍参与登记，需显式退役；没有自动 TTL 删除，避免把暂时离线目标误判为废弃。

退役操作只用于确认不再使用的目标。先停止共享此库的全部写者与 Worker，确认要退役的 64 位 scope 摘要；在运维事务中锁定 `agent_output_projection_registry` 的 id=1 行，依次删除该 scope 的 `agent_output_active`、`agent_output_projection_scope`，再删除其 `agent_output_maintenance` 中 work_kind='projection' 的修复游标。保留清理游标、Session / 事件和其他目标。之后旧目标若重新启用会重新登记并从历史修复建立缓存。当前没有管理后台退役入口，操作需走部署维护流程。

备份包含并校验这三张表；隔离恢复在验证后清空活跃提示和目标登记，保留注册互斥行，再由恢复分支重新建立工作状态。`ActiveProjectionTest` 覆盖合并 / 回滚、登记竞态、提交乱序、接管 / 退避、锁等待后过期、历史数据不阻塞新输出，以及持续活跃下修复机会保留。

该机制减少活跃输出对完整历史扫描的依赖，不能作为目标环境容量或租户公平性证明。每次事件写入增加一条合并提示语句，代价随登记目标数量增长；目标规模的执行计划、写入竞争、重建滞后与长期压力仍需验收。只有缓存目的地摘要和 Session / 序号 / 调度状态进入提示表，不保存额外事件正文或身份凭据。

## 12. 传输恢复信号与熔断探测

故障负载验证发现，仅使用命令熔断指数退避与 Lettuce 默认重连，会在 Redis 进程恢复后继续等待两个退避窗口。现在通过 Boot 的 ClientResourcesBuilderCustomizer 将共享 Lettuce 看门狗重连延迟限制在 `AGENT_REDIS_RECOVERY_RECONNECT_MIN_MS`（默认 100）与 `AGENT_REDIS_RECOVERY_RECONNECT_MAX_MS`（默认 1000）之间；这是同一 Boot ClientResources 的传输重连设置，不是每条用户连接的探测器。

ConnectionActivatedEvent 只表示可以重新尝试。订阅收到事件后推进缓存访问代次、隔离旧 socket 的迟到结果，并在熔断状态允许新代次单次探测；不直接关闭熔断，也不把 TCP / 协议激活当作业务命令成功。只有实际命令成功才关闭熔断。旧代次命令可能仍在途，整体并发上限继续生效；关闭应用时取消事件订阅。Redis 缓存关闭时不订阅。

`agent_output_cache_transport_activations_total` 单独记录传输激活事件，不与命令计数混用。`RedisTransportRecoveryTest` 覆盖订阅生命周期与延迟界限；缓存状态专项验证激活只放行探测、旧在途失败不能覆盖恢复；真实 Redis 测试在十秒冷却下验证激活事件能提前恢复。实际重建时间还取决于活跃提示、退避、写入预算及历史修复，不是单纯的 PING 时间。


## Redis 输出通知与必需模式

设置 `AGENT_REDIS_ENABLED=true` 后，Stream 投影通过同一个 Lua 脚本执行 XADD、更新 TTL 和 PUBLISH。只有新插入事件才通知，消息仅包含 Session ID 和最大 server_seq；通知通道包含当前恢复命名空间及 Redis 端点 / 数据库摘要，隔离不同缓存目标。通知不含正文，也不授权输出。

每个 Runtime 复用一个 Pub/Sub 订阅，通过本地 Session 索引定位连接。突发通知合并到一个共享的 5ms 唤醒任务，连接仍走原有串行队列、ACK 窗口、批量数据库授权检查及连续 seq 校验。订阅回调只标记待检查状态，不直接读取数据库或发送正文。通知到达时已有检查在途的情况会再检查一次，不因旧批次覆盖而丢掉唤醒。

Pub/Sub 通知允许丢失，不承担消息持久化。订阅正常时，活动连接不再每 100ms 空查，改为至多约 1s 的定期对账（不超过授权检查最大年龄）；丢通知、订阅重连、断线恢复仍按已确认 seq 补读。权限 / 租约维护仍然存在，本阶段没有把 SQL 权限事实迁入 Redis，也没有改变逐片 SQL 可靠日志。

新增 `AGENT_REDIS_REQUIRED`，默认 false，保持可选缓存模式兼容。启用时必须同时启用 Redis，并在 Gateway、Runtime、Worker 一致设置：

```properties
AGENT_REDIS_ENABLED=true
AGENT_REDIS_REQUIRED=true
```

必需模式按进程本地健康状态准入：Redis 故障时，新 Session 返回 503、新 WebSocket 返回 1013、Runtime 拒绝新 RPC / 新任务命令，Worker 暂停领取新任务；`redisDelivery` 就绪检查为 DOWN。Runtime 额外要求本机 Pub/Sub 订阅健康；独立 Gateway / Worker 不自动汇总远端 Runtime 的订阅状态，已接受任务仍可独立于连接执行。既有已提交任务与输出仍保存在 SQL，Redis 恢复后继续领取和补发。取消、管理、撤权及读取持久快照仍可使用数据库。健康探测每秒一次，缓存状态有效期 2s，故障准入检测有调度与探测延迟，不是瞬时屏障。Redis 读取额度耗尽只延后输出，不回源、不把短时拥塞当成连接故障。

指标包括 `agent.output.notifications{outcome=received|subscribed|subscription_error|listener_error|dropped}` 与 `agent.output.notifications.available`。回调执行器仅两个处理线程、最多 1024 个排队回调，过载时丢弃通知并依靠周期对账恢复，不能改成无限排队。

验证覆盖原子写入后可读、重复写入不重复通知、监听注销、Redis 异常不回源、缺项受限恢复、通知合并与丢失补读、真实 Redis 停机后的准入 / Worker 暂停及恢复重放。新增真实 Redis 通知测试使用 `REDIS_TEST_PORT`；独立停机测试使用 `REDIS_TEST_BIN` 启动并关闭专属 Redis，不操作共享服务。SQL 写放大、连接租约迁入 Redis 和 Redis 作为唯一输出持久层不属于本阶段。
