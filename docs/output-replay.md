# 可靠输出日志与 Redis Streams 重放设计

## 1. 目标与边界

在客户端断线、切换网关或应用重启后，已可靠记录的文字增量和音频片段仍可恢复。允许重复传输，客户端按稳定 ID 幂等保存和应用。供应商已经生成、但尚未提交到可靠日志的输出，不在交付保证内；中断的模型请求仍遵循显式重试策略。

所有输出均先入可靠日志，再交付客户端，不能只在发现离线时缓存。数据库是恢复依据，Redis Streams 是可重建的近期重放缓存及跨节点共享读取层。Redis 宕机、清空或过期时回退数据库，不以 Redis 单副本 / AOF everysec 作为唯一持久保证。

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

文字增量直接作为数据库事件保存。音频正文先写 Blob 存储、校验并完成持久化，再将引用、SHA-256、长度、片段时间和序号写入数据库。初始提供文件型不可变 Blob 实现，目录必须使用持久卷；它是对象存储接口的本地实现，不等同于已接入 S3。跨主机部署需共享可靠 Blob 后端。

Blob 写入成功而数据库事务回滚可能产生孤儿文件，但不能产生指向未落盘文件的已提交事件。初版不自动回收 Blob，避免与在途写入或未确认引用竞争；后续引用扫描 GC 独立实施。

## 3. 序号与事务

继续使用 Session 的 server_seq 作为全局连续交付游标；每个 generation 另有 output_seq，覆盖文字 / 音频输出。event_id、output_seq、segment_seq、chunk_seq 在重放时不改变。

Worker 持有有效 owner / execution_epoch，事务内锁 Session，递增 output_seq 与 server_seq，写入事件后提交。数据库未确认时不推送。任务终态和最终文本也在同一条 Session 日志中，重放已完成任务的片段不能再以 RUNNING 状态过滤。

逐片输出不进入业务 Kafka Outbox；任务、最终结果等业务事件继续通过原 Outbox 投递。业务事件另有连续 business_seq，不能再要求 Kafka 正文的 server_seq 连续，因为后者包含未进入 Kafka 的音频与文字片段。这样 Kafka 保留业务审计职责，不承担音频实时传输。

## 4. Redis Streams

每个 Session 使用独立 Stream，ID 为 `<server_seq>-0`。投影器按数据库序号写入，重复写入幂等；Stream 正文为事件元数据，音频正文仍由 Blob 引用读取。

Gateway 读取时验证从客户端游标之后开始连续。缺项、缓存失效、Redis 故障或解码失败则回源数据库。历史与实时使用同一读取路径，不再依赖进程内 Pub/Sub。因此 Worker 与 Gateway 分属不同进程时也能读取相同输出日志。

Redis 可配置 TTL / MAXLEN，因为它只缓存副本；这些配置不允许裁剪可靠数据库中的未确认消息。投影失败不阻塞 Worker，恢复后继续投影。

## 5. 客户端确认与音频恢复

事件接收后，客户端在同一 IndexedDB 事务内保存内容、音频正文和连续 server_seq，再发送 event.ack。服务端只接受当前 connection_epoch、且不超过该连接已发送游标的确认。ACK 丢失允许重发，不能以服务端 write 成功替代客户端确认。

二进制音频协议升级为 v2：在原 40 字节头后增加 server_seq、output_seq、event_id，正文从第 72 字节开始。客户端保存成功后才推进游标。旧 v1 客户端需要同步升级。

音频有两个独立进度：

- 接收游标：证明正文已经保存到客户端，可用于交付去重。
- 播放游标：记录当前 generation 最高连续已播放的音频 output_seq；只在对应音频源正常结束时确认，手动停止不得误报已播放。

刷新 / 重连后优先播放 IndexedDB 中尚未播放的音频，再接续新片段。浏览器自动播放受限时提示用户点击启用；不能在未播放时丢弃缓存。播放采用有界调度窗口，积压音频保留在 IndexedDB，不无限创建 WebAudio 节点。

取消任务或点击停止 / 提交新输入时，可显式发送 discarded=true 放弃旧音频；服务端独立记录放弃意图，不能将其假记为“已播放”。被主动放弃的片段不再进入本机播放缓存，可靠日志仍按保留策略处理。任务完成不意味着最后一片音频已经播放完。设备崩溃可能造成最后一片重复播放，不能承诺声音物理上的 exactly-once。

## 6. 保留与缺口

默认不自动删除可靠日志。可选清理只删除超过保留期的连续前缀，而且必须满足客户端已确认、任务已终止、相关业务 Outbox 已投递；音频还需已播放或被明确取消。未确认记录不会因 TTL 被删除。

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

- `AudioStorage` 定义保存 / 校验读取接口，`AudioBlobs` 提供本地 / 共享持久卷实现；还没有 S3 客户端或 Blob GC。
- `DurableStore.output` 对每个输出分配事务序号，`OutputLog` 统一读缓存或数据库，旧进程内 LiveEvents 已移除。
- `RedisOutputCache` 使用 Lua 保证 Stream ID 单调写入，保存正文 SHA-256；损坏缓存触发数据库回源。
- Gateway 对每个连接最多发送 32 条未确认事件，接收 ACK 后继续，避免补发无限积压。
- IndexedDB v2 同事务保存音频正文、界面数据与接收游标。本机未播放音频预算为 16 MB，达到上限明确暂停 / 重连，数据库未确认消息保留。
- WebAudio 调度窗口约 1 秒；已结束但尚未保存播放进度的片段不会再次调度。刷新需重新点击启用音频，这是浏览器自动播放限制。

配置：`AGENT_REDIS_ENABLED`（默认 false）、`AGENT_REDIS_HOST/PORT/PASSWORD`、`AGENT_REDIS_PREFIX`、`AGENT_REDIS_CACHE_ENTRIES`（默认 10000）、`AGENT_REDIS_CACHE_TTL_SECONDS`（默认 86400）、`AGENT_AUDIO_BLOB_DIR`（默认 data/audio）、`AGENT_OUTPUT_RETENTION_MS`（默认 0，不清理）。启用保留期时业务 Outbox 仍须已确认，否则前缀不会删除。

V2 数据库迁移保留既有 Session / Run；二进制协议变为 v2，浏览器必须同步刷新。默认 H2 单进程使用；MySQL + Redis 的跨节点部署还要求共享 AudioStorage，不能让各节点使用互不可见的本地磁盘。

对应测试为 OutputStoreTest、OutputReplayIntegrationTest、RedisReplayTest 与 Chromium output-audio.spec.js；它们补充原有强杀重启、命令去重和 Kafka 测试。真实供应商语音质量、跨主机共享存储部署与容量仍需实际验证。
