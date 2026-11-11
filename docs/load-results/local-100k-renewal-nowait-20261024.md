# MySQL 共享续租锁：10 万连接复测

**本轮未通过。** 目标 100000，最高在线采样 57694。基于 `529cb734988a349b09c32bc70625992fb5efa67b` 加本地未提交修改。

## 变更与环境

[续租锁设计](../connection-renewal-locking.md)：MySQL 续租使用共享租户锁，连接准入和策略更新仍使用排他锁；保留之前的空输出 XREAD 优化及读取异常延后重试。相关并发与安全测试通过（含真实 MySQL 与 H2），测试数见验证记录。

本轮还包含：共享续租锁 NOWAIT、锁忙时不续租仅返回新鲜检查点并退避重试；探针固定 1 秒周期，记录耗时/间隔/失败原因。健康窗口仍为 2 秒，命令超时仍为 1 秒，真实故障不旁路。
M4 Pro 14 核 / 48GiB；原生 4 Gateway / 2 Runtime / 2 Worker、4 个 Node 22 ws 客户端，显式源端口复用；独立 MySQL 8.0（6 CPU / 4GiB）和 Redis 7.4（2 CPU / 1GiB、AOF 关闭、required=true）。堆分别 1536MiB / 5GiB / 512MiB，JDBC 池分别 8 / 32 / 8。FD=65535，心跳 15 秒、pong 超时 45 秒、ready 超时 2 秒、Redis 超时 1 秒、SQL 超时 5 秒、租约 90 秒，均未放宽。

## 结果

| 已完成保持档位 | 时长 |
|---|---:|
| 10000 | 30 秒 |

- JDBC 获取连接超时采样累计：0。
- 指标采样 261 次，抓取错误 0 次；RSS 采样缺失 101 次，观测测试进程 RSS 峰值约 7.97GiB（不是连续峰值或整机内存）。
- 停止原因：`client 1 reported a failure; original live state capture requested`。先捕获现场再停止；不把未完成档位计为通过。

## 观测与现场

锁链采样 465 次，探测错误 1 次。请求/阻塞事务、表、索引与锁模式保留在私有 `lock-waits.jsonl`，并与独立 Redis/MySQL 延迟、日志、线程和 JFR 对照；观测到锁等待不等于判定唯一根因。

证据目录：`/Users/aias/Work/github/stream-agent/.omx/capacity-runs/run-20261024T033950Z-455c0cd7`。所有测试进程退出、独立数据库和 Redis 容器停止并保留，未删除数据库或卷。SQL gzip、会话表结构、导出完成标记及 Redis RDB 文件头校验通过，冻结构建、脚本和备份保存 SHA-256。没有执行本轮整库恢复演练。

之前 [61993 在线采样失败](local-100k-cache-isolation-20261024.md)与 [1 万功能及 Redis 故障回归](local-10k-cache-isolation-20261024.md)独立留存，不能与本轮混合为同一次验收。本轮不代表真实模型吞吐、生产网络、跨入口/跨主机容灾或一小时长期稳定性，也不能证明机器绝对上限。

结构化结果见 [JSON](local-100k-renewal-nowait-20261024.json)。

## 本轮首发与后续修订

最高在线采样 57694；未完成 6 万档位。Runtime-1 首先在 03:54:52.314 UTC 记录 `stale or expired connection`，此前没有探针失败或连接检查点异常日志。整批 NOWAIT 重试会在一个租户锁忙时连带延后其他租户，使部分续租长期得不到进展；不能通过延长租约或误记续租成功规避保护。

后续代码改为专用 `FOR SHARE SKIP LOCKED` 续租接口，续租可用租户，只给忙租户返回 `renewed=false` 并退避重试；原批量排他锁接口继续用于 OIDC 登出撤销，不能跳过租户。另用并发用例验证：忙租户不拖住同批空闲租户，部分锁定之后的已提交撤销必须在检查点可见。此修订不包含在本轮冻结构建中，需另行验收。
