# 任务交付工具授权

PR 的“生成审阅建议”和“向 GitHub 提交审阅”是两个不同权限边界。模型结果不得直接等同于写操作授权。当前将自动提交和页面手动提交共同收口到任务绑定的交付工具协议；未授权时分析正常完成，自动交付返回 ADVICE_ONLY，页面写操作拒绝。

## 两种工具执行位置

- 模型推理循环里的工具继续使用 ToolRegistry／ToolEngine／ToolLedger，受发布能力的 allowedTools、Schema、预算、运行租约等约束。
- 结果生成后的交付工具由可信业务适配器执行，使用 TaskDeliveryTools 策略和台账。它不把 v1 的“零历史、无模型工具”契约改成可以调用任意写工具，也不向模型暴露 GitHub 凭证。交付工具是 Agent 的另一项显式工具配置，不能从 verdict、自动提交开关或 API Key 推断授权。

当前 PR 交付工具为 `github_review_submit@1`。中台代码使用通用工具名／版本／操作／资源模型；GitHub 契约由部署配置登记，凭证与固定 GitHub HTTP 实现仍在业务适配器中。它不是允许模型传入命令的 `gh` shell 工具，也不支持代码推送、合并 PR 或任意 GitHub URL。

## 授权交集

写操作必须同时满足：

1. 部署通过 `AGENT_API_DELIVERY_TOOL_CATALOG` 安装工具契约，包含工具名、版本、允许操作和参数 Schema；请求不能安装工具。
2. 管理员为 Agent 配置 enabled 的交付工具策略，逐项指定工具版本、操作、资源与允许的应用 ID。
3. 应用和当前 Key 都具备 `tools:execute`，准备／开始操作还需 `tasks:create`；记录回执还需 `tasks:read`。
4. 任务属于该应用、业务租户和 Subject，已经成功完成且结果 VALIDATED。
5. 任务接受时已有对应策略快照；后来给 Agent 增加授权不会追授旧任务。新任务冻结策略 revision 与已安装契约摘要。
6. 开始写操作前重新检查 Agent／应用／能力的启用、能力授权、当前策略 revision 和工具契约摘要。策略修改、停用或撤权会阻止尚未开始的旧操作。
7. PR 业务继续检查当前 head、证据覆盖、CI、review verdict 和目标仓库。工具授权不取代这些业务校验。

默认没有任何 Agent 策略，也不自动给当前应用／Key 增加工具 scope。本轮只安装工具登记，不启用实际 GitHub 写权限。原有 API Key 和 GitHub 凭证不旋转、不扩大权限。

## 管理协议

均使用现有管理会话及 CSRF：

- `GET /api/admin/console/integrations/delivery-tool-catalog`：已登记工具。
- `GET /api/admin/console/integrations/agents/{agent}/delivery-tools`：Agent 策略，无配置返回 revision 0、disabled。
- `PUT /api/admin/console/integrations/agents/{agent}/delivery-tools`：携带 expected revision（正文 revision），变更写入管理审计。

例如以下是明确关闭的配置示例，不是默认启用建议：

```json
{
  "agentId": "repo-triage",
  "revision": 0,
  "enabled": false,
  "tools": [{
    "tool": "github_review_submit",
    "version": "1",
    "operations": ["COMMENT"],
    "resources": ["apache/shenyu"],
    "clients": ["repo-triage-development"]
  }]
}
```

APPROVE／REQUEST_CHANGES 必须单独出现在允许操作列表，不能因为允许 COMMENT 就执行。工具目录样例见 `examples/repo-triage/github-delivery-tools.example.json`。中台只保存配置引用和授权，不接收 GitHub token；本轮尚未提供图形化策略编辑器。

## 执行与未知结果

适用于 v1／v2 Task，所有调用沿用原应用身份：

| 调用 | 用途 |
|---|---|
| `POST /api/v{1,2}/tasks/{task}/delivery-tools` | 使用 Idempotency-Key 准备操作，绑定工具、版本、操作、资源和完整参数摘要 |
| `POST .../{operation}/start` | 重新授权并从 PREPARED 改为 STARTED；仅首次返回 execute_once=true |
| `GET .../{operation}` | 查询操作状态和回执，读取权限仍按原任务归属检查 |
| `POST .../{operation}/receipt` | 写入 external_id 回执，同一回执幂等，改变回执返回冲突 |

