# 自动任务路由与规则快速路径

中台提供应用侧自动任务路由：从已有、已发布、已授权的 v3 能力中选择目标，再复用统一执行器。目标可以是单 Agent、固定 Workflow 或多 Agent 定义。平台不包含 PR、贡献提名等业务判断代码；业务通过管理配置声明规则。

本版本已实现规则快速路径、默认目标、显式目标、影子评估、输入校验、持久决策及原子派发。未接入模型分类兜底；没有规则和默认目标时返回 `NO_MATCH`，由业务追问或显式指定目标，不会隐藏调用分类模型。原生聊天仍按会话绑定 Agent，本入口不会改变会话归属、跨设备连接或历史作用域。

```mermaid
flowchart TD
    A[应用请求与幂等键] --> B[身份 / 业务租户 / 用户校验]
    B --> C{已有派发回执?}
    C -->|是| D[返回原路由决策与 Task ID]
    C -->|否| E[加载活动策略版本与授权候选]
    E --> F{指定目标?}
    F -->|是| G[验证指定目标]
    F -->|否| H[按优先级匹配规则]
    H --> I{唯一可用目标?}
    I -->|冲突| J[AMBIGUOUS：需要澄清]
    I -->|匹配但不可用| K[UNAVAILABLE：不降级改派]
    I -->|无匹配| L{配置默认目标?}
    I -->|是| M[校验目标输入 Schema]
    G --> M
    L -->|有| M
    L -->|无| R[NO_MATCH：需要明确任务]
    M -->|参数不完整或不合法| N[NEEDS_INPUT：不创建任务]
    M -->|合法| O[同事务保存决策与创建 v3 Task]
    O --> P[现有准入 / 排队 / Worker / 取消与恢复]
    P --> Q[现有 SSE / WS / 查询结果]
```

## 启用与兼容

```properties
agent.routing.enabled=true
agent.routing.max-decisions-per-client=100000
```

环境变量为 `AGENT_ROUTING_ENABLED`、`AGENT_ROUTING_MAX_DECISIONS_PER_CLIENT`。路由还要求 `agent.api.enabled=true`、`agent.api.executions-enabled=true`；多 Agent 目标另受现有 `agent.api.multi-agent-enabled` 限制。

默认关闭。V82 只增加路由表，不改已有 v1/v2/v3 的直接调用契约。新模块不自动迁移 PR 审阅业务，也不修改现有 Agent 授权。启用前按现有流程备份数据库，应用增量迁移，再发布策略、创建活动绑定。关闭路由开关不会停止已经进入统一执行器的任务。

## 规则结构

管理员先发布目标能力并授予应用，再发布应用自己的路由策略：

```json
{
  "id": "business-router",
  "version": "1",
  "rules": [
    {
      "id": "pr-review-type",
      "priority": 100,
      "all": [
        {"pointer": "/task_type", "operator": "EQUALS", "value": "pr_review"}
      ],
      "target": {"id": "review.execution", "version": "1"}
    },
    {
      "id": "nomination-command",
      "priority": 90,
      "all": [
        {"pointer": "/text", "operator": "COMMAND", "value": "/nominate"}
      ],
      "target": {"id": "nomination.execution", "version": "1"}
    }
  ],
  "defaultTarget": null
}
```

规则优先级取值 0–10000，数值大者优先。同一规则的条件全部满足才命中。只考虑最高匹配优先级：多个规则指向同一目标时合并命中记录，指向不同已授权目标时返回 `AMBIGUOUS`。最高优先级的匹配目标均不可用时返回 `UNAVAILABLE`，不自动转给低优先级或默认 Agent。

| 操作符 | 语义 |
|---|---|
| EQUALS | 标量精确匹配，保持字符串、布尔值、数字的类型区别 |
| EXISTS | 字段存在且不为 null；省略 value |
| COMMAND | `/text` 开头的完整命令，后面只能结束或跟空白；`/reviewing` 不命中 `/review` |

允许的路径为 `/text`、`/task_type`、`/channel` 和 `/input` 下的简单嵌套字段。首版不执行任意脚本、正则、外部 URL 或 JSON Pointer 转义段。每个策略最多 64 条规则，每条最多 8 个条件，策略 JSON 最多 64 KiB；每个应用最多保存 256 个不可变策略版本。

`task_type`、`channel` 和 `input` 都是调用方提供的路由提示，不是平台对事件真实性的证明，也不会扩大权限。Webhook 验签和业务事件真实性仍由可信业务接入层负责。逻辑 Channel 不替代用户身份或动作授权。

## 管理与影子验证

管理接口前缀：`/api/admin/console/integrations/clients/{client}/routing`，沿用管理登录、Origin 校验、CSRF 和审计。

| 方法与后缀 | 行为 |
|---|---|
| GET /policies | 查询已发布策略版本元数据 |
| POST /policies | 发布不可变版本；相同内容重试幂等，不同内容复用版本号返回 409 |
| GET /policies/{id}/versions/{version} | 查看完整策略 |
| PUT /policies/{id}/versions/{version} | `{"enabled":false}` 停用版本 |
| GET /binding | 查询活动绑定 |
| PUT /binding | 使用当前 revision 更新策略版本和 ACTIVE／SHADOW／DISABLED 模式 |
| GET /binding/history | 最近 100 次绑定修订；回滚通过当前 revision 指回历史策略版本完成 |
| POST /preview | 用有效应用 Key ID 和样例请求评估，不需要填写 Key 正文 |

