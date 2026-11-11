# 连接容量与数据库负载验证

首次本地执行请先看[本地压测操作手册](local-load-testing.md)，包含隔离启动、分档负载、验收和清理。本页保留历史构建实测与架构验证细节。

目标是单区域万级在线连接。在线数、活动任务数和同时模型请求数分别限额；本页的本机短时 fixture 不代表生产容量、真实模型吞吐或长期稳定性验收。可复现负载脚本为 [`scripts/load-connections.mjs`](../scripts/load-connections.mjs)，观测结果保存在 [capacity-results.json](load-results/capacity-results.json)。

## 最新容量结论（2026-10-24 UTC）

当前可明确对外表述：**单机已验证10万长连接保持10分钟，尚未验证该连接规模下完整业务处理能力。**

| 验证项 | 结论 |
|---|---|
| 10万在线长连接，保持600秒 | 通过 |
| 10万连接在线，同时持续运行fake任务300秒 | 未通过，活动约7.5秒后Worker获取JDBC连接超时 |
| 10万在线规模的100次跨节点重连 | 未完成验收 |
| 10万并发模型请求 | 未测试 |
| 生产环境/一小时以上稳定性 | 未验证 |

环境为M4 Pro14核/48GiB宿主、24GiB Linux VM，4 Gateway / 2 Runtime / 2 Worker，共享MySQL/Redis，压测客户端也在同一VM；fake模型、客户端任务并发上限合计32。此结论是该配置的短时实测下界，不能当作机器绝对峰值。[完整报告](load-results/local-100k-linux-24g-4gw-20261024.md)与[Worker排查](load-results/local-worker-pool-investigation-20261024.md)保留失败边界。

此前Mac原生服务分档复测完成 **8 万连接保持 180 秒**，未通过10万。[Docker ws 客户端轮次](load-results/local-100k-docker-ws-clients-20261024.md)最高采样 96216；[onReady 轮次](load-results/local-100k-ready-callback-20261024.md)最高采样 80027；[扩展至 8 Gateway / 4 Runtime / 2 Worker](load-results/local-100k-expanded-roles-20261024.md)最高采样 83680。均未完成 10 万保持及该规模任务、重连验收；采样峰值不是稳定容量。最近两轮首先记录到 45 秒 WebSocket 接收超时，尚未定位心跳延迟的根因，不能归结为 Redis 性能或连接池耗尽。各轮数据和失败现场保留。

[TCP 路径诊断结论](load-results/local-tcp-path-diagnosis-20261024.md)：新增应用观测复现 TCP 重传/超时后，去掉 Java、gRPC、Redis、MySQL 的纯 TCP 对照在约 8.8 万连接也出现同类退化，而同服务上的 100 条 Mac 原生控制连接正常。已定位到本机 Linux 容器/VM ↔ macOS 的传输路径；具体底层组件仍未确认，不能据此认定硬件绝对上限。

[全 Linux 容器实测](load-results/local-linux-capacity-20261024.md)：VM已扩为24GiB，4 Gateway / 2 Runtime / 2 Worker完成 **10万连接保持600秒**；随后活动阶段Worker获取JDBC连接超时，300秒任务及100次重连未完成，整轮未通过。首错时VM仍有约6.5GiB可用、swap为0；后续收尾存在容器OOM，不能等同于VM整体耗尽。详见[本轮报告](load-results/local-100k-linux-24g-4gw-20261024.md)。

## Gateway 就绪等待

[事件驱动的 gRPC 就绪等待](gateway-grpc-readiness.md)：已可写消息同步转发，否则等待 onReady 回调；移除逐消息 5ms 周期轮询，2 秒截止时间及队列限制不变。

## 连接续租并发修复

[租户锁设计与验证](connection-renewal-locking.md)：MySQL 续租使用共享租户锁，准入与策略更新保留排他锁；不同会话可并发续租，不放宽配额、身份与租约约束。65 项相关测试通过，修复后容量需单独实测。

## 缓存读取抖动隔离

首次恢复连接若已追平 attach 返回的数据库输出高水位，跳过该次 Redis XREAD；之后仍由新鲜的授权检查点发现并发送新增输出。此优化不延长授权、租约、心跳或 ready 的时限。

`agent.redis.required=true` 时，单次缓存读取异常仅延后当前读取，默认约 100–124ms 加抖动重试，不直接清零整个 Runtime 的通知健康。缓存原有并发上限和熔断仍生效；独立 PING、订阅状态及健康窗口继续控制真实故障时的准入与投递保护。读取异常不直接回退 SQL，缓存缺失时仍使用原有受限 SQL 补发。

这些改动用于减少空读取和隔离瞬时错误。[修复后复测](load-results/local-100k-cache-isolation-20261024.md)完成 6 万 / 120 秒，最高在线采样 61993，随后在连接续租 SQL 超时后停止；10 万仍未通过，不代表底层延迟问题已消除。

## 2026-10-24 UTC 缓存隔离修复后复测（未通过）

[1 万功能回归](load-results/local-10k-cache-isolation-20261024.md)通过：64 个任务、100 次常规重连，并验证 Redis 停机拒绝准入及恢复后的 64 会话 / 1651 条输出重放。[大规模复测](load-results/local-100k-cache-isolation-20261024.md)完成 60000 条连接保持 120 秒；向 8 万爬升时失败，最高实际采样 61993，未进入大规模任务或重连阶段。首发为租户策略锁上的连接续租 SQL 超时，本轮没有 XREAD 读取失败；精确阻塞事务链仍待排查，不能将其表述为已确认的硬件容量上限。所有数据库、快照、冻结构建和原始容器均保留。

## 2026-10-23 M4 Pro 本机 10 万连接尝试（未通过）

[压测与现场保留报告](load-results/local-100k-results-20261023.md)：修正压测器的服务端探针回复行为后，按当前页面协议及默认 15 秒主动心跳重测，完成 60000 条连接保持 120 秒，最高实际采样 64703 时发生缓存超时与不可用保护；目标 100000 未通过，未进入该档位的任务与重连验收。此前不同部署与客户端路径最高采样 80000，但没有完成 8 万整档保持，且存在压测器协议缺口，不能把它当作稳定容量或绝对峰值。停机前后 MySQL 导出、Redis 快照、日志、线程、JFR 和停止后的原始容器及数据卷均保留。

