# 统一执行定义治理

状态：当前工作区已实现 v3 定义的持久草稿、版本差异、预检发布、应用活动版本绑定及回滚。协议见[治理 OpenAPI](api/execution-governance-openapi.json)与[v3 调用 OpenAPI](api/executions-openapi.json)。需要 `AGENT_API_ENABLED=true` 和 `AGENT_API_EXECUTIONS_ENABLED=true`；动态多 Agent 调用仍需要其独立开关。代码实现不代表现有服务已经升级。

发布版本始终不可变。草稿属于管理员控制面，API Key 只能发现并调用当前应用获授权的版本或活动绑定。绑定只是版本选择，不授予能力权限，也不修改在途任务的冻结定义。

## 草稿、预检与发布

后台“统一执行能力”新增持久 JSON 草稿，可创建草稿或从已发布版本复制。草稿允许缺少配置，便于分次编辑；只有预检和发布时才严格校验三种模式、基础能力、Schema、预算及冻结契约。复制旧版本后需修改版本号，不能覆盖已发布内容。

步骤为：保存草稿 → 预检当前修订 → 核对版本与定义摘要 → 发布。预检不执行模型、工具或处理器，不创建任务，不预占版本，也不能证明当前有在线且兼容的 Worker。正式发布重新读取草稿、校验基础能力及定义摘要，并在同一事务中写入不可变版本、更新草稿状态和审计。

管理根路径为 `/api/admin/console/integrations`。所有接口要求管理员会话 Cookie；写入与预检额外校验准确 Origin 和 `X-CSRF-Token`，应用 API Key 不可替代管理身份。

| 方法与后缀 | 用途 |
|---|---|
| `GET /execution-drafts?limit=100&cursor=...` | 分页摘要，不返回完整正文 |
| `GET /execution-drafts/{uuid}` | 读取草稿与当前修订 |
| `PUT /execution-drafts/{uuid}` | `{expectedRevision,publication}` 保存 JSON 对象 |
| `POST /execution-drafts/{uuid}/preflight` | `{expectedRevision}`，返回 `definitionHash` 及目标版本 |
| `POST /execution-drafts/{uuid}/publish` | `{expectedRevision,definitionHash}` 发布 |
| `POST /execution-drafts/{uuid}/archive` | `{expectedRevision}` 归档未发布草稿 |
| `GET /execution-drafts/{uuid}/diff?baseVersion=1` | 与同一能力的已发布版本比较 |

创建时由客户端生成并保留小写 UUID，`expectedRevision=0`；后续保存使用服务端返回的修订。状态为 `DRAFT / PUBLISHED / ARCHIVED`，只有 DRAFT 可编辑或归档，最多同时存在 256 个 DRAFT。归档不删除数据库记录。HTTP 正文最多 131072 UTF-8 字节、深度 24；命令拒绝未知字段、重复字段、尾随 JSON 和类型强转。

预检摘要对应保存后的修订和冻结定义，编辑后必须重新保存、重新预检。发布时修订或摘要不一致返回 409；相同发布命令在响应丢失后重试，返回已经发布的同一结果，不重复创建版本。保存、发布或绑定更新发生网络错误时，后台保留本地编辑，并要求读取原 UUID / 绑定名核对，不能自动换 ID、增加版本号或把未知结果当作失败后重新创建。

差异返回 JSON Pointer 路径、`add/remove/replace` 和变更前后规范化 JSON 的 SHA-256，不复制完整提示词或配置正文。完整草稿先按 Publication 补齐缺省字段，未完成草稿比较原 JSON。数组作为整体比较，最多 128 项；另有单路径 4096 UTF-8 字节及完整差异响应 131072 字节预算。超限设置 `truncated=true` 并省略后续差异，不返回被截短的伪路径。比较对象是 publication，不是冻结叶子中的私有提示词；字段差异也不构成向后兼容性证明。审计保存身份、修订及摘要，不保存草稿正文。

