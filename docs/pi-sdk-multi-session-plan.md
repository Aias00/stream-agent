> 已通过 P0 实测正式否决（NO_GO_BOTH，见 docs/pi-concurrency-p0-decision.md），并发改造已切换至方案 B（docs/engine-multiprocess-pool-plan.md）。

# Pi 单进程多 Session 并发改造方案（修订版 v2）

> 状态：待 P0 门禁实测与拍板的修订版设计草案，未实施、未部署。
>
> 日期：2026-11-20。基线参考：`feat/phase3-acpx-generic-engine`（`b6ab5db`）已落地通用 `acpx` 容器桥与四重引擎无关权威结算；本文在当前工作分支 `feat/phase4-declarative-onboarding-and-sdk` 上修订，不改动代码、镜像、数据库或生产配置。
>
> v2 修订摘要：吸收首轮架构审阅意见，重点解决 5 项核心问题——① 将“单容器多进程 vs 单进程多 SDK Session”对比与 Pi 1.5.2 全局状态审计前移至 **P0 Go/No-Go 门禁**；② 明确与 Phase 3B 通用 ACP / `acpx` 路线的分工与组件复用（复用 `RunModelProxy`、`EngineToolServer`、`AcpSettlementVerifier` 四重结算，**不再移植 `_streamagent/pi_event` 私有上报体系**）；③ 废除自造 `ACP protocolVersion: 2`，拆清**私有控制面 + 标准 ACP v1 / 同构数据面**；④ 精确定义 `ExecutionEngine` 隔离等级冻结、`CancelStage.KILL` 在共享宿主下的诚实语义及 `SESSION_QUIESCED` 交叉证据清单；⑤ 补齐 103 字节 Unix Socket 路径预算、容器 `verify()` 独立契约与 `DurableStore` 唯一权威边界。

---

## 1. 结论、适用条件与 P0 决策门禁

技术上可行的方案是：**一个常驻 Node.js 宿主进程，嵌入多个独立的 Pi 1.5.2 SDK `AgentSession`，由 Java 控制面持有全部任务、租约、代理与权威结算权力。**

它不是让同一个 `AgentSession` 同时处理多个独立任务，也不是给当前 `pi --mode rpc` 多传几个 `sessionId`。现有 CLI/RPC 仅管理单一活动会话；若采用单进程多 Session，必须另建受信任的多会话 SDK 宿主与两级池管理。

### 1.1 战略定位与 P0 Go/No-Go 门禁（关键前置条件）

在 Phase 3B（`b6ab5db`）已经通过中立 `acpx` + `AcpContainerEngine` + `AcpSettlementVerifier` 四重权威结算统一纳管 `Pi / OpenCode / Codex / Claude Code / Gemini CLI` 5 家引擎的背景下，本方案属于 **仅针对 Pi 1.5.2 单一引擎的高密度可选特化模式**，**绝不是替代通用 ACP 架构的主干路线**。

为避免“引入共享故障域、3 张新表和 24 项验收矩阵，却只换来极窄场景下 ~100 MiB 内存节省”的 ROI 倒挂，**进入 P1 开发前必须先通过 P0 量化门禁**：

1. **三方案同机实测对比前置到 P0**（用真实 `Pi 1.5.2` + 本机假 HTTP provider，绝不以替换 `streamFunction` 的离线 PoC 充数）：
   - **方案 A（基线）**：单容器单任务进程（现有 `PiResidentPool`）。
   - **方案 B（优先备选）**：**单容器多进程槽**（将现有 `pool-supervisor.mjs` 扩为 `Map<slotId, ActiveProcessGroup>`，每任务仍独立 `detached: true` 进程组、支持独立 `SIGKILL`，且天然兼容全部 5 家 ACP CLI 引擎）。
   - **方案 C（本方案）**：单容器单宿主进程内嵌双 Pi 1.5.2 SDK `AgentSession`。
2. **准入红线（任一不满足则直接采用方案 B，终止方案 C 立项）**：
   - 方案 C 相对方案 B 在目标并发下存在可量化且不可替代的峰值 RSS 或冷启收益；
   - 目标生产流量中，满足**同一严格信任分区**（见第 4.1 节）并发 `>= 2` 的占比具备足够规模（否则双槽长期退化为单槽）；
   - Pi 1.5.2 真实安装产物源码审计与假 HTTP provider 交叉测试证明无不可消除的进程级共享可变状态；
   - 产品侧书面确认接受“首批目标业务允许不具备单任务 OS 级独立 `SIGKILL`”。

### 1.2 核心兼容性前提

当前 `ExecutionEngine` SPI（`domain/execution/ExecutionEngine.java`）要求适配器隔离进程，且 `EngineRun.stop()` 返回 `true` 必须代表执行确已物理停止。共享进程**不满足“每任务独立进程”**。不得仅修改注释，更不得把 SDK `abort()` 返回伪装成既有物理清理证明。必须在 SPI 中显式引入隔离等级与停止证明类型，确保既有定义与高隔离任务 fail-closed 拒绝共享模式。

---

## 2. 已核实事实与验证边界

### 2.1 当前工程实现（已对照源码核实）