## 2026-10-23 M4 Pro 本机 5 万连接验证

[修复与复测报告](load-results/local-50k-pool-fix.md)：50000 条认证连接保持 180 秒，随后 64 个 fake 任务、100 次同入口重连全部通过，意外关闭 / 协议错误 / JDBC 获取连接超时均为零。8 个 JVM 实际 nofile 为 65535。该结果是短时实测下界；此前 Worker 超时尚未得到完整因果解释，报告保留了失败记录与验证边界。

## 2026-10-22 M4 Pro 本机 5 万连接尝试

[本机尝试报告](load-results/local-50k-results-20261022.md)：未达到 5 万，最高采样 10351 条实际在线连接，继续爬升时发生 JDBC 连接池耗尽。历史 Mac mini M4 数据与本轮机器不同，不能混用。

## 2026-10-22 万连接三阶段重复批次验证

冻结 JAR `ef6a26b2042694292832dd2d51bb7b23b1148ee93412189e515d9ad41ca490eb`，六个独立 JVM、10000 条认证连接 / 200 租户。负载从 16:37:37 至 16:56:11 UTC，约 18 分 34 秒；在线保持 180 秒后，健康、Redis 实际停机、重启恢复每阶段顺序执行十批、每批 64 个任务，阶段至少保持五分钟。批次全部结束后的剩余时间保持连接，不宣称持续恒定到达。

| 阶段 | 完成任务 | 整体任务 P95（ms） | 心跳 P95（ms） | 批次 |
|---|---:|---:|---:|---:|
| 健康 | 640 | 11959.15 | 19.13 | 10 |
| Redis 停机 | 640 | 11937.10 | 19.78 | 10 |
| Redis 恢复 | 640 | 11988.74 | 20.29 | 10 |

1920 任务全部完成，100 次跨入口重连，意外断连 / 协议错误均为零。30 个数据库时间线断言均确认热点运行峰值 2、48 个普通任务在已接受热点任务仍排队时完成。538 次指标采样无错误，连接池等待采样峰值 8，连接超时计数均为零；零超时不表示没有数据库竞争。

退出时输出提示 pending=0，4214 条待释放连接租约在 263ms 排空，Runtime 最终名额均为零。清理确认自有进程退出、隔离库删除、临时凭据移除，外部测试 MySQL 已关闭。证据 `native-capacity-n_xuew1g`，结构化结果 `scim_repeated_10k_fault_recovery_20261022`。仍为单主机 loopback、fake 模型和测试 JWT 的有限批次试验，不证明生产 IdP / TLS / 代理 / 跨主机、严格公平性或小时 / 天级稳定性。

## 2026-10-22 SCIM 列表快照构建短时复测

冻结 JAR SHA-256 `ef6a26b2042694292832dd2d51bb7b23b1148ee93412189e515d9ad41ca490eb`，六 JVM，10000 条认证连接、200 租户，180 秒在线保持，健康 / Redis 实际停机 / 恢复各 30 秒。三阶段 192 个任务全部完成，100 次跨入口重连，意外断连与协议错误均为 0。

| 阶段 | 普通任务 P95（ms） | 热点任务 P95（ms） | 热点运行峰值 | 普通任务在热点仍排队时完成 |
|---|---:|---:|---:|---:|
| 健康 | 2159.69 | 14248.10 | 2 | 48 |
| Redis 停机 | 2010.32 | 13925.75 | 2 | 48 |
| Redis 恢复 | 1842.72 | 13790.18 | 2 | 48 |

上述进展由数据库时间线核对。负载结束提示 pending=0，退出时 1375 条待释放连接租约在 145ms 排空，最终 Runtime 名额为零。清理确认全部自有进程退出、测试库与临时凭据移除，外部测试 MySQL 已关闭。证据目录 `native-capacity-h43uumft`，结构化结果见 capacity-results.json 的 `scim_read_snapshot_fault_recovery_20261022`。仅原生 loopback / fake 模型 / 测试 JWT 的短时有限批次结果，不证明真实身份源、生产 TLS / 代理、跨主机、持续公平性或长期稳定性。下面历史结果分别属于其标注的构建。

## 2026-10-22 较早构建万连接与冷热租户复测

冻结 JAR SHA-256 `131d6dfd77ac56074e7ef989288116414fa9facecbcdf5f8077d0aaa17e6abe1`，六个独立 JVM（Gateway / Runtime / Worker 各两个），原生 MySQL 8.4.11 / Redis 7.4.2。在同机 loopback、认证 fixture 和 fake 模型下建立 10000 条连接、200 个受管租户，每个租户分布到两个入口；空闲保持 30 秒后，依次健康、实际停止 Redis、重启 Redis，三个阶段各至少 30 秒。每阶段热点租户 16 个任务、运行额度 2，48 个普通租户各一个任务，两组客户端各 16 并发。

| 阶段 | 完成任务 | 普通任务 P95（ms） | 热点任务 P95（ms） | 热点运行峰值 | 普通任务在热点已接受任务排队时完成 |
|---|---:|---:|---:|---:|---:|
| 健康 | 64 | 2044.53 | 14209.37 | 2 | 48 |
| Redis 停机 | 64 | 1893.55 | 14005.70 | 2 | 48 |
| Redis 恢复 | 64 | 1810.00 | 13982.63 | 2 | 48 |

数据库任务时间戳核对热点运行峰值及普通租户进展，不能用 WebSocket 通知先后代替该检查。共 192 个任务、100 次跨入口重连，意外断连 / 协议错误为 0；全程心跳 P95 25.67ms（138674 次观测的 100000 个均匀样本），重连 P95 49.69ms。指标采样无错误，连接池 timeout 计数均为 0，但 Worker 待连接采样峰值达到 8，说明存在短暂排队，不能把零 timeout 解释为没有竞争。空闲窗口 Com_select 约 1660.23/s，包含各角色后台与观测 SQL。