原直接发布 `/execution-definitions` 保持兼容，仍执行发布校验；需要多人编辑与预检确认时使用草稿流程。现有基础能力 v1/v2 的发布方式保持不变。

## 应用活动版本与回滚

例如为 Food 建立名为 `menu-production` 的绑定，指向 `menu.generate@1`。验证新版本后，将同一绑定切至 `menu.generate@2`；发生问题时通过相同 CAS 更新选择历史版本。回滚改变后续新任务的版本选择，不撤销外部效果、不取消旧任务、不覆盖已发布版本。

后台在应用统一执行授权旁提供绑定目录、当前目标和历史。启用或切换时，服务器校验应用当前拥有顶层能力及全部基础能力授权；不会因绑定自动扩大授权。即使应用或能力已撤权，管理员仍可停用绑定。

| 方法与后缀 | 用途 |
|---|---|
| `GET /clients/{client}/execution-bindings` | 分页查看应用绑定 |
| `GET /clients/{client}/execution-bindings/{name}` | 读取当前选择和修订 |
| `PUT /clients/{client}/execution-bindings/{name}` | 创建、切换、停用或回滚 |
| `GET /clients/{client}/execution-bindings/{name}/history` | 分页读取成功变更历史，最新修订在前 |

更新正文示例：

```json
{
  "expectedRevision": 2,
  "capabilityId": "menu.generate",
  "capabilityVersion": "1",
  "enabled": true
}
```

名称在应用内唯一，匹配 `[a-z0-9][a-z0-9_.-]{0,63}`，每应用最多 64 个。首次创建使用修订 0；后续更新使用当前修订，并在同一应用准入事务中保存选择、追加历史与审计。并发更新只有一个可成功，409 后先读取当前值再作决定。绑定和历史暂不提供删除、自动清理或跨应用复制接口。

## 业务调用与幂等

业务可以继续显式提交 `capability_id + capability_version`，也可以改用以下选择器，两种方式严格二选一：

```http
POST /api/v3/tasks
X-API-Key: <application-key>
Idempotency-Key: <stable-business-operation-id>
Content-Type: application/json
```

```json
{
  "capability_binding": "menu-production",
  "input": {"text": "制定一周高蛋白菜单"},
  "business_reference": {"request_id": "menu-request-42"}
}
```

`GET /api/v3/bindings?limit=100&cursor=...` 需要 `capabilities:read`，只公开当前启用且有权限的绑定名称、修订、能力 ID / 版本和模式。任务响应仍明确返回实际冻结的 `capability_id / capability_version`，现有状态、结果、SSE / WebSocket 和 ACK 路径保持不变。

受理事务先查幂等记录，再解析绑定。绑定调用的请求指纹记录原选择器、输入和业务引用，不包含随后可能变化的目标版本。因此：

- 同一幂等键、相同原请求，在切换、回滚或停用绑定后仍返回原任务；仍需要有效应用 Key 和相应请求权限。
- 新业务意图使用新幂等键，解析当时的活动版本并冻结。
- 同一键改输入、业务引用或选择器返回冲突；不能把原显式版本请求改为绑定请求后仍期望相同指纹。
- 已接受任务执行时继续检查原版本的当前授权与启用状态。只切换绑定不撤权；停用原定义或撤销原授权仍会阻止原任务继续执行。

## 升级与范围

V50 新增草稿、应用绑定和历史表，不改写原发布版本、授权、任务或幂等记录。先备份并完成迁移，升级处理这些管理与 v3 请求的 Gateway，再启用绑定调用；旧 Gateway 会拒绝新字段，不应在混合入口上发送新选择器。所有执行仍使用已有冻结定义；涉及三模式、处理器或 V49 父事件的升级约束继续遵循[分布式部署](distributed-deployment.md)。

当前提供显式版本选择与回滚，没有自动灰度比例、流量实验、发布审批人或自动质量评估。人工交互、handoff、条件 / 循环 / 子流程仍属于后续执行能力；绑定历史不是业务操作回执。