业务先获得授权，再持久化 SUBMITTING 意图并调用 start，只有明确收到首次执行许可才向 GitHub POST。相同 Task＋幂等键改变参数被拒绝；任务最多准备 64 个操作。工具参数必须通过部署登记的 Schema，不能临时提供 URL 或凭证。

STARTED 表示外部效果可能已发生，GET 显示 effect=UNKNOWN，不能通过再次 start 自动重写。start 响应丢失、GitHub 响应丢失或回执落库失败时，业务按原 commit、内容标记、操作和操作者查询 GitHub；找到后补回执，没有找到则等待人工确认，不自动重复 POST。已完成 Run 的取消不会撤销已发生的 GitHub 写入。

跨系统不能靠两个数据库事务保证恰好一次；该协议提供写前显式许可、稳定操作身份与未知结果保护。可信业务适配器必须遵循 execute_once 约束；持有 GitHub token 的恶意宿主仍可绕过代码直接访问 GitHub，这个问题属于凭证隔离，不能靠中台授权接口凭空消除。

旧交付记录可继续只读核对和展示，不自动生成新授权，也不为“恢复自动发布”重跑历史任务。

## 本地验证与启用状态（2026-11-05）

中台及 PR 业务适配器已升级并重启。GitHub Review 工具仅登记目录，未为现有 Agent、应用或 API Key 新增权限；当前 PR 结果仅作为建议保存，不自动提交 GitHub。启用必须显式配置 Agent 策略和应用／Key scope，且只对之后接收的新任务生效。

业务回归 291 项：290 通过、1 跳过（未发布的压缩提示优化）。工具授权专项覆盖默认拒绝、任务授权冻结、撤权、跨应用隔离、单次启动和回执幂等；验证没有触发真实 GitHub 写入。

## 旧统一工具配置入口（兼容接口）

管理配置统一使用 `GET /api/admin/console/integrations/agents/{agent}/tools` 和对应的 `PUT`。不再需要分别维护模型工具列表和适配器授权请求。示例：

```json
{
  "agentId": "repo-triage",
  "agentRevision": 12,
  "adapterRevision": 1,
  "adapterEnabled": true,
  "tools": [{
    "tool": "github_review_submit",
    "version": "1",
    "executor": "ADAPTER",
    "operations": ["COMMENT", "APPROVE", "REQUEST_CHANGES"],
    "resources": ["apache/shenyu"],
    "clients": ["repo-triage-development"]
  }]
}
```

模型工具同样放在 `tools` 中，使用 `executor: MODEL`；现有模型工具按注册名称识别，`version` 为 null，operations/resources/clients 为空。适配器工具使用版本化授权。executor 描述执行位置，不限制何时读写。当前模型工具的资源级约束仍由原工具契约执行，不支持通过此入口赋予新的细粒度权限。

PUT 是完整替换，必须带 GET 返回的两个版本号；任何一类授权校验失败，整个事务回滚。不变配置不递增版本。adapterEnabled 是旧适配器总开关的兼容字段，现阶段保留。旧 allowedTools、delivery-tools API 和数据库表仍作为兼容投影，现有发布与任务快照不改写；因此本次是配置入口统一，并非执行器或 GitHub 读取链路的迁移。新接口需部署新版服务后使用。

后续已收敛为 Agent 内嵌 tools、单 revision 的管理模型。新接入应使用标准 Agent 管理 API，见 [Agent 工具管理](agent-tool-management.md)。本节双版本入口只保留兼容，不是新的配置格式。

## Agent ACL 收口

新代码将资源授权独立到 Agent ACL。旧工具授权接口仅保留兼容，不能替代 ACL；新 Run 缺少授权即拒绝，旧 Run 缺少授权快照也不能执行新的工具操作。部署与迁移步骤见 [Agent ACL](agent-acl.md)。本文前述工具内嵌操作／资源字段属于旧版本协议。

2026-11-06 本地已部署 V79 和独立 Agent ACL，替代前述部署状态。实际授权与验证见 [本地部署验证](agent-acl.md#本地部署验证2026-11-06)。
