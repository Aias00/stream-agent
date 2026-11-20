> 历史资料：归档于2026-11-19，不代表当前实现或部署。当前说明见上级同名文档。

# 执行引擎协议与 pi 接入方案（草案）

状态：设计草案，未实现。本文是目标方案，不是部署契约。现有 v1/v2/v3 协议与 native 执行路径不因本文改变。

## 1. 目标与范围

在 stream-agent 中新增 L2 自主执行级引擎协议，以 pi（`@earendil-works/pi-coding-agent`）作为首个外部引擎。控制面（SQL 任务领取、租约、执行 epoch fencing、期限、输出日志、ACK、配额、治理）保持不变。

目的：Agent 运行时（循环、工具、上下文压缩、编码能力）的新能力通过接入外部引擎获得；中台继续自研多租户、可靠交付与治理。

POC 范围：
- 场景：PR 审阅，只读源码探索。
- 工具：pi 内置只读工具 `read`、`grep`、`find`、`ls`；不开放 `bash`、`edit`、`write`。
- 粒度：一个 Run 一个 pi 进程，`--no-session`。
- 模型：pi 直连供应商，使用测试 key；token 用量取 pi 上报值。

非目标（POC 之后）：可写工作区与沙箱、`bash`、外部写副作用、引擎侧续跑、MCP、SDK 适配、dsh 引擎。

## 2. 两级引擎协议

| 级别 | 循环与工具归属 | 接口 | 引擎 |
|---|---|---|---|
| L1 模型轮级 | Worker 驱动循环并执行工具 | 现有 `domain/execution/AgentRuntime` | native@1 |
| L2 自主执行级 | 引擎驱动循环并执行工具 | 新增 `ExecutionEngine` | pi，后续 dsh 等 |

现有 `AgentRuntime.Conversation` 的 `next()` 返回单次模型调用的 chunk，`continueWith(content, calls)` 交回工具结果，由 Worker 执行工具。pi 自己执行循环和工具，无法放进这一级，因此新增 L2，L1 不改。

两级共同不变量：
- 控制面是唯一权威：Run 状态、终态、输出 seq、用量记录都由 Worker 写库。
- 引擎是不可信、可杀、不保存权威状态的执行单元；崩溃即中断，不依赖引擎自报终态。
- 期限、取消、预算由 Worker 计时与执行，不依赖引擎遵守。
- `ContextContributor` 与 `ResultAcceptance` 仍由 Worker 执行；`ModelWrapper`、`ToolPolicy` 是否支持由引擎在 `supportedProcessorKinds()` 声明，pi 适配器 POC 不声明。

Worker 根据能力发布时冻结的引擎 `id@version` 选择 L1 或 L2 路径；`RunWorker` 的 L1 路径不改。

### 2.1 L2 接口草案

```java
public interface ExecutionEngine {
    AgentRuntime.Descriptor descriptor();          // 例如 pi@<版本>，capabilities 复用 L1 定义
    default Set<ProcessorPlan.Kind> supportedProcessorKinds() { return Set.of(); }
    EngineRun start(EngineStartSpec spec, ExecutionContext context);
}

public record EngineStartSpec(
        String runId,
        ModelBinding model,                // provider、model、协议、base URL、凭证引用
        Set<String> allowedTools,          // 发布时冻结
        WorkspaceRef workspace,            // POC：只读目录
        String systemPrompt,               // 可选追加，含 ContextContributor 结果
        List<InputMessage> inputs,
        JsonNode engineConfig) {}          // 引擎私有配置，发布时校验并冻结

public interface EngineRun {
    Flux<EngineEvent> events();            // 单订阅，背压由适配器有界队列承担
    Mono<Void> steer(InputMessage input);  // 追加输入
    Mono<Void> cancel(CancelReason reason);// 触发取消升级序列
}

public sealed interface EngineEvent {
    record TextDelta(int block, String delta) implements EngineEvent {}
    record ThinkingDelta(int block, String delta) implements EngineEvent {}
    record AssistantCompleted(String text, ModelUsage usage, String stopReason) implements EngineEvent {}
    record ToolStarted(String callId, String tool, JsonNode args) implements EngineEvent {}
    record ToolProgress(String callId, JsonNode partial) implements EngineEvent {}
    record ToolCompleted(String callId, JsonNode result, boolean error, Long durationMs) implements EngineEvent {}
    record AuxiliaryUsage(String purpose, ModelUsage usage) implements EngineEvent {}   // compaction 等
    record Retry(int attempt, int max, String reason) implements EngineEvent {}
    record Settled(boolean aborted) implements EngineEvent {}
    record Failed(EngineFailure failure) implements EngineEvent {}                    // 进程退出、协议错误、超时、背压
}
```

