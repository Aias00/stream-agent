# M4 Pro 本机 5 万连接尝试（2026-10-22）

**结果：未达到 50000 条在线连接。最高采样到 10351 条实际 Runtime 在线连接，两轮分别完成了 10000 条连接保持 30 秒，随后继续爬升失败。** 这些结果不是稳定容量或本机绝对峰值；诊断复跑在更低的连接数就失败，存在运行状态与调度差异。

历史容量记录来自另一台 Mac mini M4，不用于证明本机性能。本轮机器为 MacBook Pro、Apple M4 Pro（10 性能核＋4 能效核）、48GiB 内存；Docker 可用约 15.7GiB、14 CPU。保留了日常运行服务和其他后台应用，因此存在资源竞争。

## 部署与负载

- 4 个 Gateway、2 个 Runtime、2 个 Worker，均为本机独立 Java 21 进程；Gateway 分别固定路由到两个 Runtime，没有生产负载均衡或 TLS。
- Gateway 最大堆各 1GiB，Runtime 各 3GiB，Worker 各 512MiB。ActiveProcessorCount 分别为 4 / 8 / 2，限制按宿主核数自动配置的线程数量；单实例配置不代表 CPU 配额。
- 4 个独立 Node 22 客户端，分别目标 12500 条连接、250 租户，合计 50000 条 / 1000 租户；每个客户端固定访问一个 Gateway。避免单目标 loopback 临时端口约 16384 的限制。
- 控制器请求将子进程文件描述符上限提高为 65536，没有修改系统全局限制。后续验证发现本机 OpenJDK 21.0.2 会将继承上限重设为 10240；原轮次没有逐 JVM 核验，不能将请求值视为 Java 实际值。后续复测增加 `-XX:-MaxFDLimit` 并逐实例读取 `process_files_max_files`。原失败时每个 Gateway 约 2500 条连接，JDBC 耗尽仍须独立解决。
- 专属 MySQL 8.0、Redis 7.4 Docker 容器与数据；认证和受管租户开启，fake 模型、TTS / Kafka 关闭。Redis 为必需模式，未注入故障，AOF 关闭。
- 客户端心跳每 10 秒，计划按 10000 / 30000 / 50000 爬升，分别保持 30 / 30 / 180 秒。最终计划执行 64 个 fake 任务和 100 次重连，但未到达该阶段。
- 使用候选工作区构建，包含事务内序号复用和文字 / ACK 合并。最后一轮仅额外开启异常诊断日志。各 JAR 哈希保存在结构化结果中。

## 尝试与证据

| 尝试 | 结果 | 解释 |
|---|---|---|
| 同时启动 4 个客户端 | 管理登录返回 500，未建连 | 管理会话清理与插入事务发生死锁；改为串行登录后再并发建连 |
| 串行登录、JVM 洛杉矶时区 | 累计建连记录增长，但实际 Runtime 在线数很低 | JDBC 数据库时间解码偏差导致连接有效期检查失败；排除此轮容量结论 |
| 统一 UTC 的初始配置 | 10000 条保持 30 秒，最高采样 10351，继续爬升失败 | Runtime 池上限 24，维护批次 128 / 并发 4，每客户端建连并发 16；出现取连接超时 |
| 调优配置 | 10000 条保持 30 秒，继续爬升失败 | Runtime 池 32，维护批次 256 / 并发 2，每客户端并发 8；连接租约 90 秒，MySQL 增至 6 CPU / 4GiB / 2GiB buffer pool |
| 同一调优配置＋异常日志 | 更早失败，最高采样 7729 | 捕获具体 JDBC 连接耗尽栈；并非重复得到固定 1 万条上限 |

时区验证直接比较 `getTimestamp(CURRENT_TIMESTAMP(3)).getTime()` 与数据库 `UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000`：JVM 使用 America/Los_Angeles 时相差 **25200000ms（7 小时）**，UTC 时为 0。隔离环境已统一 `TZ=UTC`，并在 JDBC URL 显式配置 `connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true`；未修改日常服务配置。

最后一轮的首个异常现场：

```text
SessionRuntime.Connection.handle
  -> DurableStore.owns
  -> SessionSecurity.identity / UserAccessPolicy.effective
  -> CannotGetJdbcConnectionException
  -> SQLTransientConnectionException:
     request timed out after 3059ms
     total=32, active=32, idle=0, waiting=700
```

这是连接维护 / 入站处理中的权威身份与权限读取，不是模型推理或输出持久化阶段。所有客户端的活动任务数当时仍为 0。

## 能确认与尚不能确认的事

能确认：直接故障为 Runtime 获取 JDBC 连接超时，随后返回 recovery.error 并关闭连接。调优配置在 1 万保持阶段采样到池等待为 0，但继续爬升或复跑仍会失稳；单纯将池从 24 提到 32 没有解决问题。

值得继续验证的机制：心跳未命中近期有效检查点时，会进入完整 `owns / callerReadable` 校验；这些逐连接读库与维护批次共享连接池。连接池等待可能延迟维护，导致更多心跳回退，形成放大。代码路径与异常栈支持这一假设，但本轮未完整取得失效瞬间的锁、SQL、GC、虚拟线程阻塞与 CPU 时间线，不能把它写成已证明的最终根因。

最高测试进程 RSS 求和采样约 **5.31GiB**，不包含 Docker 数据库、Redis和其他应用，也不是去重物理内存；采样在失败附近出现超时，不能据此精确断言峰值资源占用。没有证据将故障直接归因于 48GiB 内存不足，也不能声称已经排除 CPU、Docker 网络或数据库锁等待。

下一轮应先采集心跳检查点复用 / 回退次数、鉴权 SQL 次数、连接池等待、维护轮转耗时及数据库锁等待，再针对实际瓶颈修复。保持权限撤销、连接 epoch 和执行租约校验，不通过关闭认证或放宽安全校验来获得虚高连接数。

## 清理与复现材料

五次尝试的应用进程和客户端均已退出，专属 MySQL / Redis 容器及其匿名卷已删除，私有数据库凭据文件已移除。未停止日常服务或其他项目容器。

聚合计数、逐轮配置、构建哈希、原始证据目录与清理结果见 [local-50k-results-20261022.json](local-50k-results-20261022.json)。原始目录包含客户端结果、逐实例日志、samples.jsonl、资源清单和 cleanup.json；最后两轮还冻结了测试控制器。它们位于本机临时目录，长期留存应另行归档。临时控制器在原负载脚本上只增加了分档爬升闸门，没有改动协议错误、意外关闭、序号或任务成功判定。