绑定示例：

```json
{"revision":0,"policyId":"business-router","policyVersion":"1","mode":"SHADOW"}
```

后台“接入应用 → 自动任务路由”提供策略发布、活动绑定、历史查看和规则试跑。试跑请求为 `{"keyId":"<有效Key ID>","request":{...}}`，按所选 Key 的权限评估，不创建 Task，不调用模型，不保存路由回执；仍计入现有应用请求频率。

SHADOW 模式保留 `proposal` 供观察，但只允许请求显式指定的授权目标执行；没有显式目标时返回 `SHADOW_ONLY`，不会真的自动派发。确认样例与真实回执后，将绑定切换为 ACTIVE。DISABLED 拒绝新的路由请求；已接受请求的幂等回执仍可重放。

## 应用调用

沿用 `X-API-Key`、`X-Agent-Tenant`、`X-Agent-Subject`。预览和派发需要 `tasks:create`，查询回执需要 `tasks:read`。

| 接口 | 行为 |
|---|---|
| POST /api/v3/routes/preview | 返回当前策略评估，既不保存决策也不派发 |
| POST /api/v3/routes/dispatch | 要求 Idempotency-Key；保存决策并按需创建 v3 Task |
| GET /api/v3/routes/decisions/{id} | 按应用、业务租户和用户查询回执 |

```json
{
  "task_type": "pr_review",
  "text": "审阅该 PR",
  "channel": "web",
  "input": {"text": "由业务构造的完整审阅输入"},
  "business_reference": {"pull_request": "8365"}
}
```

显式目标使用 `"target":{"id":"review.execution","version":"1"}`，优先于规则，但仍须是已授权的已发布能力。省略 input 时中台只构造 `{"text":"请求的text"}`；其他业务参数不会由路由器编造。input、context_refs、business_reference 和 delegation_id 复用现有 v3 校验与作用域。

成功派发返回 202，包括决策 ID、冻结的策略 ID／版本／哈希、绑定修订、命中规则、目标和 `task_id`，以及 task、events、result 的站内链接。后续继续使用 `/api/v3/tasks/{task_id}` 的查询、SSE、取消、交互和结果接口。

没有派发时返回 200：

| outcome | 含义 |
|---|---|
| NO_MATCH | 无规则或默认目标；应追问或让用户指定能力 |
| AMBIGUOUS | 同优先级存在不同目标；应澄清 |
| UNAVAILABLE | 目标未授权、已撤销、停用或受部署开关限制 |
| NEEDS_INPUT | 目标 Schema 校验失败；missingFields 列出缺少的顶层必填字段，其他类型错误可能为空 |
| SHADOW_ONLY | 影子模式下没有指定实际执行目标 |

这类派发回执也会持久化。补充参数后使用新的幂等键；同键改参数返回冲突，不能把“修正输入”当作原请求重试。

## 权限、幂等与容量

活动模式的显式目标直接进入授权校验；规则路径仅加载最高匹配优先级的相关候选，避免扫描无关能力。规则不授予能力、工具或资源权限。候选验证应用和能力授权、叶节点可用性、检索及委派约束；实际执行仍经过完整的 Schema、上下文资源、Agent ACL、准入与预算校验。预览是当前路由与输入校验结果，不是预留资源或保证之后一定可执行。

派发在租户事务和应用锁内完成：路由决策与 Task 一起提交或回滚。唯一回执键包含应用及业务租户／用户作用域，Key 轮换可继续查原回执。相同键重试不重新分类、不创建新 Task，不受之后策略切换或回滚影响；新请求使用新活动版本。内部任务命令使用独立 namespace，不与调用者直接提交的 v3 命令冲突。

任务继续复用统一执行器的队列、并发、背压、租约、取消和恢复。路由没有自行创建 Worker 或内存工作队列。容量不足的事务不会留下“已派发但没有 Task”的记录。每应用决策默认最多 100000 条，可调上限 1000000；达到限额返回非自动重试的 `ROUTE_STORAGE_LIMITED`，已有回执仍可重放。当前不自动删除回执，避免静默失去去重保证；运维需按业务保留契约管理容量。

## 可观测与验证

- Trace 增加 `agent.routing`，关联决策 ID、策略版本、规则 ID、选择来源与 workflow ID；实际任务作为子链路继续执行。
- `agent.routing.duration` 提供直方图，可查询分位数；指标标签仅使用有界 outcome 和 source，不使用 user_id、session_id、规则 ID。
- 决策记录保存路由／派发耗时、元数据和输入哈希，不保存用户正文、模型隐藏推理或凭证。没有分类模型消耗；执行成本仍归入现有 Task。
- 回归覆盖优先级、命令边界、歧义、撤权、影子模式、Schema、版本冲突、回滚、并发去重、业务用户隔离、事务回滚、HTTP 鉴权和默认关闭，以及管理端只评估不派发。

后续模型分类应作为独立、可取消、有预算的异步阶段，在事务外运行，并只从授权候选中选择；不能把模型网络调用放进当前派发事务。原生账号聊天的逐轮跨 Agent 路由也需要单独的发布、上下文交接和权限快照契约，不能靠修改共享 Session 的 agent_id 实现。
