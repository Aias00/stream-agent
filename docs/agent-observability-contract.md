# Agent 可观测口径：阶段、尾延迟、完整成本与可靠性

本文固定统计边界，区分已实现观测与待补的账本/客户端数据。指标不应只展示总体平均值，也不能把“有 Trace”当成每种成本都已完整记录。

## 耗时与流式边界

| 区间 | 当前来源 | 口径与限制 |
|---|---|---|
| 持久队列 | agent.task.queue / agent_operation_duration_seconds | 最近 CREATED 转换到本次领取；按执行尝试，不包含仍未领取或排队中到期的任务 |
| Worker 本地队列与派发 | agent_worker_phase_seconds，stage=queue/dispatch/claim | 本地执行器等待与数据库领取；与持久队列可能重叠，不相加 |
| Context 完整构建 | agent.stage.context Trace；worker phase=context histogram | 指令、身份、技能、检索、记忆、附件、贡献器、历史及裁剪；RAG/Memory 为子观测，不重复计入总耗时 |
| 模型响应头 | agent_model_response_latency_seconds，stage=headers | 本次 provider 请求开始到响应头 |
| SSE 首帧 | 同上，stage=first_frame | 第一帧完整 SSE；可能只是角色、心跳或空内容，不等同首 Token |
| 模型首正文 | 同上，stage=first_text | 第一条非空 content；准确名称是首内容延迟，不能保证对应一个 tokenizer token |
| 后续生成 | agent_model_generation_duration_seconds | 首条非空 content 到 provider 流终止，含末尾 usage 帧；按 success/error/cancelled 区分，无正文响应不生成此样本 |
| Tool | agent.tool.call Trace / operation histogram | 单次工具调用，重试有独立次数和调用记录，不能把同工具多个调用合并成一次 |
| 输出持久化 | agent.task.output、agent.task.complete；Worker output/transaction/commit | 输出提交与最终结果事务；complete 不是整个任务完成时延 |
| SSE 出站 | agent_api_stream_transport_write_duration_seconds | 单个 headers/body/trailer 的 Netty write promise 完成；成功与失败分开，不是客户端收到或已处理 |
| SSE/WebSocket 订阅 | agent.api.events | publisher 交付、游标、重放、首次持久事件和关闭原因；连接存活时长不能当模型生成或任务端到端耗时 |
| 客户端 TTFT / 最终呈现 | 客户端单调时钟实测 | 从用户请求/提交到收到首个有效正文；需要注明是否包含排队、连接和重连。当前没有统一的生产客户端采集服务 |
| 业务消费完成 | 可选业务 ACK | 证明业务消费确认，不代表可从服务端发送时间推断客户端接收时间；当前没有统一 ACK 延迟直方图 |

每个区间至少同时检查 P50/P95/P99、样本量、失败/取消和无输出超时。无正文而超时的请求是右删失/失败样本，不把 90 秒超时伪造成“TTFT=90秒”，也不能从成功首正文分位数中忽略它的失败事实。

分位数按相同口径的 histogram bucket 跨实例汇总后计算，不平均实例分位数，不相加各阶段 P95。并行 Agent 和 Tool 的墙钟耗时与各调用耗时之和是两件事；使用 Trace 的父子关系、并行关系与关键路径定位。

```promql
histogram_quantile(0.99,
  sum by (le, outcome) (
    rate(agent_operation_duration_seconds_bucket{operation="agent.run"}[5m])
  )
)
```

同时查看对应 count 的 increase。样本少时不作稳定 SLO 推断；没有数据保持空缺，不填零。执行耗时和 Worker 阶段 histogram 的有限桶现已覆盖到 5 分钟，避免几十秒请求全部落入默认较短上界之外；超过有限上界仍需结合 max/Trace 排查，不能认为上界就是实际耗时。长连接生命周期不使用这套桶解释客户端体验。

## 成本与用量：不能把 Token 当货币账单

现有 Task usage 对同一 Run 的全部已记录 epoch 和模型调用求和，包含失败、恢复和结果修复；业务审阅的 event_task_ids / review_node_attempts 进一步收集节点及显式重试 Task，以 task_id 去重。PR 累计还会去重复用节点。这些机制已存在，不应退回只统计最终成功调用。

但当前 `complete=true` 只表示 Task 已终态且已记录调用都有输入/输出 usage，**不表示货币成本、缓存细分、工具费用或业务目标成本完整**。`billing=false` 是统计接口不承担结算的声明，不表示调用免费。reserved/estimated tokens 不是 provider 实际消耗，缺失 usage 保持未知。

目标账本应按不可变调用身份保存：

- 模型：provider、实际模型及路由、价格版本/币种、生效时刻、输入、输出、缓存读取、缓存写入及 provider 请求/用量回执。先明确 provider 的 input 是否包含缓存，禁止再把缓存 token 重复相加。
- 重试与恢复：run、epoch、节点、call、retry_of / recovery_of，以及成功、失败、取消、未知状态；已经失败或取消的计费调用仍计入目标成本。
- 工具：每次调用的外部收费、执行时长或 CPU/内存/沙箱等必要费用，标注供应商实付或基础设施分摊及其依据；不能只计算工具成功的一次。
- 关联与去重：外部 usage 更新按调用身份修订，查询或重放不再累计。复用产物区分实际新增支出与分摊归属，不在多事件中重复冒充新增支出。
- 完整性：每个组成项携带 known/unknown/estimated、缺失原因及核对状态；币种未转换不可直接求和。价格或工具开销缺失时，完整成本为未知，已知下限可以单列。

