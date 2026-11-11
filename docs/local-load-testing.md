# 本地压测操作手册

本手册用于验证 WebSocket 在线连接、认证与租户配额、任务调度、输出 ACK 和重连。使用仓库现有的 [`load-connections.mjs`](../scripts/load-connections.mjs)，不需要安装额外 Node 依赖。历史实测及六进程细节见 [容量验证记录](capacity.md)。

此前原生服务分档复测已完成 **8 万连接保持 180 秒**，但 **10 万仍未通过**。[Docker ws 客户端轮次](load-results/local-100k-docker-ws-clients-20261024.md)最高采样 96216；[onReady 轮次](load-results/local-100k-ready-callback-20261024.md)最高采样 80027；[扩展至 8 Gateway / 4 Runtime / 2 Worker](load-results/local-100k-expanded-roles-20261024.md)最高采样 83680。均未完成 10 万保持及该规模任务、重连验收；采样峰值不是稳定容量。最近两轮首先记录到 45 秒 WebSocket 接收超时，尚未定位心跳延迟的根因，不能归结为 Redis 性能或连接池耗尽。各轮数据和失败现场保留。

历史 [M4 Pro 10 万连接尝试](load-results/local-100k-results-20261023.md)未通过。压测器遗漏服务端探针回复的缺陷修正后，标准负载完成 6 万 / 120 秒，最高采样 64703；此前最高 8 万未完成保持，不能当作容量上限。失败现场和数据均保留。之前 [M4 Pro 5 万连接复测](load-results/local-50k-pool-fix.md)完成 50000 条连接保持 180 秒、64 个 fake 任务及 100 次同入口重连；该历史报告仍是当时测试条件的记录。

默认自动源端口分配曾限制本机原生客户端规模；显式复用不同目标之间的源端口后，原生 10 万纯 TCP 校验通过，最终使用原生 Node ws 客户端进行应用压测。客户端库、网络路径与旧 Docker 轮次不同，结果须分开记录。压测器现会回应服务端 `heartbeat.ping`，并采用服务端下发的 pong 超时；主动心跳间隔仍由 `AGENT_LOAD_HEARTBEAT_MS` 显式控制。按页面默认协议对照时设为 15000，不能把修正后的总控制帧负载简单按主动心跳间隔换算。

异常轮次先取证再停止：保留服务日志、客户端关闭原因、指标、线程 / JFR、数据库事务与锁，以及停机前后数据库导出、Redis 快照和原始卷。使用持久证据目录，不依赖系统临时目录；记录资源清单和备份校验结果。保留现场时不要执行后文的删除容器、数据库或卷步骤。本轮私有配置和原始数据位于 `.omx/capacity-runs/`，不上传远程仓库。

Issue #1 的阶段计时、超时现场采集、一小时持续批次与并发阶梯代码使用见 [Worker JDBC 诊断](worker-jdbc-diagnostics.md)。新增工具尚未取得实际长测证据，不改变本页历史结论。

[TCP 路径诊断结论](load-results/local-tcp-path-diagnosis-20261024.md)：新增应用观测复现 TCP 重传/超时后，去掉 Java、gRPC、Redis、MySQL 的纯 TCP 对照在约 8.8 万连接也出现同类退化，而同服务上的 100 条 Mac 原生控制连接正常。已定位到本机 Linux 容器/VM ↔ macOS 的传输路径；具体底层组件仍未确认，不能据此认定硬件绝对上限。

[全 Linux 容器实测](load-results/local-linux-capacity-20261024.md)：VM已扩为24GiB，4 Gateway / 2 Runtime / 2 Worker完成 **10万连接保持600秒**；随后活动阶段Worker获取JDBC连接超时，300秒任务及100次重连未完成，整轮未通过。首错时VM仍有约6.5GiB可用、swap为0；后续收尾存在容器OOM，不能等同于VM整体耗尽。详见[本轮报告](load-results/local-100k-linux-24g-4gw-20261024.md)。

后续压测的指标、采集命令、首错保留及观测边界见[压测链路观测](load-observability.md)。