任务结束时输出提示、连接名额及非零连接租约均为零；控制器清理确认六个应用进程 / 客户端 / Redis 退出、独立测试库删除、临时客户端凭据移除。额外启动的测试 MySQL 已关闭。原始证据目录 `native-capacity-_0r0rmws`，聚合见 capacity-results.json 的 `current_hot_cold_fault_recovery_20261022`。本轮没有源码改动。

这是一轮有限批次的单机短时验证，未使用 TLS、生产代理、真实模型 / 语音 / IdP 或跨主机网络，不证明持续到达下的严格公平性、长期稳定性或生产 SLA。当前内置密码和 OIDC 并非万连接登录来源；连接认证使用测试 JWT，不把它宣称为真实 IdP / 密码登录压力。下面各历史记录仍属于各自构建。

## 连接维护实现

Runtime 共用定时器，并以有界虚拟线程任务批量读取连接状态。默认后台每批 128 个连接、最多 4 个数据库批次并发；当前另设最多 1 个不取续租锁的只读心跳批次；批次完成后立即补充下一批，轮转选取已到检查时间的连接。定时器负责唤醒，不将处理速度硬限制为“每个 tick 仅处理四批”。每连接仍保持串行、有界输入与输出队列。

每批只查询一次会话元数据，再读取一次数据库检查时间。检查包含连接 epoch、租约、身份期限和输出高水位。所有受支持的撤权入口在同一事务中推进相关连接 epoch：组织 / 成员 / 角色、用户权限、账号停用 / 改密 / 解绑、退出、用户 / 租户阻断、Session 撤销及身份刷新。测试逐项核对这些入口；不能通过手动修改数据库策略表替代这些 API。

此检查只服务已完整鉴权的连接和定时重放，不用于命令准入。命令、资源读取、输出 / 播放 ACK 等仍使用当前完整授权及事务内 fencing。持久任务继续使用原权限快照、执行 lease 和 execution epoch。

已追平高水位的连接不访问 Redis 或事件表；有新输出时，用批次的高水位确定所需事件数，缓存缺项或故障仍回源数据库。空闲输出检查退避至约 1 秒；Redis 通知未启用或不可用时，活动任务保持快速检查。当前代码新增 Redis 通知驱动唤醒：订阅可用时活动连接也使用约 1 秒的定期对账，通知通过合并调度提前唤醒；上述冻结构建结果不作为新调度路径的容量结论。批次结果超过最大年龄时不会发送输出，慢存储返回后也重新检查年龄。权限收回及旧连接关闭是异步检测，检测延迟受轮询、数据库等待和连接队列影响；不承诺网络上已交付数据可以收回。

纯心跳只在近期检查有效、没有待发送正文且通道可写时直接回复 pong，不刷新输出轮询退避。它不携带资源内容；不满足条件时仍执行完整检查。过期身份不能通过心跳延长登录。

续租与新连接准入共用租户锁。批量续租按“租户 → Session”的顺序锁定，在取得锁后用数据库时间判断租约，条件更新对应 epoch；不以批次开始前的旧时间复活过期租约。未完成握手、ACK 窗口耗尽和慢消费者仍有最小检查间隔，避免空转。

| 参数 | 默认值 | 范围与用途 |
|---|---:|---|
| `AGENT_RUNTIME_MAINTENANCE_BATCH_SIZE` | 128 | 1–512，限制单次元数据读取及续租批次 |
| `AGENT_RUNTIME_MAINTENANCE_CONCURRENCY` | 4 | 1–16，限制同时进行的维护批次 |
| `AGENT_RUNTIME_MAINTENANCE_INTERVAL_MS` | 100 | 25–1000，唤醒与每连接最小检查间隔 |
| `AGENT_RUNTIME_MAINTENANCE_MAX_CHECKPOINT_AGE_MS` | 1000 | 不小于 interval，最多 5000；限制检查结果复用年龄 |
| `AGENT_TRANSPORT_MAX_CONNECTIONS` | 256 | 每个 Gateway / Runtime 实例的连接上限，万连接验证需显式提高 |

维护并发必须计入数据库连接池预算；全部应用副本连接池上限之和，还要为管理、迁移、观测和故障处理留出数据库连接。本文使用单实例池上限 24，不是每个生产副本的推荐值。元数据必须读取权威数据库，不能直接切换到有复制延迟的只读副本。

配置绑定已补显式构造绑定，避免带无参构造的不可变配置类忽略覆盖值。`OperationalSettingsBindingTest` 验证非默认批次 / 并发 / 间隔 / 最大检查年龄确实绑定，非法值会阻止启动。本页负载构建使用表中的默认维护值，其历史测量不依赖后续绑定修复。

## 负载脚本

先构建 JAR，启动隔离的 fake 模型部署及独立 MySQL 数据库 / Redis 前缀。开启认证、受管组织和管理后台，使用临时测试身份源的 HS256 密钥。客户端与服务端配置的 issuer / audience / secret 必须一致。脚本创建 `load-` 前缀租户、角色和成员，不使用匿名模式绕开权限链路，也不自动删除数据库。

本机验证可使用如下设置；数据库密码、JWT 密钥及管理密钥通过私有环境文件或密钥服务注入，不写入仓库：

```sh
export SERVER_ADDRESS=127.0.0.1 SERVER_PORT=18090
export MANAGEMENT_SERVER_ADDRESS=127.0.0.1 MANAGEMENT_SERVER_PORT=18091
export AGENT_AUTH_ENABLED=true AGENT_ORGANIZATION_REQUIRE_MANAGED=true
export AGENT_AUTH_ISSUER=capacity-fixture AGENT_AUTH_AUDIENCE=capacity-test
export AGENT_ADMIN_CONSOLE_ENABLED=true AGENT_ADMIN_COOKIE_SECURE=false
export AGENT_ADMIN_PUBLIC_ORIGIN=http://127.0.0.1:18090
export AGENT_MODELS_MODE=fake AGENT_MODELS_TTS_ENABLED=false
export AGENT_TRANSPORT_MAX_CONNECTIONS=11000 AGENT_DB_POOL_MAX_SIZE=24
ulimit -n 32768
java -Xms512m -Xmx3g -jar target/stream-agent-0.1.0-SNAPSHOT.jar
```

