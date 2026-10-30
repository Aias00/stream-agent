# 任务恢复判断与后续检查点

Run / 阶段流转、逐次 Worker 领取和显式重试谱系已增加持久审计，见[状态审计](task-state-audit.md)。V61 增加执行准备门禁，恢复判断同时检查持久模型准入记录；没有输出不再被解释为没有调用过模型。

## Worker 自动恢复（已实现）

恢复不依赖 HTTP 查询。Worker 启动后异步立即扫描，之后默认每秒扫描；未过期租约不会因为某个 Worker 重启被抢占。启动扫描遇到数据库故障会记录日志，由后续扫描继续尝试。同实例扫描防重入，不同实例通过 Session 锁、状态条件更新和 epoch 保证接管隔离。

V61 的 `agent_run.recovery_mode` 记录执行准备边界，与 Run 状态和 `execution_epoch` 分开保存：

| recovery_mode | 恢复含义 |
|---|---|
| UNSTARTED | 尚未进入 Worker 的执行准备；包括仅被领取、尚未调用预算或扩展的任务 |
| PREPARING | 已进入准备，在打开预算和扩展前持久设置；未证明整个准备过程可安全重复 |
| REPLAYABLE | 纯文本、内置 Native 执行器与实际模型 / 工具 / 上下文链通过安全检查；仍须核对整个 Run 的模型、工具和输出记录 |
| UNKNOWN | 升级前可能执行过的历史任务，缺少新的持久安全证明 |

过期 RUNNING 只有模式为 `UNSTARTED` 或 `REPLAYABLE`，且整个 Run 没有任何模型用量预留、工具台账、已提交输出，并且未耗尽自动恢复次数时，才失效旧 epoch、保留阶段现场、增加持久 `recovery_attempts`，重新排队为 CREATED，发布 `run.requeued`。正常领取随后重新核对当前权限、配置与预算，执行同一 Run。无需页面在线或提交 run.retry；这是尚未开始外部调用时的有界重排，不是模型流或阶段检查点续跑。

`UNSTARTED` 的排队音频可以首次执行。Worker 一旦进入音频准备，即使转写已写入 `input_text`，也不自动从头重跑；原始音频和准备门禁共同防止重复 ASR。自定义 runtime、处理器或没有明确安全声明的扩展同样不能通过没有输出来获得恢复资格。

`AGENT_WORKER_RECOVERY_MAX_RESTARTS` 默认 2，范围 0–10；0 关闭自动重新排队，仍进行故障识别和隔离。次数存于数据库，服务重启不会清零。直接调用持久层原有两参数恢复方法仍采用仅隔离语义；生产 Worker 使用带恢复次数限制的入口。

已有模型预留、提交输出、任何工具台账（包括读工具）、不满足准备门禁或次数耗尽时，转为 RECOVERY_REQUIRED，保留输出并把在途工具标 UNKNOWN，不自动重放。模型预留存在只说明请求已获准，不能证明 HTTP 已发送、供应商仍在执行或已经计费；在准入后、订阅前崩溃也保守停止。摘要模型与主模型使用相同规则，旧 epoch 的迟到输出不能推进任务。原有模型预留和许可不因租约恢复被清空或退款。

完整工具对话和通用业务回执解析契约尚未持久化，因此不能自动跳过已完成工具继续任意后续步骤。工具写操作必须走台账，模型 Provider 只应负责推理；扩展如实声明可重放能力和在外部请求前持久预留是安全前提，框架不能推断未登记的副作用，也不承诺跨供应商 exactly-once。

V33 增加恢复次数列；V61 增加准备模式，旧 RUNNING 及 `execution_epoch>0` 的旧 CREATED 标为 UNKNOWN，不能按零输出自动重跑，需进入 RECOVERY_REQUIRED 后明确创建新 Run。真正尚未领取的旧 CREATED 保持可执行。升级前备份、暂停领取并排空旧 Worker，再迁移和统一升级；旧 Worker 不记录准备门禁，不能与新恢复语义混用。不要通过重置模式、清理用量或降级二进制来重新获得自动恢复资格。

同一 Run 重做前，已有上下文来源信息通过 `run.context_archived` 持久事件归档，当前 `agent_run_context` 更新为最新执行的来源，并标记 `execution_epoch`。归档不含完整提示词，遵循事件留存规则；模型用量仍按各自 execution_epoch 留存。

## 当前接口

`GET /api/sessions/{session}/runs/{run}/recovery`

沿用会话接口的 `Authorization: Bearer <resume_token>`、`X-Client-Stream`，启用认证时还受现有身份校验和 `runs:read` 权限限制。会话不存在或认证失败返回 401；通过会话认证但 Run 不属于该会话或不存在返回 400，不返回其他会话的任务信息。