## 测什么

| 场景 | 能回答的问题 | 不能据此得出的结论 |
|---|---|---|
| 空闲连接 + 心跳 | 给定资源下能稳定维持多少在线连接 | 同等数量的并发推理 |
| 连接 + fake 文字任务 | 调度、数据库、Redis、输出链路与补发开销 | 真实模型吞吐和首 token 延迟 |
| 原凭据重连 | 连接恢复与事件序号连续性 | 任意时间断网、进程崩溃下的全部恢复行为 |
| 六进程故障 fixture | 跨入口恢复、Redis 可选模式下 SQL 回源 | Redis 必需模式下故障时仍应接收任务 |

这是有限批次、闭环负载：请求完成后才继续提交，不是恒定到达率 RPS 工具，也不覆盖浏览器渲染、语音、真实 IdP、生产 TLS / 代理。`ACTIVE_RUNS=64` 是每批任务总数；uniform 场景默认客户端并行度为 16，实际 Worker 同时运行数还受服务端配额限制。

## 1. 环境准备

需要 Java 21、Node.js 22+、Maven、Docker 和 Python 3（读取报告）。在仓库根目录执行：

```bash
java -version
node --version
mvn -version
docker info
mvn -B -ntp -Dstyle.color=never -DskipTests package
```

确保 Maven 使用 Java 21；如需切换，先将 `JAVA_HOME` 指向本机 JDK 21，再更新 `PATH`。构建跳过测试只用于准备产物，不代表测试通过。

使用独立的 18090（HTTP）、18091（指标）、19091（gRPC）、16380（Redis）端口；若被占用，应统一更换对应配置。日常服务内部 gRPC 使用 19090，不要对当前 8080 真实模型服务执行此负载。

创建专属 Redis，不复用日常 Redis 数据：

```bash
docker run -d --name stream-agent-load-redis \
  -p 127.0.0.1:16380:6379 redis:7.4 \
  redis-server --save '' --appendonly no
docker exec stream-agent-load-redis redis-cli ping
```

应返回 `PONG`。此实例不启用磁盘持久化，因此结果不包含 AOF 开销。若要模拟生产 Redis，请在独立实例启用相同持久化策略后重新测量。

## 2. 启动隔离服务（终端 A）

先从仓库根目录进入干净 shell，避免继承日常 `AGENT_*`、`SPRING_*` 或模型配置。后续命令均在这个 shell 内执行；不加载项目 `.env`。

```bash
env -i HOME="$HOME" PATH="$PATH" JAVA_HOME="${JAVA_HOME:-}" bash --noprofile --norc
```

再执行以下配置。固定密钥仅供本地 fixture 使用，不能用于生产：

```bash
export SERVER_ADDRESS=127.0.0.1 SERVER_PORT=18090
export MANAGEMENT_SERVER_ADDRESS=127.0.0.1 MANAGEMENT_SERVER_PORT=18091
export AGENT_MODELS_MODE=fake AGENT_MODELS_TTS_ENABLED=false
export AGENT_AUTH_ENABLED=true AGENT_ORGANIZATION_REQUIRE_MANAGED=true
export AGENT_AUTH_ISSUER=capacity-fixture AGENT_AUTH_AUDIENCE=capacity-test
export AGENT_AUTH_JWT_SECRET=local-load-only-secret-0123456789abcdef
export AGENT_ADMIN_CONSOLE_ENABLED=true AGENT_ADMIN_KEY=local-load-only-admin-0123456789abcdef
export AGENT_ADMIN_COOKIE_SECURE=false
export AGENT_ADMIN_PUBLIC_ORIGIN=http://127.0.0.1:18090
export AGENT_DB_URL='jdbc:h2:mem:capacity;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1'
export AGENT_DB_USER=sa AGENT_DB_PASSWORD=''
export AGENT_DB_POOL_MAX_SIZE=24
export AGENT_REDIS_ENABLED=true AGENT_REDIS_REQUIRED=true
export AGENT_REDIS_HOST=127.0.0.1 AGENT_REDIS_PORT=16380
export AGENT_REDIS_PREFIX=stream-agent-load
export AGENT_TRANSPORT_MAX_CONNECTIONS=11000
ulimit -S -n 65535
java -XX:-MaxFDLimit -Xms512m -Xmx3g -jar target/stream-agent-0.1.0-SNAPSHOT.jar \
  --agent.grpc.port=19091
```

