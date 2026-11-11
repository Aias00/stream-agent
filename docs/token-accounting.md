# Token 消耗观察模式

当前部署使用 `AGENT_MODELS_TOKEN_BUDGET_MODE=observe-only`。该配置由部署方控制，覆盖所有现有及新增应用、业务租户、用户和原生会话，不需要逐项维护白名单。

## 运行行为

- 不因输入 Token 估算、单任务累计 Token 预留、辅助模型预算或应用／租户／用户日月 Token 配额拒绝执行。
- 工作流创建、批量节点重试、多 Agent 分派不再以累计 Token 分配值拒绝，轮数、节点数、并发和期限限制仍生效。
- OpenAI Chat／Responses 与 Gemini 请求省略可选输出 Token 上限，采用供应商默认行为；不通过提高某个数值伪装为“无限”。Anthropic Messages 需要输出最大值参数，保留 Provider 协议配置，未取消供应商本身的上下文和生成限制。
- 后台 AI 配置助手同步省略可选输出上限。
- 原有 Agent、执行配置、租户和发布定义里的 Token 数字保留为配置参考，不重写历史快照。工作流数据库的 `max_tokens` 在观察模式随分配扩大，以满足原有存储一致性约束；请求中的原始参考值仍保留在冻结计划。

## 继续记录

模型调用、输入／输出、缓存、失败尝试、重试及计量缺失仍记录；预算预留是估算，不是供应商计费 Token。缺失用量保持缺失，不记为零。应用 usage 的 `token_budget_mode` 返回 `OBSERVE_ONLY`，原生租户 token-usage 的 `observe_only` 为 true。观察模式不清零历史用量。

`enforced` 模式仍作为显式可恢复配置保留；未提供全局模式的旧部署保持原行为。原有按应用／租户的观察名单仍可在 enforced 模式使用。修改模式需重启所有承担接入、调度、Worker 的实例，避免不同实例策略不一致。

Token 观察不解除身份授权、工具权限、并发、超时、请求／结果／协议帧大小和上下文字符安全保护。供应商仍可能因自身上下文窗口、额度或服务问题拒绝请求；此类错误应按真实上游原因记录。

协议参考：[Anthropic Messages](https://platform.claude.com/docs/en/api/messages/create)。
