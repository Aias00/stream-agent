# Docker 压测器与原生 Redis：10 万连接复测

**本轮未通过。** 目标 100000，最高在线采样 96216。基于 `529cb734988a349b09c32bc70625992fb5efa67b` 加本地未提交修改。

## 变更与环境

[续租锁设计](../connection-renewal-locking.md)：MySQL 续租使用共享租户锁，连接准入和策略更新仍使用排他锁；保留之前的空输出 XREAD 优化及读取异常延后重试。相关并发与安全测试通过（含真实 MySQL 与 H2），测试数见验证记录。

本轮还包含：按成功锁定的租户部分续租，忙租户仅返回未续租的新鲜检查点并退避重试（SKIP LOCKED），登出撤销仍用完整排他锁；探针固定 1 秒周期，记录耗时/间隔/失败原因。健康窗口仍为 2 秒，命令超时仍为 1 秒，真实故障不旁路。
Redis 源码 SHA-256 与官方 redis-hashes 核对，通过本机编译与 6 项原生 Redis 回归。此部署对照同时改变 OS/网络路径和内存分配器，不是仅端口转发因素的隔离 A/B；不以通过或失败认定唯一底层原因。
本轮压测进程通过 taskpolicy 设置 latency/throughput tier=0；只作用于自有测试进程，不修改系统全局策略或其他服务。协议时限、租约、配额和 JVM 资源配置不变。
本轮客户端库/网络路径与原生 Mac ws 客户端不同，不能作单一因素因果比较。Mac 原生进程 RSS 不包含 Docker 客户端与 MySQL 容器，容器占用见原始 dockerStats。
M4 Pro 14 核 / 48GiB；原生 4 Gateway / 2 Runtime / 2 Worker、4 个 Docker Linux Node 22 客户端（项目现有 ws）（各 2 CPU / 2GiB，自动源端口）；独立 MySQL 8.0（6 CPU / 4GiB）和 Mac 原生 Redis 7.4.11（libc、maxmemory=512MiB、无 cgroup CPU 上限、AOF 关闭、required=true）。堆分别 1536MiB / 5GiB / 512MiB，JDBC 池分别 8 / 32 / 8。FD=65535，心跳 15 秒、pong 超时 45 秒、ready 超时 2 秒、Redis 超时 1 秒、SQL 超时 5 秒、租约 90 秒，均未放宽。

## 结果

| 已完成保持档位 | 时长 |
|---|---:|
| 10000 | 30 秒 |
| 60000 | 120 秒 |
| 80000 | 180 秒 |

- JDBC 获取连接超时采样累计：0。
- 指标采样 609 次，抓取错误 14 次；RSS 采样缺失 265 次，观测测试进程 RSS 峰值约 9.33GiB（不是连续峰值或整机内存）。
- 停止原因：`client 0 reported a failure; original live state capture requested`。先捕获现场再停止；不把未完成档位计为通过。

## 观测与现场

锁链采样 1090 次，探测错误 1 次。请求/阻塞事务、表、索引与锁模式保留在私有 `lock-waits.jsonl`，并与独立 Redis/MySQL 延迟、日志、线程和 JFR 对照；观测到锁等待不等于判定唯一根因。

证据目录：`.omx/capacity-runs/run-20261024T062823Z-faacf878`。所有测试进程退出、MySQL 容器停止并保留、原生 Redis 进程退出且数据目录保留，未删除数据库或卷。SQL gzip、会话表结构、导出完成标记及 Redis RDB 文件头校验通过，冻结构建、脚本和备份保存 SHA-256。没有执行本轮整库恢复演练。

之前 [61993 在线采样失败](local-100k-cache-isolation-20261024.md)与 [1 万功能及 Redis 故障回归](local-10k-cache-isolation-20261024.md)独立留存，不能与本轮混合为同一次验收。本轮不代表真实模型吞吐、生产网络、跨入口/跨主机容灾或一小时长期稳定性，也不能证明机器绝对上限。

结构化结果见 [JSON](local-100k-docker-ws-clients-20261024.json)。

## 首发与后续修改

本轮最早 Runtime 关闭日志为 07:04:21.421 UTC 的 connection idle timeout，Gateway 同期记录 2000ms 就绪等待超时；客户端随后出现 recovery.error、心跳延迟与 WebSocket 协议关闭。后续取证阶段出现的探测间隔尖峰不应倒置为首发原因。

后续代码移除 Gateway 每消息 5ms 周期 isReady 轮询，已可写时同步发送，不可写时使用 gRPC onReady 事件唤醒，并保留 2 秒截止时间。补充同步、延迟、丢唤醒竞争、过期信号、超时与取消测试；这些修改不包含于本轮冻结 JAR，不能回写为本轮通过。
