# 10 万连接尝试：首次 XREAD 超时诊断

## 结论

确定的直接触发点是 Runtime-1 的非阻塞 Redis Stream XREAD 超过配置的 1 秒等待期限；确定的故障放大点是 required 模式将单次缓存读取异常提升为当前 Runtime 的通知不可用。尚不能将超时归因于 Redis 服务端性能耗尽，也未测得硬件连接上限。

现场：`.omx/capacity-runs/run-20261023T201010Z-9d2e06f8/`。本次仅离线检查保留证据，未重启现场容器，未变更生产代码或日常服务。

## 证据与调用链

- `runtime-1.log`：20:27:56.744 UTC 首次 `QueryTimeoutException`，底层 `RedisCommandTimeoutException: Command timed out after 1 second(s)`；堆栈为 `SessionRuntime.Connection.handle → drain → OutputLog.read:41 → RedisOutputCache.read:70 → LettuceConnection.await`。20:27:56.752 记录连接关闭。
- `RedisOutputCache.read` 使用 `StreamReadOptions.empty().count(count)`，没有 BLOCK。1 秒是客户端等待超时，不是主动阻塞取消息的时长，也不能等同于 Redis 实际执行耗时。
- `OutputLog.cacheFailure` 对真实 Redis 读取异常直接执行 `notifications.unavailable()` 并抛出 Unavailable；不会走 SQL 回退。CacheAccess 自身的忙/熔断拒绝则转换成 Deferred，是不同分支。
- `notifications.unavailable()` 清零进程级 healthyUntil。后续检查可用性的请求可能被拒绝；并非跨 Runtime 的永久全局熔断。每秒健康探测成功可重新建立 2 秒健康窗口。20:28:03 样本中 Runtime-1 通知已恢复可用，但缓存熔断器已打开，累计 3 次操作错误。
- 无 checkpoint 的 drain 路径先读 Redis，再检查 SQL 高水位。首次建连即使没有任何输出也会访问缓存；有 checkpoint 的路径已有 highWater<=cursor 跳过读取的优化。不能将这次负载描述为所有存量连接每秒执行 XREAD。

## 排除与边界

- 20:27:42 最近一次 Redis 容器样本 CPU 0.57%、内存 4.742MiB/1GiB。20:27:38–50 两个 Runtime 缓存 in-flight 样本为 0 或 1；20:27:50 Runtime-1 累计 32304 次尝试、32303 次成功。这些样本不支持持续 Redis 高负载或持续 16 并发限流，但不能排除采样间瞬时问题。
- Runtime-1 JFR 在 20:27:45–56 持续记录 CPU 事件；20:27:53 GC 暂停约 22.1ms，附近安全点及 VM 操作为亚毫秒级。没有该时间窗内秒级 stop-the-world 的证据。
- 压测控制器明确将 SPRING_DATA_REDIS_TIMEOUT 和 CONNECT_TIMEOUT 设置为 1s；与异常吻合，不是未经解释的配置漂移。
- 现有现场没有故障秒的 Redis SLOWLOG/commandstats、独立 PING 延迟、Lettuce 命令入队/发送/首包/完成分段耗时，也没有网络包。因此无法在 Redis 执行、OrbStack 网络转发、Lettuce 事件循环/排队和宿主机调度之间定案。不得以推测充当唯一根因。

## 下一轮最小验证

在独立 fake 环境增加 Redis 延迟/slowlog/commandstats 与客户端命令分段观测，先复现首次超时，而非直接重复 10 万全量压测。优先验证：无输出首次连接是否可利用已取得的可信高水位省掉 XREAD，以及缓存读取短暂失败是否可使用有界 SQL 回退/延后重试而不直接清零进程通知健康。后者必须保留 required 模式契约、顺序补发、授权新鲜度与限流保护，需回归测试后再改。

## 补充：故障窗口的 Lettuce JFR

从原始 JFR 流式提取 20:27:40–58 的线程事件，两个 Lettuce NIO 线程各取得 23 个 NativeMethodSample，其中 45 个为 KQueue/Selector 等待路径、1 个为 socket write 路径；未提取到该窗口内目标连接线程的 ThreadPark 或执行样本。这不支持已采到的网络线程被业务代码持续占用，但采样不能排除间隙内延迟，也无法证明响应包已到达。精简提取保存为私有现场 `runtime-1-xread-thread-window.json`；原始 JFR 未改动。

## 已实施的缓解修改（基于 529cb73）

远程代码同步后，输出模块位于 `infrastructure/output`，连接模块位于 `runtime`。首次 resume 已追平 attach 高水位时保留身份/拥有权校验，但跳过空输出读取；下一轮维护继续使用新鲜 checkpoint 发现新增输出。required 模式下数据读取异常转成既有 Deferred 重试，不再清零通知健康；独立 PING 和订阅状态仍判定真实故障。没有改大超时、租约、ready 或授权窗口，没有启用异常时无界 SQL 回退。此修改是减少不必要请求及隔离故障传播，不能据此认定底层超时已消除或 10 万连接已通过。

验证：清理构建后执行全量 Java 测试，发现远程 V32 迁移数量及共享指标刷新引入的 4 处旧测试前提，更新后对相关测试及缓存回归串行复测。汇总 565 项中 532 通过、33 因环境条件跳过，失败/错误为 0；6 项 Node 脚本测试、包边界检查和 diff 检查通过。未执行新一轮容量压测。
