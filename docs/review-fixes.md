# 完整审阅问题修复

针对 `952e600` 的完整审阅确认了 7 个 P2 问题。本轮逐项修复，复用现有数据库迁移和协议字段；实际验证结果与代码版本见 [验收记录](validation.md)。

修复代码 `e0e9444` 的 [CI](https://github.com/Aias00/stream-agent/actions/runs/39530385796) 已成功：131 项后端、16 项浏览器，以及真实 Nginx、认证六副本和观测链路全部通过。

| 问题 | 修复行为 | 回归依据 |
|---|---|---|
| 撤权与读取竞态 | 快照、会话指标、撤销操作在同一 Session 事务内鉴权与执行；租户用量先锁租户再锁 Session | `SessionReadAuthorizationTest` 在 H2 / MySQL 检查两种撤权交错顺序及所有者撤销权限 |
| 认证 HTTP 悬挂 | 初始化和身份请求有超时，覆盖响应体读取；停止或新一轮连接取消旧请求；登录输入等待独立于网络超时 | `client-lifecycle.spec.js` 检查请求 / 响应体悬挂、重试、停止与过时连接 |
| 拒绝命令堵塞发件箱 | 输入先校验；明确拒绝才允许显式修正 / 丢弃，未知结果保留原命令；新文字不额外发送 interrupt | `DurableStoreTest`、`TransportIntegrationTest`、认证多实例与浏览器认证恢复测试 |
| 取消仍占模型槽位 | ASR、规划 HTTP 和最终模型流共享协作取消信号，关闭上游订阅、释放 Worker，不中断 JDBC | `ExecutionCancellationTest`、真实 HTTP `WorkerCancellationIntegrationTest`，含唯一槽位下的后继任务 |
| 上下文超预算 | 必需身份 + 问题超限时拒绝；完整规划 / 最终系统提示及工具消息均计入字符预算，不截断原文 | `ContextBudgetIntegrationTest` 检查 4000 / 4001 边界及实际模型载荷 |
| 阻断覆盖完成步骤 | 仅取消 RUNNING 步骤，保留已结束步骤的状态和时间 | `TenantGovernanceTest.blockingPreservesFinishedStepAudit`，H2 / MySQL |
| 入口拒绝合法知识上传 | 仅知识上传路径允许 1 MiB JSON，其他入口保持 64 KiB，应用仍检查 64000 code point | Compose 冒烟通过真实 Nginx 上传最大中文 / 转义正文，并拒绝字符超限与 HTTP 超限 |

## 被拒绝命令的处理

客户端在发送前将命令标记为 `delivery=sent`；只有明确从未发送的命令才标记为 `never_sent`，旧版本缺少字段的数据按未知处理。ACK 必须匹配当前连接 epoch、当前在途命令和队首；其他 ACK 不会删除待发数据。

Runtime 退出失败事务后，在新的 Session 锁内核对当前连接、下一输入序号与 command_id 未落库。只有这些检查和安全拒绝原因全部满足，NACK 才携带 `state.not_accepted=true`。客户端还需检查 NACK 属于当前连接、当前队首和未消费序号。

用户显式修正文字会创建新 command_id，复用已证明未消费的序号；显式丢弃只允许调整后续全部 `never_sent` 的命令。处理动作与原命令 ID / 序号写入本地最近 64 条拒绝历史。权限与配额不足时可保留原 ID / 序号重试；权限可通过同用户重新认证刷新。ACK 超时、旧连接、协议冲突或未知发送状态不能作为自动删除 / 重编号的依据。刷新页面后必须重新取得当前连接的拒绝证明才能处理。

## 取消与预算边界

协作取消解除本地 Reactor HTTP 订阅，不保证供应商已经停止远端处理或返还费用。已进入同步 MCP / Sandbox 调用仍受原有有界超时与 fencing 保护；未知写工具结果仍需核对。连接断开本身不取消已接受任务。

上下文字符预算与模型 token 预留分别检查。加入必需身份或系统提示后超限会明确失败，不能靠截断问题改变用户意图；失败前已发生的模型或工具调用不会被自动回滚。

README、执行控制、身份治理、连接治理、可靠性和部署说明同步更新，移除了“尚无多租户授权 / 租户日月配额”的过时描述。