这里使用内存 H2，退出后数据消失；适合快速验证，不能替代生产 MySQL 容量测试。认证脚本会创建测试租户且不会自行删除，重复运行会累积数据；需要可比结果时重启此隔离服务，并重建专属 Redis。

## 3. 执行负载（终端 B）

同样在仓库根目录进入干净 shell，然后配置客户端：

```bash
env -i HOME="$HOME" PATH="$PATH" bash --noprofile --norc
export AGENT_LOAD_ORIGIN=http://127.0.0.1:18090
export AGENT_LOAD_METRICS_URL=http://127.0.0.1:18091/actuator/prometheus
export AGENT_LOAD_ADMIN_KEY=local-load-only-admin-0123456789abcdef
export AGENT_LOAD_JWT_SECRET=local-load-only-secret-0123456789abcdef
export AGENT_LOAD_ISSUER=capacity-fixture AGENT_LOAD_AUDIENCE=capacity-test
ulimit -S -n 65535
curl --fail http://127.0.0.1:18090/api/config
curl --fail http://127.0.0.1:18091/actuator/health
```

确认配置返回 fake 模型、要求认证，健康检查正常，再开始测试。脚本本身也会拒绝非 fake 或未开启认证的部署。

### 空闲连接分档

先执行 100 条连接、保持 60 秒：

```bash
AGENT_LOAD_CONNECTIONS=100 \
AGENT_LOAD_IDLE_MS=60000 \
AGENT_LOAD_ACTIVE_RUNS=0 \
AGENT_LOAD_RECONNECT=0 \
AGENT_LOAD_REPORT=/tmp/stream-agent-idle-100.json \
node scripts/load-connections.mjs
```

每档通过后，手动将连接数和报告文件名依次改为 500、1000、5000、10000。默认每约 50 条连接分配一个租户，避免把单租户配额误当成全局容量。不要一开始就提高到十万；本示例服务上限是 11000，该值是准入限制，不是性能证明。

### 活动任务与重连

通过空闲档位后，在同档位叠加任务；下面例子共 320 个任务、100 次重连：

```bash
AGENT_LOAD_CONNECTIONS=1000 \
AGENT_LOAD_IDLE_MS=60000 \
AGENT_LOAD_ACTIVE_RUNS=64 \
AGENT_LOAD_ACTIVITY_ROUNDS=5 \
AGENT_LOAD_PARALLEL=16 \
AGENT_LOAD_RECONNECT=100 \
AGENT_LOAD_REPORT=/tmp/stream-agent-active-1000.json \
node scripts/load-connections.mjs
```

阶段依次为：租户预置 → 建连 → 在线保持 → 顺序执行任务批次 → 原凭据重连 → 关闭。总任务数为 `ACTIVE_RUNS × ACTIVITY_ROUNDS × 阶段数`；本命令只有一个活动阶段。重连发生在任务阶段之后，不能当作生成中断网测试。

需要更长观察时提高 `AGENT_LOAD_IDLE_MS`（最多一小时）；这只延长在线保持，不产生持续任务流。增加 `ACTIVITY_ROUNDS`（最多 100）会重复有限批次。默认单任务期限 30 秒；只有在目标 SLA 允许时才提高 `AGENT_LOAD_DEADLINE_MS`（最多 120000），不要用加长超时掩盖退化。

## 4. 验收与定位

运行结束检查退出码，并读取报告：

```bash
# 紧接 node 命令执行；非零表示失败。
echo $?
python3 -m json.tool /tmp/stream-agent-active-1000.json
```

