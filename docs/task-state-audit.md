# 任务状态审计与执行尝试

## 持久化职责

MySQL/H2 是任务事实来源。Redis、进程指标和 Trace 都不能代替任务状态；数据库和存储本身的持久性仍取决于部署配置。

| 表 | 职责 |
|---|---|
| agent_run | 当前任务快照、输入、状态、租约、epoch、恢复次数、输出摘要；retry_of_run 指向显式重试的上一个 Run |
| agent_run_transition | 只追加的 Run / 阶段状态流转历史，应用不覆盖旧记录 |
| agent_run_attempt | 每次成功领取的执行记录，以 run_id + execution_epoch 唯一标识 |
| agent_step | 当前阶段汇总，不能代替逐次执行历史 |
| agent_tool_call | 工具调用结果、参数摘要及 UNKNOWN，独立于 Run 是否结束 |
| agent_event / agent_outbox | 对客户端可重放的协议事件及待投递事件 |
| agent_run_context / agent_model_usage | 当前上下文来源、历史来源归档事件和分 epoch 的模型用量 |

V34 增加流转表、执行记录和 retry_of_run，不把旧任务的当前状态伪装成历史。迁移前已经执行过的过程无法完整回填；首次部署后的旧在途任务也可能没有对应 attempt 行，应结合原事件、日志和 Trace 排查。

## 每条流转记录

| 字段 | 含义 |
|---|---|
| transition_id | 数据库生成的游标；允许间断，不是客户端 server_seq |
| run_id / session_id | 归属任务和会话 |
| kind / step_key | RUN 或 STEP，阶段记录附阶段名 |
| from_status / to_status | 前后状态；新任务或新 epoch 首次阶段记录的 from_status 可为空 |
| reason_code | 固定原因，如 command_accepted、worker_claimed、automatic_restart、execution_failed |
| owner_id / execution_epoch | 记录发生时的任务执行归属和 fencing 版本 |
| occurred_at | 数据库时间，毫秒 |

恢复受阻原因细分为 lease_expired_disabled、lease_expired_limit_reached、lease_expired_blocked_output、lease_expired_blocked_tools、lease_expired_blocked_model、lease_expired_blocked_preparation。多个条件同时成立时按关闭自动恢复、次数、输出、工具、模型预留、准备模式的优先级记录一个主原因；其他事实通过输出、context / model_usage 和工具台账查看。

V61 的 `agent_run.recovery_mode` 区分尚未进入准备的 `UNSTARTED`、已进入但未证明可重复的 `PREPARING`、经内置执行链检查的 `REPLAYABLE` 与历史缺少证明的 `UNKNOWN`。`blocked_preparation` 包括 PREPARING、UNKNOWN、未知模式，以及 REPLAYABLE 仍带原始音频的情况；UNSTARTED 音频允许首次执行。模式不是检查点，也不能覆盖模型、工具或输出的阻断事实。模型预留包含获准但未订阅的请求，不能用其数量推断供应商已处理次数或实际费用。

创建、领取、失败、完成、取消、租约失效和自动重排均写 Run 流转。阶段状态每次更新追加 STEP 记录；失败、取消、租约失效会记录正在运行阶段的结束状态。Run 完成时尚未收到独立结束回调的阶段按 run_completed 原因收尾，这是 Run 级结束推断，不能当作独立阶段成功回执。

Run 租约失效先递增 epoch，因此对应 Run 流转的 epoch 是失效后的版本；旧 attempt 保留原领取 epoch，结束为 RECOVERY_REQUIRED。STEP 结束记录仍归属原执行 epoch。自动恢复沿用 Run ID，下一次领取产生新 attempt；显式 run.retry 则创建新 Run，并保存 retry_of_run。

不保存提示词、工具参数原文、模型错误正文或认证凭据。错误细节继续使用既有脱敏日志、工具台账及协议事件；审计表不是完整执行快照，也不提供防篡改签名。

## 事务与并发

任务状态、流转日志、attempt 开始/结束和相应协议事件，在同一个 Session 事务锁内提交。审计写入失败时整个状态变化回滚，不采用“先变状态再异步补审计”。旧 epoch 的迟到写入不产生新流转；重复命令不重复创建任务或审计记录。

task.transition 和 worker.recovery.decision 指标在事务提交后才增加，回滚不增加。它们仍是可丢失、重启归零的进程指标：提交后立即宕机可能来不及计数，不能用于结算或替代数据库审计。持久化多了额外写入，尚未用新版本重新验收容量上限。

## 查询接口

`GET /api/sessions/{session}/runs/{run}/history?after=0&limit=100`

沿用会话凭据、身份和 runs:read 校验；Run 必须属于已认证会话。默认 100 条、最多 200 条流转，使用 next_after 继续；has_more 表示当前还有记录。attempts 返回最多 200 条 execution_epoch 顺序的领取记录，与流转分页独立。每次分页读取是当前时点快照，不锁定整个跨页查询期间的状态。

响应包含 run_id、status、recovery_attempts、retry_of_run、entries、attempts、next_after、has_more；V61 另提供当前 `recovery_mode` 只读字段。attempt 包含 owner_id、execution_epoch、status、reason_code、started_at、finished_at；finished_at=0 表示未结束。当前自动恢复上限为 10 次，正常自动恢复不会接近 200 条 attempt 上限。

`recovery_mode` 是当前恢复门禁，不是逐次执行日志或模型调用计数。迁移前已终态的历史任务保留新增列的默认值，不能据此推断它从未执行；核对历史调用仍需模型用量、工具台账和原有 attempt / transition。

该接口只查询；Worker 恢复不依赖它。无效会话认证返回 401；已认证会话中的未知/外部 Run 或非法分页参数返回 400，与现有恢复接口一致。

## 运维边界

- agent_run.started_at 是最近一次领取时间；按 Run 的耗时汇总不等于所有 attempt 耗时之和。逐次执行耗时用 attempt.finished_at - started_at，未结束记录不能算完成延迟。
- agent_step 是历史兼容汇总，时间字段不能准确区分多个 epoch；分析恢复前后阶段必须查询 STEP 历史和 Trace。阶段内循环仍没有通用业务步骤 ID 或持久化程序位置。
- 流转和 attempt 没有自动 TTL 清理。需要为审计制定留存、归档和访问策略；它们不会随客户端输出 ACK 一起删除。数据库管理员仍能修改记录，不是不可篡改审计系统。
- 租约续期和每个 token 不写流转表；只记录任务/阶段变化，控制额外数据库负担。

## 验证分类

- 状态、恢复、幂等与隔离：RunExecutionJournalTest、AutomaticRunRecoveryTest、DurableStoreTest。
- 事务回滚与指标提交边界：RunExecutionJournalTest。
- 身份及 HTTP 分页：ContextIntegrationTest。
- 恢复扫描成功/失败指标：RecoveryObservabilityTest、WorkerResilienceTest。
- 真实进程强杀：RestartRecoveryTest。

可观测性入口、指标语义和排障顺序见[执行可观测性](observability.md)，恢复条件见[任务恢复](task-recovery.md)。

早期审计实现的定向与兼容回归曾有 59 个不同用例通过（无跳过），包含真实子进程强杀、本地 HTTP/WS、内存及文件 H2；该轮没有生产 MySQL 恢复、高并发容量或真实告警通知验收。V61 的新增安全门禁与当前部署证据另见 [validation.md](validation.md)。