`ModelUsage` 中未上报的字段保持缺失（`null`），不记为 0，与[Token 消耗观察模式](token-accounting.md)的规则一致。

## 3. pi 进程与通信

启动命令（POC）：

```
pi --mode rpc --no-session --provider <p> --model <m> \
   --tools read,grep,find,ls -e <sa-bridge 扩展路径>
```

- 工作目录：Run 独立的只读工作区。
- 环境变量：模型凭证（POC）或 Run 令牌（阶段 2）、`TRACEPARENT`、Run ID；不继承 Worker 的其余环境。
- 运行时：Node 版本与 CI 一致；pi 版本锁定，随镜像或部署目录分发；发布记录 `pi@<版本>`。
- 通信：stdin 写命令，stdout 读 JSONL。严格按 LF 切分，允许前置 CR；不能使用把 U+2028/U+2029 当作换行的读取器。stderr 单独接入日志，不解析为协议。
- stdout 由专用线程持续读取，写入有界队列；队列满按 `Failed(BACKPRESSURE)` 处理并进入取消序列，读取不停止。
- 命令带唯一 `id`，响应按 `id` 关联，不按顺序关联。

`sa-bridge` 是本方案自带的 pi 扩展：
- `tool_call` 处理器：按启动时传入的冻结策略校验工具名与路径白名单；不符合时返回 `{ block: true, reason }`，工具的 `execute()` 不运行。
- 阶段 2：带副作用工具回调控制面复核（见第 6 节）；把 provider 的 `baseUrl` 指向模型透传代理（见第 7 节）。

## 4. 生命周期与控制

### 4.1 状态

`STARTING → READY → RUNNING → SETTLED | CANCELLING → TERMINATED`

- `STARTING`：进程已启动，发送 `get_state` 并等待响应；超时即 `Failed(STARTUP)`。
- `READY → RUNNING`：发送 `prompt`，收到 `disposition: started`。`handled` 或 `queued` 视为协议违例（POC 不允许扩展命令与并发 prompt）。
- 追加输入：运行中使用 `steer`；不使用 `follow_up`。
- `RUNNING → SETTLED`：收到 `agent_settled`。只有 `agent_settled` 是终态信号；`agent_end` 之后仍可能发生重试、溢出恢复、compaction、steering。
- 任何状态下进程意外退出：`Failed(EXITED)`，Run 标记中断。

### 4.2 取消升级

每一级有独立期限，前一级超时才进入下一级：

1. 发送 `abort`（pi 等待会话空闲后才响应）。
2. 关闭 stdin（有序关闭）。
3. SIGTERM。
4. SIGKILL（以进程组为单位）。

触发条件：用户取消、期限到达、失去租约或执行 epoch、预算超限（enforced 模式）、背压失败、扩展错误。取消被受理不等于供应商已停止计费。

### 4.3 孤儿进程

- pi 读到 stdin EOF 会有序退出；Worker 退出时管道断开即可触发。
- 进程放入独立进程组；Linux 部署再加 `PR_SET_PDEATHSIG`，或用容器承载每个 Run。
- Worker 启动时清理上次残留、带本 Worker 标记的 pi 进程或容器。

### 4.4 崩溃语义

- 不续跑：pi 崩溃或被杀后，本次 Run 标记中断；已写库的输出保留。是否重新执行由控制面现有恢复规则决定。
- POC 只读工具无外部副作用；阶段 2 起，未收到 `tool_execution_end` 的副作用工具调用记为 UNKNOWN，不自动重做。

## 5. 事件映射

