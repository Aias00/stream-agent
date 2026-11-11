# Worker JDBC 超时诊断与容量验收

对应 [Issue #1](https://github.com/Aias00/stream-agent/issues/1)。工具初次提交时未在当前机器执行测试或压测；后续已执行针对性测试及 [2026-10-23 本机十万连接尝试](load-results/local-100k-results-20261023.md)，保留了失败现场，并修复压测器遗漏服务端心跳探针回复的缺陷。十万目标未通过；历史连接池超时根因、五万连接一小时结果及吞吐曲线仍未闭环，不以新增指标或一次构建替代验收。

## 已改动的运行观测

`agent_worker_phase_seconds` 使用固定 stage / outcome 标签，无租户、用户、任务、Session、SQL 或错误正文标签。按实际 Worker 实例筛选，再分析以下阶段：

| stage | 范围 |
|---|---|
| queue | 数据库 created_at 至成功领取后的 started_at；仅提交成功的领取计数，不增加查询 |
| dispatch | 领取结束后提交到执行线程开始之间的本机单调时间 |
| claim | DurableStore.claim，包括租户 / Session 锁及事务 |
| trace_context | 主执行边界前读取持久 trace context |
| policy | 打开 Agent 策略与 Run 权限上下文 |
| context | 权限相关上下文、RAG、Memory、历史及来源持久化 |
| authorization | SessionSecurity.identity 的当前权限与依赖复核；不改变检查频率 |
| output | 单次 Blob 外置及可靠输出持久化 |
| complete | 任务终态与最终输出提交 |
| transaction / transaction_body | DurableStore 事务总时间 / 回调执行时间 |
| commit | 最外层事务 beforeCommit 到 afterCompletion，失败提交单独记 error |

这些时间可重叠，不能相加当作端到端耗时；事务总时间包含获取连接、begin、回调及完成，commit 包含 Spring 完成回调，不是纯服务端 COMMIT 时间。没有覆盖所有独立 TransactionTemplate。JDBC 获取和占用继续使用已有 `hikaricp_connections_acquire_seconds` / `hikaricp_connections_usage_seconds`、pending、timeout，避免更换 DataSource 身份破坏事务连接复用。角色实例须从部署采集标签区分。

Worker 的 trace 查询、追踪初始化与模型执行现在共用异常边界。初始化失败会记录固定 `worker.execution/error` 和脱敏 FailureDiagnostics，并尝试通过原有 fencing 校验写入失败状态；若数据库仍不可用，则记录 `worker.failure_persistence/error`，交由原有租约过期恢复流程处理。FutureTask 的 done 回调继续捕获逃逸异常。该处理不自动重做任务、不延长执行租约，也不能证明历史 JDBC 超时都来自此处。

## 等待或超时时保留现场

将 [配置模板](../deploy/capacity/worker-diagnostics.example.json)复制到仓库外的私有文件，替换真实的隔离测试库、MySQL CLI、私有客户端配置、指标端口及当前用户拥有的 Java PID。配置与 MySQL defaults 文件都必须权限 600，不接受符号链接。MySQL host 与指标入口必须 loopback，库名必须以 agent_test_ 开头，入口必须声明 fake 且已认证。PID / 端口与该隔离部署的对应关系仍由操作者核对，工具不会创建或停止服务。

```sh
python3 scripts/capture-worker-diagnostics.py \
  --config /private/worker-load/diagnostics.json \
  --output /private/worker-load/evidence-unique \
  --duration-seconds 5400 --interval-seconds 2
```

输出目录必须不存在，自动设为私有。工具采集逐实例池、阶段计时、CPU / RSS、平台线程及 GC 计数；线程全量信息另用 JDK 21 jcmd Thread.dump_to_file 包括虚拟线程。首次采集基线，随后持续三个采样点等待或出现新的连接超时增量时留存：Worker 线程、专属库事务 / 锁 / 会话状态、归一化 SQL 摘要的 digest / 分类 / 次数 / 耗时 / 扫描量。SQL 原文、参数、锁键内容、命令行及数据库客户端 stderr 不进入证据。错误只保留结构类型，诊断权限不足不会被报成成功。

默认最多六份现场，普通等待现场间隔至少一分钟；新的超时可优先触发，仍受总份数限制。每份线程文件最多 8MiB，采样日志最多 256MiB，工具总时长最多两小时。被截断、查询失败或指标缺失均会标记不完整。SQL / jcmd 有独立期限，现场采集可能干扰调度；snapshot.json 记录耗时，不能将两秒采样间隔当作连续观测，也不能认定分步查询原子反映同一瞬间。达到取证预算后不再保证捕获每次失败，应保留原始服务日志并记录限制。

## 固定五万连接的持续批次及并发阶梯

沿用 [本地隔离部署手册](local-load-testing.md)，准备与历史报告一致的独立 fake 模型、MySQL、Redis、4 Gateway / 2 Runtime / 2 Worker 及四个 Linux Node 客户端。不访问日常真实模型；保留 Worker max-active=16、pool=8、Runtime pool=32 和现有租约 / 检查点窗口。

下列是**每个客户端**的负载配置，四个客户端各 12500 条连接、独立租户前缀，指向相应测试 Gateway。身份与管理员凭据从私有配置传入，不写入仓库。必须核对总数为五万，全部连接建立后再进行活动阶段；可用现有 AGENT_LOAD_CONTROL_DIR 对四个客户端分别设独立闸门，等待全部 ready 后发布各自匹配的 release。

```sh
export AGENT_LOAD_CONNECTIONS=12500 AGENT_LOAD_TENANTS=250
export AGENT_LOAD_ACTIVE_RUNS=64 AGENT_LOAD_RECONNECT=25
export AGENT_LOAD_ACTIVITY_PHASES=soak,c8,c16,c32,c64,c128
export AGENT_LOAD_PHASE_DURATIONS_MS='[3660000,120000,120000,120000,120000,120000]'
export AGENT_LOAD_CONCURRENCY_STEPS='[16,2,4,8,16,32]'
export AGENT_LOAD_ACTIVITY_ROUNDS=1 AGENT_LOAD_ACTIVITY_HOLD_MS=0
export AGENT_LOAD_TENANT_DAILY_TOKENS=1000000000
export AGENT_LOAD_REPORT=/private/worker-load/client-a.json
node scripts/load-connections.mjs
```

每客户端必须另设唯一 AGENT_LOAD_PREFIX、已验证的测试 Origin 和身份配置；Docker 内只挂载客户端自己的目录，使用 --rm，勿挂载真实服务密钥。示例只提高新建测试租户的明确 token 预算，不修改生产默认值。四客户端并发和分别为 soak 64、阶梯 8 / 16 / 32 / 64 / 128；这些是客户端在途请求上限，实际 Worker 活动数另从指标采样，模型请求并发也不等同于在线数。

soak 设置 61 分钟为客户端启动误差留少量余量，验收须检查四客户端重叠活动窗口确实至少一小时。阶段内一批完成立即提交下一批，不再只空闲保持；这是闭环有限批次，不是恒定到达率。每批核对在线连接、事件序号和完成数；总提交 / 完成数严格匹配，失败时保留未完成阶段。阶段最多 10000 批，任务延迟使用最多 100000 个均匀样本，报告包含 observations；长测不无限增长延迟数组。活动时长加空闲时间必须给两小时测试身份留至少十分钟，不能靠延长业务鉴权窗口完成验收。

## 离线汇总及判定

诊断采集覆盖全部负载窗口、正常结束生成 summary.json 后汇总四个客户端：

```sh
python3 scripts/summarize-worker-capacity.py \
  --report /private/worker-load/client-a.json \
  --report /private/worker-load/client-b.json \
  --report /private/worker-load/client-c.json \
  --report /private/worker-load/client-d.json \
  --samples /private/worker-load/evidence-unique/samples.jsonl \
  --output /private/worker-load/capacity-summary.json
```

汇总按实际活动时间与完成数计算吞吐，保留每阶段客户端并发、Worker 采样活动峰值、任务 P95/P99 和失败率。延迟合并按样本 observations 加权，不平均客户端分位数；抽样结果显式标记 estimated。阶段 queue / context / authorization / JDBC acquire / usage / 事务时间由 Worker counter 差值给出均值，离散边界和重置限制必须保留。客户端任务错误率不是服务端 FAILED 状态比例，未完成项不能一概当作失败或丢失；须和专属库任务终态、输出序号核对。

工具不会自动宣布稳定吞吐、饱和拐点或根因闭环。应在实际 Worker 活动数不再增长、吞吐平台化、尾延迟 / pending 上升的档位保留现场，降低负载复核可重复性。任何超时都保留原失败目录，新增成功运行不能覆盖或删除历史失败。

结束后客户端关闭自己建立的连接；诊断器只读，不会停止外部 PID 或删除数据库。隔离服务的创建者须依据自己记录的容器 / 进程 / 随机库清单清理自有资源，确认日常服务未受影响；取证文件和失败报告先私有归档。当前 issue 的一小时结果、吞吐曲线及历史超时因果链仍保持待验收。

最新排查：[10万连接活动阶段Worker连接池超时](load-results/local-worker-pool-investigation-20261024.md)，含失败时序、CPU/GC/连接池证据、堆栈恢复和100连接定向对照，尚未证明唯一触发根因。