| 位置 | 当前行为 | 对改造的影响 |
|---|---|---|
| `integrations/pi/package-lock.json` | 锁定 Pi 1.5.2 | SDK、依赖和新宿主必须精确锁定到 1.5.2 |
| `integrations/pi/container/container-entry.mjs` | 启动 `pi --mode rpc` 子进程，独立临时目录和通道 | 不作为多会话宿主实现 |
| `integrations/pi/acp/adapter.mjs` | 单 `session` 变量，耦合 `_streamagent/pi_event` | **不延续该文件**；多会话宿主走私有控制面 + 标准数据面 |
| `integrations/pi/acp/pool-supervisor.mjs` | 单 `active` 进程组；清理后扫描 `/proc` 仅允许 `init + supervisor` 存活 | 不可弱化其既有断言；方案 B 可演进该文件，方案 C 需全新宿主入口 |
| `worker/engine/PiResidentPool.java` | 单容器单活槽；`stopChild()` 执行独立 `docker top` 进程普查（`census == 3`）；`verify()` 硬编码 `512MiB`/`PidsLimit=32`/`NanoCpus=1e9` | 不可改坏既有 `agent_pi_pool_slot` 语义与 `verify()` 硬编码；新模式独立建表与校验集 |
| `worker/engine/PiPoolProcess.java` | 将单通道包装为每任务 `Process` | 共享宿主禁止伪装成每任务专属 `Process` |
| `worker/engine/PiObservationCollector.java` | 强制 Unix socket 路径 UTF-8 `<= 103` 字节；承载 Pi 私有扩展事件 | 多会话必须严控路径字节预算；**不再把私有上报扩展迁入 SDK 宿主** |
| `worker/engine/RunModelProxy.java` / `ProxyDiagnostics.java` | 已支持 4 协议、单 Run `Grant`、`inFlight` 互斥与不可伪造诊断 | **直接复用**，天然按 Run 隔离模型代理与计费 |
| `domain/execution/EngineToolCalls.java` / `EngineToolServer.java` | 已支持 `EngineToolPolicy`、`callCount()`、`hasDanglingCalls()`、逐 Run MCP 令牌 | **直接复用**，无需重写只读工具授权账本 |
| `worker/engine/AcpSettlementVerifier.java` | 已落地四重引擎无关权威结算与零副作用重试证明 `isProvenSideEffectFree()` | **直接复用**，取代 `_streamagent/pi_event` 结算 |
| `worker/execution/ExternalEngineExecutor.java` | 固定 `ABORT → CLOSE_INPUT → TERMINATE → KILL` 升级；`settled` 后停止失败抛 `STOP_FAILED` | 新引擎 `stop()` 必须与 4 阶段语义诚实对齐，绝不伪报 `true` |

当前生产配置最近一次只读核对为：池容量 1，单槽单活，闲置回收 300000ms，最多 1000 个任务、最大存活 86400000ms。本文不修改这些配置，也不把它们当成新模式已验证的容量参数。

### 2.2 已完成的离线概念验证与未验证项

已完成离线 PoC（使用已安装的真实 Pi 1.5.2 SDK；证据目录：`/Volumes/data/.build-logs/pi-single-process-sessions-20261120/`，含 `probe.mjs`、`result.json`、`analysis-evidence.json`）：

- 同一 Node PID 内两个独立 `AgentSession` 的模拟模型流并发重叠（最大重叠数 2）；
- 历史、最终输出及同名自定义工具结果相互独立，工具各自读取独立合成目录；
- 取消会话 C 后会话 D 正常完成；同一会话重入普通 prompt 被拒绝；
- 零网络请求，会话均已 dispose，临时目录已清理。

**尚未验证（均已前移为 P0/P1 强制门禁，不得跳过）：**

1. PoC 替换了 `agent.streamFunction`，未覆盖 SDK 原生 `ModelRuntime.streamSimple()` 的真实 HTTP/SSE 路径、Node 全局 `undici` dispatcher 及认证头隔离；
2. 本地 `/Volumes/data/pi` 源码版本为 `1.3.0`，尚未审计锁定安装产物 `1.5.2` 的模块级全局可变状态（provider 注册表、`process.env` 读取、缓存、隐式重试/压缩）；
3. 尚未验证完整生产链路（`RunModelProxy` + `EngineToolServer` + Java 租约 + 双通道协议 + Linux 容器清理）；
4. 尚未测得真实并发下的 RSS、heap/FD 增长斜率、单事件循环噪声邻居延迟抖动，也未证明不合作工具/同步阻塞时的隔离恢复耗时。