| 项目 | 最小验收条件 |
|---|---|
| 脚本退出码 | 0 |
| `connections` | 等于目标连接数 |
| `unexpectedClose` / `protocolErrors` | 均为 0 |
| `completed` / `totalRuns` | 均为预期总任务数（活动示例为 320） |
| `reconnected` | 等于目标重连数（活动示例为 100） |
| `latencyMs` | 对比 connect / heartbeat / run / reconnect 的 P95、P99 |
| 数据库 | 连接池等待不持续堆积，连接超时计数无新增 |
| 资源 | CPU、RSS、堆内存无持续恶化；负载结束后连接与名额释放 |

延迟阈值应在测试前根据业务 SLA 写定，没有统一的“P95 小于多少就算百万并发”标准。对每档记录机器 CPU / 内存、OS、提交号、JAR SHA-256、JVM 参数、数据库 / Redis 配置及报告；同档至少重复三次。长期稳定性应另做小时级测试，不以 60 秒结果替代。

Prometheus 地址为 `http://127.0.0.1:18091/actuator/prometheus`。脚本保存部分白名单指标及阶段前后快照，不是完整时间序列；需要峰值和走势时用独立监控持续采样，特别关注 `hikaricp_*`、`jvm_memory_*`、`process_cpu_usage`、`agent_runtime_*` 和 `agent_output_notifications_*`。通知指标不在当前负载报告白名单内，需要额外采集。客户端也占 CPU、内存和文件描述符，同机压测结果包含客户端竞争。

本项目的 `scripts/dev.sh` 会在启动 Maven / Java 前将子进程 soft nofile 默认设为 **65535**，可用 `AGENT_NOFILE_LIMIT` 覆盖；无效值或不足的 hard limit 会明确报错，不会默默按低上限启动。原生多进程控制器也默认采用 65535。已有进程不会被追溯修改，需要重新启动；这里不修改全局 `launchctl` 或系统内核上限。

在本机 OpenJDK 21.0.2 上，仅提高 shell 上限仍会被 JVM 降回 10240；macOS 启动脚本通过 `JAVA_TOOL_OPTIONS=-XX:-MaxFDLimit`（保留已有参数）覆盖这一行为，原生压测控制器也对其 Java 子进程传入该参数。手动启动 JAR 时应在 `java` 后加 `-XX:-MaxFDLimit`。

Java 的实际值可从 Prometheus 的 `process_files_max_files` 核对，当前打开数看 `process_files_open_files`。不能只看发起命令的 shell：上一轮压测控制器请求的是 65536，未逐 JVM 验证；后续确认该 JDK 会复位为 10240。因此必须读取 JVM 实际指标，不能把控制器请求值当作生效值。日常旧服务的 10240 也已由指标验证。

常见失败：

- `Too many open files`：分别核对服务端与客户端 shell 的 `ulimit -n`；macOS 系统上限也可能限制提升。
- `Address already in use`：检查 HTTP、管理、gRPC、Redis 四个端口，不能只改 HTTP。
- 401 / 403：核对两端 issuer、audience、secret、admin key 及管理后台 Origin。
- 连接准入被拒绝：先核对服务总连接上限、租户配额和 Redis 健康，再判断是否资源瓶颈。
- 超时 / CPU 饱和：保留失败报告与服务日志，停止加压；先检查客户端、数据库等待及 Worker 配额。

## 5. MySQL、多进程与 Redis 故障

原生 fixture 显式使用 UTC JVM 和 UTC JDBC 会话，避免数据库墙上时间被解码成错误的租约时间；该设置仅作用于测试子进程。

正式架构验证使用 [`load-native-distributed.py`](../scripts/load-native-distributed.py)，启动 Gateway / Runtime / Worker 各两个进程。它需要独立 loopback MySQL、MySQL 客户端、Java 21、Node 22+、Python 3.9+，以及同目录下的原生 `redis-server` / `redis-cli`。不要把普通 Docker 命令直接填成 redisBinary。

复制 [`native.example.json`](../deploy/capacity/native.example.json) 到仓库外的私有文件，填入工具路径、JAR 路径和测试 MySQL 凭据，并执行 `chmod 600`。数据库账号需要创建 / 删除 fixture 数据库的权限。

