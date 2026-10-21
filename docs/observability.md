# 执行链路可观测性与任务指标

## 追踪链路

当前链路为 `agent.gateway.command → agent.runtime.command → agent.run → agent.stage.asr / llm / tts`。命令在 Gateway 创建 span，W3C traceparent 通过 protobuf ClientEvent 传递，Runtime 的接受命令 span context 与 Run 同事务保存。Worker 即使晚于连接关闭才领取任务，也从持久 context 创建子 span；异步线程、任务排队和输出重放不会丢掉关联关系。

采样关闭只影响导出，合法 trace context 仍可关联。无效 context 被忽略，不采信全零 trace / span ID。重复命令可以产生新的接入 span，但不重写原任务的持久 context，也不重复创建任务。重试会创建新 Run 与新执行 span；此前中断的 Run 保持其状态及追踪记录。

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

Actuator 仅暴露 health 与 prometheus。`/actuator/health/liveness` 检查存活；`/actuator/health/readiness` 检查应用就绪与数据库。Redis 是可丢失的缓存，故障回源，因此不作为 readiness 失败条件。health 不暴露详细连接信息。

默认 HTTP 仍只监听 loopback，管理端点与应用共用端口。部署时设置独立 MANAGEMENT_SERVER_PORT / MANAGEMENT_SERVER_ADDRESS，管理端口仅允许内部采集网络访问；不要把 Prometheus 与健康之外的 Actuator 管理 API 放到公网。全局汇总密钥通过环境 / Secret 注入，不写入镜像和仓库。

所有 HTTP JDBC 请求通过有界（64 个并发）虚拟线程任务执行；客户端断开不会中断在途数据库 I/O。任务会继续到成功或 JDBC 超时，避免取消关闭 H2 的共享 FileChannel。超过准入上限返回 503。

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

工具、MCP、Sandbox 已接入相同 trace 体系，持久汇总包含 tool_groups 和 agent_tools_persisted 状态快照；台账包含去重请求，不等于实际外部副作用次数。详细语义及安全边界见 [工具执行](tools-mcp-sandbox.md)。

多副本必须逐实例抓取运行指标，不能只抓一个负载均衡 Service。提供 [K8s Pod 发现](../deploy/observability/prometheus-kubernetes.example.yml) 与 [只读 RBAC](../deploy/kubernetes/monitoring-rbac.example.yml)，CI 使用 Docker DNS SD 验证 6 个应用副本均可采集。共享数据库状态指标仍按副本取 max，不能与本实例计数器混用。

实际 Collector → Tempo、Prometheus 6 副本采集和 Grafana 仪表盘已在 CI 验证通过，具体版本与结果见 [验收记录](validation.md)。

召回质量评测、只读工具重试及持久 token 预算的参数和边界见 [执行控制说明](execution-controls.md)。
