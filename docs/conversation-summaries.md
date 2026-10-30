# 可选增量会话摘要

原生多轮会话可以在最近完整消息窗口之前，增加一份持久化的历史摘要。默认关闭；开启后仅使用同一 Session 中已完成、早于当前命令且离开最近窗口的轮次。原始消息不删除、不改写，摘要不写入用户记忆，也不参与授权。

## 启用与预算

```dotenv
AGENT_CONTEXT_SUMMARY_ENABLED=true
AGENT_CONTEXT_SUMMARY_BATCH_TURNS=4
AGENT_CONTEXT_SUMMARY_MAX_INPUT_CHARACTERS=6000
AGENT_CONTEXT_SUMMARY_MAX_SUMMARY_CHARACTERS=1200
AGENT_CONTEXT_SUMMARY_TIMEOUT_SECONDS=5
```

配置已透传到单机 Compose、分布式 Compose 和 Kubernetes ConfigMap。需部署包含 V56 的服务并统一 Worker 配置；改动环境文件不会更新现有进程。源码和当前发布状态见[验收记录](validation.md)。

开启后仍遵守 Agent 的 `historyTurns` 和总上下文字符预算。`historyTurns=0`、上下文空间不足或假模型模式不会调用摘要模型；应用 API 的零历史任务不会因此获得跨任务记忆。首次使用时只处理一个批次，较长历史需要后续任务逐步追赶。

摘要使用当前执行路由、生命周期模型处理器、取消信号和同一 Run 的模型预算。最多发起一次摘要请求；请求仍受共享模型并发、RPM、TPM 和租户额度控制。进入模型准入事务前，为主生成保留一次完整有效输入 / 输出上限；放不下辅助请求时直接跳过，不产生该请求的 usage。剩余执行时间不超过两倍摘要超时也直接跳过。摘要最多占用配置的超时，辅助流取消后释放模型许可。

这是一项额外模型调用，可能增加首 token 延迟和额度消耗。保留的是本 Run 一次主生成的 token 空间及一段执行时间，不预占其他任务可用的租户或供应商额度，也不保证多轮工具调用都有剩余预算。建议在需要长对话连续性的原生会话启用，先用[评测工具](quality-evaluation.md)比较效果与成本。

## 处理顺序

1. 找到当前命令之前的最近完整轮次，保留为原消息窗口。实时模式排除假模型和缺少兼容模式 provenance 的历史。
2. 从已覆盖序号之后读取最多一个批次；不足配置轮数时等待后续任务，不逐轮重复调用模型。
3. 将旧摘要和批次中的历史作为明确标记的不可信数据交给模型。同时检查摘要字符限制和当前路由的序列化 UTF-8 输入估值；输入过大先减少批次大小，单轮仍过大时按 Unicode 字符前缀有界截断，保留 `[truncated]` 标记。旧摘要也可能因输入限额被截断。
4. 输出必须为非空有界文本，拒绝工具调用和超长输出。成功后在 Run epoch fence 下比较摘要 revision，原子提交摘要与覆盖序号。
5. 组装“摘要 + 最近完整轮次”。优先保证最新完整消息对能够放入上下文；放不下时省略摘要。整个上下文继续通过原有预算校验。

截断意味着摘要可能缺少早期细节，不能作为完整事实存档。`source_truncated` 会累计持久化，并出现在模型上下文及运行审计中；来源哈希仍基于完整原始轮次。超长轮次成功处理后会推进覆盖序号，避免永久阻塞后续历史。生成失败不会推进序号，继续使用上次摘要和有界消息窗口。数据库失败、执行取消、失去权限或 epoch、总期限到达仍会按执行契约失败，不能伪装成成功降级。

## 隔离、版本与观测

V56 新增 `agent_conversation_summary`，每 Session 一行，包含摘要 revision、覆盖 `client_seq`、来源 SHA-256、截断标志和更新时间。写入经过原有 Session / Run fencing 与 revision 比较；旧 Worker 的迟到结果不能覆盖新执行。

上下文键绑定模型模式、默认模型、Agent 策略 revision、执行选择、摘要输入 / 输出 / 批次配置及提示词哈希。键变化后从原始历史重新构建，不复用不兼容的摘要。会话不共享摘要，应用任务不从别的 Session 读取内容。

`agent_run_context.provenance.history` 记录策略、结果、revision、覆盖序号、上下文键及来源 / 摘要哈希，不复制摘要正文。主要结果包括 `updated`、`updated_truncated`、`reused`、`awaiting_batch`、`primary_budget_reserved` 和 `generation_failed`。`agent.context.summary` 提供独立执行 span 与低基数结果指标，摘要模型调用沿用模型 usage / tracing，不计为面向用户的首 token。

本轮没有独立后台摘要队列、用户可编辑摘要 API、跨会话长期记忆同步或语义正确性保证。这些机制需要各自的权限、版本和质量验收，不能由开启摘要开关推导得到。
