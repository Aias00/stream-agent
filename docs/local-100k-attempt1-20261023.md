# M4 Pro 本机 10 万连接压测

本轮状态：**未通过**。目标 100000，实际在线采样峰值 80000。构建 `aacdaf4cebd9986c5ec083d1939f6bed94f03293`。

## 环境与负载

- M4 Pro 14 核、48GiB；本机原生 4 Gateway、2 Runtime、2 Worker，4 个 Docker Linux Node 客户端。
- Gateway 每实例最大堆 1536MiB，Runtime 5GiB，Worker 512MiB；JVM 实际 FD 上限均为 65535。
- Runtime JDBC pool=32，Worker pool=8、max-active=16；连接租约仍为 90 秒，检查点年龄上限未放宽。
- 独立 MySQL 8.0（6 CPU / 4GiB）及 Redis 7.4（2 CPU / 1GiB、AOF 关闭、required=true），未压测日常真实模型服务。
- 计划：1 万 / 30 秒、3 万 / 30 秒、5 万 / 180 秒、6 万 / 120 秒、8 万 / 180 秒、10 万 / 600 秒；最后每客户端连续 300 秒 fake 任务，4 客户端合计请求并发上限 32，之后 100 次同入口重连。

## 结果

| 项目 | 结果 |
|---|---:|
| 实际在线采样峰值 | 80000 |
| JDBC 获取连接超时 | 0 |
| 指标采样 / 采样错误 | 493 / 11 |
| 测试进程 RSS 采样峰值 | 7.66 GiB |
| RSS 采样失败 | 184 |

失败原因：`actual online connections fell below stage target: 79996.0 < 80000`。原始失败记录及快照均保留，不将部分档位通过计为整体通过。

## 现场与数据保留

本轮完整私有证据目录：`/Users/aias/Work/github/stream-agent/.omx/capacity-runs/run-20261023T160533Z-c2bb6ca1`。

- 保留原始服务日志、客户端报告、指标、线程快照、数据库事务/锁/SQL 摘要、Worker JFR、冻结 JAR 及私有配置。
- 保留 `mysql-dump.sql.gz`、`redis-dump.rdb`，所有测试容器停止后保留，数据库和卷未删除。失败时另尝试保存停机前的 `failure-live-mysql.sql.gz`。
- 配置和原始数据含测试凭据，只放在权限受限的 `.omx` 目录，不应上传远程。
- `resources.json` 记录自有容器和进程；`preservation.json` 记录导出与停止结果。

## 验证边界

这是单机隔离 fake 环境的有限负载结果，不代表真实模型、语音、生产网络、跨入口故障或长期稳定性；10 万在线不等于 10 万并发推理，也不代表已测得机器绝对峰值。此前 Worker 偶发超时的因果链需另行核对。本轮目标是 10 万连接与短时任务验证，不替代 Issue #1 的一小时持续负载验收。

完整结构化数据见 [JSON](local-100k-attempt1-20261023.json)。

## 首次异常补充

首次少量关闭出现在 Gateway 1，对应客户端记录 unexpectedClose=1、protocolErrors=0，未记录关闭码。Runtime 当时没有相应关闭原因日志，因此尚不能判断是 Gateway 超时、客户端调度/网络还是其他原因。其后大批 CANCELLED 与控制器停止客户端重叠，不能当作最初故障原因。

首次 Worker / SQL 快照完整；Runtime 全量虚拟线程导出超时。后采平台线程中存在数百个空闲 grpc-default-executor 线程，但采集已处于停止阶段，不能据此认定线程增长导致了最初断连。第二轮补充关闭码、Gateway DEBUG、Runtime JFR 和平台线程优先导出。停机前数据库导出成功，约 9.4MB；停机后导出与 Redis 快照也均成功。

首次尝试完成的整档保持为：10000 / 30 秒、30000 / 30 秒、50000 / 180 秒、60000 / 120 秒。80000 仅达到在线数，未完成计划的 180 秒保持；尚未进入任务阶段，不能据此评价本轮 Worker 任务吞吐。
