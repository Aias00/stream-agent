# Stream Agent 通用化与多引擎自愈改造方案（代码级设计）

> **基线状态**：基于 `/Volumes/data/stream-agent` 收敛后的 `main` 基线 `ae1bc9a`（含 `deployed-baseline-20261119`、`951198e` Arco 前端、`16169ea` Pi/ACP 常驻池、`8aeba47` V122–V126 通用平台、`3c4017b` 文档对齐及 `cef4be6` 拆分重构），当前数据库最高迁移版本为 `V126__context_reference_owners.sql`，后续增量迁移自 `V127` 起顺延。

---

## 1. 改造目标与核心原则

本次改造围绕两个紧耦合的直接诉求展开，**顺手将原本特化于 PR 审阅与 Pi 1.5.2 的逻辑抽为平台通用机制**，避免二次返工：

1. **补齐 PR 审阅的最后两块自愈短板**：修复外部引擎瞬态故障（`EXECUTION_ENGINE_*`）被直接打入 `RECOVERY_BLOCKED` 的断层，并将只读外部交付对账接入自动化退避自愈，减少人工介入。
2. **打通多 CLI 编码 Agent 与非 PR 业务接入通道**：以 `Aias00/acpx`（`feat/ato-client-reliability`）中立底座 + 极薄容器桥接器替代 `PiRpcProtocol` 硬绑定，把 `RunModelProxy` 扩展为多协议代理，把 `EngineToolCalls` 从 Git 4 工具硬编码中解放为通用只读工具桥，并清理核心层最后一处 `domain.review` 反向依赖。

**强制遵守的既有架构红线**（通过 [`scripts/check-backend-packages.py`](../scripts/check-backend-packages.py) 检验）：
- 6 层依赖方向不变：`domain` / `infrastructure` 不依赖 `gateway` / `runtime` / `worker`；三个角色互不直接依赖。
- 单执行权威不变：一切执行仍收敛在 `DurableStore`（`agent_run` / `agent_run_attempt`）与 `RunWorker` 租约/Epoch Fencing，不引入第二套队列或状态机。
- 副作用安全不变：**任何不确定外部写（`UNKNOWN`）严禁自动重发**；自动对账仅限纯只读查证，查无唯一精确回执仍挂起人工处理。
- 锁序不变：所有跨层资源与交付清理/对账均遵守 `tenant -> client -> entity` 锁序并使用 `FOR UPDATE SKIP LOCKED`。

```mermaid
flowchart TB
    subgraph Core["Stream Agent 平台通用层（零业务硬编码）"]
        Rec["M1: 通用引擎恢复策略对齐\nRecoveryDecisions + 业务窄化"]
        Recon["M2: 通用外部交付只读对账 SPI\nDeliveryReconciler + 有界退避"]
        ToolBridge["M3: 通用只读工具桥\nEngineToolCalls + WorkerEngineTools"]
        Proxy["M4: 多协议无密钥模型代理\nRunModelProxy + ProxyUsageParser"]
        AcpEng["M5: 通用容器 ACP 引擎\nAcpContainerEngine + AcpBridgeProtocol"]
        Decouple["M6: 去审阅耦合与声明式配置\nSnapshotVirtualDiffProvider + 声明式保留/调度 + SDK"]
    end

    subgraph Container["隔离容器（按引擎分区常驻池）"]
        Bridge["Stream Agent 容器桥接器 (~120行)\nUnix Socket NDJSON <-> createAcpRuntime()"]
        ACPX["Aias00/acpx (feat/ato-client-reliability)\n中立 ACP v1 客户端: Assurance + SafeObservation"]
        CLIs["版本锁定 CLI + ACP Peer\nPi / OpenCode / Codex / Claude Code / Gemini CLI"]
    end

    AcpEng <-->|"Unix Socket NDJSON (1MiB 帧 / 2MiB 背压)"| Bridge
    Bridge <-->|"进程内 API (oneshot + memory store + fail-closed)"| ACPX
    ACPX <-->|"ACP v1 stdio (无 npx 回退)"| CLIs
    CLIs -->|"无密钥一次性 Token"| Proxy
    CLIs -->|"只读 MCP over Unix Socket"| ToolBridge
    Rec --> AcpEng
    Recon --> Core
```