```bash
python3 scripts/load-native-distributed.py --config /absolute/private/native-load.json \
  --connections 1000 --idle-ms 60000 --active-runs 64 \
  --activity-rounds 5 --phase-hold-ms 30000 --timeout-seconds 900 \
  --report-parent /absolute/private/capacity-results
```

这里的私有路径需要按本机实际替换。先从 1000 条开始，通过后再改 10000；控制器最多允许 20000。三个阶段为 healthy / redis-down / recovered，本例共 `64 × 5 × 3 = 960` 个任务；冷热租户场景增加 `--activity-distribution hot-cold`，每组客户端并行度为 16。

**模式区别：**该控制器清除继承的 `AGENT_*` 配置，当前未设置 `AGENT_REDIS_REQUIRED`，使用默认 false，验收的是 Redis 可选模式故障后 SQL 回源。它不会验证前面单实例的 required=true 行为。必需模式下应验收故障时拒绝新实时连接 / 命令、Worker 暂停领取，以及 Redis 恢复后的服务恢复；不能拿“停 Redis 后仍完成全部新任务”作为该模式标准。现有脚本没有自动化这一故障场景，需另补专项测试。

成功必须同时核对控制器退出码、`load-result.json` 和 `cleanup.json`。控制器清理自己的进程和 `agent_test_capacity_*` 数据库，不清理外部 MySQL 服务；异常强杀后按 `resources.json` 核对残留。详情与历史证据见 [capacity.md](capacity.md)。

## 6. 清理单实例 fixture

负载正常结束会关闭自己的连接。终端 A 按 Ctrl-C 停止隔离 Java 服务，内存数据库随之销毁；只删除本手册创建的 Redis：

```bash
docker rm -f stream-agent-load-redis
```

保留 `/tmp/stream-agent-*.json` 用于比较，需要长期留存时复制到私有证据目录。不要提交含测试数据库密码、JWT 或 Cookie 的配置文件。

## 7. SQL 复用与合并效果指标

当前优化保持 SQL 为权威输出记录，不引入跨事务的权限或租约缓存：

- 会话行已锁定时，在当前事务内复用 server / business 序号；提交、回滚或事务挂起后不会跨事务复用。
- Worker 最多按 16 个事件 / 25ms 窗口合并相邻文字片段，合并后的文字目标上限为 4096 个 UTF-16 单元（原始较大单片保留）；不跨音频或控制事件合并。时间窗口是调度目标，背压或 CPU 饱和时不是延迟承诺。fake 每 60ms 输出一次，通常不能从 25ms 的合并窗口获得明显的片段减少。
- Runtime 累计 ACK 按最多 16 次进展 / 25ms 调度落库，在后续业务命令或播放 ACK 前先刷新；每次持久化仍校验当前权限与连接 fencing。连接断开可丢弃尚未持久化的 ACK，重连可能多重放少量事件，客户端仍须按序号去重。每条 ACK 的入口授权检查仍保留。

指标复用 `agent_operations_total{operation="...",outcome="..."}`，压测脚本将下面四组计数纳入白名单：

| operation | outcome | 用途 |
|---|---|---|
| `durable.sequence_reuse` | `hit` / `miss` | append 是否复用了事务内已锁定的序号 |
| `worker.text_fragment` | `input` / `persisted` | 输入文字片段数与成功持久化片段数 |
| `runtime.ack` | `received` / `persisted` | 合法 ACK 输入数（包含重复值）与成功持久化次数 |
| `runtime.heartbeat` | `checkpoint_hit` / `checkpoint_miss` / `batched_reply` | 近期检查点直接回复、等待批量检查、批量检查后回复次数 |

用同一轮测试前后的计数增量计算：

- 序号复用命中率 = hit / (hit + miss)。这是事务内复用率，不是 Redis / 本地输出缓存命中率；计数包含最终回滚的 append 尝试。
- 输出片段减少比例 = 1 − persisted / input。
- ACK 事务减少比例 = 1 − persisted / received，包含重复 ACK 抑制及累计合并的收益。