| pi 事件 | EngineEvent | 对外事件（沿用现有） |
|---|---|---|
| `message_update` / `text_delta` | `TextDelta` | `task.preview`（`validation="UNVALIDATED"`） |
| `message_update` / `thinking_delta` | `ThinkingDelta` | 默认不对外发布 |
| `message_update` / `toolcall_*` | 不单独产生 | 等 `tool_execution_start` |
| `message_end`（assistant） | `AssistantCompleted` | 不单独发布；以 `message_end.message` 为权威内容，记一次模型调用尝试 |
| `tool_execution_start` | `ToolStarted` | `tool.started` |
| `tool_execution_update` | `ToolProgress` | 沿用现有工具进度事件 |
| `tool_execution_end` | `ToolCompleted` | `tool.completed` 或 `tool.failed` |
| 进程中断时未结束的副作用工具 | 由适配器合成 | `tool.unknown`（阶段 2 起） |
| `compaction_end.result.usage` | `AuxiliaryUsage("compaction")` | 不发布；记辅助模型调用 |
| `auto_retry_start` / `auto_retry_end` | `Retry` | 不发布；记失败尝试 |
| `agent_settled` | `Settled` | 结果校验后 `task.completed`，或 `task.failed` / `task.cancelled` |
| `extension_error` | `Failed(EXTENSION)` | 进入取消序列 |
| 进程退出 / 协议解析错误 | `Failed(...)` | Run 中断 |

最终结果：`Settled(aborted=false)` 后取最后一条 assistant 消息，走现有冻结 Schema 校验与 `ResultAcceptance`。pi 的 `cost` 字段不使用，成本由 `CostPolicy` 计算。

## 6. 工具授权

- POC：静态策略。允许的工具由 `--tools` 限定；`sa-bridge` 在 `tool_call` 中做路径白名单与参数校验；所有调用由 `tool_execution_*` 事件记账。
- 阶段 2（开放 `bash`、写工具之前）：`sa-bridge` 对带副作用工具在 `tool_call` 中回调 Worker 复核。回调走本机回环 HTTP，只监听回环地址，使用 Run 令牌认证；设超时，超时即 `block`。复核沿用现有服务端权限复核、调用台账与执行 epoch fencing。

## 7. Token 计量与模型访问

### 7.1 用量来源

| 阶段 | 来源 | 可信度 | 用途 |
|---|---|---|---|
| POC | pi 事件上报（`source=engine_reported`） | 引擎自报，崩溃时丢失进行中的调用 | 观察与记录 |
| 阶段 2 | 控制面模型透传代理实测（`source=proxy_measured`） | 权威 | 记录、配额、对账 |
| 阶段 2 起 | pi 上报保留 | 对照 | 与代理实测对账 |

POC 记录规则：
- 每条 assistant `message_end` 记一次模型调用尝试，用量取消息内 usage（input、output、cacheRead、cacheWrite）。
- `compaction_end.result.usage` 记为辅助调用；该字段可能缺失。
- 自动重试的失败尝试：有 usage 则记，无则记为缺失。
- 崩溃或强杀时进行中的调用：记为缺失，不记 0。
- Run 结束前可调用 `get_session_stats` 取 pi 的累计 tokens 做一致性检查，不作为记账来源。

当前部署为 `observe-only`，POC 不需要按预算拒绝执行。

### 7.2 阶段 2：模型透传代理

先在 Java 控制面实现，不先建 Go 网关：

- pi 配置：通过 `models.json` 或 `sa-bridge` 的 `registerProvider` 把所用 provider 的 `baseUrl` 指向代理，`apiKey` 为 Run 级短期令牌。pi 进程不接触真实供应商密钥。
- 代理行为：校验令牌并解析出 Run；注入真实密钥；按原协议透传请求与流式响应，不做协议转换，保留 pi 对 thinking、缓存等协议特性的原生处理；旁路解析各协议的最终用量（OpenAI Chat/Responses、Anthropic、Gemini），记一次调用尝试。
- 控制：按 Run 限制并发与期限；enforced 模式下预算超限直接拒绝请求。
- 网络：引擎进程出网只允许访问代理。

多个引擎或规模需要时，Go 网关在相同约定（base URL、Run 令牌、用量回写）下替换该代理，引擎侧不变。

真实租户流量接入 pi 之前必须完成阶段 2。决定性原因是密钥隔离，不是计量。

## 8. 发布与版本冻结