---

## 2. 模块一：外部引擎故障恢复策略对齐（消除 `EXECUTION_ENGINE_*` 断层）

### 2.1 问题定位
- [`RecoveryDecisions.java`](../src/main/java/org/streamagent/domain/execution/RecoveryDecisions.java) 已将 `EXECUTION_ENGINE_STARTUP`、`EXECUTION_ENGINE_EXITED`、`EXECUTION_ENGINE_OOM`、`EXECUTION_ENGINE_BACKPRESSURE` 归类为 `TRANSIENT_INFRASTRUCTURE` / `CAPACITY_DEFERRED`。
- 但 [`ReviewRecovery.java`](../src/main/java/org/streamagent/domain/review/ReviewRecovery.java) 仍维护了一份旧硬编码白名单 `CODES`，**缺少全部 `EXECUTION_ENGINE_*` 错误码**；`!CODES.contains(code)` 会把未在租约层原地重启兜住的 Pi/ACP 容器失败直接以 0 次重试打入 `RECOVERY_BLOCKED`。

### 2.2 通用化设计
将“哪些平台/引擎错误码允许创建后继 Task”的默认分类收口到 `RecoveryDecisions`，业务适配器仅叠加**业务级收窄策略**（如尝试上限、OOM 专项上限、业务 deadline、外部写副作用检查）。

#### A. `domain/execution/RecoveryDecisions.java` 增强
1. 新增显式后继重试基线判定方法（纯函数，无 IO）：
   - `platformAllowsSuccessor(Failure failure)`：
     - 允许：`TRANSIENT_INFRASTRUCTURE`、`CAPACITY_DEFERRED`、`CANCELLED_DEADLINE`（仅超时类：`TASK_DEADLINE_EXCEEDED` / `MODEL_CAPACITY_WAIT_EXPIRED` / `MODEL_GENERATION_TIMEOUT` / `EXECUTION_ENGINE_DEADLINE`，不含人工取消）、`INVALID_INPUT_RESULT`（仅 `RESULT_SCHEMA_INVALID`，不含 `EXECUTION_ENGINE_PROTOCOL` / `CONTEXT_RESOURCE_DELETED` / `MODEL_REQUEST_REJECTED`）；
     - 永不允许：`PERMISSION_REVOKED`、`PERMANENT_EXECUTION`、`UNKNOWN_EXTERNAL_EFFECT`、`OPERATOR_ATTENTION`。
   - `recommendedSuccessorCeiling(Failure failure, int businessCeiling)`：对 `EXECUTION_ENGINE_OOM` 将后继自动重试上限收紧为 `Math.min(businessCeiling, 1)`，防止同一大输入循环触发 OOM。
2. 明确维持 `EXECUTION_ENGINE_PROTOCOL` 不进入自动重试、`EXECUTION_ENGINE_EXTENSION` 为 `PERMANENT_EXECUTION`、`EXECUTION_ENGINE_STOP_FAILED` 为 `OPERATOR_ATTENTION`。

#### B. `domain/review/ReviewRecovery.java` 改造
- 移除过时的 `CODES` 穷举列表；保留 `PERMANENT` 作为显式拒绝集合，使用 `RecoveryDecisions.forCode(code)`、`platformAllowsSuccessor(failure)` 与 `recommendedSuccessorCeiling(failure, DELAYS.length)` 判定后继策略，并传入 `tasks.recoveryDecision(p, taskId, !blocked, retries, ceiling, due, effects)`。
- **核心安全前提保持不变**：仍检查 `store.noUncertain(repo, number)`（只要存在未知外部写，`effects = Effects.UNKNOWN`，强制 `RECONCILE / retryEligible=false`）、WorkItem `deadline` 与 4 档退避 `[30s, 2m, 10m, 30m]`；未知业务错误码仍落 `OPERATOR_ATTENTION` 并阻断。