响应包含 `run_id`、`status`、`action`、`retry_requires_new_run`、`checkpoint_resume_supported`、`completed_writes` 和 `uncertain_writes`。查询只读，在 Session 事务锁内读取一致的任务和工具台账，不执行工具、不创建重试。

| action | 含义 |
|---|---|
| WAIT_FOR_WORKER | CREATED，等待领取 |
| WAIT_FOR_EXECUTION_OR_LEASE_RECOVERY | RUNNING，等待执行或租约恢复扫描；查询不主动判定宕机 |
| REPLAY_COMMITTED_OUTPUT | COMPLETED，已提交输出可按现有重放协议读取；不代表业务成功 |
| RECONCILE_BUSINESS_EFFECTS_BEFORE_RETRY | 可重试终态存在 COMPLETED 写工具或 STARTED/UNKNOWN 写工具，应先核对业务回执 |
| EXPLICIT_RETRY_NEW_RUN | 可重试终态未发现上述写工具记录；可显式提交 run.retry，仍需重新验证权限和配额 |

`retry_requires_new_run=true` 表示该终态的重试必须创建新 Run，不代表已经获准重试或已完成业务核对。`checkpoint_resume_supported` 当前固定为 false。显式重试可能再次发起模型请求并产生费用；已有模型预留可通过 Run 的 context / model_usage 查询，恢复阻断原因通过 history 查询。

写操作计数仅反映框架工具台账，不能证明业务侧不存在副作用；工具必须如实声明写属性。FAILED 写调用的安全性仍依赖适配器正确区分“确认失败”和“结果不明”。COMPLETED 写调用也要求核对，防止新 Run 再次执行已成功的操作。接口建议不会强制阻断原有 run.retry，也不提供自动业务对账。

外部应用协议不新增恢复状态：原 Run 的 RECOVERY_REQUIRED 仍投影为 `FAILED` / `task.failed`，保留原 task ID 和幂等回执，父工作流把子任务视为失败。SDK、Food 和 Interview 不因此自动生成新业务意图；重复查询、事件重放及同 key 提交都不能把原失败任务变成一次新执行。

## 后续检查点设计边界（尚未实现）

按业务步骤恢复与重新执行整个 Agent Run 是两种不同能力。增加断点续跑前需要：

1. 定义可恢复步骤契约，持久保存步骤版本、输入摘要、输出引用、完成状态和重试谱系；事务提交检查点后才进入下一步。
2. 明确配置、模型历史及权限变化策略；恢复时重新校验权限，不能把旧授权快照当成持续授权。
3. 对外部写操作持久保存业务 operation ID，提供业务回执查询契约。UNKNOWN 先对账；只有业务确认未应用且幂等条件成立才能重试。
4. 对模型流采用重启一个模型步骤的语义，不能宣称从供应商任意 token 继续；区分旧输出和新一轮输出。
5. 验证检查点事务前后、业务成功但回执未保存、旧 Worker 恢复、撤权、配置变更等故障窗口。

查询接口仅查看建议；自动恢复由 Worker 独立触发，阶段日志仍不是完整检查点。

## 验证分类

- 状态与隔离：`RunRecoveryAssessmentTest`，验证等待/重试/重放建议、旧执行者隔离、跨会话拒绝、查询无副作用。
- 业务不确定性：同一测试类验证已完成写与未知写都提示对账，并保留 UNKNOWN。
- HTTP 集成：`ContextIntegrationTest`，验证接口响应、无效会话凭据和跨会话 Run 查询。
- 真实进程恢复：`RestartRecoveryTest`，使用子 JVM、强杀和文件数据库验证既有恢复协议。
- 自动恢复：`AutomaticRunRecoveryTest` 验证安全的同 Run 重排、次数持久化、多实例争抢和输出 / 工具阻断；`WorkerResilienceTest` 验证启动扫描与故障后重试；`RestartRecoveryTest` 用同一真实 HTTP fixture 验证模型请求已发出但无输出时强杀后不再调用，同时保留尚未执行的音频任务重启后首次执行用例。

定向回归命令（Java 21）：

```sh
JAVA_TOOL_OPTIONS=-Duser.timezone=UTC mvn -B -Dfrontend.skip=true -Dtest=AutomaticRunRecoveryTest,WorkerResilienceTest,DurableStoreTest,RunRecoveryAssessmentTest,RestartRecoveryTest,BackgroundMaintenanceTest,ContextIntegrationTest test
```

该组使用隔离 H2 数据库、文件库和本地模拟模型端点，不调用真实模型或业务系统。没有配置 MYSQL_TEST_URL 时，不构成生产 MySQL 恢复验证。
