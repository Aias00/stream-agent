# 框架执行约束与验证

本轮将约束落在运行入口、模型预算和公共外部调用出口，避免仅靠提示词、工具目录过滤或适配器约定维持执行边界。适用于现有单Agent工具循环；未引入工作流引擎、数据库迁移或新依赖。

## 配置额度只允许逐层收紧

业务Agent的配置仍保存原始请求值与revision；运行时有效值取部署值与Agent值的较小者，不通过改写配置伪造新版本。新任务不能借调提示词或提高Agent参数突破部署额度，Agent仍可设置更小的限额。

| 额度 | 部署参数 | 生效位置 |
|---|---|---|
| 工具调用次数 | agent.tools.max-calls | AgentTools批次准入与ToolEngine逐次调用均检查 |
| 只读重试次数 | agent.tools.max-retries | ToolEngine；写操作仍不自动重试 |
| 模型输入/输出预算 | agent.models.max-input-tokens / max-output-tokens | CompatibleModels构造请求前检查；请求max_completion_tokens使用有效输出额度 |
| 整个Run的Token预留总额 | agent.models.max-run-tokens | ModelBudget持久化预留前检查，不允许负数或整数溢出的预留输入 |
| 上下文拼装字符数 | agent.context.max-characters | ContextService；必需内容超限则拒绝，不静默截断 |
| 检索top K | agent.context.rag-top-k | ContextService调用Retriever时使用有效K |

完整工具对话仍受agent.tools.max-context-characters、模型输入估算及Run期限约束；本轮未改变Token估算为供应商精确计费。后台目前保存/展示的是Agent配置，未新增有效预算展示接口，应结合部署值理解实际限额。

## 工具调用的统一检查点

1. **批次准入**：AgentTools先检查本轮工具数、累计调用数、模型调用ID唯一性和上下文预算。调用额度不足的批次在执行任何一项前拒绝。
2. **执行入口**：ToolEngine独立复核工具名与Definition一致、部署白名单、部署写开关、Agent白名单和正数ordinal；不能仅凭调用者传入的available目录绕过这些限制。
3. **参数与幂等键**：参数必须是一个完整JSON对象，拒绝重复字段、尾随JSON/垃圾、Schema不符、过大或过深输入。账本参数规范化不再忽略尾随内容，不能用非法尾随内容命中正常调用的缓存。
4. **缓存命中**：返回已有工具结果前仍检查当次部署/Agent约束、有效期限、Run及用户权限；拒绝不改写原有终态观察。
5. **外部请求前**：ToolEngine供应可信Invocation；公共参考HTTP客户端在每次请求前checkActive。MCP在握手前、握手后tools/call前复核；Sandbox在申请本地许可和启动执行前复核。
6. **结果接受前**：执行状态、结果Schema/尺寸、期限和用户权限再次检查。已经调用的写若超时或权限变化，不能被当作成功；可持久记录时保留UNKNOWN，读操作记录失败。Run已失效时继续遵守原fencing/撤销语义。

多步骤适配器应使用框架提供的出口或在外部请求前调用可信Invocation.checkActive，不自行构造上下文替代ToolEngine。MCP运维凭据与_meta仍不是业务资源授权，业务服务必须检查主体对具体资源的权限。

## 结果与副作用边界

- 执行截止后才返回的值不再作为成功结果交给模型。普通同步Java Invoker仍可能阻塞到自己返回；本轮没有通过强制中断JDBC线程、杀进程或回滚外部系统伪造“强制停止”。
- 超时后可能已经发生写入，因此UNKNOWN仍需按业务operation_id核对。取消检查不能原子覆盖两个系统，也不能撤回已经发出的请求。
- 每个工具参数/结果分别校验，多工具调用不构成跨业务事务，不提供整批回滚。需要原子业务动作时，应由业务服务提供相应事务API。
- 已声明的输出Schema会被强制执行；兼容工具仍允许未声明输出Schema，当前不声称所有外部工具已有完整业务契约。
- 写属性来自受信任注册/管理员声明，框架无法自动识别被错误标为只读的真实写API，也不能隔离任意恶意Java代码。业务规则、资源ACL、操作回执和实际幂等仍由业务系统承担。

## 分类验证

标签`framework-policy`覆盖本轮新增测试。先在修改前复现失败，再验证修复；具体结果以本轮最终回归为准。