---

## 3. 模块二：通用外部交付只读自动对账（抽自 `ReviewPublisher.reconcile()`）

### 3.1 问题定位
- [`ReviewPublisher.java`](../src/main/java/org/streamagent/domain/review/ReviewPublisher.java) 已实现纯只读、强校验的 `reconcile()`，但 [`ReviewScheduleBridge.java`](../src/main/java/org/streamagent/domain/review/ReviewScheduleBridge.java) 从未自动调用它；一旦产生 `UNKNOWN`/`SUBMITTING`，该 PR 会永久阻塞直到人工介入。
- 平台级 [`TaskDeliveryTools.java`](../src/main/java/org/streamagent/domain/access/TaskDeliveryTools.java)（`V77__task_delivery_tools.sql`）已存在 `agent_delivery_tool_call` 账本，应将自动只读对账抽为通用机制，避免后续新业务重复实现。

### 3.2 通用化设计

#### A. 增量迁移：`V127__delivery_reconciliation.sql`（纯增量，不修改 `V77`）
```sql
CREATE TABLE agent_delivery_reconciliation (
    operation_id VARCHAR(36) PRIMARY KEY,
    client_id VARCHAR(64) NOT NULL,
    tool_key VARCHAR(100) NOT NULL,
    state VARCHAR(32) NOT NULL,              -- PENDING | RECONCILED | HELD | EXHAUSTED
    attempts INT NOT NULL DEFAULT 0,
    max_attempts INT NOT NULL DEFAULT 3,
    next_check_at BIGINT NOT NULL,
    last_code VARCHAR(64),
    hold_reason VARCHAR(64),
    lease_owner VARCHAR(128),
    lease_until BIGINT NOT NULL DEFAULT 0,
    created_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL,
    FOREIGN KEY (operation_id) REFERENCES agent_delivery_tool_call(operation_id)
);
CREATE INDEX idx_delivery_recon_due
    ON agent_delivery_reconciliation (state, next_check_at, operation_id);
```

#### B. 平台级 SPI（`org.streamagent.domain.access`）
1. **`DeliveryReconciler`**（可信部署态 Spring Bean，禁止 HTTP 注册）：
   - `toolKey()`：如 `"github_review_submit@1"`；
   - `reconcile(Context ctx)`：纯只读外部查证，返回密封 `Outcome`：
     - `Matched(JsonNode receiptJson)`：外部唯一精确匹配到真实回执；
     - `NotFound(String code)`：全量查证未找到，绝不自动重发；
     - `RetryLater(String code)`：外部暂不可用（5xx/超时/限流），延迟退避再查；
     - `Hold(String code)`：隔离/多条匹配/身份不符/分页不完整，立即转 `HELD` 停止自动对账。
   - 可选 `onMatched(Context ctx, JsonNode receiptJson)`（在同事务内同步更新业务侧交付回执表，例如 `agent_review_delivery`）。
2. **`DeliveryReconciliations`**（注册表 + 事务状态推进）：
   - 启动校验不重复 `toolKey()`；
   - 固定退避序列 `[120_000, 300_000, 900_000]`（2m / 5m / 15m，默认 `max_attempts = 3`）；
   - `enqueue(String operationId, String clientId, String toolKey)`：幂等入队（已存在不覆盖 `RECONCILED`/`HELD`），初始冷却 `next_check_at = now + 120_000`；
   - `markReconciled(String operationId)`：当业务手动 `reconcile()` 或正常 `receipt()` 完成时同步闭环；
   - `sweep(String workerId)`：跳过 `created_at <= store.executionFloor()` 历史数据（保护历史导入与 630/631 记录）；短事务 `FOR UPDATE SKIP LOCKED` 领取租约（`lease_until = now + 30_000`）→ 释放事务执行只读外部查询 → 短事务校验 `lease_owner` 落库 `Outcome`。