- 现状：`TaskApiV2Controller` 的能力描述输出 `runtime: {kind, version, features, capabilities}`，固定取 `AgentRuntime.NATIVE_DESCRIPTOR`；已发布定义没有持久的引擎字段，隐式使用 `native@1`。
- 目标：已发布定义 `ApiAccess.Definition` 增加可选 JSON 字段 `engine: { id, version, config }`（`@JsonInclude(NON_NULL)`，为空不序列化，历史发布指纹不变，无需数据库迁移），发布时校验并冻结，新任务受理时选定，不改写旧任务；能力描述的 `runtime` 输出实际冻结的引擎。
- 未声明引擎的现有定义继续隐式使用 `native@1`，序列化与执行语义不变。
- 引擎配置变更走现有草稿、差异、预检发布与回滚流程。
- 首个承载 pi 的入口：建议 v2 `agent_task`（能力描述已有 `runtime` 字段）；P0 调研后确定，也可能选 v3 单 Agent。

## 9. 分阶段计划与验收

| 阶段 | 内容 | 验收 |
|---|---|---|
| P0 | `ExecutionEngine` 接口、`EngineEvent`、Worker 的 L2 分支、已发布定义的可选引擎字段（无数据库迁移） | 用假引擎的单元测试覆盖正常结束、取消升级各级、进程崩溃、背压失败、期限、失去租约；H2 与 MySQL 下 fencing 测试通过；未声明引擎的定义的发布 JSON、指纹与行为不变 |
| P1 | pi 适配器、`sa-bridge`（静态策略）、事件映射、引擎上报计量 | 本机端到端：PR 审阅任务提交后 SSE 续传、取消、强杀后中断标记、用量记录都正确；路径白名单外的读取被阻断；冷启动耗时与单进程内存有实测记录 |
| P2 | 模型透传代理、回调复核、可写工作区与沙箱 | 代理与引擎上报的对账误差有记录；密钥不进入引擎进程；副作用工具中断时为 UNKNOWN 且不重做 |
| P3 | PR 审阅对比实验：native 与 pi | 在 20～30 个已有人工结论的 PR 上比较结论准确率、真实问题数、token、耗时 |

## 10. 实施方式

- 在 `/Volumes/data/.stream-agent-runtime/worktrees/` 下新建独立 worktree，分支 `feat/execution-engine-pi`；不在主 checkout 修改，不碰 `data/`，不占用 8080/18080。
- 第一步只提交文档：本文放入 `docs/`，并在 `framework-architecture-direction.md` 中链接。
- P0 编码前比对仍在进行的执行与恢复相关分支（如 `review-reliability`、`recovery-review-fixes`、`continuous-recovery`、`review-timeout-recovery`）与 main 的差异，确认 `RunWorker`、`AgentRuntime`、能力定义相关文件的重叠，再定合并顺序。
- 线上上线或观察任务进行期间不跑构建与测试，避免干扰观察结果。

## 11. 待确认与风险

- pi API 稳定性：RPC 记录类型与扩展 API 跟随 pi 版本变化；用录制的事件流做契约测试，升级 pi 前回归。
- `tool_call` 处理器的阻断行为需在锁定的 pi 版本上用测试确认（社区资料显示返回 `{ block: true }` 后 `execute()` 不运行）。
- `message_end` 中 assistant 消息 usage 字段的完整结构以锁定版本的 `rpc-types.ts` 为准。
- Node 运行时与 pi 的分发方式：随 JAR 镜像，或独立引擎镜像。
- 每个 Run 一个进程的冷启动与内存开销需在 P1 实测；超出预算时再评估长驻 Node 引擎服务（进程内托管多个 pi SDK 会话，Java 经 gRPC 连接），引擎协议不变。

## 参考

- [pi RPC 模式](https://github.com/earendil-works/pi/blob/main/packages/coding-agent/docs/rpc.md)
- [pi RPC 命令](https://github.com/earendil-works/pi/blob/main/packages/coding-agent/docs/rpc-commands.md)
- [pi JSON 事件流](https://github.com/earendil-works/pi/blob/main/packages/coding-agent/docs/json.md)
- [pi 自定义模型与 provider](https://github.com/earendil-works/pi/blob/main/packages/coding-agent/docs/models.md)