官方 1.5.2 参考：
- [Pi 1.5.2 SDK](https://github.com/earendil-works/pi/blob/v1.5.2/packages/coding-agent/docs/sdk.md)
- [Pi 1.5.2 SDK factory](https://github.com/earendil-works/pi/blob/v1.5.2/packages/coding-agent/src/core/sdk.ts)
- [Pi 1.5.2 RPC mode](https://github.com/earendil-works/pi/blob/v1.5.2/packages/coding-agent/src/modes/rpc/rpc-mode.ts)

---

## 3. 目标架构（双通道分离 + 复用四重权威结算）

```mermaid
flowchart TB
    JAVA["Java 控制面<br/>RunWorker / DurableStore / 租约 / Epoch / 预算 / AcpSettlementVerifier"]
    POOL["通用两级引擎宿主池<br/>按引擎与信任分区分配 Host 与 Slot"]
    DB[("MySQL 权威状态与执行账本")]
    JAVA <--> DB
    JAVA --> POOL
    subgraph CONTAINER["一个受限只读容器（network=none）"]
        subgraph HOST["常驻 Node SDK 宿主进程"]
            CTRL["私有控制面（c.sock）<br/>host_control_v1：status / drain / slot lifecycle"]
            S0["Slot 0：AgentSession A<br/>独立历史、配置、工具闭包、a.sock"]
            S1["Slot 1：AgentSession B<br/>独立历史、配置、工具闭包、a.sock"]
            CTRL --> S0
            CTRL --> S1
        end
    end
    POOL <-->|"控制面 Unix Socket（c.sock）"| CTRL
    JAVA <-->|"会话 A 数据面（s0/a.sock）"| S0
    JAVA <-->|"会话 B 数据面（s1/a.sock）"| S1
    S0 -->|"s0/m.sock & s0/t.sock"| RELAY_A["Run A 专属 EngineSocketRelay"]
    S1 -->|"s1/m.sock & s1/t.sock"| RELAY_B["Run B 专属 EngineSocketRelay"]
    RELAY_A --> PROXY["RunModelProxy + EngineToolServer（Run A Grant / Token）"]
    RELAY_B --> PROXY2["RunModelProxy + EngineToolServer（Run B Grant / Token）"]
    PROXY --> JAVA
    PROXY2 --> JAVA
```

架构核心不变量：
- **一次平台物理执行 = 一个独立 `AgentSession` 实例**，首版仅承载单次 prompt，结束后立刻 `dispose()` 并销毁会话短目录与通道，不跨任务复用任何内存对象。
- **控制面与数据面物理分离**：控制面 `c.sock` 仅负责宿主健康、drain 与槽位生命周期；每个会话拥有独立的短目录、数据流 socket（`a.sock`）、模型代理 relay（`m.sock`）与工具代理 relay（`t.sock`）。单会话慢消费者或通道销毁不会阻断控制面或另一会话。
- **结算与计费完全收口到宿主侧**：直接复用 Phase 3B 的 `AcpSettlementVerifier` 四重权威结算（ACP 交付回执 + 轮次终态 + 宿主 `RunModelProxy` `ProxyDiagnostics` 不可伪造事实 + Worker `EngineToolCalls` 账本与输出校验），**彻底不再引入 `_streamagent/pi_event` 或 Pi 私有上报扩展**。

---

## 4. 首版范围、信任分区与明确排除项

### 4.1 首版候选范围

1. 锁定 `Pi 1.5.2`，注册为独立可选引擎标识 `pi-sdk@1.5.2`，显式声明隔离等级 `SHARED_TRUSTED_PROCESS`；既有发布定义与默认配置绝不自动切换。
2. 单容器内单 SDK 宿主，首批最大并发槽数 `2`；宿主数（`hosts`）与每宿主并发槽（`max-sessions-per-host`）分离配置，均默认关闭（`enabled=false`）。
3. **严格同信任分区复用**：沿用并扩展 `PiResidentPool.partition()` 的安全边界，分区指纹必须覆盖：
   - 宿主不可变配置指纹（镜像摘要、SDK/宿主代码摘要、资源限额、隔离等级）；
   - 租户与身份（`tenant_id`、`client_id`、`business_tenant`、`business_subject`；非 API 会话按 `run.sessionId()` 独享）；
   - 能力与权限快照（`capability_id`、`capability_version`、`definition_json`、client `revision`、`grants_json`、`scopes_json`、允许的只读 `tools` 集合、模型路由/模型绑定）。
   - **P0 必核指标**：上线评估前须基于目标业务近期任务样本统计上述严格分区下并发 `>= 2` 的命中率，避免“强分区导致几乎无法命中复用”。
4. 首版仅允许经 `EngineToolPolicy` 批准的只读工具（通过宿主 `EngineToolServer` 执行），禁止任意项目/用户扩展、禁止 bash/终端/任意本地文件工具。
5. 保持原有平台队列、租户/应用限流、模型/工具预算与发布门禁，不因增加会话槽而放大外部配额。

### 4.2 明确排除项

- 多租户或跨信任分区共享进程；
- 写工具、任意 JS/项目扩展执行、单会话多任务并行、多轮 `steering` / `loadSession` 续接；
- 强限时单任务 OS 级独立强杀保障（有此需求的能力必须选择 `PROCESS_ISOLATED` 引擎，即现有单进程模式或方案 B 单容器多进程）；
- 替代 Phase 3B 的 `acpx` + `AcpContainerEngine` 通用多引擎路线。

---

## 5. 会话隔离与 Pi 1.5.2 共享状态审计清单（P0 必过）

| 资源 | 强隔离要求 | P0 必须完成的源码/实测核查 |
|---|---|---|
| `Agent` / `AgentSession` | 每物理执行独立新建，结束必 `dispose()` | 核查 1.5.2 `dispose()` 是否释放全部 listener、AbortController 与内部 timer |
| `SessionManager` | 每会话独立内存态，不写磁盘，不加载历史 | 确认无默认 `~/.pi` 目录读写 |
| `SettingsManager` | 显式构造，显式关闭自动重试、自动压缩、遥测、更新检查、缓存预热 | 在 1.5.2 真实安装产物中逐项确认配置项名称与生效路径，确保不触发隐式后台模型调用 |
| `ModelRuntime` / HTTP 层 | 每会话绑定专属 `m.sock` 本地转发端口与单 Run `Grant` token | **P0 阻断验证**：审计 `pi-ai@1.5.2` 无全局默认 provider/key 缓存、无共享 `process.env` 覆盖；用双本地假 HTTP provider 走原生 `streamSimple()` 验证模型、鉴权头、取消信号与 SSE 互不串扰 |
| `ResourceLoader` | 固定受信任内存实现，禁用项目/用户扩展、skills、themes、templates 发现 | 放置诱饵 `~/.pi` 与项目 `.pi` 扩展文件，证明零加载（A05） |
| 工具闭包 | 绑定本执行 `t.sock` 与单 Run MCP token；所有授权与账本仍在 Java Worker | 验证跨会话复用对方 token 或调用未授权工具被 `EngineToolServer` 与宿主双保险拒绝（A04） |
| 工作目录与环境变量 | 每会话独立短目录，严禁 `process.chdir()`；宿主启动后冻结 `process.env` | 断言并发任务下 `process.cwd()` 与 `process.env` 全程不可变 |
| 观测与结果标识 | 由 Java 控制面按通道绑定 `runId`/`epoch`/`leaseGeneration`，不信任模型输出中的任何 ID | 验证模型输出伪造 ID 无法污染账本或观测 |

---

## 6. Java 权威所有权、两级数据模型与准入

### 6.1 唯一权威不变量

- `RunWorker`、`DurableStore`、`SandboxExecutions` 与 `RecoveryDecisions` 仍是任务状态、外部副作用判断与恢复决策的**唯一权威**；Node 宿主绝不领取、排队、续命、重试或裁决平台任务。
- 新增表**仅作为物理宿主与会话槽租约账本**（与现有 `agent_pi_pool_slot`/`agent_pi_pool_lease` 同级定位，但不混用旧表），所有分配、状态推进与释放在 `DurableStore.fenced(run, ...)` 同一事务边界内执行，严格遵循 `tenant → client → entity` 锁序。
- 物理容量上限 = `hosts × maxSessionsPerHost`，实际准入取其与平台/租户/应用/模型现有上限的交集；满额直接返回 `BACKPRESSURE`，宿主内部不建第二套任务队列。
- `host_generation`、`lease_generation` 与 `execution_epoch` 严格分字段、单调递增，禁止共用字段含义。

### 6.2 引擎无关两级池数据模型（草案，同样适配方案 B）

表命名保持引擎无关，使**即便 P0 决定转向方案 B（单容器多进程）也可直接复用同一套两级池架构**：

| 表（草案，迁移版本号实施时顺延，不预占） | 职责与核心字段 | 核心约束 |
|---|---|---|
| `agent_engine_host` | 容器/宿主实例账本：`host_id`, `pool_id`, `engine_id`, `engine_version`, `isolation_level`, `daemon_id`, `container_id`, `host_generation`, `config_hash`, `partition_hash`, `root_path`, `state` (`EMPTY/STARTING/READY/DRAINING/REMOVING/QUARANTINED`), `drain_flag`, `born_at`, `idle_at`, `task_count`, `owner_id`, `lease_until` | `daemon_id` 不可变；`config_hash` 变更必须先 drain 旧宿主；单容器仅允许匹配 `partition_hash` |
| `agent_engine_session_slot` | 宿主内槽位当前所有权：`host_id`, `slot_id`, `host_generation`, `lease_generation`, `state` (`IDLE/PREPARING/RUNNING/CANCELLING/SETTLING/QUARANTINED`), `active_physical_id`, `owner_id`, `lease_until` | 主键 `(host_id, slot_id)` 保证同槽同一时刻至多一份所有权；每次分配 CAS 递增 `lease_generation` |
| `agent_engine_session_lease` | 不可覆盖的物理会话执行证据：`physical_session_id` (PK), `host_id`, `slot_id`, `host_generation`, `lease_generation`, `run_id`, `session_id`, `execution_epoch`, `worker_owner`, `manifest_hash`, `state` (`PREPARED/ACCEPTED/RUNNING/SETTLED/QUIESCED/UNKNOWN/CLEANED`), `stop_proof_kind`, `stop_proof_json`, `created_at`, `cleaned_at` | `physical_session_id` 全局唯一；历史行永不覆盖；唯一约束/查询保证同一活跃 Run 不得同时持有两份有效 lease |

不改动既有 `agent_pi_pool_slot` / `agent_pi_pool_lease` 任何语义，旧单槽进程模式零受影响。

### 6.3 准入与幂等顺序

1. 校验冻结的引擎版本、工具白名单（`EngineToolPolicy`）及**隔离等级兼容性**（若定义要求 `PROCESS_ISOLATED`，直接 fail-closed 拒绝）。
2. 由 `RunWorker` 获得既有 Run 执行权与 `epoch`。
3. 在 `DurableStore.fenced(run, ...)` 事务内，按 `tenant → client → entity` 锁序分配同分区的 `READY` 宿主与 `IDLE` 槽位，CAS 递增 `lease_generation` 并插入 `PREPARED` 态 `agent_engine_session_lease`。
4. 提交后创建会话短目录、`RunModelProxy.Grant`、`EngineToolServer`（若需工具）与专属 `EngineSocketRelay`，再向宿主发起 `slot/prepare`；相同 `(physicalSessionId, leaseGeneration, manifestHash)` 重试仅幂等返回原回执。
5. 若准备或 prompt 接受状态不明（`delivery != "unsent"` 或代理 `requestOrdinal > 0`），**严禁释放槽位或新建会话盲重放**；仅当满足 `AcpSettlementVerifier.isProvenSideEffectFree(assurance, proxyDiagnostics, toolCount)` 时才构成零副作用铁证。

---

## 7. 双层协议与状态机（保持标准 ACP v1，废除自造 v2）

### 7.1 控制面与数据面分离

**不自造 `ACP protocolVersion: 2`**，避免污染标准 ACP 协议并与 `acpx` 产生概念冲突：

1. **控制面协议（`host_control_v1`，独立 `c.sock`）**：仅承载宿主与槽位管理，全部字段由 Java 构造并校验，模型与业务输入不可覆盖：
   ```json
   {
     "protocol": "host_control_v1",
     "op": "slot/prepare | slot/status | slot/close | host/status | host/drain",
     "hostId": "deployment-owned-id",
     "hostGeneration": "uuid",
     "slotId": 0,
     "leaseGeneration": 12,
     "physicalSessionId": "uuid",
     "runId": "platform-run-id",
     "executionEpoch": 3,
     "manifestHash": "sha256"
   }
   ```
   - `host/status`：返回宿主健康、当前 `hostGeneration`、活跃槽位列表、内存/FD 摘要、是否已 `poisoned` 或 `draining`；
   - `host/drain`：停止接收新 `slot/prepare`，等待既有槽位自然收尾；
   - `slot/prepare`：为已分配槽位绑定独立目录与通道、初始化独立 `AgentSession` 并暴露逐会话数据 socket `s<slot>/a.sock`；
   - `slot/status`：按精确 `(physicalSessionId, leaseGeneration)` 查询接受状态（`unsent / submitted / finished / failed / unknown`）、终结状态与 `SESSION_QUIESCED` 证据；
   - `slot/close`：触发 `abort()` + 解绑 + `dispose()` 并返回宿主侧清理回执。

2. **数据面协议（逐会话 `s<slot>/a.sock`，与 `AcpBridgeProtocol` 同构）**：
   - 采用与 Phase 3B [acpx-container-bridge.mjs](file:///Volumes/data/stream-agent/integrations/engines/acpx-container-bridge.mjs) / [AcpBridgeProtocol.java](file:///Volumes/data/stream-agent/src/main/java/org/streamagent/worker/engine/AcpBridgeProtocol.java) 一致的有界 NDJSON 帧（1 MiB 单帧上限、每会话 1 MiB / 宿主总计 2 MiB 出站队列背压）：
     - 入站：`start`（每物理会话最多接受一次，不可重入）/ `cancel` / `shutdown`；
     - 出站：`ready` / `delta`（排除 `thought`，遵循多轮工具调用 `segmentText` 分段重置规则）/ `observation`（`AcpSafeObservation` v1）/ `tool_audit`（双保险未授权工具拦截）/ `settled`（携带标准 `turnResult` + `assurance` + `assistantText` + `toolAudit` + `protocolViolation`）。
   - **权威终结**：Java 侧直接调用 `AcpSettlementVerifier.verify(...)` 完成四重校验（ACP 交付回执 + `completed/end_turn` + 宿主 `ProxyDiagnostics` 不可伪造事实 + `EngineToolCalls` 账本与文本边界），再进入原有结果 Schema 校验与 `DurableStore` 终态提交。

### 7.2 状态机

- **宿主状态**：`EMPTY → STARTING → READY → DRAINING → REMOVING → EMPTY`；任何不可恢复异常、事件循环失活或未明归属状态进入 `QUARANTINED`（禁止新准入，等已有健康会话结束或超时后强制销毁容器重建）。
- **槽位状态**：`IDLE → PREPARING → RUNNING → SETTLING → IDLE`；取消走 `CANCELLING`；凡接受状态不明、停止超时或交叉证据不全均转入 `QUARANTINED`，**只能随宿主 drain 重建清零，绝不就地复用**。

---

## 8. 取消、停止证明与共享故障域处理

这是本方案风险最高、必须在 P0 写死的部分。

### 8.1 显式 SPI 契约演进

在 `AgentRuntime.Descriptor` / `ExecutionEngine` 层显式区分隔离与停止证明等级（保持向后兼容，默认值不变）：
- `IsolationLevel.PROCESS_ISOLATED`（默认，既有 `PiProcessEngine`、`AcpContainerEngine` 及方案 B 均属此类）→ 对应 `StopProofKind.PROCESS_TREE_EXITED`；
- `IsolationLevel.SHARED_TRUSTED_PROCESS`（仅 `pi-sdk@1.5.2` 显式 opt-in）→ 对应 `StopProofKind.SESSION_QUIESCED`。

任何未显式允许 `SHARED_TRUSTED_PROCESS` 的发布定义、或包含写工具/扩展/强限时独立强杀需求的任务，准入阶段即 fail-closed 拒绝。

### 8.2 对应 `ExternalEngineExecutor` 4 阶段的诚实停止语义

| `CancelStage` | 共享 SDK 宿主行为 | 返回值语义 |
|---|---|---|
| `ABORT` | 向目标 `a.sock` 发送 `cancel`，触发目标 `AgentSession.abort()` 与信号中断 | 仅当已提前完成全部核验时返 `true`，否则返 `false` |
| `CLOSE_INPUT` | 关闭目标会话 `a.sock` 写入并调用 `slot/close` | 若目标会话已完成全部交叉核验则返 `true`，否则返 `false` |
| `TERMINATE` | **宿主侧强断流**：立即撤销该 Run 的 `RunModelProxy.Grant`、关闭 `EngineToolServer`、关闭该会话全部 `EngineSocketRelay`，等待 `slot/close` 回执并核验 `SESSION_QUIESCED` 证据清单，删除会话短目录 | 仅当以下 **6 项交叉证据全部成立** 且 CAS 释放槽位成功时返 `true` |
| `KILL` | **绝不因终止 A 而强杀正在跑 B 的宿主**。确保 A 的 `Grant`/工具/relay 已 100% 撤销切断（外部副作用通道归零），将 A 槽位标记 `QUARANTINED`，发送 `host/drain` 禁止新准入并等待 B 自然结束后重建容器 | **若 A 仍未满足 `SESSION_QUIESCED`，必须诚实返回 `false`**（使 `ExternalEngineExecutor` 真实记录 `STOP_FAILED`，严禁伪报清理成功） |

**`SESSION_QUIESCED` 强制交叉证据清单（Java + 宿主双边核对，缺一不可）：**
1. Java `RunModelProxy.Grant` 已撤销且 `grant.inFlight() == false`；
2. Java `EngineToolServer` 已关闭且 `EngineToolCalls.hasDanglingCalls() == false`；
3. 会话专属 `EngineSocketRelay`（`m.sock`/`t.sock`）全部关闭且活跃连接数为 0；
4. 宿主 `slot/close` / `slot/status` 返回精确匹配的 `(hostGeneration, physicalSessionId, leaseGeneration)`，`disposed == true`、session-owned timer/listener 归零、拒绝一切新命令；
5. 会话短目录在宿主删净（`NOFOLLOW_LINKS` 核验不存在）；
6. 宿主 `host/status` 仍健康、非 `poisoned` 且无额外子进程产生（`docker top` / `/proc` 核对无逃逸子进程）。

### 8.3 宿主级灾难故障与 Java 重启

- **事件循环卡死 / 宿主 OOM / 容器崩溃 / 安全边界破坏**：宿主级强杀影响当前宿主全部活跃槽位；Java 按 `agent_engine_session_lease` 逐 Run 归因失败（例如 OOM 走 `EXECUTION_ENGINE_OOM`，受 Phase 1 `RecoveryDecisions` 最多 1 次退避上限约束），绝不将邻居任务误报成功。
- **Java 重启或失联**：绝不推定 Node 内会话已消失；重启后先通过 `host/status` 与 `slot/status` 核对原 `physicalSessionId`。若 `Grant` 已丢失或状态无法证实 `isProvenSideEffectFree`，标记宿主 `DRAINING`/隔离重建，按平台原恢复策略与 `UNKNOWN` 阻断规则处理，严禁自动重发 prompt。

---

## 9. 资源限额、Unix Socket 路径预算与容器校验

### 9.1 103 字节 Unix Socket 路径精确预算（必守硬约束）

Linux `sun_path` 上限 108 字节，工程既有校验（`PiObservationCollector.java`）硬限 UTF-8 `<= 103` 字节。共享宿主下每个会话需挂载独立通道，**严禁在子路径中拼接完整 36 字符 UUID**。规定固定短路径规范：

- 宿主机根目录：`<poolRoot>`（部署强制 `<= 48` 字节，如 `/var/lib/sa-pool`）；
- 宿主目录：`<poolRoot>/h-<8hex>`（`+11` 字节，其中 `<8hex>` 为 `hostGeneration` 映射的短唯一目录名，容器内挂载为 `/slot`）；
- 控制面 socket：`<poolRoot>/h-<8hex>/c.sock`（`+7` 字节）；
- 会话通道目录：`<poolRoot>/h-<8hex>/s<slotId>-<4hex>/`（`+10` 字节，每轮新分配递增/随机 4 位 hex 避免旧连接串用）；
- 会话 socket：`a.sock`（数据面）、`m.sock`（模型代理）、`t.sock`（工具代理，均 `+7` 字节）。
- **最坏总路径长度**：`48 + 11 + 10 + 7 = 76` 字节（容器内仅 `/slot/s0-0001/m.sock` = 20 字节），远低于 103 字节硬上限。

### 9.2 容器独立 `verify()` 与资源水位

- **绝不修改既有 `PiResidentPool.verify()` 的硬编码断言**（`512MiB` / `PidsLimit=32` / `NanoCpus=1e9` / `census==3`）。新两级池持有独立的容器规格配置与 `verify()` 校验集：
  - 容器仍强制 `--network none --read-only --cap-drop ALL --security-opt no-new-privileges:true --init`；
  - 内存、CPU、`nofile` 与 `--pids-limit` 须在 P0/P5 实测双会话峰值 RSS + V8 heap + 原生 buffer + 多 relay FD 后冻结，不拍脑袋翻倍；
  - 宿主内部维护 RSS/heap 高水位阈值：超水位立即停止新准入并进入 `DRAINING`，避免单会话膨胀触发整个容器 OOM 连累邻居；
  - 空闲回收仅在宿主全部槽位 `IDLE` 且无未确认 lease 时开始计时；最大任务数与最大存活时间到期先 `DRAINING`，不强杀活跃任务。

---

## 10. 观测、计量与运维兼容

- **计量唯一来源**：模型 Token / 费用 / `finishReason` / 上游状态码一律以宿主 `RunModelProxy`（`ProxyModelAccounting` + `ProxyDiagnostics`）为准；工具调用以 Worker `EngineToolCalls` 为准。**不再把 Pi 私有上报扩展（`PiObservationCollector`）迁移到 SDK 宿主**，从根本上消除重复计费与扩展漏报风险。
- **过程观测**：通过数据面 `observation` 帧转发有界、脱敏的 `AcpSafeObservation` v1（关联 `run_id`, `execution_epoch`, `host_generation`, `physical_session_id`, `lease_generation`），不含 prompt 正文、文件内容或任何凭据；观测异常保持非干扰，不改变业务结果。
- **运维与空闲部署判断**：新增独立的新模式检查分支，绝不放宽旧单进程模式的断言。判定部署“安全空闲”必须联合核对两套池的活跃 Run、未清理 `agent_engine_session_lease`、`QUARANTINED` 槽位及 `UNKNOWN` 工具账本，不能仅靠容器数或 PID 数判断。

---

## 11. 分阶段实施计划与代码变更落点

| 阶段 | 核心内容 | 通过门禁（未过不得进入下一阶段） |
|---|---|---|
| **P0 门禁审查与三方案基准** | ① 冻结 SPI 隔离等级与停止契约；② 审计 Pi 1.5.2 真实安装产物全局可变状态；③ 统计目标业务严格信任分区并发命中率；④ 同机跑真实 `Pi 1.5.2` + 假 HTTP provider 的**方案 A / 方案 B（单容器多进程）/ 方案 C（单进程双 SDK）**实测对比 | 书面拍板 Go/No-Go：**仅当方案 C 相对方案 B 具有决定性不可替代收益且无不可解共享状态时才进入 P1；否则转用方案 B 并复用第 6.2 节两级池模型** |
| **P1 SDK 宿主核心** | 实现固定受信任 `ResourceLoader`、每会话配置/工具闭包/取消信号管理、双假 HTTP provider 原生 `streamSimple()` 并发与 `dispose()` 清理 | A01–A06、A13 离线全绿，零全局状态泄漏 |
| **P2 双通道协议** | 实现 `host_control_v1`（`c.sock`）+ 逐会话数据面（`a.sock`）、103 字节短路径规范、1 MiB 帧与队列背压、幂等接受与四重结算对接 | A07、A10、A24 全绿，与 `AcpBridgeProtocol` / `AcpSettlementVerifier` 对齐 |
| **P3 Java 两级池与适配** | 实现 `IsolationLevel`/`StopProofKind`、增量 Flyway 迁移（`agent_engine_host/session_slot/session_lease`）、`EngineHostPool`、`PiSdkEngine`（复用 `RunModelProxy` + `EngineToolServer` + `AcpSettlementVerifier`）、opt-in 配置（默认关闭） | A11、A12、A14、A16、A18、A20 在 H2 与独立 MySQL 8.4 fixture 均通过；`check-backend-packages.py` 与 Spotless 0 违规 |
| **P4 Linux 容器实机验证** | 锁定镜像打包、真实 Docker `--network none --read-only` 通道、多会话 `EngineSocketRelay`、独立 `verify()` 与跨会话撤权清理 | A08、A09、A15、A17、A19、A21 在真实 Linux 容器环境全绿 |
| **P5 容量、噪声邻居与长稳** | 1000 次反复创建/销毁压测、大载荷噪声邻居 TTFT/cancel 抖动测试、故障注入与内存斜率复核 | A22、A23 达标，无持续内存/FD/listener 泄漏 |
| **P6 候选交接** | 固定 JAR/镜像/迁移/配置摘要与安全切换手册，保持 `enabled=false` | 不修改既有发布定义，由后续独立指令决定灰度范围 |

### 11.1 拟定代码变更位置（按现状校准，均尚未创建）

| 位置 | 职责 |
|---|---|
| `integrations/pi/sdk-host/session-context.mjs` | 构造单会话 Pi 1.5.2 SDK 实例、显式设置、工具闭包、取消信号与 `dispose()` 证据汇总 |
| `integrations/pi/sdk-host/session-registry.mjs` | 槽位状态机、`(physicalSessionId, leaseGeneration)` 幂等、逐会话/总队列背压 |
| `integrations/pi/sdk-host/control-server.mjs` | `host_control_v1`（`c.sock`）宿主控制协议与逐会话 `a.sock` 生命周期管理 |
| `integrations/pi/sdk-host/host-main.mjs` | 受信任容器入口、环境变量冻结、RSS 水位监控与 `drain` 收尾 |
| `integrations/pi/sdk-host/*.test.mjs` | 含双本地假 HTTP provider 原生 `streamSimple()` 测试、不合作工具与噪声邻居测试 |
| `domain/execution/AgentRuntime.java` / `ExecutionEngine.java` | 窄化新增 `IsolationLevel` 与 `StopProofKind`（默认 `PROCESS_ISOLATED`，完全向后兼容） |
| `worker/engine/EngineHostPool.java` / `EngineHostTransport.java` | 引擎无关两级宿主/槽位池（`agent_engine_host/session_slot/session_lease`），同时适配方案 B/C |
| `worker/engine/PiSdkEngine.java` | `ExecutionEngine` 适配，直接复用 `RunModelProxy`、`EngineToolServer`、`AcpBridgeProtocol`、`AcpSettlementVerifier` |
| `bootstrap/engine/PiSdkEngineConfiguration.java` | `@EnabledRole("worker")`，默认关闭，强校验版本锁定白名单与路径长度预算 |
| `src/main/resources/db/migration/` | 实施时按最高版本顺延的增量迁移（不改历史 checksum、不用 repair） |

---

## 12. 验收矩阵（24 项）

| 编号 | 场景 | 必须证明 |
|---|---|---|
| A01 | 同 PID 双会话 | 两个执行区间真实重叠，而非串行切换 |
| A02 | 历史与结果隔离 | A/B 上下文、输出、`segmentText` 分段、工具结果互不混入 |
| A03 | 原生 SDK HTTP 路径 | **不替换 `streamFunction`**，双本地假 HTTP provider 的模型、单 Run token、取消信号与 SSE 准确路由 |
| A04 | 工具授权与跨槽撤权 | 同名工具不同权限；跨会话 token、未授权工具被 `EngineToolServer` 与宿主双保险拒绝 |
| A05 | 禁用隐式发现 | 存在诱饵 `~/.pi`、项目扩展、环境变量凭据时均未被读取或触发后台模型调用 |
| A06 | 单会话重入拒绝 | 同会话并发第二条 prompt 被拒绝，邻居会话不受影响 |
| A07 | 重复接受与断线幂等 | `slot/prepare` 与 `start` 重复投递或响应丢失不增加模型请求次数 |
| A08 | 独立取消 | 取消 A（含在途模型流/在途工具/输出阻塞）后 B 正常完成，A 撤销 `Grant`/工具/relay 后零新计费与工具请求 |
| A09 | 不合作工具取消 | 不强杀 B、不伪报清理成功；诚实触发 `STOP_FAILED`、隔离 A 槽并 `host/drain`，无副作用重放 |
| A10 | 慢消费者与超大帧 | 逐会话 1 MiB 帧与队列背压生效，A 阻塞时不拖死控制面 `c.sock` 与 B |
| A11 | 双 Worker SQL 争抢 | H2 + 独立 MySQL 8.4 验证同一槽/Run 唯一所有权、`tenant→client→entity` 锁序与 CAS |
| A12 | 完成/取消/过期竞态 | 终态不被旧回调覆盖，旧 `leaseGeneration` 无法释放或关闭新任务 |
| A13 | 槽位安全复用 | A 释放后同槽新任务 C 不含 A 的历史、文件、短目录、token、listener 或闭包状态 |
| A14 | Java 重启核对 | 不推定会话消失；通过 `host/status` + `slot/status` 核对，不明状态隔离重建且不盲重放 |
| A15 | 宿主崩溃或 OOM | 受影响的全部活跃 Run 均可精确追溯并走 `RecoveryDecisions`（OOM 上限 1 次），绝不误报成功 |
| A16 | 宿主 drain | `DRAINING` 停止新准入，活跃任务自然收尾；到期/高水位不直接杀健康任务 |
| A17 | 逃逸子进程/异常状态 | 容器内发现非预期进程或 `poisoned` 立即隔离宿主，不靠健康检查重新开放槽位 |
| A18 | 结果校验与业务恢复 | 原结果 Schema、期限、重试上限、发布门禁与 `UNKNOWN` 阻断规则完全保持 |
| A19 | 宿主代理计费与非干扰观测 | 逐 Run 用量完全由 `RunModelProxy` 准确入账无串单/双计；`AcpSafeObservation` 故障不影响任务结果 |
| A20 | 旧模式零回归 | 既有单槽 `PiResidentPool`、`verify()` 硬编码断言、`PiProcessEngine` 及 `AcpContainerEngine` 全量回归通过 |
| A21 | 空闲部署判定 | 常驻空闲宿主可存活，但存在活跃/`QUARANTINED`/未确认 lease 时绝不误判为空闲 |
| A22 | 长稳与资源压测 | 1000 次创建/销毁基线下的启动延迟、吞吐、峰值 RSS、heap/FD/listener 斜率与取消延迟均可复查 |
| **A23** | **单事件循环噪声邻居** | **会话 A 处理 64 KiB JSON 工具返回与高频 SSE 时，实测会话 B 的 TTFT 抖动与 cancel P99 延迟在阈值内** |
| **A24** | **四重结算防伪造与零副作用证明** | **宿主 `ProxyDiagnostics` 拦截伪造 `end_turn`、`length→MODEL_OUTPUT_LIMIT`；仅 `unsent + requestOrdinal==0 + toolCount==0` 构成零副作用铁证，`unknown`/`submitted` 严禁重放** |

---

## 13. P0 三方案对比基准与候选交接材料

在 P0 阶段即使用相同输入、工具响应、模拟模型延迟与容器限额完成三方对比，**作为是否立项方案 C 的唯一客观依据**：

| 方案 | 隔离与停止等级 | 引擎覆盖面 | 重点观测指标 |
|---|---|---|---|
| **A：单容器单任务进程** | `PROCESS_ISOLATED` / 独立强杀 | 全引擎 | 兼容基线 |
| **B：单容器双任务进程组** | `PROCESS_ISOLATED` / 独立 `SIGKILL` | **5 家 ACP CLI 通用** | 验证不牺牲进程隔离即可获得的并发收益与额外 RSS 成本 |
| **C：单容器单宿主双 Pi SDK Session** | `SHARED_TRUSTED_PROCESS` / `SESSION_QUIESCED` | 仅 Pi 1.5.2 | 验证相对方案 B 的净 RSS/冷启收益是否足以覆盖共享故障域、噪声邻居抖动与维护代价 |

所有指标（首任务/后续任务准入到首输出、完成 P50/P95/P99、峰值 RSS、CPU、cancel 延迟、噪声邻居抖动、故障波及面）必须来自真实 `Pi 1.5.2` + 本地假 HTTP provider 的同机实测，不得引用离线内存流 PoC 耗时。

若通过 P0 并走完 P1–P6，候选交接须附带：代码提交、SDK/镜像/宿主摘要、增量迁移说明、信任分区与权限快照、A01–A24 完整回执、旧模式保留方式与安全空闲切换步骤；默认保持 `enabled=false`，严禁覆盖旧发布定义或跨模式盲重放。

---

## 14. 审阅问题闭环状态与待拍板项

| # | 原审阅挑战问题 | v2 修订状态 |
|---|---|---|
| 1 | SPI 进程隔离保证如何演进？哪些旧定义拒绝共享模式？ | **已收口（第 8.1 节）**：引入显式 `IsolationLevel`（默认 `PROCESS_ISOLATED`），旧定义及写工具/扩展/强强杀任务准入即 fail-closed 拒绝。 |
| 2 | `SESSION_QUIESCED` 证据是否足够？哪些情况只能隔离？ | **已收口（第 8.2 节）**：给出 6 项 Java + 宿主交叉证据清单，少任一项或停止超时一律隔离槽位 + `host/drain` + 诚实返回 `false`（`STOP_FAILED`）。 |
| 3 | 无法独立强杀是否被产品接受？否则直接选方案 B？ | **待 P0 产品拍板 + 实测门禁（第 1.1、13 节）**：若不接受或方案 C 相对方案 B 无决定性收益，直接转方案 B。 |
| 4 | 新表与现有回执如何对接，是否双权威？ | **已收口（第 6.1、6.2 节）**：新表严格限定为物理宿主/槽位租约账本，与 `DurableStore.fenced()` 同事务、`tenant→client→entity` 锁序，无双权威，且方案 B/C 通用。 |
| 5 | Pi 1.5.2 SDK 是否还有进程级共享可变状态？ | **已前移至 P0 阻断审计（第 2.2、5 节）**：要求审计 1.5.2 真实产物并用双假 HTTP provider 走原生 `streamSimple()` 实测验证。 |
| 6 | Java 故障、Node 仍活跃时如何处理不重放？ | **已收口（第 6.3、8.3 节）**：重启核对 `host/status` + `slot/status`，非 `isProvenSideEffectFree` 严禁重放，走原恢复策略与 `UNKNOWN` 阻断。 |
| 7 | 原 Pi 上报扩展迁到 SDK 模式是否遗漏上下文？ | **已收口（第 3、10 节）**：彻底废弃迁移旧 Pi 私有上报扩展，统一复用宿主 `RunModelProxy` 计量 + `AcpSafeObservation` + `AcpSettlementVerifier` 四重结算。 |
| 8 | 真实内存节省能否覆盖复杂度与共享故障域代价？ | **待 P0 量化裁决（第 1.1、13 节）**：以三方案同机实测数据 + 严格信任分区并发命中率作为 Go/No-Go 依据。 |

---

## 15. 后续实现边界

本文为修订版评审草案，不代表批准实施或上线。后续启动任何 P0 验证或开发时，应保持原有任务和失败历史不变，不得因本方案修改 Stock/共享数据库维护、Nginx/DNS、现有 PR 策略和隔离记录，也不得扩大业务、工具或模型权限。


## 历史结论与当前开发边界

本稿为被否决的 P0 研究方案。P0 的 B/C 实验模式与后续独立进程容器池“方案 B”不是同一命名空间；NO_GO_BOTH 不因后续方案 B 开发验收而改写。后续默认关闭候选的本地隔离验收不构成旧方案复活或生产启用授权。原稿完整字节已归档并记录 SHA256。