3. **Worker 定时维护器：`DeliveryReconciliationMaintenance`**（`worker/execution`，`@EnabledRole("worker")`）：
   - 开关：`agent.delivery.reconciliation.enabled=${AGENT_DELIVERY_RECONCILIATION_ENABLED:false}`（默认关闭，灰度开启）；
   - 周期：`agent.delivery.reconciliation.delay-ms=${AGENT_DELIVERY_RECONCILIATION_DELAY_MS:30000}`，注册 Micrometer 计数器（`scanned` / `reconciled` / `deferred` / `held` / `exhausted` / `failed`）。

#### C. PR 审阅适配器实现：`ReviewDeliveryReconciler`（`domain/review`）
- 实现 `DeliveryReconciler`，`toolKey() = "github_review_submit@1"`；
- 复用 `ReviewPublisher` 的只读查询与 `matches()` 精确匹配校验：
  - 若 `agent_review_delivery` 缺失 / 已 `PUBLISHED` → 闭环或 `Hold`；
  - 若存在 `agent_review_delivery_hold` 或 `import_id != null` → 立即 `Hold("REVIEW_INTENT_QUARANTINED")`；
  - 若 `actor` 不匹配 / 多条匹配 / 分页不完整 → `Hold(...)`；
  - 若 GitHub 5xx/超时/限流 → `RetryLater(...)`；
  - 若全量扫描命中 0 条 → `NotFound("REVIEW_REMOTE_NOT_FOUND")`（3 次后 `EXHAUSTED` 升级人工，绝不重发 POST）；
  - 若唯一精确匹配 → `Matched(receipt)`，并在 `onMatched` 事务内原子更新 `agent_review_delivery` 为 `PUBLISHED`、写 `PUBLICATION_RECEIPT` 审计日志，自动解除该 PR 的 `noUncertain()` 阻塞。

---

## 4. 模块三：打破工具桥与资源快照的 PR 硬编码

### 4.1 泛化 `EngineToolCalls` / `WorkerEngineTools`（从 Git 4 工具 → 通用只读工具桥）

#### 当前硬编码位置（共 5 处）
1. [`EngineToolCalls.java`](../src/main/java/org/streamagent/domain/execution/EngineToolCalls.java)：硬校验 `RESOURCE_READS.containsAll(definitions.keySet())`；
2. [`WorkerEngineTools.java`](../src/main/java/org/streamagent/worker/engine/WorkerEngineTools.java)：硬校验 `RESOURCE_READS.containsAll(names)`；
3. [`RunModelProxy.java`](../src/main/java/org/streamagent/worker/engine/RunModelProxy.java)：`grant()` 硬校验 `RESOURCE_READS.containsAll(tools.keySet())`；
4. [`PiProcessEngine.java`](../src/main/java/org/streamagent/worker/engine/PiProcessEngine.java)：硬校验 `RESOURCE_READS.containsAll(names)`；
5. [`PiRpcProtocol.java`](../src/main/java/org/streamagent/worker/engine/PiRpcProtocol.java)：硬校验 `RESOURCE_READS.containsAll(allowedTools)`（Phase 3 移除 `PiRpcProtocol` 后一并消除）。

#### 改造设计（Phase 2 实施）
- 引入 `EngineToolPolicy`（`domain/execution`），默认 `resource-only` 兼容现状，支持配置 `agent.execution.engines.tool-mode=read-only-registered` 放行当前能力冻结白名单内全部只读注册工具（`definition.writes() == false`，含 `mcp_*` 只读 HTTP MCP 工具与 `knowledge_search`）；
- 同步解除 `RunModelProxy.grant()`、`WorkerEngineTools`、`EngineToolCalls` 的硬编码限制；
- 新增通用非 Git 附件只读浏览工具（`context_resource_read` / `context_resource_search`），使非 PR 业务的大文档/JSON/日志附件也可按游标分页阅读。