分母为零时记为“不适用”。片段比例要在任务全部完成、无失败取消且管道已排空的窗口比较；取消会丢弃未落库片段，不能把这些计为优化收益。ACK 比例也应排除断连丢弃窗口。报告中的指标是累计计数，应先算增量再比较。结合事务 / 数据库等待、任务及首片延迟一起验收，不能只追求合并比例。

### 2026-10-22 小规模指标验证

使用打包后的单 JVM all-role 服务、独立内存 H2、Redis 关闭、同机 Node 客户端、fake 模型；100 条连接，客户端并行度 16，完成 64 个任务、10 次重连，意外断连和协议错误均为 0。活动阶段至少保持 15 秒，使正常 ACK 有机会落库。此轮只验证指标和合并路径，不代表 MySQL / Redis 架构容量，也没有优化前后吞吐基线。

| 统计 | 计数 | 比例 |
|---|---|---|
| 事务内序号复用 | hit 1672，未出现 miss 序列（按 0 计算） | 100% |
| 文字片段 | input 1600 → persisted 1416 | 减少 11.50% |
| ACK | received 1672 → persisted 1258 | 写事务次数减少 24.76% |

fake 的 60ms 出片间隔通常超过合并窗口，但下游背压与调度仍可能形成突发，因此本轮出现少量合并；比例会随负载与调度变化，不保证重复运行相同。统计及候选 JAR 哈希见 [batching-smoke-results.json](load-results/batching-smoke-results.json)。验证结束后隔离 Java 服务已停止，内存库已销毁。

本机 M4 Pro 的 5 万连接尝试未通过，配置、失败现场与清理结果见[本机尝试报告](load-results/local-50k-results-20261022.md)。

心跳的检查点命中率可按 `checkpoint_hit / (checkpoint_hit + checkpoint_miss)` 计算。未命中时只进入有界的批量维护，不再退回逐连接完整鉴权；一个连接最多等待 8 个心跳回复，超限关闭。检查点的最大年龄、身份截止时间及连接 epoch 校验保持原有约束，业务命令与 ACK 仍做完整权威校验。

批量检查点的年龄从真正开始读取 Session 权威元数据之前计算；等待续租 / 租户锁的时间不算作尚未读取的数据年龄。元数据查询、事务提交、连接队列和发送等待仍计入，超过原有最大年龄仍拒绝使用；`runtime.connection_checkpoint` 的 `stale` 计数记录这类拒绝。权限有效窗口没有加长。

心跳检查点未命中时使用独立的只读批次执行槽（每 Runtime 最多 1 批），调用同一权威检查方法但不申请续租 / 租户锁；后台续租仍由配置的 maintenance concurrency 限制。因此数据库连接预算应按“后台维护并发＋1 个只读心跳批次”预留，再计入业务、释放与观测。`agent_runtime_heartbeat_maintenance_active` 可观察专用槽是否占用。它不另建数据库连接池，不缓存或跳过权限变更的 epoch。

维护使用稳定 FIFO 连接轮转，连接增长或关闭不会重新排列尚未检查的连接；到期续租优先于输出轮询退避，不会被只读心跳不断推迟。只读心跳队列按连接去重并有界，不绕过租约过期检查。压测建连过程中一旦出现意外关闭或协议错误，脚本立即停止新增连接，而非等到目标数量才判失败。

### 本地 MySQL 回归的时区

运行使用`MYSQL_TEST_URL`的Java测试时，将测试JVM与隔离MySQL统一为UTC，例如在原测试命令前设置`JAVA_TOOL_OPTIONS=-Duser.timezone=UTC`。当前测试fixture创建随机数据库时不保留URL查询参数；本机JVM时区与数据库不同可能导致身份、OIDC及租约校验失败。此次123项定向回归初次出现10项失败，统一UTC后相关失败方法重跑17项全部通过；这不等于已修复任意时区配置下的兼容性。
