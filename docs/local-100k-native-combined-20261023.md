# M4 Pro 本机 10 万连接压测

本轮状态：**未通过**。目标 100000，实际在线采样峰值 69497。构建 `aacdaf4cebd9986c5ec083d1939f6bed94f03293`。

## 环境与负载

- M4 Pro 14 核、48GiB；本机原生 2 Gateway、2 Runtime、2 Worker，4 个本机原生 Node 22 客户端（显式源端口复用、现有 ws 库）。
- 实际仅有 2 个合并角色 JVM，每个均承担 Gateway / Runtime / Worker；每 JVM 最大堆 6GiB、ActiveProcessorCount=8、共享 JDBC 池 48，Worker max-active=16。逻辑角色数不是独立 JVM 数。
- Runtime 与 Gateway 逻辑连接上限每 JVM 56000，目标各 50000；实际 FD 上限 65535。90 秒租约及所有业务时限不变。
- 独立 MySQL 8.0（6 CPU / 4GiB）及 Redis 7.4（2 CPU / 1GiB、AOF 关闭、required=true），未压测日常真实模型服务。
- 计划：1 万 / 30 秒、3 万 / 30 秒、5 万 / 180 秒、6 万 / 120 秒、8 万 / 180 秒、10 万 / 600 秒；最后每客户端连续 300 秒 fake 任务，4 客户端合计请求并发上限 32，之后 100 次同入口重连。

## 结果

| 项目 | 结果 |
|---|---:|
| 实际在线采样峰值 | 69497 |
| JDBC 获取连接超时 | 1 |
| 指标采样 / 采样错误 | 333 / 0 |
| 测试进程 RSS 采样峰值 | 7.87 GiB |
| RSS 采样失败 | 11 |

失败原因：`client 3 reported a failure; original live state capture requested`。原始失败记录及快照均保留，不将部分档位通过计为整体通过。

## 现场与数据保留

本轮完整私有证据目录：`/Users/aias/Work/github/stream-agent/.omx/capacity-runs/run-20261023T190458Z-6fc20772`。

- 保留原始服务日志、客户端报告、指标、线程快照、数据库事务/锁/SQL 摘要、Worker JFR、冻结 JAR 及私有配置。
- 保留 `mysql-dump.sql.gz`、`redis-dump.rdb`，所有测试容器停止后保留，数据库和卷未删除。失败时另尝试保存停机前的 `failure-live-mysql.sql.gz`。
- 配置和原始数据含测试凭据，只放在权限受限的 `.omx` 目录，不应上传远程。
- `resources.json` 记录自有容器和进程；`preservation.json` 记录导出与停止结果。

## 验证边界

此前 4 Gateway / 2 Runtime 尝试在 80000 连接保持时出现意外断连，未完成该档位验收；失败报告与原始数据独立保留，见 [首次尝试](local-100k-attempt1-20261023.md)。4 Gateway / 4 Runtime 第二次尝试也在 8 万保持时失败，见 [第二次尝试](local-100k-attempt2-20261023.md)。本轮若使用 8 Gateway / 4 Runtime，是不同资源分配的单独验收，不能据此宣称原拓扑故障已修复。

这是单机隔离 fake 环境的有限负载结果，不代表真实模型、语音、生产网络、跨入口故障或长期稳定性；10 万在线不等于 10 万并发推理，也不代表已测得机器绝对峰值。此前 Worker 偶发超时的因果链需另行核对。本轮目标是 10 万连接与短时任务验证，不替代 Issue #1 的一小时持续负载验收。

完整结构化数据见 [JSON](local-100k-native-combined-20261023.json)。

## 首发信号与取证影响

19:21:57 UTC，`all-1.log` 先记录 `2000ms in next` TimeoutException，对应 Gateway 等待 gRPC 可写就绪信号的路径。该记录尚不能区分通道持续不可写与调度延迟导致信号未及时执行；不能把它表述为已确认的 HTTP/2 硬流数上限。约 19:22:11 起出现检查点 SQL 超时、回滚失败及连接获取超时，与昂贵的全量线程取证重叠，属于需要分开分析的后续时间线。

本轮原生客户端的局部 `EADDRINUSE` 均在 TCP 建连前被有界分配器换端口处理，未重复创建业务 Session。业务连接上的 recovery.error、关闭与超时仍直接判为失败。压测客户端库和网络路径均与 Docker 轮次不同，本轮失败不能用于单独归因 Docker、Node 内置 WebSocket 或服务端某个组件。