### 4.2 剥离 `ResourceSnapshots.java` 最后一处 `domain.review` 反向依赖（Phase 1 实施）

- 在 `org.streamagent.domain.resources` 新增 `SnapshotVirtualDiffProvider` SPI：
  ```java
  public interface SnapshotVirtualDiffProvider {
      String virtualPath();
      VersionedResourceProvider.DiffPage readPage(
              String baseId, String headId, int offset, int maxChars, Runnable guard);
  }
  ```
- [`ResourceSnapshots.java`](../src/main/java/org/streamagent/domain/resources/ResourceSnapshots.java) 新增接收 `List<SnapshotVirtualDiffProvider>` 的构造器（保留原有 6 参构造器兼容既有测试），`diff()` 委托给注册的 Provider；重复 `virtualPath()` 启动失败。
- 在 `org.streamagent.domain.review` 新增 `ReviewDiscussionVirtualDiffProvider`（受 `agent.api.review-business-enabled=true` 控制），承接原 `review-discussion` 的 SQL 查询与 `discussion_sha256` 校验。
- 在 [`scripts/check-backend-packages.py`](../scripts/check-backend-packages.py) 追加静态门禁：禁止 `domain.resources`、`domain.access`、`domain.execution`、`domain.context`、`domain.conversation`、`domain.model`、`domain.tools`、`domain.routing`、`infrastructure`、`runtime`、`worker` 任何文件引用 `org.streamagent.domain.review.`。

---

## 5. 模块四：多协议 `RunModelProxy` 与多 CLI 引擎通用化（对接 `Aias00/acpx`）

### 5.1 多协议 `RunModelProxy` 与 `ProxyUsageParser` 扩展（Phase 2 实施）

| `ProxyProtocol` 枚举 | 容器侧本地路径 | 上游转发后缀 | 宿主侧鉴权注入 | `ProxyUsageParser` 计量字段 |
| --- | --- | --- | --- | --- |
| `OPENAI_CHAT` | `/v1/chat/completions` | `/chat/completions` | `Authorization: Bearer <key>` | `usage.{prompt_tokens, completion_tokens, prompt_tokens_details.cached_tokens}` |
| `OPENAI_RESPONSES` | `/v1/responses` | `/responses` | `Authorization: Bearer <key>` | `response.completed.response.usage.{input_tokens, output_tokens, input_tokens_details.cached_tokens}` |
| `ANTHROPIC_MESSAGES` | `/v1/messages` | `/messages` | `x-api-key: <key>` + 白名单 `anthropic-version` | `message_start.message.usage.{input_tokens, cache_creation_input_tokens, cache_read_input_tokens}` + `message_delta.usage.output_tokens` |
| `GEMINI_GENERATE` | `/v1beta/models/{m}:streamGenerateContent` | `/models/{m}:streamGenerateContent` | `x-goog-api-key: <key>` | `usageMetadata.{promptTokenCount, candidatesTokenCount, cachedContentTokenCount}` |

### 5.2 基于 `Aias00/acpx`（`feat/ato-client-reliability`）的四重权威结算与集成架构（Phase 3 实施）

直接复用 `Aias00/acpx` 已实现的 `createAcpRuntime()`、`mode: "oneshot"`、`AcpTurnAssurance`、`AcpSafeObservation` v1、`getCapabilityEvidence()`、`AcpControlAuthority`、`fs: false`、`terminal: false`、`agentProcessEnvAllow: []` 与 `ACPX_MAX_ACP_MESSAGE_BYTES`，**保持 `acpx` 完全中立**：

