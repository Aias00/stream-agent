# 应用委派与连接管理

V53 为 v3 三种执行模式增加可选的应用后端委派，并提供连接登记和后台管理。需启用 `AGENT_API_ENABLED` 与 `AGENT_API_EXECUTIONS_ENABLED`，每个应用的委派策略默认关闭。本地运行服务已升级至 V54；升级数据库不代表已开启 v3 或应用委派策略，具体见[部署记录](validation.md#2026-10-28-v54-与-food-业务租户接入部署)。

业务后端仍只持有一把 `X-API-Key`。管理员明确授权该后端作为本应用的用户身份声明方；后端先验证用户登录及业务资源 ACL，再申请限时 `delegation_id`。这个 ID 是持久授权记录的引用，不能单独作为登录凭据，不能跨应用使用。平台验证应用身份和管理员授权的交集，**没有独立验证终端用户登录，也没有实现 OAuth Token Exchange 或签名用户断言**。

Food 继续管理家庭成员、菜单归属及用户对某个任务的读取权限。普通任务查询、结果、取消、人工交互读取及 SSE / WebSocket 仍按应用 API Key 授权。API Key 只能保存在业务后端；它不能发给浏览器作为最终用户隔离凭据。`business_reference`、输入中的 `user_id` 或模型输出均不产生授权。

V54 可选[业务租户与用户身份](application-business-tenants.md)在 Key 之下增加严格归属与配额。签发委派、引用、查看及撤销都必须使用同一对业务头，签发的 `subject` 必须与 `X-Agent-Subject` 一致。它仍是受信后端声明，不能替代 Food 的登录与成员权限检查。

## 管理员配置

在“应用接入”选定应用，打开“委派与连接”。先授予应用 v3 能力版本，再保存显式启用的委派策略：

- `capabilities`：精确的 v3 根能力版本，例如 `menu.review@1`；仍须具备所有基础能力和传递子流程授权。
- `scopes`：`tasks:create`、可选 `tasks:respond`，必须在应用当前 scope 内。
- `resources`：精确资源白名单，例如 `household:42`；不接受通配符。它限定后端可声明的最大集合，Food 还须校验该用户实际拥有的子集。
- `connectionIds`：允许引用的本应用连接。
- `maxTtlSeconds`：1 至 604800 秒。任何策略保存都会增加 revision，使旧委派失效；保存前应评估活动任务。

每个列表最多 64 项，每个应用最多 64 个连接、256 个尚未过期且未撤销的委派。原有 Key 默认 scope 不变；签发委派需另外授予 `delegations:create`，查询需 `delegations:read`，撤销需 `delegations:revoke`。签发 Key 还必须拥有此次委派请求中的 `tasks:create` / `tasks:respond` 权限。

管理接口沿用管理员 Cookie、Origin 与 CSRF 校验，输入 / 输出字段使用 camelCase：

| 接口 | 用途 |
|---|---|
| `GET /api/admin/console/integrations/connection-connectors` | 列出部署登记的连接器、可选凭据引用与操作名，不返回地址、环境变量名或密钥值 |
| `GET/PUT /api/admin/console/integrations/clients/{client}/delegation-policy` | 获取 / CAS 保存策略；不存在时返回 revision=0 的关闭策略 |
| `GET /api/admin/console/integrations/clients/{client}/connections` | 列出本应用连接 |
| `PUT /api/admin/console/integrations/clients/{client}/connections/{id}` | CAS 新建、修改或停用连接；新建 revision=0 |

后台试运行仍使用原来的应用级执行权限，本轮不模拟用户委派；不能通过试运行请求绕过委派校验。

## 业务后端调用

公开接口字段使用 snake_case，完整 Schema 见 [v3 OpenAPI](api/executions-openapi.json)。所有请求仍使用 HTTPS 和 `X-API-Key`。

1. 业务后端验证用户及资源权限后，调用 `POST /api/v3/delegations`，携带 `Idempotency-Key`。以下 `expires_at` 应替换为当前时间之后、策略 TTL 之内的毫秒时间戳：

```json
{
  "subject": "user-123",
  "capabilities": ["menu.review@1"],
  "scopes": ["tasks:create", "tasks:respond"],
  "resources": ["household:42"],
  "connection_ids": [],
  "expires_at": 1793300000000
}
```

返回 201 和 `{ "id": "…", "delegation": { … } }`。主体按 `(client_id, subject)` 隔离，保留大小写，长度至多 128；不映射为平台原生用户或租户。`GET /api/v3/delegations/{id}` 查询当前显式撤销标志与原始声明；`revoked=false` 不等于仍可执行，过期、策略变更、能力撤权或连接失效也会拒绝执行。

2. 按原 v3 协议创建任务，额外传 `delegation_id`。绑定选择器也受同一检查：先解析具体能力版本，再检查该版本是否在委派范围内。

```json
{
  "capability_id": "menu.review",
  "capability_version": "1",
  "input": {"request": "拟定一周菜单"},
  "delegation_id": "00000000-0000-4000-8000-000000000001"
}
```

平台在父任务中冻结主体、能力、scope、资源、连接 revision、策略 revision 和到期时间。公开任务只增加 `delegation_id`；授权快照不注入模型提示、工具参数或会话 profile。现有 `service` 身份和原有工具隔离保持生效，声明资源不自动授予 RAG、Memory 或任意网络调用权限。

3. 对委派任务回答 `HUMAN_INPUT` 时，在原 `expected_revision`、`request_hash`、`response` 之外携带**同一个** `delegation_id`。必须同时通过应用 `tasks:read` / `tasks:respond`、原委派 `tasks:create` / `tasks:respond` 及当前完整能力授权检查。遗漏、更换委派或用未委派的旧入口回复都被拒绝。回答事务记录委派 ID、Key ID、响应和幂等回执；它证明受信后端的声明，不是终端用户签名，也不是针对外部写动作的审批凭证。

4. `DELETE /api/v3/delegations/{id}` 撤销该委派，重复调用保持幂等。显式撤销、策略保存和连接保存会在同一事务内锁定受影响的活动会话并取消 Run，与正在提交的输出串行化；操作返回后，旧 Worker 不能再提交持久输出。到期或部署目录变化则在协调推进、派发与 Worker 的现有授权检查点生效。活动模型请求由既有取消机制结束，已经发送或交付的内容无法收回。等待人工输入不会延长委派有效期，也不能更换主体继续原任务。

API Key 轮换不撤销已接受的委派，新有效 Key 可继续操作同一应用的任务。应用、能力、scope、委派、连接本身的撤权仍实时复核。已提交的幂等创建 / 回答即使之后撤权，凭当前有效 Key 重试原请求仍返回原任务 / 原回执；这只确认历史提交，不启动新的执行。更换委派 ID 或请求内容需使用新的业务幂等命令，不能把失败任务悄悄换身份重跑。

## 宿主连接与凭据

部署方通过 `AGENT_API_CONNECTION_CATALOG` 指向 JSON 文件，例如：

```json
{
  "connectors": [{
    "id": "food-read",
    "endpoint": "https://food.internal.example/api/agent",
    "credentials": {"food-service": "FOOD_AGENT_SERVICE_TOKEN"},
    "operations": ["menus:read"]
  }]
}
```

文件只保存环境变量引用；实际 `FOOD_AGENT_SERVICE_TOKEN` 由部署秘密配置提供。各执行角色需要一致的连接器目录。容器部署需显式挂载文件并传入相应路径；本轮没有自动新增 secret 卷或容器环境透传。不要将真实凭据放入示例、任务输入、连接名称或资源 ID。

连接登记内容为 `clientId,id,name,enabled,revision,connectorRef,credentialRef,operations,resources`。管理员只能选择目录已登记的引用和只读操作；操作名格式限定为 `资源类型:read`、`:list`、`:search`，实际只读语义仍须由后续受控适配器落实。不能通过接口新增 URL、认证头或密钥。委派选择的资源必须同时处于策略和每个被引用连接的资源白名单内。

连接授权还固定部署目标、凭据来源引用和所选操作的摘要。目录改变目标或凭据来源会拒绝旧连接授权，须重新保存连接并签发委派；同一凭据引用下更新实际密钥值不扩大授权。若环境变量来自进程启动环境，轮换实际值仍需按部署方式重启进程。停用连接不依赖原目录仍然存在。

**本轮完成的是连接授权登记、凭据引用解析和失效检查。现有模型 / MCP 调用不会自动改走这个目录，也没有新增向 Food 发送 HTTP 请求的工具。** 下一阶段的受控适配器须在每次外部调用前验证冻结委派、资源和连接，再从宿主取得凭据，只向固定目标注入。凭据解析本身不等于网络或业务权限；不能把这一步直接开放成模型可调用的通用 HTTP 工具。

## 持久化、升级与后续边界

V53 新增连接、委派策略和委派记录，父任务保存委派快照，人工回答保存委派引用。策略、连接变更、签发和撤销写入审计，只含对象 ID、revision、状态、期限等元数据，不含用户声明、资源正文或密钥。写操作沿用租户 → 应用的数据库事务门；显式撤权再按会话 ID 排序加锁，阻止输出跨过撤权事务。Worker 复核只读父授权，不从会话锁反向争抢父任务锁。

升级前备份，停止受理并统一升级 Gateway / Runtime / Worker，执行 V52 / V53 后再启用。旧 Worker 不识别委派，禁止与新受理节点混跑。现有无委派的 v1/v2/v3 任务及历史幂等指纹保持兼容；委派是可选请求字段，并不强制旧应用为所有任务提供用户身份。

过期只结束授权，不删除委派、主体、资源、命令回执或历史快照；事件保留策略不负责这些记录清理。正式上线前仍需数据保留策略与 MySQL 多实例验证。后续尚缺：独立用户签名断言 / 联邦身份、自动资源授权同步、凭据保险库和按用户 OAuth 连接、受控读取适配器、外部写入的业务 operation_id / 回执查询 / UNKNOWN 对账。本轮不宣称已经具备上述能力。