上述关闭 Secure Cookie 仅适用于 loopback HTTP 测试；生产 HTTPS 配置不沿用它。另一个终端设置负载参数，密钥值复用隔离部署的临时凭据：

```sh
export AGENT_LOAD_ORIGIN=http://127.0.0.1:18090
export AGENT_LOAD_METRICS_URL=http://127.0.0.1:18091/actuator/prometheus
export AGENT_LOAD_ADMIN_KEY="$AGENT_ADMIN_KEY"
export AGENT_LOAD_JWT_SECRET="$AGENT_AUTH_JWT_SECRET"
export AGENT_LOAD_ISSUER="$AGENT_AUTH_ISSUER"
export AGENT_LOAD_AUDIENCE="$AGENT_AUTH_AUDIENCE"
export AGENT_LOAD_CONNECTIONS=10000 AGENT_LOAD_TENANTS=200
export AGENT_LOAD_IDLE_MS=60000 AGENT_LOAD_ACTIVE_RUNS=64
export AGENT_LOAD_RECONNECT=100 AGENT_LOAD_REPORT=/tmp/capacity-report.json
ulimit -n 32768
node scripts/load-connections.mjs
```

需要 Node 22+。默认 HTTP / WS 启动并行度 16，可用 `AGENT_LOAD_PARALLEL` 调整，最高 48。脚本只接受 fake 模型和认证部署；远程入口需显式设置 `AGENT_LOAD_ALLOW_REMOTE=true`。每租户默认约 50 个连接，租户连接配额需覆盖它们。心跳默认每连接 10 秒一次，由 250ms 的客户端循环分散发送，因此仍会产生小批次突发。

阶段依次为组织预置、连接建立、在线保持、文字任务、原凭据重连、关闭。`AGENT_LOAD_ACTIVE_RUNS=64` 表示共执行 64 个任务，默认客户端并行度为 16，不表示同时运行 64 个模型请求。断连、序号缺口、NACK、失败任务或心跳超时都会使结果失败。报告只保存计数、延迟和白名单指标，不保存 JWT、Cookie 或恢复凭据；敏感凭据只在负载进程内存中使用。脚本不测试语音、浏览器本地持久化或真实 IdP 交换吞吐。

## 本机短时实测

2026-10-21 连接维护轮次的被测构建建立 10,000 条认证连接，分属 200 个受管租户，在线保持 60 秒，完成 64 个文字任务及 100 次重连。意外断连和协议错误均为 0；爬升耗时 23.017 秒，心跳 P95 为 19.11ms，任务完成 P95 为 1906.71ms，重连 P95 为 27.76ms。被测构建 SHA-256 固定保存在结果文件中；后续 V18 工具并发改动另有专项回归，不将本次 fake 模型连接试验作为工具吞吐证明。

| 空闲阶段采样指标 | 早期中间实现 | 最终实现 |
|---|---:|---:|
| MySQL SELECT / 秒 | 19,510.80 | 1,964.44 |
| 连接池等待采样峰值 | 219 | 0 |
| 连接池超时总数 | 0 | 0 |
| JVM 堆采样峰值 | 976.62 MiB | 987.70 MiB |

SELECT 速率较该早期中间实现下降约 89.9%。该对照不是工程改造前的基线，也不是受控 A/B；最终实现包含心跳快捷回复、批次完成后立即补充任务和每批一次数据库时间读取。构建 SHA-256、采样窗口、原始计数及延迟分布见 [capacity-results.json](load-results/capacity-results.json)。

## 采样口径与限制

本轮环境为 Apple M4、10 个逻辑 CPU、16 GiB 内存；Corretto 21，单个 all 角色 JVM，最大堆 3 GiB、Hikari 池 24，原生 MySQL 8.4.11 / Redis 7.4.2，同机 loopback HTTP / WebSocket / gRPC。采用独立数据库及 Redis 前缀，未启用付费模型、TLS、生产代理或多节点部署。

每两秒采集进程 RSS、Prometheus 的堆 / CPU / 线程 / 连接池指标及 MySQL `SHOW GLOBAL STATUS`。SQL 速率使用在线保持阶段去掉开始 5 秒和结束 2 秒后的 `Com_select` 差值除以采样时长，包含维护、心跳、缓存投影及应用后台查询，不是仅计算新批量查询。池等待为瞬时采样峰值，不能将没有超时解释为没有排队；CPU 指标按 JVM 可用处理器数归一化。

顺序试验期间数据库历史逐轮增长，JIT、缓存及系统状态也会变化，因此这些是工程观测，不是严格 A/B 或可直接外推的生产容量承诺。元数据 128 主键查询的真实 MySQL EXPLAIN 使用 PRIMARY range、估计 128 行；续租和鉴权竞争另由真实 MySQL 并发测试验证。

首轮组织预置实际发现跨租户新增成员的 InnoDB 间隙锁死锁。成员角色更新已改为差量更新，仅删除已存在的完整主键、保留未变分配；32 个租户同时新增和替换角色的 H2 / MySQL 回归通过，不通过客户端重试掩盖该问题。

仍需目标环境的多副本、TLS 外部入口、长时间稳定性、重连风暴、慢客户端、数据库 / Redis 故障及恢复压力、真实模型和语音并发验收。当前连接验证不等于这些项目已经完成。现行 Kubernetes 入口已改用 [Gateway API 与 Envoy Gateway](distributed-deployment.md)，上述历史容量结果没有覆盖该控制器、数据面或其长连接配置，不能据此宣称迁移后的容量已经验收。

## 输出回源保护与容量预算