1. **`Aias00/acpx` 上仅补 4 项轻量中立增强**：
   - `createMemorySessionStore()`（导出于 `acpx/runtime`，实现零磁盘会话残留）；
   - `AcpRuntimeOptions.maxMessageBytes?: number`（运行时显式锁定 1 MiB，保留 `detailCode: "ACP_MESSAGE_LIMIT_EXCEEDED"`）；
   - `createAgentRegistry({ allowPackageExecFallback?: boolean })`（离线容器设为 `false`，杜绝触发 `npx` 联网下载，缺失本地二进制立即 fail-closed）；
   - `AcpRuntimeOptions.processGroupCleanup?: boolean`（仅针对本 runtime `detached: true` 拉起的受控子进程组 PGID 做分阶段清理，区分 `owned_close_settled` 与 `cleanup_timed_out`）。

2. **Stream Agent 容器桥接器（`integrations/engines/acpx-container-bridge.mjs`）**：
   - 进程内调用 `createAcpRuntime()`，对外经 Unix Socket NDJSON（1 MiB 帧 / 2 MiB 队列背压）仅暴露 `start / cancel / shutdown` 与 `ready / delta / observation / tool_audit / settled`。

3. **四重引擎无关权威结算（彻底取代 `_streamagent/pi_event` 与 `PiRpcProtocol`）**：
   - **证据 1（ACP 传输与交付回执）**：`AcpTurnAssurance.delivery == "finished"`、`transport == "response"`、`failureCategory == "none"`、`cancellation.requested == false`；失败时 `delivery == "unsent"` + 代理 `requestOrdinal == 0` + 工具数为 0 构成零副作用重试铁证，`unknown`/`submitted` 失联严禁盲重放。
   - **证据 2（ACP 轮次结果）**：`turn.result.status == "completed"` 且 `stopReason == "end_turn"`。
   - **证据 3（宿主代理模型事实，容器不可伪造）**：[`ProxyDiagnostics.java`](../src/main/java/org/streamagent/worker/engine/ProxyDiagnostics.java) 核验 `requestOrdinal >= 1`、`lease.inFlight == false`，最后一次主生成请求满足 `configuredUpstreamStatus ∈ [200, 299]`、`terminal == "COMPLETE"`、`sseDoneSeen == true`、`sseErrorKeySeen == false`、`sseObservationValid == true`、归一化后 `finishReason == "stop"`（`length` → `MODEL_OUTPUT_LIMIT`；`content_filter` → `MODEL_CONTENT_FILTERED`；`tool_calls` → `EXECUTION_ENGINE_PROTOCOL`）。
   - **证据 4（工具账本与结果校验）**：`EngineToolServer` / `EngineToolCalls` 无悬空未完结调用、全部合法入账 `ToolLedger`、`AcpSafeObservation` 无越界污染，且 `assistantText` 非空（`1..65536` 字符）通过 `ResultValidator` Schema 校验。

4. **四重结算的 5 条实战边界兜底规则**：
   1. **多轮工具循环文本分段**：Bridge 维护 `segmentText`，遇 `tool_call` 或 `text_delta.messageId` 切换即重置，仅上报最后一个工具调用结束后的文本段作为权威 `assistantText`；
   2. **多协议 `finishReason` 统一归一化**：`ProxyUsageParser` 将四类上游协议结束原因统一映射到 `ProxyDiagnostics` 固定枚举；
   3. **禁用 CLI 后台辅助请求**：各引擎 Profile 禁用标题生成/自动摘要/记忆，配合 `ProxyDiagnostics` 总请求/失败计数与 `RunModelProxy` 模型锁定拦截非主模型调用；
   4. **同步解除 `RunModelProxy.grant()` 工具白名单硬编码**：与 `WorkerEngineTools` 同步切到 `EngineToolPolicy`；
   5. **未授权内置工具双保险拦截**：容器层禁内置工具/只读根文件系统/断外网，同时 Bridge 监测到任意非 `allowedTools` 的 `tool_call` 立即中止并上报 `EngineEvent.Code.PROTOCOL`。

