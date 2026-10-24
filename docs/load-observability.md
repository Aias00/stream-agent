# 压测链路观测与现场保留

后续容量测试必须先启动观测，再建连。所有节点保存 UTC 时间、实例角色、构建 SHA、配置及资源上限。单进程耗时使用单调时钟；不同主机的 UTC 时间只能在校时误差范围内比较。连接数、短时在线峰值、任务吞吐和长期稳定性分别验收。

## 采集范围

| 环节 | 观测与数据来源 | 用途与边界 |
|---|---|---|
| 每个压测客户端 | `client-diagnostics` 每 5 秒输出：事件循环 p99/max、利用率、CPU 核数、RSS、在线数、WebSocket bufferedAmount 总量/最大值、待 pong 数/最大年龄、发送心跳/探针回复/收到 pong 累计数、心跳发送迟到最大值 | 区分客户端调度延迟和本地发送积压；send 返回不等于服务端收到。CPU 以单核为 1，不是整机百分比。事件循环统计每窗口重置，traffic 计数及迟到最大值累计 |
| Gateway | `agent_gateway_inbound_total` 按 received/forwarded、heartbeat/other 计数；`agent_gateway_ready_wait_seconds` 按 complete/error/cancelled 记录分布；`agent_gateway_grpc_send_seconds` 记录同步转交耗时；`agent_gateway_outbound_total`、`agent_gateway_bridge_failures_total` | received 为解码后的消息，forwarded 为 gRPC onNext 返回；outbound 为准备交给 WebSocket 发送。均不能证明远端实际消费。ready 等待与同步 gRPC 转交分别计时；后者包含命令遥测调用，不等于 Runtime 消费耗时 |
| Runtime | `agent_runtime_*`、`agent_operations_total`、`agent_operation_duration_seconds` | 在线连接、维护并发、心跳处理、授权检查点、续租 deferred/error、ACK 与释放排队；保留 histogram bucket，不能只记录均值 |
| Worker / 模型及工具 | 现有 `agent_worker_*`、操作耗时、持久任务/工具聚合 | 活动数、排队、执行、首输出、完成/失败。空闲连接测试不能推导模型吞吐；fake 和真实 Provider 分开记录 |
| Redis | 通知探针耗时/间隔/成功年龄/失败原因、缓存读取与回退指标；独立 PING、INFO、脱敏 SLOWLOG | 分开观察应用调用与独立探测。累计计数要与本轮基线作差，不能将历史错误归入本轮 |
| MySQL / JDBC | 每实例 Hikari active/idle/pending/acquire/timeout；独立状态及 performance_schema 锁链 | 区分等待连接、执行 SQL 和锁等待；保留阻塞事务关系，不只看连接池大小 |
| JVM / 主机 / 容器 | 每实例 CPU、RSS、FD、堆、GC、线程；所有角色滚动 JFR；主机 TCP/VM；容器 CPU throttling、memory.events、socket、网络 IO | 区分硬件压力、cgroup 限流和传输问题。Docker CLI PID 不是容器内 Node；宿主 RSS 不包含完整 VM 占用 |
| 观测系统自身 | 每次抓取 UTC、耗时、目标名、错误类别、缺失目标数 | 缺失不是零。抓取开始/结束有时间偏差；不要把串行采集误认为同一时刻快照 |

Gateway JFR、TCP 计数和上述聚合指标用于缩小范围，尚不能计算单条心跳的跨端单向网络延迟。当前也没有独立的 Gateway 事件循环延迟时间序列；需结合 JFR 判断调度情况，不能直接据一次线程快照定性。若仍无法分辨发送/网络/读取，应针对少量连接增加有界采样关联记录，不对十万连接逐条打印日志。

## 仓库内可用采集命令

客户端运行 [`load-connections.mjs`](../scripts/load-connections.mjs) 时自动输出诊断 JSON 行；成功或失败结果都有 `diagnostics` 最终快照。保存完整 stdout，只有最终报告无法还原故障前的时序。每个客户端只输出本进程聚合，不记录 token、会话 ID 或正文。

独立采集所有应用实例的 Prometheus 指标，目标使用各自管理端口，不经过负载均衡入口：

```bash
mkdir -m 700 -p .omx/load-observation-example
python3 scripts/collect-load-metrics.py \
  --target gateway-0=http://127.0.0.1:18091/actuator/prometheus \
  --target runtime-0=http://127.0.0.1:18191/actuator/prometheus \
  --target worker-0=http://127.0.0.1:18291/actuator/prometheus \
  --interval 5 --duration 3600 \
  --output .omx/load-observation-example/metrics.jsonl
```

端口只是示例，需替换为实际隔离部署端口，并列出全部实例。脚本仅采集现有聚合指标，不启动 Redis/MySQL/主机观察器或 JFR，也不生成 Grafana 看板。单目标抓取超时 2 秒、响应上限 8MiB；一个目标失败仍保留其他目标结果。输出为 0600 文件，已有文件拒绝覆盖。采集完成周期可能长于配置间隔，实际耗时在每行记录。

JVM 压测启动参数可增加以下录制，文件名必须按实例唯一：

```text
-XX:StartFlightRecording=filename=/private-evidence/gateway-0.jfr,settings=profile,maxsize=128m,dumponexit=true
```

本地私有容量控制器已配置所有 Gateway/Runtime/Worker 录制 JFR，并扩展指标、主机 TCP/VM、Docker 网络 IO 和 cgroup 采集。历史轮次使用各自冻结脚本，不能倒推其已有新指标。该控制器及原始现场位于 `.omx/`，不作为已提交的公共工具，也不上传私有凭据。

## 故障与验收

先进行小规模功能冒烟，检查每个实例及每个客户端都有连续观测；Redis/MySQL 观察器须独立验证可用。每个升档前记录基线，建连、保持、任务、重连阶段带明确时间标记。首次协议错误、心跳超时或资源保护触发后停止升档，先捕获现场再停自有测试进程；不放宽超时凑通过。

保存故障前时间序列、首错时间、客户端诊断、各角色日志/JFR/线程、锁链、网络计数以及 SQL/RDB 和校验和。JFR 为按大小滚动的历史，不能保证保留整个测试。记录采集开销及缺失窗口；新增观测后的容量需要重新验收，不能沿用旧构建结论。原始材料保留在私有目录，公开报告只导出脱敏摘要。