后续实现增加每进程 Redis 输出并发 / 熔断与数据库输出读取准入，默认每进程 8 个在途读取、500 次读取 / 秒、64 突发。完整缓存命中与已追平连接不计入额度，额度不足由连接延后重试。它不覆盖连接检查等所有 SQL，也不提供租户公平保证；所有 Runtime 副本的额度、连接池、Worker 写入和缓存重建必须一起预算。已有万连接结果固定在原被测构建，不作为新保护参数、缓存故障或长期容量的结果。详细配置见[输出回源保护](output-replay.md#9-redis-故障与输出回源准入)。

## V23 活跃投影索引边界

V23 增加事件事务内的目标 / Session 合并提示，活跃轮不扫描全部历史；默认每十个合格轮保留一次历史修复。每个事件多执行一条面向登记目标的合并写语句，最多 8 个目标，需将其写入代价纳入预算。活跃队列只改变缓存投影调度，Runtime 仍按原检查点读取输出，没有接入跨节点实时推送。局部索引计划不能替代多实例吞吐、数据库竞争和长期故障压力。

2026-10-21 在独立 MySQL 8.4.11 测试库中使用 V23 活跃队列表结构及仅含 Session 主键的父表，生成 100,000 个合成主键和 100,000 行合成提示（90,000 行到期）。实际领取 SQL 的 `EXPLAIN FORMAT=JSON` 选择 `output_active_due`，访问类型为 range，并返回预期首条到期记录。结果为本机 `active-output-plan-96b152bh/result.json`，临时库已删除。这是局部索引与边界检查，不是完整应用数据、并发吞吐、扫描行数上限或生产容量验收。

## 多入口与分阶段故障负载

`load-connections.mjs` 兼容原 `AGENT_LOAD_ORIGIN`。多入口使用 `AGENT_LOAD_ORIGINS` JSON 数组（1–8 个），不要同时设置两者；每个入口都必须报告认证开启及 fake 模型。分配按租户和连接批次轮转，避免租户数恰好是入口数倍数时把同一租户固定到单入口。报告包含初始入口连接数及跨入口租户数，重连会切换到下一个入口。

`AGENT_LOAD_ACTIVITY_PHASES` 为 1–8 个唯一的小写阶段名，默认单阶段 activity。每阶段执行 `AGENT_LOAD_ACTIVE_RUNS` 个任务，客户端并发仍为 `AGENT_LOAD_PARALLEL`（默认 16）；总任务数为阶段数乘每阶段数量。`AGENT_LOAD_ACTIVITY_HOLD_MS` 默认 0，可要求阶段至少保持指定时间，便于覆盖多个业务心跳周期。报告区分任务执行耗时和包含保持期的阶段时长。

可选 `AGENT_LOAD_CONTROL_DIR` 必须是当前用户拥有的空私有目录。脚本在每阶段写 `ready-N.json`（run / phase / index），外部控制器完成故障操作后，以私有临时文件加原子 rename 发布同内容的 `release-N.json`。不接受符号链接、过大文件、错误所有者 / 权限或不匹配的阶段；`AGENT_LOAD_CONTROL_TIMEOUT_MS` 默认 60 秒。负载脚本本身不执行外部命令，也不把一个阶段名当作实际故障证据。等待期间连接仍发送心跳，异常连接会使运行失败。

`AGENT_LOAD_METRICS_URLS` 可提供最多 16 个指标 URL 的 JSON 数组，与单端点 `AGENT_LOAD_METRICS_URL` 二选一。逐实例记录指标，保持旧的首端点字段，并增加全实例快照及各阶段前后快照。拒绝带用户凭据的 URL；远程负载 / 指标仍需显式允许。

心跳超过十万次时采用全程均匀蓄水池采样，最多保存 100,000 个延迟；每阶段独立最多保存 10,000 个，报告 samples 与 observations。分位数为该有界样本的估计，不再只保留最初十万次而漏掉后续故障阶段。报告仍不保存 JWT、Cookie、Session 恢复凭据或提示词。

## 可复用原生六进程 fixture

[`scripts/load-native-distributed.py`](../scripts/load-native-distributed.py) 在 POSIX 主机启动两个 Gateway、两个 Runtime、两个 Worker，全部 loopback，强制 fake 模型、认证、受管组织和独立临时身份源；仅创建并清理自己生成的 `agent_test_capacity_*` 数据库。它自建独立 Redis，在显式阶段暂停点停机 / 重启，核对退出、端口与 PING 后才放行任务；不会停止已有 Redis 服务。

准备 Python 3.9+、Node 22+、Java 21、MySQL 客户端、相邻的 redis-server / redis-cli，以及隔离的 loopback MySQL 测试实例。将[配置模板](../deploy/capacity/native.example.json)复制到私有文件，填入本机工具路径、候选 JAR 和测试库凭据，设置权限 600；不要把含凭据的副本加入仓库。MySQL 用户须能创建 / 删除这些独立测试库。凭据通过私有临时客户端文件和子进程环境传递，不放命令行；临时凭据文件在结束时删除。

```sh
python3 scripts/load-native-distributed.py --config /private/native-load.json \
  --connections 10000 --idle-ms 180000 --active-runs 64 --phase-hold-ms 30000 \
  --report-parent /private/capacity-results
```

工具将 JAR 与负载脚本复制成只读快照，记录两者 SHA-256，防止打包替换运行中的构建。配置上限为 20,000 条连接；该固定本机配置不是生产推荐规格。Runtime 各使用 1536MiB 最大堆、池 14、维护并发 2，其他进程各 512MiB、池 8，连接池总上限 60。活动任务默认每阶段 32，命令示例为 64，客户端最多 16 个同时请求。

输出目录记录负载结果、故障控制证据、逐实例采样和应用日志。MySQL SQL 速率来自该测试实例的全局计数，因此不要与其他负载共用或并行比较；RSS 求和也不代表去重后的物理内存占用。所有自己启动的进程、独立 Redis 和测试库均在退出流程清理。代码不提供生产故障注入、跨主机部署、真实 IdP / 模型质量或长期容量验收。

### 热点与普通租户混合负载

增加 `--activity-distribution hot-cold` 可让一个热点租户的 16 条会话提交任务，运行配额设为 2；剩余活动任务分别来自不同的普通租户。两组客户端各使用 16 并发池，合计最多 32，避免客户端热点排队阻塞普通租户。默认 uniform 场景仍使用原来的 16 并发。

例如使用 `--connections 10000 --idle-ms 30000 --active-runs 64 --activity-distribution hot-cold --phase-hold-ms 30000`。独立 Node 脚本对应 `AGENT_LOAD_ACTIVITY_DISTRIBUTION=hot-cold`。规模必须满足热点至少 16 条连接、每个普通任务来自不同租户。报告包含两组任务延迟及客户端并发。

原生控制器在删除临时数据库前检查任务 created_at / started_at / finished_at：按每条会话中的任务顺序区分三个阶段，验证热点运行区间重叠峰值不超过 2，且每阶段至少一个普通任务完成时，热点仍有已创建、尚未开始的任务。这避免把 WebSocket 通知延迟误判为排队。该检查覆盖有限批次的进展与并发隔离，尚不证明持续到达下的严格公平性或等待时限。

2026-10-21 实测：固定 d8446e 构建先后通过千连接和万连接场景。万连接 / 200 租户每阶段 16 个热点任务与 48 个普通租户任务，共 192 个任务；三阶段热点运行峰值均为 2，48 个普通任务均在热点仍有已接收、未开始任务时完成。普通任务 P95 健康 / Redis 停机 / 恢复分别为 2217.04 / 1892.30 / 1904.50ms；热点组分别为 14337.61 / 14074.08 / 13981.19ms。心跳 P95 24.99ms，重连 P95 54.29ms，意外断连 / 协议错误为 0。连接名额、非零数据库租约和输出提示最终归零，清理通过。聚合位于 hot_cold_tenant_fault_recovery_20261021；详见验收记录。本轮在线保持 30 秒、三个阶段各至少 30 秒，仍属于单机 fake 短时验证。

原生控制器默认负载期限 900 秒，可用 `--timeout-seconds` 设置为 60–7200 秒，期限必须覆盖在线保持及三个阶段保持期。正常退出、异常和可处理终止信号均执行清理；`resources.json` 记录自己创建的资源，`cleanup.json` 单独记录进程退出、数据库删除与临时凭据移除结果。成功应同时核对进程退出码、负载结果及清理结果。无法处理的强制终止仍需按资源记录人工核对。CI 已声明百连接原生 fixture 检查，不代表远端 CI 已在本轮执行。

## 六进程万连接故障实测（2026-10-21 当前构建）

当前构建 SHA-256 为 `18eb7bfbe8631e41e4ee7bffb25784273217f9bd15b944364f882cab8d03cba5`。本机六进程配置建立 10,000 条认证连接，200 个受管租户各 50 条，每个租户均分布到两个入口，两个 Runtime 各持有 5,000 条连接。在线保持 180 秒后，在相同连接上依次执行健康、Redis 停机、Redis 进程重启后三个阶段，每阶段至少 30 秒、64 个任务，共 192 个；任务客户端并发 16，涉及 64 个活跃租户，不是万路同时推理。最后完成 100 次跨入口重连。

| 阶段 | 完成任务 | 任务完成 P95（ms） | 心跳样本 P95（ms） |
|---|---:|---:|---:|
| 健康 | 64 | 2023.51 | 18.73 |
| Redis 停机 | 64 | 1892.52 | 17.85 |
| Redis 进程重启后 | 64 | 1899.70 | 15.58 |

意外断连与协议错误均为 0；连接爬升 31.878 秒，建立 P95 68.47ms，跨入口重连 P95 47.84ms。全程心跳采样 P95 19.11ms，100,000 个均匀样本来自 284,939 次观测；每阶段独立保留 10,000 个样本。指标采样无错误，连接池超时计数为 0，采样排队峰值为 2，不能据此断言没有短暂排队。

在线保持窗口去掉开始 5 秒与结束 2 秒后，MySQL `Com_select` 约 1748.54 次 / 秒，包含六个进程的维护、投影与观测。Runtime 堆采样峰值约 340 / 343MiB，Gateway 约 251 / 252MiB，Worker 约 176 / 182MiB；它们不是堆上限或物理总内存。客户端 RSS 采样峰值约 656MiB，详细逐实例 RSS 与池数据见结果 JSON。

修复前，同拓扑顺序试验也完成了全部任务，但 Redis 进程重启后的 30 秒阶段没有投影写入，结束时仍有 64 条提示，随后约 5.8 秒才清空。新增有界看门狗重连及激活后探测后，约 1.738 秒的采样点首次观察到投影计数增长，恢复阶段有 5,568 次写入尝试，阶段结束时队列已为空；后置 9ms 是空队列检查耗时，不是 Redis 恢复时间。

两次试验顺序进行，JIT、缓存和系统状态可能不同，指标白名单也有扩展，因此不把表中延迟差异解释为吞吐收益或故障反而更快。当前数据只证明本机这一负载下的连续交付、熔断回源及恢复行为。没有 TLS、生产网关、跨主机网络、真实模型 / 语音 / IdP、热点租户争抢、撤权压力或长期 soak 验收。详细样本、构建 / 脚本摘要与限制保存在 `capacity-results.json` 的 `distributed_fault_recovery_20261021` 中，保留了原单进程历史记录。

最终原生 fixture 证据为本机 `native-capacity-jdep67ow`；新构建百连接三阶段冒烟为 `native-capacity-o8mfi_1p`，SIGTERM 清理验证为 `native-capacity-onoto8d_`。三个目录的清理记录均确认自己启动的进程退出、测试库删除与临时凭据移除。旧万连接试验保留在 `current-capacity-lplg5stg`，不将它冒充修复后的结果。

## V24 当前构建万连接复测

2026-10-21 冻结构建 `27fbb54b1a10d2f09147a2836cc47b9ae2c3a050ef2034fd08d21080f9a5ba5a` 使用同一原生六进程 fixture 复测。10,000 条认证连接、200 个受管租户全部跨两个入口，180 秒在线保持；正常、Redis 进程停机、重启恢复三个阶段各保持至少 30 秒、各执行 64 个任务，共 192 个，客户端并发 16。完成 100 次跨入口重连，意外断连 / 协议错误均为 0。负载、应用和采样单独运行，没有并行构建或浏览器测试。

爬升 39.717 秒，心跳 P95 21.95ms（100,000 样本 / 289,262 次观测），fake 任务完成 P95 1970.31ms，重连 P95 96.51ms。空闲窗口六进程合计 MySQL SELECT 约 1653.74/s；池超时为 0，采样错误为 0。每个阶段只有 64 个租户执行任务，不是严格租户公平或万路推理压测。

池等待采样峰值 29 出现在正常活动阶段，空闲阶段峰值 10、Redis 停机阶段 3、恢复阶段 0；Runtime 单实例峰值 29，Worker 单实例峰值 6。没有超时不等于没有排队，这一信号需继续定位。Runtime 堆采样峰值约 351MiB / 实例，Gateway 约 255MiB，Worker 约 183MiB；同机顺序观测不作为相对旧构建的性能收益结论。

Redis 停机阶段缓存成功数为 0，数据库输出回源准入 1042 次；恢复阶段缓存成功 9960 次、投影尝试 5568 次，结束时活跃提示队列为空。后置 11ms 只是空队列检查，不是缓存恢复延迟。未从两秒采样给出严格恢复 SLA。

证据目录 `native-capacity-f33ld3uu`，聚合数据保存在 [capacity-results.json](load-results/capacity-results.json) 的 `v24_distributed_fault_recovery_20261021`。fixture 清理确认进程退出、临时数据库删除与临时客户端凭据移除；本轮启动的外部 MySQL 也正常关闭。没有生产 TLS / 代理 / 跨主机、真实模型 / 音频 / IdP、热点争抢、撤权压力或长期稳定性结论。

## 连接池等待的诊断采样

V24 万连接记录的 151 次采样中有 6 次观测到等待。此前原生采样仅保留池等待与超时，缺少同时刻活动 / 空闲连接，不能据此归因到具体 SQL、锁或线程。原生 fixture 现保留全部 Hikari 指标、Runtime 维护活动数、HTTP 数据库准入活动 / 上限 / 拒绝、数据库不可用响应数、输出回源在途数，以及进程 CPU / 线程数；Node 阶段快照同步扩展 Hikari 和数据库指标。均使用固定指标前缀，不采集 SQL 正文、JWT 或用户标识。

采样仍为每两秒逐实例 HTTP 抓取，不是原子跨进程快照；HTTP 准入指标不覆盖 Runtime / Worker 所有 SQL。零值或缺少观测不能替代 SQL / 锁与线程证据。Runtime 维护指标仅在 Runtime 存在，其他角色不要求该项。

fixture 同时保存只读 Python 采样器快照并在 result.json 记录 runnerSha256，补充原 JAR / Node harness 两个哈希。小负载验收：200 连接、三阶段 96 任务、9 次采样，所有角色的适用指标存在、采样错误 0，进程 / 测试库 / 临时凭据清理通过。证据目录 `native-capacity-oqc2u_kb`。这次只验证诊断采样，不替代万连接重新定位。

## 连接关闭突发的诊断与归还隔离

扩展采样后的万连接复现 `native-capacity-6c7jxyku` 完成 192 任务 / 100 重连、180 秒在线保持及 Redis 三阶段，断连 / 协议错误 0。151 次采样中有 3 个实例等待观测，最大 147 发生在 `close` 阶段开始之后；同次采样 Runtime 活动连接 13/14、HTTP 准入和输出回源在途均为 0、维护活动 1。连接获取耗时窗口最大值 362ms、超时 0。Hikari 各字段不是原子快照，不能根据活动 13 与等待 147 推断池实现错误。完整聚合保存在 capacity-results.json 的 v24_pool_diagnostics_20261021。

该运行 JAR 仍为 `27fbb54b1a10d2f09147a2836cc47b9ae2c3a050ef2034fd08d21080f9a5ba5a`。代码核对显示旧连接关闭会在每连接串行执行器中独立执行 detach，关闭突发可能令大量 JDBC 任务同时争用池。本轮据此增加 ConnectionReleases：每 Runtime 两个虚拟线程工作者、最多 min(maxConnections,8192) 个排队 Binding。归还提交仍排在该连接在途 attach / 命令之后，detach 的 epoch 条件保留；不在 Netty 回调或队列饱和的调用线程上执行 JDBC。

队列满、执行器关闭或数据库失败时使用既有租约到期兜底，可能延迟释放租户连接占用；不得承诺物理断线即刻归还额度。指标 agent_runtime_release_active / pending 表示本实例归还任务，agent_operations_total 中 operation=runtime.connection_release 的 success / error / deferred 记录处理结果。Runtime 关闭时停止接收归还任务，已排队任务正常退出进程前可继续执行；迟到回调依靠租约到期。

候选新 JAR `d66ef1b9d3b5607075b599095a0850810a2f31233ae33dd381eaba88f3146249` 已通过千连接、96 任务 / 100 重连的三阶段功能冒烟，证据 native-capacity-dkviolv5；两秒采样未捕捉到短归还活动，不作为峰值改善证据。需要新构建万连接关闭与完整回归，再评估效果。

## 关闭句柄导致的负载进程驻留与退出验证

归还隔离候选的第一次万连接轮次 native-capacity-dbtc7cp6 完成 192 任务 / 100 重连，客户端已持久化结果、断连 / 协议错误 0；但 Node 因一个已请求关闭的 WebSocket TCP 句柄驻留，fixture 无法进入最终成功分支。检查时数据库输出提示与非零连接租约均已为 0。终止该自有负载进程后 fixture 按失败退出并完整清理，**该轮不记为通过**，也不据其采样峰值 14 与旧轮 147 宣称性能改善。

独立 CLI 在协议检查、有限时 disconnect、报告落盘和 stdout 回调完成后显式退出，避免 Undici 的迟到关闭握手让测试无限驻留。fixture 在停应用前新增检查：健康数据库中 connection_lease_until 非零的行必须全部归零；保存 connectionLeasesAtLoadEnd、connectionReleaseDrainMs 及最终归还指标。此检查不以 TTL 已过期代替真正归还。归还 drain 时间从负载退出后计时，不是从首次关闭开始的端到端时长。

退出修复后千连接 native-capacity-w6nb7k5h 通过，96 任务 / 100 重连，两个 Runtime 合计 1100 次成功归还、非零租约 0、最终活动与队列 0。另在百连接 native-capacity-y2p4xvlr 故意通过 NODE_OPTIONS 预加载保活 interval，仍在结果写完后正常退出，cleanup 三项通过。新万连接完整通过仍待复测。

## 归还隔离与退出修复后的完整万连接验证

修复后的 fixture 使用固定候选 JAR `d66ef1b9d3b5607075b599095a0850810a2f31233ae33dd381eaba88f3146249` 完成 native-capacity-br3wtnok：10000 认证连接、200 租户全部跨入口，180 秒保持、三个各至少 30 秒阶段、192 任务及 100 重连，意外断连 / 协议错误均为 0，负载正常退出。两个 Runtime 最终归还 SQL success 各 5050，总 10100；无 error / deferred 系列，非零连接租约 0，归还 active / pending 均 0。旧收尾失败轮次仍单独保留，不改记通过。

心跳 P95 19.87ms、fake 任务 2081.16ms、重连 82.61ms，空闲 SELECT 1650.47/s。池等待采样峰值 15、超时 0；这不是无排队保证，也不与旧轮峰值作受控因果对比。后置租约检查 13ms 是检查已归零租约，不是首次断连到归还的时延。进程 / 临时数据库 / 凭据清理均通过，数据追加在 capacity-results.json 的 bounded_release_fault_recovery_20261021。

当前归还候选已有完整万连接功能证据，全量后端 / 浏览器仍需执行；真实 TLS、代理、多机与持续热点压力尚未验收。

归还隔离固定 JAR 的后续完整回归已完成：后端 490 项、零失败（4 Docker 专项跳过），Chromium 109 项全部通过。311 个应用 / 资源与 145 个依赖库和万连接被测 JAR 一致，详见[对应验收记录](validation.md)。这补齐同构建功能回归，不扩展前述容量 / 生产边界。

## 在途连接名额生命周期的万连接验收

固定新 JAR `30cd65f00e143131d667a6aa62c66ee97bee308287452ea774d33d5a15ca734a` 完成 native-capacity-ita1ji_j：10000 条认证连接、200 租户跨两个入口，180 秒保持，三个至少 30 秒阶段各 64 个 fake 任务，共 192 个，100 次重连。断连 / 协议错误 / 采样错误均 0，进程正常退出。心跳 P95 21.19ms、任务 2077.80ms、重连 51.75ms；空闲 SELECT 1692.70/s，池等待采样峰值 2、超时 0，不作为受控性能收益结论。

fixture 在停应用前要求 Runtime 的 `agent_runtime_connection_slots_inuse` 存在并归零，然后等待数据库非零连接租约清空。负载退出后两个 Runtime 名额已是 0，名额检查 9ms；租约初次仍有 5512 条非零，继续等待 405ms 后清空。最终两个实例归还 SQL success 分别 5049 / 5051，合计 10100，归还活动 / 队列均 0，没有 error / deferred 系列。上述时间从对应收尾检查开始计，不是端到端断连延迟。

公开聚合追加在 capacity-results.json 的 slot_lifecycle_fault_recovery_20261021，保留所有历史构建及失败轮次。新 fixture 依赖当前 Runtime 的名额 gauge，不应使用不含该指标的旧 JAR。该固定 JAR 已有 497 后端 / 109 浏览器全量证据；目标生产 TLS、跨主机与长期热点 / 撤权压力仍未验收。

## Runtime / Gateway 异常清理版本的万连接复测

固定 JAR `d8446e3242699ac19e9d1c6dbcef2042c186c769c26c9259fbebe39d7a142cfb` 完成 native-capacity-pq0jrgem：六进程、10000 条认证连接、200 租户、180 秒保持，健康 / Redis 停机 / 恢复三个阶段各 64 个 fake 任务，共 192 个，另有 100 次跨入口重连。意外断连、协议错误、采样错误均为 0，负载正常退出。

心跳 P95 18.57ms、fake 任务 P95 1998.77ms、重连 P95 60.64ms，空闲 SELECT 1636.31/s。收尾两个 Runtime 名额均为 0；初次检查有 2549 条非零租约，继续等待 143ms 后清空。最终归还成功 5049 / 5051 次，共 10100 次，归还活动 / 队列均为 0，无 error / deferred 系列；输出待投影提示为 0。名额检查 10ms、输出检查 17ms 均为后置检查耗时，不是端到端关闭延迟。

聚合记录追加至 capacity-results.json 的 transport_cleanup_fault_recovery_20261021；历史记录保持原构建归属。同一固定 JAR 已通过 499 项后端回归（4 项 Docker 专项跳过）及 109 项 Chromium 用例。当前证据仅覆盖本机、loopback、fake 模型和短时故障，尚未覆盖生产 TLS / 代理、多机、真实身份源 / 模型及长期热点公平性。

## 有界重复活动批次

原生工具新增 `--activity-rounds`，独立 Node 入口对应 `AGENT_LOAD_ACTIVITY_ROUNDS`，默认 1、范围 1–100。每个健康 / Redis 停机 / 恢复阶段顺序执行指定批数，每批完成后立即提交下一批；每批仍使用不同 Session 的有界客户端并发。总任务数为 active-runs × activity-rounds × 阶段数，不提高瞬时模型并发上限。`phase-hold-ms` 仍是整个阶段的最小保持时间，不能当成每批等待时间；扩大轮数时须设置足够的 `--timeout-seconds`，超时仍清理自有资源。

报告保留阶段总数与延迟，并以 activityBatches 保存逐批分组结果。单批的 cohorts 字段保持原语义，多批时该字段为 null，应读取 activityBatches；不把最后一批的分组延迟当作整阶段聚合。热点场景的数据库公平性报告新增 round，逐阶段、逐批检查任务数、完成状态、运行峰值和普通任务在已接受热点任务排队时的进展。

本机默认 100 连接 / 单批 / 共 24 任务回归通过（native-capacity-lr37beua）。1000 连接 / 20 租户 / 每阶段两批 / 每批 32 任务，共 192 任务回归通过（native-capacity-9mnuel8k）；六批热点峰值均 2，16 个普通任务均在热点仍排队时完成，意外断连 / 协议错误为 0。两次均实际停机及重启 Redis，并完成进程 / 测试库 / 凭据清理。它是重复有限批次验收，不是持续到达模型、无边界公平性或长期 soak；随后已完成本页顶部的万连接 / 30 批次约 18 分钟试验，小时 / 天级稳定性仍未验收。