5. **5 家 CLI 引擎容器接入顺序**：`Pi (1.5.2 等价替换) → OpenCode → Codex → Claude Code → Gemini CLI`，常驻池分区统一命名为 `{engineId}-resident-acp-v{rev}`。

---

## 6. 模块五：降低外部业务接入摩擦（Phase 4 实施）

- **声明式客户端上下文保留策略**：在 `ContextRetentionPolicies` 新增部署配置文件加载器 `agent.api.context.retention-policies-file`，新应用无需写 Java Bean 即可安全启用 V126 正文自动回收；
- **声明式 `capability.call` 周期作业目录**：新增可选部署配置文件 `agent.schedules.capability-registrations-file`（仅通过 `api_key_env` 引用宿主环境变量，修订变更需递增 `registration_revision`）；
- **多语言 SDK 补齐**：在 `sdk/python`、`sdk/typescript`、`sdk/java` 补齐 `ContextResources`、v2 Task / `WorkItems` / 恢复决策读视图、`ApplicationConversations` 与 `TaskDeliveryTools` 客户端原语，共享 `sdk/conformance/` 合成测试套件。

---

## 7. 分阶段实施与验收矩阵

| 阶段 | 实施内容 | 数据库迁移 | 核心验证与通过门禁 |
| --- | --- | --- | --- |
| **Phase 0（前置）** | 核对收敛后 `main` 基线（`ae1bc9a`）、确认 `check-backend-packages.py` 与构建基线 | 无 | `check-backend-packages.py` + 目标测试基线通过 |
| **Phase 1（PR 自愈 & 去耦合）** | 模块一（`RecoveryDecisions` + `ReviewRecovery` 引擎失败码对齐）+ 模块二（`DeliveryReconciler` / `DeliveryReconciliations` / `DeliveryReconciliationMaintenance` / `ReviewDeliveryReconciler`）+ 模块三 4.2（`SnapshotVirtualDiffProvider` 剥离 `ResourceSnapshots` 审阅耦合 + 静态门禁） | `V127__delivery_reconciliation.sql` | 1. 模拟 `EXECUTION_ENGINE_STARTUP/EXITED/OOM/BACKPRESSURE/PROTOCOL` 验证自动退避与 OOM 上限 1 次；<br>2. 模拟 GitHub `UNKNOWN`（唯一匹配自愈 / 0 匹配退避至 `EXHAUSTED` / 多条或隔离 `HELD` / 630·631 与 `executionFloor` 跳过 / 并发租约竞争）；<br>3. 无审阅表启动验证 + `check-backend-packages.py` 通过 + Spotless 格式化检查；<br>4. 独立 MySQL 8.4 实例验证 Flyway `V127` 与锁序并发回归 |
| **Phase 2（工具桥 & 多协议代理）** | 模块三 4.1（`EngineToolPolicy` 解放 5 处硬编码 + `context_resource_read/search`）+ 模块四 5.1（多协议 `RunModelProxy` + `ProxyUsageParser`） | 无 | 外部容器调用只读 HTTP MCP / `knowledge_search` 正负向测试 + 四协议代理 mock 端到端计量与篡改拦截测试 |
| **Phase 3（对接 `Aias00/acpx` & 去 Pi 化）** | `Aias00/acpx` 4 项中立增强 + `acpx-container-bridge.mjs` + Java `AcpBridgeProtocol`/`AcpContainerEngine`；依次纳管 `Pi → OpenCode → Codex → Claude Code → Gemini CLI` | 无 | `acpx` `pnpm run check` / `check:docs` 全绿 + 各引擎 Linux 容器隔离/帧限流/背压/四重结算/崩溃恢复验收 + 移除 `PiRpcProtocol` 双轨 |
| **Phase 4（配置化与 SDK）** | 模块五（声明式保留策略、声明式 `capability.call` 注册、多语言 SDK 补齐） | 无 | 非法/重复声明式配置 fail-closed 测试 + SDK 跨语言 conformance + 零 Java 代码接入 1 个只读测试能力 |