| ID | 类别 | 场景 | 测试入口 | 本轮结果 |
|---|---|---|---|---|
| F01 | 部署策略 | 绕过目录过滤提供未允许工具、关闭写开关仍传入写Definition、目录键与工具名不一致，均不得调用 | FrameworkExecutionPolicyTest#engineDoesNotTrustCallerSuppliedCatalogToEnforceDeploymentPolicy（3组） | 通过 |
| F02 | 缓存授权 | 正常结果缓存后权限被拒绝，不能再次取得缓存结果，原终态不改写 | FrameworkExecutionPolicyTest#cachedResultStillRequiresCurrentAuthorization | 通过 |
| F03 | 调用额度 | Agent额度高于部署值不能扩大实际次数；超额批次不部分执行 | FrameworkExecutionPolicyTest#agentCannotExpandDeploymentCallLimitOrPartiallyExecuteAnOverBudgetBatch | 通过 |
| F04 | 重试额度 | Agent配置5次重试、部署0次，实际仅尝试一次 | FrameworkExecutionPolicyTest#agentCannotExpandDeploymentRetryLimit | 通过 |
| F05 | 超时观察 | 同步调用在期限后返回，读失败、写UNKNOWN，不接受迟到成功 | FrameworkExecutionPolicyTest#lateResultIsNotAcceptedAndALateWriteRemainsUncertain（2组） | 通过 |
| F06 | 结果授权 | 调用过程中收回权限，返回结果不能作为成功接受 | FrameworkExecutionPolicyTest#permissionIsCheckedAgainBeforeAcceptingTheResult（2组） | 通过 |
| F07 | JSON边界 | 拒绝第二个JSON值、标量或垃圾；合法尾随空白保留兼容 | FrameworkExecutionPolicyTest#argumentsMustContainExactlyOneJsonValue（4组） | 通过 |
| F08 | 账本一致性 | 非法尾随参数不能复用合法参数的缓存结果 | FrameworkExecutionPolicyTest#malformedArgumentsCannotReuseACachedValidResult | 通过 |
| F09 | 模型额度 | Agent不能扩大部署输入、输出和整Run预留额度 | FrameworkBudgetPolicyTest的输入/输出/总额3项 | 通过 |
| F10 | 上下文额度 | Agent不能扩大部署拼装字符数和检索K | FrameworkBudgetPolicyTest的上下文/检索2项 | 通过 |
| F11 | 预算输入 | 负数input/output及相加整数溢出被拒绝，不写入预留，不减少已用预算 | FrameworkBudgetPolicyTest#invalidReservationCountsCannotReduceBudget（4组） | 通过 |
| F12 | 外部出口 | MCP握手期间失效不发tools/call；Sandbox失效不尝试启动执行 | FrameworkExternalEffectGuardTest（2项） | 通过 |

分类运行：

```sh
JAVA_TOOL_OPTIONS=-Duser.timezone=UTC mvn -B -Dfrontend.skip=true \
  -Dgroups=framework-policy test
```

工具账本、兼容模型流、用量发布以及原五类业务的回归结果也应一起核验。业务模拟、HTTP异常和未测生产范围继续见[业务验证分类记录](business-scenario-validation.md)。本轮不运行真实Provider、外部通知、实际Docker沙箱任务、MySQL参数化分支或容量压测，不把本地专项测试当作完整生产稳定性验收。

### 本轮验证结果

新增26项约束用例先在修复前失败，修复后通过；最终21个测试类共113项回归通过，失败/错误/跳过均为0。包括原五类业务、模型工具流、用量发布、工具账本、MCP及上下文预算。本轮使用H2/本地HTTP fixture，未执行全仓verify、真实模型、MySQL参数化分支或实际Docker沙箱任务。

完整回归命令：

```sh
JAVA_TOOL_OPTIONS=-Duser.timezone=UTC mvn -B -Dfrontend.skip=true \
  -Dtest=FrameworkExecutionPolicyTest,FrameworkBudgetPolicyTest,FrameworkExternalEffectGuardTest,ScenarioBusinessIntegrationTest,ReferenceBusinessTransportTest,BusinessWriteGuardTest,ReferenceBusinessDiagnosticsTest,ReferenceBusinessClientTest,ExampleBusinessConfigurationTest,BusinessAdaptersIntegrationTest,ToolExecutionIntegrationTest,AgentRuntimeConfigurationTest,AgentSessionTest,ToolValidationTest,ModelRoleIsolationTest,ToolConcurrencyTest,McpIntegrationTest,ContextBudgetIntegrationTest,ToolLedgerStoreTest,CompatibleToolPlanningTest,ModelUsagePublicationTest test
```