成功成本需区分两个口径：

1. **某成功业务任务的累计成本**：沿该业务任务的执行图汇总所有模型、失败重试、恢复、修复及必要工具调用；保持业务事件间独立。
2. **窗口内每成功任务的系统成本**：同一时间/归属口径的全部实际支出除以成功业务任务数，用于反映失败浪费；成功数为零时返回未知，不返回零或无限大。不能只把成功任务的最后一次调用放入分子。

统一缓存分项持久账本、版本化定价、工具费用和成功任务货币成本报表目前仍待实现；本轮没有补造价格或宣称这些已落地。看板继续明确展示“已报告输入/输出 Token”和 usage 缺失，不能将其改名为完整费用。

## 可靠性与安全

可靠性同时观察：准入/排队积压与最老年龄、执行失败、模型/工具重试、取消与传播、租约恢复、RECOVERY_REQUIRED、外部副作用 UNKNOWN、Outbox 堆积、事件重放、SSE 写阻塞/失败、下游错误及可选业务 ACK。

已有持久任务/工具状态、Outbox、取消、工具重试、恢复扫描、流写失败及缺失用量观测；任务重试/恢复的统一业务级成功率、全部最老积压年龄、下游客户端错误归因仍未完全统一。扫描次数不等于实际恢复次数，连接关闭不等于任务失败，HTTP 200/SSE 建连成功不等于业务成功。

修复尝试计数使用独立 `agent_operations_total{operation="agent.result.repair.attempt"}`；同名 Trace 关闭的通用计数仍为 operation=agent.result.repair。二者不可相加，避免一次修复被“业务结果计数 + Span 结束计数”重复统计。

安全关注跨应用/租户越权、撤权、敏感信息暴露、危险工具/外部动作、伪造或重放回执。现有鉴权和审计不等于统一安全指标已覆盖全部场景；后续安全事件只使用固定类型、结果和受控规则类别，敏感主体及证据引用留在受权审计记录。

## Trace、日志与资料边界

Trace 用 business correlation、Task、Run、epoch、node、call 和父子 span 串联；不同执行节点保持独立身份，不能共享可变 ThreadLocal。业务归属、Tool 真实回执、结果与必要证据以持久数据为准，Trace 是诊断副本。

日志只保留可公开的阶段、动作类型、结果、固定错误码、异常类/代码位置及受控证据引用。不记录模型隐藏推理、reasoning/thought 内容、完整原始输入、工具结果、密钥或任意异常消息。当前 AI 内容捕获默认 off；redacted 必须显式提供脱敏器，不能用截断代替脱敏。原始资料仍按现有资源归属、授权和保留策略存储，不因观测需求复制到日志或 Trace。

user_id、session_id、run_id、task_id、call_id、PR 编号、原始 URL、异常消息不进入指标标签。标签只选固定阶段、状态、结果、传输、方向等低基数维度；模型/工具/租户维度若将来加入，也必须受控且有基数预算。标识符可在权限控制下用于 Trace 查询或日志定位，不无界索引全部正文。

## 本轮交付与验证

- 完整 Context span 及其检索/记忆子关系；首内容后生成时长，成功、失败、取消独立统计。
- SSE headers/body/trailer write promise 的完成时长，测量止于服务器传输边界，不假装是客户端 TTFT。
- 执行与 Worker 阶段桶范围扩至 5 分钟；增加慢请求有限桶与指标标签测试。
- Grafana 配置补齐分阶段 P50/P95/P99、样本量、已知 Token、重试、UNKNOWN 和下游错误；PromQL 通过本机 Prometheus 解析验证。看板文件存在不代表本机已经启动 Grafana。
- 真正的客户端 TTFT、统一完整货币账本与安全聚合指标按上面缺口继续实现，不能以本轮分段监控替代。

看板：[agent.json](../deploy/observability/grafana/dashboards/agent.json)。既有部署与内容治理见 [Langfuse](langfuse.md)。

## 本机发布证据（2026-11-03）

相关 57 项 Java 回归无失败，覆盖 Context 关联、跨线程 Trace 元数据、失败/取消生成区间、90 秒样本的有限桶、高基数标识不入指标标签、SSE promise 完成与失败等边界。看板 42 条 PromQL 在本机 Prometheus 解析成功，23 条告警规则及规则测试通过。

升级前暂停业务新派发，等待在途 Run 结束并核对停机数据库备份；升级后健康 UP、调度恢复。复用已完成的合成 Task 重放 145 个 SSE 帧，验证服务器写时长 histogram 有实际样本、执行桶包含有限 300 秒边界；该验证没有新增模型调用或 GitHub 写入。Grafana 文件配置已更新，本机未为此新建 Grafana 服务。

真实模型长结果探针的成功与失败、分段响应和完整用量边界见 [v6 验证](repo-triage-v6-validation.md)。这些是少量验证，不是 P95/P99 基准。统一缓存/定价/工具成本账本和生产客户端 TTFT 采集仍为明确缺口。
