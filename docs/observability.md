# 执行链路可观测性与任务指标

AI 专用观测包括逐次 Provider 请求的 generation、Agent / tool / retriever 类型和可选正文脱敏；应用 API 另已关联受理、排队、输出持久化、SSE 订阅与可选业务 ACK，通过 OTLP 接入 Langfuse。完整任务 metadata、各交付边界、配置和验收限制见 [Langfuse 接入](langfuse.md#应用任务的工程内追踪契约)。

## 任务名称与输入输出

2026-11-04：Langfuse v4 events_only 的运行 Observation 已适配显式业务任务名；`agent.operation.name=agent.run` 保留固定阶段标识，指标 operation 不变。任务级 Input/Output 是引用与持久结果状态，模型 generation 正文仍默认关闭。开启需提供 `AiContentSanitizer` 并配置 `redacted`；长正文有省略上限，不代表完整原文归档。具体字段及边界见[Langfuse](langfuse.md#任务名称和输入输出展示)。已知用量、缺失用量、估算成本和实际费用必须区分；未提交的核算实现不计入已发布能力。全局能力边界见[中台总览](platform-capabilities.md)。

## Worker 领取唤醒

`agent_worker_wakeup_total{source="local|redis",outcome="..."}` 来自 `WorkerNotifications` 的 `agent.worker.wakeup` counter。`local/received` 表示本进程提交或名额释放产生提示，不保证本机有 Worker、已领取或已经开始执行；`local/signal_error` 表示本地通知回调失败。Redis 的 `published/received/subscribed` 分别表示发布完成、收到合法 ready 提示和订阅建立；`publish_error/subscription_error/dropped` 记录故障或有界发布器拒绝。它们都不是业务任务计数，不应相加当作吞吐量。

唤醒只促使 Worker 扫描 SQL 队列，不含 task/用户/正文，也不替代租约、权限或公平准入。启动与周期扫描保留，Redis 故障不等于队列丢失；执行进度仍结合 `agent_worker_active`、持久任务状态、排队时延和数据库等待判断。当前没有新增 Worker 通知可用性 gauge，不能把原生 Redis 输出链路的 available 指标解释为此通知通道状态。

V60 的模型容量等待沿用 `CREATED` / 应用 `QUEUED`，因此总排队数同时包含首次排队与等待重试。`agent_run.model_not_before` 表示最早可再次领取时间，`model_wait_deadline` 表示不可延长的绝对期限，`model_wait_attempts` 是已提交的等待次数；历史任务默认为 0。逐 Run 的 attempt / transition 以 `model_capacity_wait` 记录退回队列，以 `model_capacity_wait_expired` 记录等待失败；这些写入与公开事件在同一事务提交。

`agent.model.wait` 的固定 outcome 为 `deferred` / `unsafe` / `fenced` / `expired`，只记录 Worker 尝试持久等待的结果；安全声明检查前拒绝的请求和后台过期扫描不计入此 counter。`agent.task.capacity_wait` span 对应这次持久转换，重排成功的执行 attempt 不标为模型执行错误；恢复扫描另带 `capacity_wait.expired` 数量。指标不包含租户、Run 或容量组标签，完整状态仍以数据库与任务事件为准。

排查时先看上述持久字段与原 API deadline，再对照 `agent.model.admission` 的 concurrency_limited / rpm_limited / tpm_limited 计数和 `agent_models_permits` 快照。容量拒绝次数可以多于任务数，也不代表供应商收到请求；业务端收到 `task.queued` 后继续追踪原 task。等待终态错误码为 `MODEL_CAPACITY_WAIT_EXPIRED`，原 API deadline 到期优先 `TASK_DEADLINE_EXCEEDED`。即使本机模型策略漂移暂停领取，独立超时维护仍须推进；唤醒提示不保证任务已经到时或获准。当前未增加等待专用仪表盘与分位数，不能从 attempt 次数推导实际模型首 Token 延迟。

## 首文本与 SSE 交付延迟

首个 SSE 心跳或角色帧不等于首个可展示文本。Worker 对每次实际 chat 请求记录第一个非空文本，对每个执行 epoch 记录第一个成功提交的文本输出；工具调用但没有文本、失败且没有文本的请求不产生零耗时样本。

| Prometheus 直方图 | 计时范围 |
|---|---|
| `agent_first_output_latency_seconds{stage="model_first_text"}` | 每次模型请求开始到首个非空文本到达，包含本机到模型端的请求和传输等待 |
| `agent_first_output_latency_seconds{stage="first_text_to_commit"}` | 当前执行 attempt 收到首个文本，到首个通过 fencing 的文本输出事务成功返回 |
| `agent_api_events_first_preview_delivery_seconds{mode="live"}` | 订阅打开后新增的首条预览，从数据库事件创建到 Gateway 向响应流水线交付该事件 |
| `agent_api_events_first_preview_delivery_seconds{mode="replay"}` | 订阅打开时已存在的首条预览，单独统计历史重放的年龄 |

直方图导出 `_bucket`、`_count`、`_sum`。前两段采用本机单调时钟；SSE 段使用共享数据库时钟计算事件年龄，再用 Gateway 单调时钟累计本机等待，避免直接相减不同主机的系统时钟。事件创建时间早于事务提交，因此 SSE 段包含该事务剩余时间，不能与首文本持久化耗时简单相加。SSE 交付点是服务端 `onNext`，包含本地背压等待，但不包含代理缓冲、网络传输或浏览器渲染。要测用户实际首屏，业务端仍需记录自身收到和展示时间。

例如，按 stage 查看五分钟 P95（将 `0.95` 改为 `0.50` 查看 P50）：

```promql
histogram_quantile(0.95, sum by (le, stage) (rate(agent_first_output_latency_seconds_bucket[5m])))
histogram_quantile(0.95, sum by (le) (rate(agent_api_events_first_preview_delivery_seconds_bucket{mode="live"}[5m])))
```

多个独立环境应先用 job / cluster 筛选；无样本不代表耗时为零。上述直方图是本进程观测，重启归零，不替代数据库任务历史。Worker 使用 `operation=first_output` 日志记录 model_request、model_first_text、first_text_received、first_text_committed；通过 trace_id、run_id、session_id、execution_epoch、model_request 关联单次任务。Gateway 使用同一 operation 和 `stage=sse_first_preview`，记录 task_id、event_seq、mode 与交付时间，可通过任务记录关联 Run。日志不含正文或凭据，也不把这些 ID 放入指标标签。原有 `agent_run.first_output_at` 和任务汇总接口语义保持不变。

API 通知使用以下逐进程指标：

| 指标 | 含义 |
|---|---|
| `agent_api_events_wakeup_total{source,outcome}` | 本地 / Redis 通知接收、发布、丢弃及订阅 / 发布错误；一次提交可能在本地和 Redis 各计一次，不能视作任务数 |
| `agent_api_events_read_total{trigger}` | initial / page / wakeup / fallback 触发的日志读取尝试 |
| `agent_api_events_subscribers` | 本机活动通知观察者，最多 128 |
| `agent_api_events_publish_pending`、`agent_api_events_publish_active` | 合并后的待发布任务数与正在发布数；等待最多 256，发布最多 1 |
| `agent_api_events_redis_subscribed` | 本机 Gateway 是否已订阅 Redis 通知；Worker 或未启用 Redis 时为 0 |
| `agent_api_stream_frame_rejected_total` | 编码后完整 SSE 帧超过字节预算的拒绝次数，跨 DataBuffer 仍累积 |
| `agent_api_stream_transport_pending_bytes` | 本机所有受保护 SSE 响应中，已交给 Netty 而 promise 尚未完成的正文总字节数 |
| `agent_api_stream_transport_closed_total{reason}` | 因 `pending_bytes/write_stall/write_failure` 关闭响应的次数，不表示 Worker 任务失败 |

通知故障不改变已提交任务状态；Gateway 继续从同一 SQL 游标每 250ms 回退读取。排查延迟时，先比较模型首文本与持久化，再看 live 预览交付、fallback 比例和数据库等待；不要把历史 replay 年龄当作实时生成延迟。完整配置及冻结版本语义见[执行配置](application-api.md#模型绑定与执行配置)。

出现 pending_bytes 或 write_stall 关闭时，检查业务后端是否持续读取、代理缓冲及网络写入是否停滞；这些指标不测浏览器消费速度。pending gauge 只计尚未完成的正文，不包含内核/TLS 缓冲和上游预取，也不是总连接内存。write_stall 检查所有尚未完成的 headers/body/trailer promise，因此正文 pending 为 0 仍可能因头部或尾部写入停滞关闭；无未完成写入、仅等待模型内容时不触发此超时。帧拒绝可能发生在响应头提交后，因此客户端可能只看到断流；保留最后已处理的完整事件游标重连，同帧持续失败时改查任务和结果并核对字节预算。

V40 的终态公共事件保留默认对 v2 开启 7 天，对 v1 默认关闭。`event_floor` 是已删除最高序号，`events_expires_at` 是持久化的最早清理时间；分页删除会让实际清空稍晚于截止。`410 EVENT_HISTORY_EXPIRED` 表示请求游标落入已删除范围，不是执行失败；应取任务/结果快照，不重提任务。清理不删原生审计、任务或幂等，慢订阅也不延长期限；本轮尚未新增保留清理专用指标，诊断以持久水位和固定错误码为准。默认值、历史升级宽限和暂停规则见[事件保留配置](application-api.md#sse-字节预算与事件保留)。

V59 的[上下文正文保留策略](context-resources.md#可配置的正文回收)使用独立指标，不能与公共事件裁剪混用。仅 Worker / all 角色执行维护，默认两种 TTL 均为 0，不扫描；启用后先通过 `mode="dry_run"` 观察资格，再允许实际回收。

| Prometheus 指标 | 含义 |
|---|---|
| `agent_api_context_cleanup_scanned_total{mode}` | 本轮检查资源数的累计值，包含被跳过或失败的候选 |
| `agent_api_context_cleanup_eligible_total{mode}` | 满足当前保留条件的累计观察数；dry-run 重扫同一资源会重复计数 |
| `agent_api_context_cleanup_purged_total{mode}` | 已提交正文清空的资源数，dry-run 不增加 |
| `agent_api_context_cleanup_purged_bytes_total{mode}` | 已提交回收正文的原始 UTF-8 字节数，不等同于数据库文件缩小量 |
| `agent_api_context_cleanup_skipped_total{mode}` | 锁忙、资源已变化等跳过次数，由后续扫描重新检查 |
| `agent_api_context_cleanup_failed_total{mode}` | 扫描或单资源事务失败次数，不包含未提交的回收量 |

这些计数只按 `mode=dry_run|apply` 分类，属于进程累计观测，重启归零；没有资源、应用或租户标签。`scanned` / `eligible` 不是去重库存，跨轮或跨副本累加不能推算资源总数。实际资源状态以 GET 的 `deleted`、`body_retained`、`purged_at` 为准；墓碑、引用和元数据配额仍保留。失败计数持续上升时结合数据库健康和锁竞争检查，当前未新增专用告警规则或自动启用清理。

## 原生 WebSocket / gRPC 背压

原生 Session 链路独立于应用 SSE。新增指标使用固定类别，不将用户、Session、Run 或连接 ID 作为标签：

| 指标 | 含义 |
|---|---|
| `agent_operations_total{operation="runtime.grpc_backpressure",outcome="ready_timeout"}` | Runtime 的响应方向持续 `isReady=false` 超时，关闭该 RPC |
| `agent_operations_total{operation="runtime.grpc_backpressure",outcome="event_too_large"}` | 单个持久 protobuf 事件超过未确认字节窗口，关闭该 RPC并保留日志 |
| `agent_gateway_ws_frame_rejected_total` | Gateway 在有界 UTF-8 / 二进制编码阶段拒绝过大 payload |
| `agent_gateway_ws_transport_pending_bytes` | 本进程受保护 WS 中，已进入网络写入处理器且 write promise 未完成的 payload 总字节数 |
| `agent_gateway_ws_transport_closed_total{reason}` | WS 网络层以 `frame_bytes/pending_bytes/write_stall/write_failure` 分类的关闭次数 |

gRPC `isReady` 只证明当前 API 可继续提交消息，不证明网络或浏览器已消费；业务 ACK 字节窗口按实际 `onNext` 后尚未确认的持久 protobuf 计数，保留原 32 条上限。WebSocket pending 指标则按实际编码 payload 统计，音频的 72 字节应用协议头计入，不含 WebSocket framing、内核、socket、TLS 缓冲，以及 Netty sender 有限预取中尚未进入写入处理器的已编码帧。旧 protobuf 队列在编码交接时扣减；这些独立预算没有共享预留，不能当作总连接内存硬上限。零字节控制帧仍可有未完成写入，所以 pending bytes 为 0 时也可能触发 write_stall。

这些关闭不等于 Run 失败或取消。排查时先区分 Runtime readiness、业务 ACK、WS 编码帧和网络写入哪个限制触发，再看该连接的恢复和任务终态；不要通过更换 command_id 或重建任务恢复传输。断线客户端重放已提交事件，已有鉴权、连接 epoch 与快照恢复仍生效。连接名额可能等在途串行工作结束后才归还，相关 `agent_runtime_connection_slots_inuse` 与 release 指标沿用原语义。配置与确认层级见[连接治理](connection-governance.md#双向流控)；本轮没有据此宣称通过目标环境连接容量验收。

## 任务流转与恢复观测

任务持久审计见[状态流转和执行尝试](task-state-audit.md)。新增 runs/{run}/history 会话接口可以查逐条状态变化、每次 Worker 领取和恢复谱系，不以进程日志或抽样 Trace 作为唯一依据。

| 指标 / 追踪 | 含义 |
|---|---|
| agent_operations_total{operation="task.transition",outcome} | 当前进程成功提交的 Run 状态变化次数，outcome 为小写状态；包含自动重排的中间 RECOVERY_REQUIRED，不等于待处理积压 |
| agent_operations_total{operation="worker.recovery.decision",outcome} | 成功提交的恢复决策次数，outcome 只取 requeued / disabled / limit_reached / blocked_output / blocked_tools / blocked_model / blocked_preparation |
| agent_operations_total{operation="worker.recovery.scan",outcome} | 扫描结束次数，success 包含空扫描，error 表示扫描异常；扫描中已提交部分任务后发生异常时，已提交决策仍保留 |
| agent_operation_duration_seconds{operation="worker.recovery.scan",outcome} | 扫描耗时直方图；Trace 的 recovery.processed 属性记录本次成功扫描处理数，不增加指标标签 |
| agent_tasks_persisted{status="RECOVERY_REQUIRED"} | 当前仍需核对的任务数，来自持久汇总；不要用状态变化速率推导当前积压 |
| agent_tools_persisted{status="UNKNOWN"} | 结果不明工具数，包括读工具，需要结合台账识别业务副作用 |

扫描 span 没有具体 Run 父级，是 Worker 的周期运维操作；任务实际重新执行仍沿用持久 traceparent，并使用新的 execution.epoch 属性区分 attempt。扫描失败日志使用既有脱敏异常诊断。无客户端在线也会恢复；查询接口不会启动扫描。

恢复决策和状态计数在事务提交后增加，重启会归零且存在提交后计数前的故障窗口；准确历史以数据库为准。标签不使用 Run、会话、租户、owner、异常正文或动态阶段名。

`blocked_model` 表示整个 Run 已有持久模型预留，即使没有输出也禁止自动从头执行；它不能证明供应商收到请求或已经计费。`blocked_preparation` 表示执行准备缺少可重放证明，包含 PREPARING、UNKNOWN、未知模式和带原始音频的 REPLAYABLE。`UNSTARTED` 表示尚未进入预算与扩展执行，包括未执行的音频；`REPLAYABLE` 也必须同时通过模型、工具、输出和次数检查。多个条件同时存在时按关闭、次数、输出、工具、模型、准备顺序只记录一个主原因。

排障可依次查看：

1. agent_tasks_persisted 和 agent_tasks_aggregate_timestamp，先确认持久状态与采集新鲜度。共享数据库的副本取 max，不能相加。
2. worker.recovery.scan 的 error 速率及耗时，再看 Hikari pending、超时和数据库故障，区分扫描慢与模型慢。
3. worker.recovery.decision 的 blocked_* / limit_reached；查询该 Run 的 history、tools 和 context 定位阻断条件。
4. 按 Run ID / epoch 关联结构化日志和执行 Trace，查看模型、工具、RAG、TTS 等耗时。Run 最新时间字段不代表所有 attempt 的累计时长。

参考查询：

```promql
sum by (job, instance, outcome) (rate(agent_operations_total{operation="worker.recovery.decision"}[5m]))
sum by (job, instance) (rate(agent_operations_total{operation="worker.recovery.scan",outcome="error"}[5m]))
histogram_quantile(0.95, sum by (le, job, instance) (rate(agent_operation_duration_seconds_bucket{operation="worker.recovery.scan"}[5m])))
max by (status) (agent_tasks_persisted{status="RECOVERY_REQUIRED"})
```

现有仓库提供 Prometheus、Grafana、OTel Collector 和 Tempo 的部署配置，以及采集失联、任务失败、汇总过期、数据库等待等告警规则；配置存在不等于当前机器已启动或已接入生产。本次新增恢复指标尚未增加专用 Grafana 面板或恢复告警规则，也未验收真实 Alertmanager 通知和独立日志存储。没有重新执行高并发压测，不能据此宣称新增审计开销已满足此前容量目标。

## SCIM 与身份续验告警

`AgentScimServiceFailures` 对每个 job / instance 检查两个来源：HTTP busy / unavailable 响应，或共享变更准入 unavailable。任一来源的五分钟失败速率大于零并持续满足两分钟即告警；同一实例同时出现两种信号只形成一条告警。准入计数也能覆盖尚未形成 HTTP 响应的预算故障。成功、正常 429 限流、身份拒绝、非法请求、资源冲突和不存在不触发该规则。for 约束的是滚动速率条件，不意味着每个请求连续失败两分钟，单次故障也可能在窗口内保持条件。

结合 `agent_scim_http_active` / limit、共享准入 accepted / limited / unavailable、Hikari 等待和数据库可用性定位原因。限额耗尽与数据库故障含义不同；正常 limited 不应通过这条故障告警推导为服务不可用。指标和共享额度边界见[账号同步](scim-provisioning.md)。

`AgentIdentityVerificationFallback` 按 job / instance 检测 `runtime.identity_check / deferred` 的五分钟平均速率超过每秒 1 次，并持续五分钟。它表示失效连接的身份分类名额持续不足，正在采用普通关闭和 HTTP 复核；不表示授权绕过或确认用户登录无效。测试中的单次大批回退、低速回退和其他 Runtime 操作不告警。结合 identity check active、maintenance concurrency、数据库池等待和集中撤权记录排查；不能据此清空会话或停用 fencing。阈值需要结合目标部署的实际撤权负载调整。

两条规则均保留实例维度，健康副本不会掩盖异常副本；不引入租户、账号、subject 或凭据标签。没有相应计数的空闲 / 关闭功能不会触发这些规则，指标采集失联仍由 scrape 告警处理。规则已用 promtool 验证，真实 Alertmanager 接收方与通知投递尚未验收。

## OIDC 后台退出

`agent_operations_total{operation="agent.oidc.backchannel.logout"}` 区分 accepted / duplicate / invalid / disabled / busy / unavailable；含义与接口边界见[后台退出指标](oidc-backchannel-logout.md#处理结果指标)。AgentOidcBackchannelLogoutFailures 只对 busy / unavailable 按实例检测，不把正常重复或无效 Token 触发的 400 当作内部故障。审计 / 数据库异常与验证拒绝分开计数，协议响应仍保持固定状态且无内部错误正文。告警需结合数据库、JWKS 和容量定位；已有规则回归不代表真实通知已送达。

## 工具并发名额释放

`agent_operations_total{operation="agent.tool.release"}` 的固定 outcome 为 released / absent / error，含义见[共享工具并发](tools-mcp-sandbox.md#跨-worker-并发准入)。AgentToolPermitReleaseFailures 按 Worker 实例检测持续释放错误；absent 是旧 token 或已过期许可的正常结果，不告警。发生错误时结合数据库可用性、容量锁和 agent_tools_permits 排查，避免通过删除在途许可强行释放仍可能运行的远端调用。当前仅验证规则触发和恢复，实际 Alertmanager 通知接收方尚需接入。

## 密码哈希容量

每个应用进程公开 `agent_login_hash_active`（正在占用哈希名额的操作数）与 `agent_login_hash_capacity`（配置上限），不可把多副本的比值直接相加。`agent_login_hash_rejections_total{operation="encode|verify"}` 记录并发名额不足产生的 login_busy / HTTP 503；不包含数据库故障、共享登录限流或密码错误。`agent_login_hash_duration_seconds` 记录获准操作的次数、总耗时及最大耗时，包括哈希异常；耗时不等于完整 HTTP 登录延迟。未知账号的 dummy 校验计入 verify，启动时预热不计入请求指标；默认未开启分位数或直方图桶，不据此推导 P95。

标签只有固定 encode / verify，不含租户、账号、密码、IP 或哈希。AgentLoginHashCapacityRejected 按 job / instance 汇总五分钟拒绝速率，连续两分钟大于零告警；不会因别的健康实例仍有名额而掩盖当前实例。先检查实例负载、异常登录流量和 hash concurrency，再结合数据库响应指标诊断；不应通过降低密码哈希强度恢复容量。实际通知接收方仍需配置。

## 登录状态清理

Worker 每分钟分批清理登录凭据、登录会话、限流桶和 OIDC 流程，每类 SQL 最多删除 1000 条。按表顺序执行，某表 SQL 失败后仍继续其他表；失败日志只含固定类别及异常类型。数据库时钟查询失败时，四类失败各记录一次，成功时间保持原值。

| 指标 | 语义 |
|---|---|
| `agent_login_cleanup_enabled` | 此 Worker 是否启用内置登录清理；禁用为 0 |
| `agent_login_cleanup_deleted_total{table}` | 本 Worker 实际删除记录累计数 |
| `agent_login_cleanup_failures_total{table}` | 本 Worker 清理失败累计数，含时钟不可用而跳过该类清理 |
| `agent_login_cleanup_batch_full{table}` | 最近一次成功清理是否删除满 1000 条；失败不改写 |
| `agent_login_cleanup_last_success{table}` | 最近一次成功清理的数据库时间，UNIX 秒；从未成功为 0 |

table 仅为 tokens、sessions、throttle、oidc_flows，不含账号、租户、会话、异常正文或凭据。指标为逐进程观测；满批说明预算可能不足，不是数据库精确积压计数。多个 Worker 的删除计数可按实际工作量求和，成功时间与满批状态保留实例维度。Grafana 增加删除率、失败率、满批及成功时间间隔四个面板。

AgentLoginCleanupFailures 按 job / instance / table 的五分钟失败速率大于零、持续两分钟告警。AgentLoginCleanupStale 在清理启用且最近成功时间超过 180 秒、持续两分钟时告警；从未成功的启用 Worker 同样能被检测，禁用 Worker 被排除。登录清理规则及其他运维规则由 promtool 时间序列回归验证；尚未配置实际 Alertmanager 通知接收方。看板仅验证 JSON / PromQL，未在真实 Grafana 展示验收。

## 追踪链路

当前链路为 `agent.gateway.command → agent.runtime.command → agent.run → agent.stage.asr / llm / tts`。命令在 Gateway 创建 span，W3C traceparent 通过 protobuf ClientEvent 传递，Runtime 的接受命令 span context 与 Run 同事务保存。Worker 即使晚于连接关闭才领取任务，也从持久 context 创建子 span；异步线程、任务排队和输出重放不会丢掉关联关系。

应用 API v1 / v2 使用 `agent.api.submit` 持久 parent，关联 `agent.task.queue`、`agent.run`、聚合 `agent.task.output`、`agent.task.complete / fail`，以及每次订阅的 `agent.api.events` 和可选 `agent.api.ack`。幂等重试额外关联 `agent.api.submit.replay`，不覆盖原 parent。任务 metadata 随工程内执行阶段与异步模型上下文传递；SSE 统计止于响应 Publisher 交付，ACK 结果以事务提交为准，均不推断外部业务实际完成。具体字段和旧任务缺少 parent 的限制见[工程内任务追踪契约](langfuse.md#应用任务的工程内追踪契约)。

v3 三模式使用 `agent.execution.submit` 作为父级，节点经 `agent.workflow.dispatch` 进入同一子任务链路；用 `workflow.id` 关联整次执行，`workflow.node_id / node_kind / round` 区分静态节点、规划和委派。`execution.mode` 标明执行模式。父级没有独立模型调用；父级进度订阅与 ACK 复用 `agent.api.events` / `agent.api.ack`，`delivery.transport=sse|websocket` 区分传输；详见[三模式追踪](langfuse.md#三种执行模式的关联)。

采样关闭只影响导出，合法 trace context 仍可关联。无效 context 被忽略，不采信全零 trace / span ID。重复命令可以产生新的接入 span，但不重写原任务的持久 context，也不重复创建任务。显式 run.retry 创建新 Run 与新执行 span；此前中断的 Run 保持其状态及追踪记录。Worker 的有条件自动重排沿用原 Run，下一次领取使用新 execution_epoch 和新执行 span，逐次历史见状态审计。

阶段回调只入有界生产链路的信号队列，由协作式 Worker 记录阶段状态与 span，避免 Reactor 取消中断 JDBC。阶段 span 起点取实际回调时间，包含等待第一段模型输出的时间。传输 ACK / heartbeat 不创建逐包业务 span，避免按 token 生成追踪数据。当前 trace 覆盖任务和模型阶段；RAG、工具、MCP、Sandbox 已接入同一追踪框架。

日志记录 operation、outcome、trace_id、span_id、run_id、session_id、duration_ms，不记录 prompt、模型错误正文、密钥或音频。trace_id / run_id 只用于日志和 span attribute，不做 Prometheus label。当前日志为 SLF4J 结构化键值；日志收集平台可提取这些字段，尚未部署独立的日志存储。

Worker 执行失败时额外记录异常类型、根因类型、SQLState / 数据库错误码及应用源码位置，用于区分数据库竞争、模型传输和工具异常。诊断只提取这些字段，不输出异常 message、完整堆栈或 SQL 参数；客户端仍收到固定的失败说明。异常链遍历有上限，并处理循环引用。

## 两种指标语义

**进程内观测指标**描述本实例的尝试和耗时：

| Prometheus 指标 | 含义 |
|---|---|
| agent_operations_total{operation,outcome} | 本实例完成的观测操作数；重启会归零，重复命令会产生接入操作 |
| agent_operation_duration_seconds_bucket / count / sum | 操作耗时直方图；用于 rate 和 P95 |
| agent_worker_active | 本实例占用的执行槽位，包括正在协作取消的任务 |

**持久汇总**从数据库事实读取，不能用进程 Counter 代替：

- `agent.tasks.persisted`（Prometheus 为 agent_tasks_persisted）按 CREATED / RUNNING / COMPLETED / FAILED / CANCELLED / RECOVERY_REQUIRED 分组。共享同一数据库的副本会暴露相同统计，集群查询使用 `max by(status)`，不能把副本求和。多个独立数据库必须用额外的集群 / 租户外部标签区分。
- agent_outbox_pending、agent_delivery_unreceived 同样是共享数据库快照，跨副本取 max。Worker 活动数和操作速率则按实例求和。
- agent_tasks_aggregate_timestamp 表示最后一次成功收集的时间，默认 5 秒采集一次；DB 异常时保留旧值，配合 staleness 告警，不能把旧值当作实时事实。
- Run 在事务中保存 created_at、started_at、first_output_at、finished_at、text_characters、audio_bytes。输出量只在通过执行 epoch fencing 的日志写入事务中递增，重放 / ACK / Redis 投影不会重复计数；状态和输出日志裁剪也不会删除这些指标。
- text_characters 是 Unicode code point 数，**不是 token 数**。compatible 模式已独立采集供应商 token usage，并保存请求预算预留；实际 usage 缺失时为 null。未配置价格表，不计算金额，也不能从字符数推算账单。audio_bytes 是可靠音频正文字节数。
- 汇总接口返回任务数及耗时 sum / 对应有效任务 count。平均耗时用 sum/count；旧迁移数据的未知时间保留为 0，并从耗时分母排除，不能用 0 当作旧任务的真实延迟。未执行即取消的任务也不计入执行耗时。

## API 与健康检查

`GET /api/sessions/{id}/metrics` 需要与快照相同的 `Authorization: Bearer <resume_token>` 和 `X-Client-Stream`；返回该会话的持久汇总与最近 100 个 Run 的时间、输出量和 traceparent。

`GET /api/admin/tasks/summary?since=<epoch_ms>&until=<epoch_ms>` 需要 `X-Admin-Key`。只有配置 AGENT_ADMIN_KEY 才启用；未配置返回 404，错误密钥返回 401。时间范围按 Run.created_at 过滤，since 包含、until 不包含，状态为查询时当前状态。接口不返回 prompt、音频或凭证。

Actuator 仅暴露 health 与 prometheus。`/actuator/health/liveness` 检查存活；`/actuator/health/readiness` 检查应用就绪、数据库与 gRPC。Gateway 通过标准 gRPC Health/Check 验证 Runtime 的 SessionService，复用内部鉴权与 mTLS，500ms 总期限内允许冷连接/IDLE 恢复；READY 通道若密钥错误或服务不可用仍判为 DOWN。Runtime 检查本地 gRPC 服务，Worker 无通道时该项正常；readiness 不替代业务调用验收。分角色升级需先升级 Runtime 的 Health 服务，再升级 Gateway。默认 `AGENT_REDIS_REQUIRED=false` 时，Redis 故障回源，不影响 readiness；显式启用原生实时交付的 required 模式时，`redisDelivery` 检查失败会影响就绪。新增 API SSE 通知自身始终保留 SQL 回退，不增加就绪失败条件。health 不暴露详细连接信息。数据库检查失败时 readiness 返回 503，liveness 独立保持进程存活，避免数据库故障引发全体应用重启；数据库恢复后健康检查可再次通过。`ReadinessFailureTest` 通过可控 DataSource 连接失败验证这一转换，未模拟连接池耗尽、慢查询或网络黑洞；探针周期、超时及 JDBC 等待上限仍须按目标环境联合验收。

默认 HTTP 仍只监听 loopback，管理端点与应用共用端口。部署时设置独立 MANAGEMENT_SERVER_PORT / MANAGEMENT_SERVER_ADDRESS，管理端口仅允许内部采集网络访问；不要把 Prometheus 与健康之外的 Actuator 管理 API 放到公网。全局汇总密钥通过环境 / Secret 注入，不写入镜像和仓库。

通过 DatabaseTasks 的 HTTP JDBC 工作使用有界虚拟线程任务执行（默认 64 个并发，可用 AGENT_DB_HTTP_CONCURRENCY 配置）；客户端断开不会中断在途数据库 I/O。任务会继续到成功或 JDBC 超时，避免取消关闭 H2 的共享 FileChannel。超过准入上限返回 503。

## 运行观测栈

提供 [Compose 配置](../deploy/observability/compose.yml)：OTel Collector → Tempo、Prometheus、Grafana，以及仪表盘和告警规则。镜像版本固定，不使用 latest。

```bash
export GRAFANA_ADMIN_PASSWORD='<local-strong-password>'
docker compose -f deploy/observability/compose.yml up -d
```

应用启用 OTLP HTTP 导出：AGENT_TRACING_EXPORT_ENABLED=true，AGENT_TRACING_ENDPOINT=http://127.0.0.1:4318/v1/traces。默认导出关闭，不要求本机已有 Collector。AGENT_TRACING_SAMPLE_RATE 默认 1.0，可按流量降低；低采样不会影响持久任务汇总。

首次启动应用前应确保 Collector 服务名可解析、OTLP 接收端就绪；启用 Tempo 时也检查 `/ready`。CI 在创建应用网络、接入 Collector 并通过接收端探测后才启动应用副本，避免 JVM 缓存早期 DNS 失败而丢失首个任务的部分 spans。观测导出不参与业务事务，不作为消息可靠投递的存储。

Prometheus 示例访问 host.docker.internal:18081。宿主应用需在容器可达的管理监听地址提供该端口；仅绑定 127.0.0.1 在 Linux bridge 下不可达。正式 Compose / K8s 应使用内部服务名抓取并隔离管理网络，不公开管理端口。OTLP Collector 本机端口只绑定 127.0.0.1；示例内部明文传输仅用于本机演示，跨主机需 TLS / mTLS 与网络策略。

Grafana 为 http://127.0.0.1:3000，用户 admin，密码为上面环境变量；Prometheus 为 http://127.0.0.1:9095。仪表盘已配置执行尝试、P95、持久状态、Worker 槽位、积压与采集延迟，Tempo 数据源可按 trace_id 查询。告警规则提供 scrape 不可达、执行错误、汇总陈旧及交付积压阈值；尚未配置 Alertmanager 外部通知接收方。

## 验证与边界

ObservabilityIntegrationTest 使用真实 WS / gRPC、数据库及 SDK SpanProcessor，检查三层 trace 关联、持久输出量 / 时间、重复命令汇总不变、指标标签和管理 / 会话鉴权。强杀重启测试继续验证 V3 迁移与已有恢复流程。

当前开发机没有 Docker / Podman，观测栈配置尚未在本机启动；不以应用单元测试代替真实 Collector / Grafana 验证。跨主机追踪、存储容量和采样策略仍需在目标环境压测。已有多进程、Compose 和逐实例采集验收；当前 CI 还配置 Collector / Tempo / Prometheus / Grafana 的实际数据冒烟，成功结果以对应 CI 记录为准。

## 工具阶段扩展

工具、MCP、Sandbox 已接入相同 trace 体系，持久汇总包含 tool_groups 和 agent_tools_persisted 状态快照；台账包含去重请求，不等于实际外部副作用次数。`agent_tools_permits` 为数据库中未过期工具许可数，共享数据库的副本取 max；`agent_operations_total` 中 operation=`agent.tool.admission` 按 accepted / global_limited / tenant_limited / tool_limited / duplicate_limited 记录逐实例准入结果，其速率可跨副本相加。许可包含可能仍未返回的取消调用，不等同于远端确认的执行数。详细语义及安全边界见 [工具执行](tools-mcp-sandbox.md)。

多副本必须逐实例抓取运行指标，不能只抓一个负载均衡 Service。提供 [K8s Pod 发现](../deploy/observability/prometheus-kubernetes.example.yml) 与 [只读 RBAC](../deploy/kubernetes/monitoring-rbac.example.yml)，CI 使用 Docker DNS SD 验证 6 个应用副本均可采集。共享数据库状态指标仍按副本取 max，不能与本实例计数器混用。

实际 Collector → Tempo、Prometheus 6 副本采集和 Grafana 仪表盘已在 CI 验证通过，具体版本与结果见 [验收记录](validation.md)。

召回质量评测、只读工具重试及持久 token 预算的参数和边界见 [执行控制说明](execution-controls.md)。

## 输出缓存与回源压力

`agent_output_cache_open` 为每进程熔断 / 探测状态，`agent_output_cache_inflight` 为在途输出缓存命令；进程状态不能按共享数据库指标取 max 后当作整个集群状态。`agent_output_cache_requests_total{outcome}` 分别记录 attempted / success / error / busy / bypassed，attempted 包含尚未结束命令，不应把各 outcome 求和当作命令总量。

`agent_output_fallback_requests_total{outcome="admitted"|"deferred"}` 描述进程输出读取准入；`agent_output_fallback_inflight` 是实际占用额度的读取数。延后不推进交付游标、不代表永久失败，也不等于所有数据库访问都已受限。完整缓存命中与已追平连接不计为回源读取；三参数一次准入仍可能执行两条 SQL。副本速率可以相加，但额度本身随副本数相加，需结合池等待、交付积压和元数据检查负载预算。

Grafana 增加逐实例缓存熔断状态、集群输出准入 / 延后速率面板。当前仅完成面板 JSON 与指标名称核对，没有在本机启动 Grafana；目标环境告警阈值、接收方及故障演练仍需配置。详细配置与边界见[输出回源保护](output-replay.md#9-redis-故障与输出回源准入)。

缓存重建新增 `agent_output_projection_budget_total{outcome="attempted"|"limited"}`：attempted 为消耗额度的写入尝试，包含失败与幂等空写；limited 为整批没有取得额度的调度次数，两个单位不同，不能相加作为事件吞吐。写入额度是每 Worker 预算，需要合计所有副本；详见[缓存投影限速](output-replay.md#10-缓存投影与重建限速)。

## 数据库连接不可用与连接池耗尽

JDBC 连接获取失败（`CannotGetJdbcConnectionException`）或事务连接创建失败（`CannotCreateTransactionException`）由 `DatabaseUnavailableHandler` 返回 HTTP 503、`Retry-After: 1` 和固定 `database_unavailable` 错误，响应禁止缓存且不包含驱动 / 连接详情。处理器位于 WebExceptionHandler 链，覆盖控制器和认证过滤器向外传播的这两类异常；已提交响应交由原错误链处理，其他 SQL 异常不转换。

Hikari 默认连接等待为 3000ms，可通过 `AGENT_DB_CONNECTION_TIMEOUT_MS` 配置；所有副本连接池仍需计入总连接预算。`Retry-After` 是建议重试间隔，不保证下一次可用，也不替代命令幂等与写操作结果查询。

`ReadinessFailureTest` 将池上限设为 2、等待设为 300ms，实际借走全部连接，验证 readiness 503、业务创建 503、liveness 200，并在释放连接后验证原应用重新就绪和创建成功。测试要求两次故障请求合计小于 4 秒，属于本地回归容差，不作为生产延迟承诺。该用例使用 H2 上的真实 Hikari 池，尚未覆盖 MySQL 网络黑洞或生产代理摘流。

数据库不可用响应计数为 `agent_database_unavailable_responses_total`，没有用户、租户、Session、URL 或异常标签，仅统计处理器准备返回的 503，不代表网络交付成功。健康探针自身的 DOWN 不计入它。`AgentDatabaseUnavailableResponses` 在全实例五分钟失败响应速率大于零并持续满足两分钟时告警；一次故障也可能在滚动窗口中保持条件，因此不应解读为连续两分钟每个请求都失败。告警需结合 Hikari 等待 / 超时与数据库状态定位原因。本机已使用与部署一致的 promtool 3.2.1 完成规则语法及十四组时间序列评估；真实 Alertmanager 通知投递仍未验收。

### 告警规则回归

使用与 `prom/prometheus:v3.2.1` 一致的 promtool：

```sh
promtool check rules deploy/observability/alerts.yml
promtool test rules deploy/observability/alerts.test.yml
```

当前 14 条规则、23 组时间序列回归包括数据库、登录清理、连接 / 工具归还、OIDC、SCIM 和身份分类回退。新增 SCIM 用例覆盖实例隔离、双信号去重、无 HTTP 响应的准入故障、正常结果不告警、计数器重置和恢复；身份分类用例覆盖 for 延迟、恢复、单次突发和低速不告警。四组数据库用例继续覆盖滚动窗口、零流量与重置。CI 已配置同版镜像运行同一规则文件；本机通过不代表远端 CI 或真实通知已执行。

Kubernetes Pod 发现示例已配置 `rule_files: [/etc/prometheus/alerts.yml]`；使用该示例时，需将仓库 `alerts.yml` 通过 ConfigMap 或其他只读卷挂载到此路径，并配置 Prometheus 使用对应 ServiceAccount。示例不是完整 Prometheus 部署清单，缺失规则文件会导致配置检查失败。告警接收方仍需另行配置 Alertmanager。

### 多副本告警的统计边界

`AgentScrapeUnavailable` 同时匹配 Compose 的 `stream-agent` 与 Kubernetes 的 `stream-agent-pods` 抓取任务，并保留实例 / Pod 标签；其他任务名需要显式修改规则。目标从服务发现消失后没有 `up=0` 序列，此规则不能替代副本数量、Deployment 可用性或 Prometheus 自身监控。

`AgentAggregateStale` 按每个实例的 `agent_tasks_aggregate_timestamp` 判断本地汇总刷新是否超过 30 秒，并保持两分钟 for。一个正常实例不能掩盖另一个实例的过期快照。指标本身缺失时仍需配合抓取和部署监控判断。`agent_tasks_persisted` 与 `agent_delivery_unreceived` 的业务数量继续按共享数据库取 max，避免把每个副本暴露的同一事实重复累加。

规则回归另有四组多副本用例：两种任务名的抓取失败均触发且无关服务不触发；健康副本不掩盖陈旧副本；两个副本各报告 6000 条共享积压不误触发 10000 阈值；10001 条积压在五分钟 for 后触发。

## HTTP 数据库工作准入

`AGENT_DB_HTTP_CONCURRENCY` 为每进程 `DatabaseTasks` 在途工作上限，默认 64，范围 1–1024，非法值拒绝启动。裸 Java、两套 Compose 和 Kubernetes ConfigMap 均可配置。该额度包含已经准入但仍在等待 JDBC 连接的工作，不等于连接池大小；Runtime 连接维护、Worker 执行与健康检查不都经过这个入口，因此它不限制全进程 SQL 或全租户流量。

失效连接关闭时的额外身份分类复核使用独立无队列名额，上限等于 Runtime maintenance concurrency，默认 4。`agent_runtime_identity_check_active` 表示当前占用；`agent_operations_total{operation="runtime.identity_check",outcome="deferred"}` 统计名额满而直接采用普通关闭 / HTTP 恢复路径的次数。deferred 不表示授权放行，数据库 fencing 仍有效；它也不表示稳定连接开始执行逐连接权限查询。详细语义见[连接治理](connection-governance.md)。

额度耗尽立即返回 503、固定 JSON `{"error":"database_busy"}`、`Retry-After: 1` 和 `Cache-Control: no-store`，不在应用中另建等待队列；执行器关闭后的请求同样返回该错误。它与连接池获取失败的 `database_unavailable` 区分，不撤销已有登录。重试提示不保证下一次可用，也不授权自动重放有副作用的请求。HTTP 订阅取消不会中断在途 JDBC，也不会提前归还额度；工作结束才释放，并在通知成功或失败订阅者之前归还额度，使完成回调能够立即提交下一次操作。工作异常与执行器关闭时的拒绝均释放已获取的许可。`agent_database_http_active` / `agent_database_http_limit` 为本实例活动数 / 上限，`agent_database_http_rejected_total` 统计准入满额或执行器关闭的拒绝，均无用户或租户标签。连接池获取失败的 `agent_database_unavailable_responses_total` 是另一个阶段的指标，不能把二者相加解释为 SQL 失败次数。所有副本额度相加，需结合 JDBC 池和数据库预算配置；该准入目前没有租户公平排队。

### 连接归还到期兜底与积压告警

`AgentConnectionReleaseFallback` 按 job / instance 汇总 `runtime.connection_release` 的 error / deferred 五分钟速率，条件持续两分钟后告警。成功归还和其他 operation 不计入。这里 for 约束的是滚动速率条件，不表示每次请求都连续失败；单次失败也可能在窗口内保持条件。

`AgentConnectionReleaseBacklog` 对每个实例的 `agent_runtime_release_pending>0` 持续两分钟告警，清空即解除，短时关闭突发不触发。它表示队列持续非空，不保证同一个 Binding 等待了两分钟。正常副本不能掩盖另一实例的积压。指标缺失、目标从服务发现消失以及 Alertmanager 通知仍需要独立监控。

排查时结合池等待 / 获取耗时、Runtime 维护并发和归还 active / pending 判断数据库压力；error 或 deferred 可能使租户连接额度延后到租约过期才释放。不要因本告警直接取消任务或盲目扩大连接池。

## S3 音频存储

可选 S3 后端提供 `agent.audio.storage.active`、`agent.audio.storage.requests` 与 `agent.audio.storage.duration`。计数和耗时仅包含固定 put / get 操作及 success / failure / rejected 结果，不使用对象名或用户标签。put 包含写入与读回完整校验，满额立即拒绝；副本数会扩大集群总并发。当前未增加该后端专用告警或看板，目标服务的失败、拒绝、请求耗时和存储增长应纳入部署验收，配置及边界见[音频存储](audio-storage.md)。

### 数据库连接池持续等待

`AgentDatabasePoolWaiting` 在单实例、单 Hikari 池的 `hikaricp_connections_pending > 0` 持续五分钟时告警。保留 job / instance / pool 标签，健康副本或另一个空闲池不会掩盖持续排队；短暂等待或中途清空会重置等待时间。它不要求已经出现连接超时，因此能补充 `AgentDatabaseUnavailableResponses` 的失败响应信号。

告警表示每次观测都有请求等待连接，不表示同一个请求等了五分钟，也不等同于 SQL 错误或租户额度耗尽。结合 active / max、获取耗时、慢 SQL、锁等待、数据库 CPU / IO 和发布副本数检查原因，再核对连接预算；直接扩大池可能加重数据库压力。指标缺失不由本规则判断，抓取失败另由 AgentScrapeUnavailable 覆盖。默认五分钟只作为初始运行阈值，目标环境需结合请求期限与负载调整；时间序列回归不证明真实通知已投递。

## macOS 外置卷访问观测

`scripts/observe-volume-access.py` 用于排查“`cd` / `stat` 成功，但 `ls` 或文件打开返回 `EPERM`”的系统访问问题。它独立于 Java 服务，不会自动修复权限、重启服务或改变 TCC 配置。

通过控制脚本启动：

```sh
python3 scripts/volume-access-observerctl.py start
```

控制脚本将运行代码复制到系统盘的 `~/Library/Application Support/stream-agent/volume-access-observer/runtime/`，随后每 60 秒采样。默认检查 `/Volumes/data/stream-agent/README.md` 和 `/Volumes/data/interview/README.md`；可以重复传入 `--target /absolute/path/to/file` 指定其他已知文件。后台进程只持续到被停止或系统重启，不安装开机启动项。重启后需要再次执行 `start`。

每次采样分别记录目录遍历、目录列举、属性读取和文件只读打开的结果及 errno，并收集 UTC / monotonic 时间、启动时间、探针 PID、祖先进程名称、磁盘可用空间、文件描述符使用量和自身限制。文件探针只读取一个字节来验证访问，不保存正文或目录条目名称，也不主动采集环境变量、完整命令行或应用凭据。探针与外部诊断命令有超时和输出上限，避免访问卡住时拖死整个观察器。

首次失败立即保存事件；持续失败最多每 15 分钟再次取证，恢复则记录 `recovered`。失败事件尝试附带最近两分钟的相关内核 / TCC 日志，记录命令失败、超时和截断情况。日志可能被系统脱敏或拒绝读取，缺少授权日志不等于没有策略拒绝。系统盘可用空间不足 1 GiB 时跳过较大的日志采集。

默认样本日志最多保留三个 5 MiB 文件，事件最多保留十份；输出目录权限为 `0700`、文件为 `0600`，拒绝输出路径中的符号链接，并限制状态保存在系统 Data 卷。这里只做本机取证，不发送外部通知；系统日志中的应用名和路径仍属于本地诊断资料。

外置盘不可读时，仍可从系统盘查看状态、现场取证和停止观察器：

```sh
observer_ctl="$HOME/Library/Application Support/stream-agent/volume-access-observer/runtime/volume-access-observerctl.py"
python3 "$observer_ctl" status
python3 "$observer_ctl" snapshot
python3 "$observer_ctl" stop
```

**后台观察器成功，只能证明观察器自身的访问上下文正常。** 它不能证明另一个 Codex、SSH 或应用进程也有相同授权。故障发生时，应在出现问题的那个终端执行 `snapshot`，让探针继承该终端的执行上下文；输出保存到独立的 `manual/snapshot-*` 目录，最多保留五次，不覆盖后台状态。子进程的责任归属仍可能由 macOS 的规则决定，应以同一时间、PID、boot 信息和授权日志关联，而不是仅凭父进程名称归因。

如果整个系统盘也无法写入，或者观察器自身被终止，本机文件采样不能保证留下证据。`status` 中的最近采样时间和进程状态应一起检查，旧的 `ok` 不代表此刻仍然正常。

回归测试：

```sh
python3 scripts/volume-access-observer.test.py
```

## 可选 ACK 与发布积压告警

`agent_delivery_unreceived` 继续展示会话累计未确认输出，跨共享数据库副本取 max。外部 Task 可以通过 REST 读取结果，也可以选择不发送业务 ACK；因此该数值不能单独判定执行或交付系统故障。

默认 `AgentDeliveryBacklog` 已替换为 `AgentOutputOutboxBacklog`：依据 `max(agent_outbox_pending) > 10000 and on() max(agent_outbox_relay_enabled) == 1` 持续 5 分钟告警，检查真正尚未发布的持久 outbox。可选 ACK 造成的历史未确认水位保留在仪表盘，不再自动触发基础设施积压告警。强制业务 ACK 的应用应依据自己配置的 consumer、处理时限与持久 ACK 水位制定规则。

模型响应三个阶段、Collector 持久导出队列和告警部署见 [Langfuse 文档](langfuse.md#导出持久队列与本地告警)。


### Langfuse maintenance-noise filtering

Successful Spring scheduled wrappers for workflow coordination, subscription checks,
metric collection and cleanup are filtered only on the Langfuse export branch.
`workflow-coordinator.wake` is a 250 ms fallback check; the one-second
`workflow-notifications.reconnect` method returns immediately when already subscribed.
A trace bearing these names is not proof of an actual network reconnect.
The filter requires SUCCESS, no exception and non-error status. Error wrappers and
`agent.*` execution/model/tool spans remain. Existing application metrics and the
separate Tempo branch are unaffected. Historical Langfuse rows are retained; use a
recent time window to check the change. Run `python3 deploy/observability/verify_maintenance_filter.py`
against an isolated Collector debug sink to verify successful checks are dropped
while errors and real Agent spans survive.

### 2026-11-09 审阅故障定位

离线候选审计确认4条 Schema 失败记录均为文字结果，没有结构化对象；代码片段含 `{}` 触发旧 FINALIZE 门槛的误判。3条执行失败日志定位到强制最终回答的工具标记拒绝。修复保留拒绝规则，只添加一次禁用工具的收尾纠正，并继续校验冻结 Schema，不将不合法输出当成功。此次未通过提高模型输出上限掩盖问题。

源码超时与残留锁是另一条链路：外层调度超时、独立 Git 子进程及 shallow.lock 生命周期必须一起处理。`SOURCE_CACHE_BUSY` 是等待，不是模型／工具执行失败。历史记录和发布回执均保留，修复后只恢复指定的受阻只读审阅任务。

### 收尾纠正的执行作用域（2026-11-09）

#8342 恢复尝试的输入估算超限来自收尾纠正在响应回调线程直接创建第二个模型请求。Worker 的线程局部模型选择、预算观察模式和计量作用域没有随回调继承，导致观察模式之外的检查被错误启用。现改为只在回调内验证并报告未执行工具标记，由 Worker 捕获后调用运行时的 `recoverFinalAnswer`，再在原作用域内发起一次纠正。外部执行器默认不声明该恢复能力。纠正期间仍检查取消、期限与执行 fence。

`Models.inputFits` 为无请求、无预留副作用的输入预检。兼容适配器与路由模型使用与真实请求一致的序列化请求体和有效输入限制；工具循环窗口同时检查字符量与该预检，覆盖工具 Schema、UTF-8 和协议开销。只读归档继续保留原指令、最近观察、公开证据笔记和工具调用配对；完整观察仍在工具台账。原有观察模式不会被预检改为强制计额。

真实恢复验证：#8342 后继 Task `56d21da2-96c2-4dc8-b6c8-1584f637f792` 完成，约229秒、45次模型调用，`resource_diff_coverage.complete=true`，覆盖121,597字符，结构化结果校验成功。业务结论 PASS，自动交付产生 APPROVE 回执 `https://github.com/apache/shenyu/pull/8342#pullrequestreview-5833395804`。该次用量完整，为681,420 tokens。该成功样本验证当前链路可完成，不代表所有任务或供应商均已稳定。

## 周期任务健康与邮件告警

repo-triage 的独立指标监听器通过 `web.py --metrics-host 0.0.0.0 --metrics-port 18083` 启用；容器端口仅发布为 `127.0.0.1:18083:18083`，Prometheus 以 `repo-triage` job 每 15 秒抓取 `/metrics`。18082 的 review UI 与公共代理路径不提供指标。

`repo_triage_events{state="RECOVERY_BLOCKED"}` 与 `repo_triage_events{state="SUPERSEDED"}` 可核对历史恢复阻塞被有效后继结果替代的数量；状态标签采用固定集合，不包含仓库、任务或用户信息。dispatch gate、NULL reservation、report dependency、可处理 PENDING 年龄和快照新鲜度由 `RepoTriage*` 告警覆盖，阈值与等待时间见 `deploy/observability/alerts.yml`。

每 5 秒（`agent.metrics.refresh-ms`）只读采集一次调度快照，查询超时 3 秒。按应用索引扫描调度表，以主键关联 active_run，并按 `(client_id,status)` 索引统计 UNKNOWN 记录。仅有调度的应用导出以下 Prometheus gauge：

| 指标 | 定义 |
|---|---|
| `agent_schedule_blocked_runs{client_id}` | BLOCK 策略下 active_run 指向 UNKNOWN，或 RUNNING 且 lease_until <= 数据库当前时间的调度数；暂停的调度仍可能阻塞 |
| `agent_schedule_blocked_oldest_seconds{client_id}` | 上述阻塞运行中最早 created_at 到数据库当前时间的秒数，非阻塞时为 0 |
| `agent_schedule_unreconciled_runs{client_id}` | 所有策略下 UNKNOWN 运行数，包括 ADVANCE 已释放 active_run 的历史；对账或延迟完成后移出 |
| `agent_schedule_executor_last_seen_seconds{client_id}` | 数据库当前时间距最后一次成功的 schedule 控制面认证的秒数（Java 名 `agent.schedule.executor.last.seen.seconds`）；从未认证按 last_seen_at=0 计算 |
| `agent_schedule_enabled{client_id}` | 启用的调度数，供离线告警关联；应用暂停时仍保留该指标 |
| `agent_schedule_overdue_intervals{client_id}` | 启用且无 active_run 的调度中，max(0, now-next_run_at)/(interval_seconds×1000) 的最大值 |
| `agent_outbox_enabled` | Worker/all 上当前 agent.outbox.enabled=true 时为 1，否则为 0；默认跟随 Kafka 开关 |
| `agent_outbox_discarded_total` | Worker/all 显式丢弃历史未发布 Outbox 行的累计数；普通输出保留清理不计入 |
| `agent_outbox_relay_enabled` | 当前部署 agent.kafka.enabled=true 时为 1，否则为 0；供 relay 积压告警判断 |

最多导出 client_id 字典序前 256 个有调度的应用，其余应用不导出，不合并到虚构应用；删除或移出此集合的应用会移除仪表。多副本按 client_id 取 max。超过此上限时须另行分片或监控未导出的应用。

`AgentScheduleExecutorOffline` 在启用调度数 >0 且认证年龄 >600 秒持续 5 分钟后发 critical；`AgentScheduleUnreconciled` 在 UNKNOWN 未对账数 >0 持续 30 分钟后发 warning。`AgentScheduleRunBlocked` 在 BLOCK 阻塞数 >0 持续 5 分钟后发 critical；`AgentScheduleOverdue` 在迟到 >3 个周期持续 10 分钟后发 warning。阻塞处理见[管理台周期任务](admin-console.md#周期任务)：先核对业务回执与执行器状态，再在“周期任务”页填写说明 reconcile。抓取中断已有 `AgentScrapeUnavailable` 覆盖 `stream-agent` / `stream-agent-pods`，持续 2 分钟发 warning。outbox 告警仅在 relay 启用时触发；Kafka 关闭时不触发该规则。`agent.outbox.enabled`（`AGENT_OUTBOX_ENABLED`）默认跟随 Kafka，关闭时不新增 Outbox，历史待发记录不阻塞输出保留清理。仅当它为 false 且 `agent.outbox.discard-unpublished-when-disabled`（`AGENT_OUTBOX_DISCARD_UNPUBLISHED_WHEN_DISABLED`，默认 false）为 true 时，Worker 每 60 秒最多删除 1000 条未发布行，日志记录条数并累加 `agent_outbox_discarded_total`；保留已发布行与可靠事件。关闭期间的事件不会在以后启用 Kafka 时补发，历史未清理待发记录仍可投递。

邮件链路：Prometheus → 本机 Alertmanager（127.0.0.1:9093）→ SMTP → 运维邮箱。模板位于 `deploy/observability/alertmanager/`；部署前替换 `/ABSOLUTE/PATH/stream-agent`、收发地址和 SMTP 主机配置。163 SMTP 示例使用 465 隐式 TLS，要求支持 `smtp_force_implicit_tls` 的 Alertmanager（本机 v0.35.0）。SMTP 授权码仅存放在 `smtp_auth_password_file` 指定的独立 0600 文件，禁止写入 YAML、Git 或命令行。

### 邮件只用于必须由人处理的问题

每条告警规则必须显式设置 `notify: human` 或 `notify: record`，与 `severity` 正交。`human` 用于服务不可用、没有自动恢复路径的持久业务阻塞、业务数据风险或明确要求操作员处理的情况；自动重试 / 自愈、质量 / 延迟信号和纯观测链路问题使用 `record`。critical 也可以只记录，warning 也可以发邮件。

Alertmanager 根路由为无通知集成的 `drop`，唯一邮件子路由匹配 `notify="human"` 并投递 `email-ops`，保留 `send_resolved: true`。`platform-record` 无条件子路由排在邮件路由之前，设置 `continue: true`，将所有告警（含 `record`、缺失标签）收录到平台；后续路由仍只为 `human` 发邮件，其他告警不发邮件。不再维护按 alertname 排除的名单。规则继续在 Prometheus 求值、保留 pending / firing 状态并展示，`drop` 只表示不通知。新增规则必须同时提交分类理由和带显式 `notify` 的 firing 回归用例，不能依靠 severity 决定通知。

以下为全部 34 条规则的分类，依据现有表达式及源码的恢复边界；分类不改变阈值、for 或 severity；每条规则的 `summary_zh` 描述真实处理边界。

| 规则 | notify | 理由 |
|---|---|---|
| RepoTriageQuarantineGrowing | record | 隔离数量增长是趋势信号；持续未解除的活跃隔离由 Stale 单独要求人工处理。 |
| RepoTriageQuarantineStale | human | 活跃事件无 retry_at 且入队年龄超过一小时，需人工修复原因或处置事件。 |
| RepoTriageDispatchGateStuck | human | 派发门持续关闭且没有在途任务，业务无法推进，需检查并恢复门控。 |
| RepoTriageReservationLeak | record | 每轮处理重建 Admission 时清理可判定的无效预留，并以持久回执 / 幂等重放恢复未知提交。 |
| RepoTriageReportDependencyBlocked | human | 报告依赖等待耗尽后保存 REPORT_DEPENDENCY_BLOCKED 且 retry_at=NULL，明确要求操作员处理。 |
| RepoTriageBacklogStalled | record | 可处理 PENDING 的队龄是延迟信号，仍包含有 retry_at 的退避，不证明自动派发已停止。 |
| RepoTriageMetricsDown | record | 独立指标入口或只读快照失败属于观测链路，不能据此断定独立 scheduler 停止。 |
| AgentScimServiceFailures | record | busy / unavailable 是请求或准入失败信号，503 提示重试，规则不证明用户被持续锁出或账号数据丢失。 |
| AgentIdentityVerificationFallback | record | 身份分类名额不足已有普通关闭与 HTTP 复核路径，fencing 继续生效。 |
| AgentOidcBackchannelLogoutFailures | record | 退出失败整体回滚，通知方可在有效期重发；速率信号不证明账号锁出或数据丢失。 |
| AgentToolPermitReleaseFailures | record | 同 token 可重试释放，普通许可可在到期后回收；错误计数不等于持久业务阻塞。 |
| AgentLoginHashCapacityRejected | record | 哈希并发名额在请求结束后自动释放，503 不撤销或锁定账号。 |
| AgentLoginCleanupFailures | record | 每分钟继续清理，单表失败不阻止其他表；到期身份仍按 expires_at 拒绝。 |
| AgentLoginCleanupStale | record | 清理仍按分钟重试，过期清理水位不等于用户无法登录或凭据仍有效。 |
| AgentConnectionReleaseFallback | record | 连接归还失败 / deferred 已有租约到期兜底。 |
| AgentConnectionReleaseBacklog | record | 归还队列自动推进，持续非空不证明同一连接永久卡住。 |
| AgentDatabaseUnavailableResponses | human | 数据库连接不可用已造成真实 HTTP 请求被拒，需恢复业务存储可用性。 |
| AgentDatabasePoolWaiting | record | 持续有人等待连接是容量 / 延迟信号，不证明数据库不可用或业务请求失败。 |
| AgentScrapeUnavailable | human | 平台服务实例入口持续不可达，按服务不可用要求人工检查。 |
| AgentTaskFailures | record | 执行错误率包含可重试 / 已恢复的失败，不识别当前未恢复的持久业务阻塞。 |
| AgentAggregateStale | record | 任务指标快照陈旧，采集按周期重试；不证明持久任务本身停止推进。 |
| AgentScheduleRunBlocked | human | UNKNOWN / 过期 RUNNING 阻塞 BLOCK 调度，须核对执行器与业务回执后 reconcile。 |
| AgentScheduleExecutorOffline | human | 有启用调度但执行器超过十分钟未认证，需恢复执行器连接。 |
| AgentScheduleUnreconciled | human | UNKNOWN 历史长期未对账，须核对外部副作用并提交回执或 reconcile。 |
| AgentScheduleOverdue | human | 启用且无 active_run 的调度超过三个周期仍未领取，需恢复周期任务执行。 |
| AgentOutputOutboxBacklog | human | relay 已启用却积压超过一万条未发布持久事件，需恢复业务输出发布。 |
| AgentModelFirstTextSlow | record | 模型首文本 P95 是质量 / 延迟信号，不要求人工恢复任务。 |
| AgentModelUsageMissing | record | 缺少供应商实际 usage 是计量完整性信号，不表示业务结果丢失。 |
| OtelCollectorScrapeUnavailable | record | Collector 指标采集不可用，仅影响观测链路。 |
| OtelCollectorQueueHigh | record | 追踪导出有持久队列和自动重试，水位属于观测信号。 |
| OtelCollectorQueueRejected | record | 可能丢失的是 trace spans，现有 Collector 不承载业务持久任务 / outbox 数据。 |
| OtelCollectorExportStalled | record | 追踪导出由持久队列无限期重试，未成功导出属于观测链路。 |
| AgentWorkWakeupFailures | record | 失败事务不消耗 SCHEDULED 预约，Worker 每秒重新扫描，数据库故障后可自动恢复。 |
| AgentResultRepairFailed | record | 格式 / Schema 纠正失败保留原候选，是任务结果质量信号，不证明平台持久工作受阻。 |

与 Kiro 初稿的调整及关键核对依据：

- `AgentAggregateStale` 从 human 改为 record：表达式只读取 `agent_tasks_aggregate_timestamp`；[TaskMetrics.collect](../src/main/java/org/streamagent/infrastructure/observability/TaskMetrics.java) 每 5 秒重新采集，失败后释放采集租约并设置下次时间。这是可重试的指标快照，不是业务任务租约或执行进展。
- `RepoTriageMetricsDown` 从 human 改为 record：[gate_metrics.Snapshot.render](../examples/repo-triage/gate_metrics.py) 每次抓取重试只读快照，失败保留上次值并置 stale；[web.metrics_listener](../examples/repo-triage/web.py) 是独立指标 socket，[scheduler](../examples/repo-triage/scheduler.py) 独立运行。现有表达式无法区分单独的观测故障与业务停机。
- `AgentWorkWakeupFailures` 采用 record：[WorkWakeups.sweep](../src/main/java/org/streamagent/domain/access/WorkWakeups.java) 捕获单条异常后保留可扫描预约，[WorkWakeupMaintenance.scan](../src/main/java/org/streamagent/worker/execution/WorkWakeupMaintenance.java) 默认每秒重试；永久因果深度 / 次数限制计入 blocked，不是本规则匹配的 failed。
- `RepoTriageBacklogStalled` 采用 record：[oldest_pending_seconds](../examples/repo-triage/backpressure.py) 排除了 WAITING_INPUT 和永久隔离，但保留有 retry_at 的自动退避；表达式只检查最老入队时间和门开启，不测最近成功进度。不能据此把正常排队或退避当作需要人工解锁。
- `RepoTriageQuarantineGrowing` 保持 record，但修正“隔离都已自动重试”的解释：[triage.Processor.process](../examples/repo-triage/triage.py) 对临时失败退避重试，[source_content.defer](../examples/repo-triage/source_content.py) 最多重试 12 次；gauge 实际统计 retry_at=NULL 的活跃隔离。增长本身不代表长期阻塞，持续隔离仍由 human 的 Stale 兜底，不宣称永久隔离会自动重试。
- `RepoTriageReservationLeak` 保持 record：[Admission.__init__](../examples/repo-triage/dispatch_admission.py) 不仅启动时执行，每轮 process 都重建并 reconcile。它只清理可证明安全的记录；未知 POST 继续占位，依靠原幂等键重放，不会盲目删除。
- `AgentTaskFailures` 保持 record，但不声称所有任务都会恢复：[RunWorker](../src/main/java/org/streamagent/worker/execution/RunWorker.java) 有有界模型重试，[repo-triage recovery](../examples/repo-triage/recovery.py) 对只读审阅退避重试；[平台恢复门禁](task-recovery.md) 会阻止重放已有输出或外部副作用的 Run。错误速率不能区分这些情形，也不能证明仍需人处理。
- SCIM / OIDC / 登录容量 / 清理 / 连接 / 工具释放均按实际恢复边界使用 record，分别见[账号同步](scim-provisioning.md)、[后台退出](oidc-backchannel-logout.md)、[连接治理](connection-governance.md)和[工具许可](tools-mcp-sandbox.md)。外部请求是否重发由调用方决定；不把“允许重试”表述成服务端保证重放。沙箱未确认 CLEANED 的许可也不会只因到期释放，本错误计数无法证明该类阻塞。
- 所有 Otel 规则均为 record：[Collector 配置](../deploy/observability/collector.yml)及[Langfuse 分支](../deploy/observability/collector.langfuse.yml)只导出 traces，使用持久发送队列与 `retry_on_failure.max_elapsed_time: 0s`。QueueRejected 保持 critical，但仅提示观测数据可能损失，不把 spans 等同业务数据。

CI 的 `Validate observability configuration` 执行 `promtool check config` 和 `promtool test rules alerts.test.yml`；全部规则都有携带固定 `notify` 的 firing 断言，标签缺失或误改会失败。本地也可运行：

```sh
promtool test rules deploy/observability/alerts.test.yml
amtool check-config deploy/observability/alertmanager/alertmanager.yml
amtool config routes test --config.file=deploy/observability/alertmanager/alertmanager.yml --verify.receivers=platform-record,email-ops alertname=AgentScheduleRunBlocked notify=human
amtool config routes test --config.file=deploy/observability/alertmanager/alertmanager.yml --verify.receivers=platform-record alertname=AgentResultRepairFailed notify=record
amtool config routes test --config.file=deploy/observability/alertmanager/alertmanager.yml --verify.receivers=platform-record alertname=SyntheticUnlabeled
```

轮换时安全地替换该密码文件，保留属主与 0600 权限，然后运行 `launchctl kickstart -k gui/$(id -u)/org.streamagent.alertmanager`。检查 Alertmanager 就绪与通知成功计数，并通过短时 synthetic-test 告警验证 SMTP 接受；不要在生产创建真实阻塞任务。launchd plist 是需替换绝对路径的安装模板，生产通知日志也应限制访问。

### 告警与自愈记录

管理台导航中的“告警与自愈记录”展示全部已收录周期，顶部显示当前进行中告警，下方按首次收录时间倒序分页。可筛选需要处理 / 自动处理 / 全部、进行中 / 已恢复、规则名称和开始时间。`notify=record` 显示“自动处理”，其中包含自动重试、降级和仅观测信号；具体自动处理边界见每条规则的中文说明，不保证所有任务都会重放。恢复仅表示监控条件消退。中文说明来自 `summary_zh`，为空时回退到原有 `summary`。

平台默认关闭 webhook（空 `agent.alerts.webhook-token-file`，返回 404）。以下为部署准备步骤示例，路径应替换为受控的配置目录；不要把实际令牌写入 YAML、Git 或命令行参数：

```sh
install -d -m 700 /ABSOLUTE/PATH/stream-agent/alertmanager
(umask 077; openssl rand -hex 32 > /ABSOLUTE/PATH/stream-agent/alertmanager/platform_webhook_token)
chmod 600 /ABSOLUTE/PATH/stream-agent/alertmanager/platform_webhook_token
```

配置 gateway 的 `agent.alerts.webhook-token-file` 为上述绝对路径（环境变量 `AGENT_ALERTS_WEBHOOK_TOKEN_FILE`），并替换 Alertmanager 模板 `platform-record.webhook_configs[].http_config.authorization.credentials_file` 的路径。两端进程需可读同一令牌；可使用受控组权限传递文件，禁止开放给其他用户。接收地址为 `POST /internal/alerts/alertmanager`，示例 gateway 端口 18080。先准备平台配置，再启用 Alertmanager 记录路由。关闭接收端但保留路由时，Alertmanager 会重试失败的 webhook；邮件投递由独立 receiver 继续处理。

令牌至少 32 字节、文件最多 4096 字节，允许尾部换行。每次请求重读文件，轮换时原子替换两端文件即可；比较双方 SHA-256 后使用常量时间比较。默认只接受实际 TCP 对端为 IPv4 / IPv6 loopback 的请求，不信任转发地址头。远程 Alertmanager 必须显式配置 `agent.alerts.allow-non-loopback=true`，同时以网络访问控制和 TLS 保护链路；不要配置会用转发头改写本端实际对端地址的代理转换器。

接收器严格解析 Alertmanager v4 JSON，拒绝重复键、尾随 JSON、错误类型或时间及非法状态；忽略未知字段。默认最大请求 256 KiB、100 条告警，可通过 `agent.alerts.max-body-bytes`（1024–262144）和 `agent.alerts.max-alerts`（1–100）调低。Alertmanager 的 `max_alerts` 保持默认 0（不截断）；不要配置截断，否则被省略的告警不能入库。若一组超过平台限制，调整 `group_by` 分组，避免超限组持续重试。仅存储标签 `alertname, severity, notify, client_id, job, instance, job_key, state`，标签值最多 512 字符（alertname 256），过滤后 labels_json 最多 8192 字符；摘要 / 中文摘要各最多 1024 字符、描述 4096 字符，注解超长截断。未知标签和注解不会落库。缺失 notify 存为 none，不发邮件。

V100 `agent_alert_event` 采用每周期一行，唯一键 `(fingerprint, starts_at)`（时间精度为毫秒）。重复投递不新增记录；resolved 更新原 firing 行的状态和 ends_at，id 与首次 received_at 保持不变；resolved 先到也能记录，之后迟到的 firing 不会重新打开。未恢复前忽略 firing 的预测 endsAt。新 starts_at 创建新周期；不额外保存投递流水。该路由记录 Alertmanager 实际发出的通知；受 group_wait、静默、抑制影响，未投递的短暂告警无法由 webhook 回补。

worker 使用现有 `@Scheduled` 维护机制，每 60 秒最多删除 256 条首次收录已超过 30 天的记录（包括仍在进行的周期）。可设置 `agent.alerts.retention-days`（1–365）、`agent.alerts.cleanup-batch-size`（1–1000）、`agent.alerts.cleanup-delay-ms`。以 received_at 判断保留期，恢复和重复通知不延长保留；过期记录后续再次投递可重新收录。

只读管理 API 沿用管理会话 cookie 鉴权并返回 `Cache-Control: no-store`：

- `GET /api/admin/console/alerts?notify=all&status=all&alertname=&since=&limit=50&cursor=`：notify 为 human / record / all，status 为 firing / resolved / all；since 为 RFC3339 开始时间下界，limit 为 1–100。返回 `{items,nextCursor}`，游标按 `(received_at DESC,id DESC)` 稳定分页；变更筛选后应清空游标。
- `GET /api/admin/console/alerts/summary`：按 alertname 返回最近 24 小时 / 7 天发生周期数及当前 firing 数；发生数量按 starts_at 计算，不按重复投递计数。只读取保留的记录，不返回即时指标或执行数据。
