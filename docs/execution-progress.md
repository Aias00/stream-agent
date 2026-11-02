# 流式执行过程与运行保护

应用任务 v1/v2/v3 均可订阅既有 `GET /api/v{n}/tasks/{id}/events` SSE。此次增加类型化 PROCESSING 投影，保留原事件名、持久 event_id、断点重放、可选 ACK、限流与背压约束；WebSocket 继续复用同一持久事件源。订阅只观察已有任务，不创建执行，断开订阅不取消任务。

## 结构化过程

事件 `data.processing`（v1 裸正文为 `processing`）包含：

```json
{
  "type": "PROCESSING",
  "component_type": "ToolCall",
  "component_id": "tool-call-uuid",
  "parent_id": "task-uuid",
  "name": "knowledge_search",
  "status": "EXECUTING",
  "state": "STARTED"
}
```

组件类型为 ToolCall、SubAgentCall、Agent、Plan；实际执行为 EXECUTING，终态为 FINISHED，尚未开始为 PENDING。`state` 保留真实状态，FINISHED 不等于成功：FAILED、CANCELLED、EXPIRED、UNKNOWN、SKIPPED 必须分别展示。工具投影仍受 v2 冻结契约的白名单控制，不公开普通写工具、参数、凭证或内部异常；UNKNOWN 不能伪装成功。

v3 节点事件包含 `processing` 和 `plan`。Plan 带 `completed`、`settled`、`total` 与子任务列表，可显示“执行计划（2/5 已完成）”；SKIPPED 计入 settled，不能当作成功增加 completed。节点的 component_id 为 `父任务:节点`，子工具在前端挂到该节点；多轮委派使用不同节点 ID，不共用一个全局“当前 Agent”。子 Agent 内部工具与文本通过其受权子 Task SSE 读取，父事件不复制所有工具日志。

后台试运行新增 Cookie 认证 SSE：

- `GET /api/admin/console/integrations/clients/{client}/execution-trials/{id}/events?key_id=...`
- `GET .../{id}/nodes/{node}/events?key_id=...`

`key_id` 只是管理员选择的配置，不能代替管理 Cookie；拒绝 X-API-Key / Authorization 混用。打开时校验该试运行及节点的应用归属；读取和续租持续校验管理会话，原事件源持续检查应用 Key 和权限。没有下发应用 API Key 给浏览器。最多三个子流与一个父流，沿用全局/应用连接额度。

试运行页面实时展示 Plan、Agent/子 Agent、内部工具及文本预览，保留 REST 状态与结果作为断流兜底。预览明确标记“未校验”，不写业务数据；最终结构化结果仍经原 Schema 验证与业务验收。切换应用/任务会关闭旧订阅并清空旧片段，组件按稳定 ID 更新，避免重放或并发串流混淆。

## 工具超时与重试

`AGENT_TOOLS_CALL_TIMEOUT_MS` 默认 8000，逐次调用建立独立期限，并取本轮工具总预算和任务剩余预算的较小值。可配置单工具 `agent.tools.timeouts.<tool>.timeout-ms`（1～60000）与 `.max-retries`（0～5）；重试次数继续受已发布 Agent 策略上限限制。

只读工具对可重试的网络/超时错误使用现有指数退避和抖动，失败结果进入工具消息，Agent 可继续推理。达到单次期限会记录 tool_timeout；写操作不因网络错误盲目重试，已调用但结果不确定仍为 UNKNOWN 并停止。身份撤销、取消、epoch/lease 失效不是普通网络错误，不降级成可继续执行的成功。

网络适配器须遵守 Invocation 的剩余期限与 checkActive，内置 HTTP/MCP 调用使用该期限。任意自定义、阻塞且不合作的第三方 Invoker 不会因为设置一个时间字段就获得强制终止保证；不将其挪到丢失身份 ThreadLocal 的后台线程来假装超时。

## ReAct 上限与收尾

保留 `maxRounds`、最大工具数、总时间和上下文预算。达到迭代或调用数上限后，不再暴露工具，追加明确说明并进行一次纯文本/结构化最终回答，要求总结已证实进展和未完成内容，仍受 Worker 任务期限、Token 预算和结果 Schema 约束。这是最多 N 个工具推理轮次加一次收尾，不是无限重试模型。无效结果仍失败，不为满足“优雅退出”伪造通过业务验收。

## Plan 与取消

现有工作流在父任务/应用锁内检查前驱状态，只有成功完成或带合法回退结果的 SKIPPED 前驱可解锁后续节点；LLM 不能直接修改数据库状态。顺序 Plan 显式串联 `dependsOn`（或结果绑定依赖），并使用 `maxParallel=1`，同一时刻最多一个执行子任务。仅设置并发为 1 不会给独立 DAG 节点隐式添加先后关系。显式并行 Workflow 保留其发布时并发上限，不能把这一规则误用于禁止所有 DAG 并行。动态规划器提交的成员、输入、轮次和并发同样由服务端校验。

取消父任务在持久事务中取消尚活跃的子任务，协调器与取消争用同一锁，避免取消后再派发新子任务。运行中的父/子 Agent 在模型轮次、工具前、等待重试及结果提交时检查取消与执行权，迟到响应不能提交结果。模型订阅/连接会取消，但已送达外部系统的请求或副作用不能保证回滚；不确定写操作保留 UNKNOWN 与人工核对边界。
