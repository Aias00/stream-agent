# 管理后台与多个 Agent

管理页面位于 `/admin/`，聊天页面提供“管理后台”入口。后台可以管理多个 Agent、查看租户与用户目录、设置权限上限与租户配额、阻断身份，以及查看操作审计。后台默认关闭，没有内置管理员密码、公开测试密码或自动创建的生产账号。

![管理后台实际页面，模拟模型与匿名聊天部署](images/admin-console.png)

## 首次启用

管理登录使用部署方自行生成的 `AGENT_ADMIN_KEY`。它与普通用户 JWT 独立；拿到用户 scope 或某个聊天会话的恢复凭据，不能登录后台。当前只有平台管理员这一种管理权限，没有租户管理员委派、成员邀请或细粒度后台角色。

已有 `.env` 时编辑原文件；首次部署可复制 `.env.example`。在自己的终端生成随机密钥，例如运行 `openssl rand -hex 32`，将输出仅保存到本机 `.env` 或部署 Secret 的 `AGENT_ADMIN_KEY`，不要提交、截图或发给普通用户。启用时要求密钥至少为 32 个 UTF-8 字节。

```dotenv
AGENT_ADMIN_CONSOLE_ENABLED=true
# AGENT_ADMIN_KEY 填写在本机生成的私有随机值，此处没有可用默认值。
AGENT_ADMIN_KEY=
AGENT_ADMIN_COOKIE_SECURE=true
# 反向代理终止 HTTPS 时设置准确的外部 Origin，不带路径。
AGENT_ADMIN_PUBLIC_ORIGIN=https://your-management-host.example
```

本机 HTTP 开发可显式设置 `AGENT_ADMIN_COOKIE_SECURE=false`，同时保持服务只对本机或受控网络开放；默认的 Secure Cookie 用于 HTTPS。不要在共享机器、公共 HTTP 入口或面向普通用户的页面公开管理密钥。管理后台和用户聊天共用应用 HTTP 端口，Actuator 的独立管理端口不承载该页面。

根目录 Docker Compose 已传入这些配置、JWT 认证配置与租户配额。保存后执行：

```bash
docker compose up -d --build --wait --wait-timeout 300
```

本机无 HTTPS 代理的开发入口是 `http://127.0.0.1:8080/admin/`，此时需选择上面的显式 HTTP Cookie 配置，`AGENT_ADMIN_PUBLIC_ORIGIN` 留空或设为完全相同的 HTTP Origin。仅 `docker compose restart` 不会更新容器环境变量。裸 Java 使用 `scripts/dev.sh` 会加载 `.env`；直接运行 JAR 需自行导出环境变量。

| 配置 | 默认值 | 行为 |
|---|---|---|
| `AGENT_ADMIN_CONSOLE_ENABLED` | `false` | 关闭时 `/api/admin/console` 管理接口不可用 |
| `AGENT_ADMIN_KEY` | 空 | 启用管理后台时需至少 32 字节；不下发到页面配置 |
| `AGENT_ADMIN_COOKIE_SECURE` | `true` | 管理会话 Cookie 标记 Secure；HTTP 开发须显式关闭 |
| `AGENT_ADMIN_PUBLIC_ORIGIN` | 空 | 未设置时匹配请求自身 Origin；设置后只接受该准确外部 Origin |

多 Gateway 部署共享数据库和相同管理配置。示例分布式 Nginx 与 Kubernetes Ingress 默认不开放 `/api/admin`；启用后台后仍需通过受控管理入口配置准确路由、TLS 与 Origin，不要把所有运维接口一起放开。管理域名必须同时提供页面资源与 `/api/admin/console`，保证 Cookie 与 CSRF 同源。

## 管理会话与浏览器安全

登录请求为 `POST /api/admin/console/login`，正文 `{ "key": "本机输入的管理密钥" }`。前端提交后清空输入，不把部署密钥写入 localStorage、IndexedDB、聊天上下文或普通 API 请求头。服务端验证后创建持久化管理会话，数据库保存凭据摘要；Cookie 为 `stream_agent_admin`，具有 `HttpOnly`、`SameSite=Strict`，路径限制在 `/api/admin/console`。会话绝对有效期为 30 分钟。

管理页面从已认证会话取得 CSRF token，保留在页面内存。写操作需要管理 Cookie、准确的 `Origin` 以及 `X-CSRF-Token`；登录也校验 Origin。服务端不根据任意 `X-Forwarded-*` 头猜测可信外部地址，TLS 代理应设置 `AGENT_ADMIN_PUBLIC_ORIGIN`。页面遇到 401 会清理已载入的管理数据并返回登录；退出会撤销服务端管理会话。

管理密钥轮换会使旧管理 Cookie 失效；多 Gateway 应同步更新配置，避免节点之间使用不同密钥。普通服务重启在数据库、密钥和有效期保持不变时可恢复管理会话，刷新页面会重新取得内存 CSRF token。

后台入口开关与用户认证开关独立：匿名开发时可以配置 Agent，但用户权限、租户配额与身份阻断的变更要求 `AGENT_AUTH_ENABLED=true`，未开启时返回 409。使用这些功能前，必须在 Gateway、Runtime、Worker 配置一致的可信 JWT / JWKS 身份源，详见 [身份与租户治理](security-tenancy.md)。管理后台不签发用户 JWT，也不负责账号注册或登录跳转。

登录限流为当前节点看到的每个来源 IP 每分钟 10 次、节点总计每分钟 60 次，成功和失败均计入。最多保留 1024 个来源状态；不信任客户端提供的转发 IP。反向代理后的多个用户可能共用代理 IP 的额度，各节点也不共享限流计数。超过限制返回 429。

管理 JSON API 均位于 `/api/admin/console`，响应禁止缓存：

| 路径 | 方法与用途 |
|---|---|
| `/login`、`/session`、`/logout` | POST 登录、GET 恢复管理会话与内存 CSRF、POST 退出 |
| `/overview` | GET 供应商公开概况、部署工具上限、身份开关、计数与权限目录 |
| `/agents`、`/agents/{id}` | GET 目录 / 配置，POST 新建，PUT 更新指定 Agent |
| `/tenants`、`/tenants/{tenant}/users` | GET 分页目录 |
| `/tenants/{tenant}/users/{user}/permissions` | GET 策略；PUT 提交 revision、permissions、allowedAgents |
| `/tenants/{tenant}/quota` | GET / PUT 租户配额 |
| `/tenants/{tenant}/blocked`、`/tenants/{tenant}/users/{user}/blocked` | PUT 提交 `{ "blocked": true/false }` |
| `/audit` | GET 分页审计，可用 tenant 限定租户 |

格式或字段无效返回 400，管理会话无效 / 过期返回 401，Origin / CSRF 或安全传输校验失败返回 403，后台未开启或 Agent 不存在返回 404，并发版本冲突返回 409。普通聊天会话凭据不能替代这些接口的管理 Cookie。

## Agent 配置与会话绑定

可创建多个有独立 ID 的 Agent，分别保存名称、系统提示词、启停状态、上下文字符预算、历史轮数、自动 RAG top K、输入 / 输出 / Run token 预算、允许工具、调用总数及只读工具额外重试次数。Agent ID 为 1–64 位字母、数字、下划线或短横线，区分大小写；创建后不能修改 ID，目前不提供删除入口。

各 Agent 共用部署配置中的供应商接口、API 凭据和模型名。后台只显示必要的供应商模式、模型标识和“密钥是否已配置”，不读取或修改 API 密钥、Base URL、JWKS、MCP 凭据或 Sandbox 主机权限；这些仍由部署方通过环境变量或 Secret 管理。`fake` 模式下修改 Agent 提示词不会将模型切换为真实供应商。

Agent 的工具集还受部署注册目录、`AGENT_TOOLS_ENABLED`、`AGENT_TOOLS_ALLOWED` 和写开关约束。后台允许列表只能从部署已开放的工具中选择，不能注册任意工具、开启宿主命令或绕过用户资源权限。输入、输出及调用预算保存前有服务端边界校验；无效配置返回 400，不静默改为其他数值。

聊天端创建新对话时可选择有权使用且已启用的 Agent。`POST /api/sessions` 正文支持 `client_stream_id` 和可选 `agent_id`；省略 ID 时优先选择有权使用且启用的 `default`，否则使用首个可用 Agent。没有可用 Agent 时拒绝创建。服务端同事务保存 `agent_session.agent_id`，旧会话升级时绑定 `default`；后续文字、音频、打断、重试和恢复始终使用该会话的 Agent，客户端不能借助命令字段换绑。

创建会话时按已验证 JWT 主体检查 Agent 权限；已有会话可通过 `GET /api/sessions/{id}/agents` 读取按权限裁剪的可用列表，只返回 ID 与名称，需要该会话的恢复凭据和 `X-Client-Stream`，启用用户认证时还需要当前同一所有者的 JWT `X-Identity-Token`。当前没有单独的 JWT Agent 目录接口。后台目录中的完整配置不下发到普通聊天端。普通聊天的[账号隔离](user-isolation.md)独立于管理 Cookie，退出或切换用户不会改变管理员权限。会话历史在当前浏览器按原有规则保存，切换 Agent 不会把已有对话历史、知识或记忆自动复制给新对话。

执行开始时读取该会话绑定的 Agent 配置，在该次执行内固定使用同一份配置。修改提示词、工具或预算影响后续执行；已开始执行的任务继续按自己的配置处理。快照是当前执行内的一致配置，不提供模型输出中间的跨重启续跑；显式重试产生新 Run，并读取当时配置。停用 Agent 阻止新会话和新任务，不自动取消此前已接受的任务，旧会话的历史仍可读取；若要立即撤销某个用户对 Agent 的访问，应调整用户的允许 Agent 范围或阻断身份。每个 Run 仍由一个 Agent 执行，没有自动多 Agent 协作、调度或跨 Agent 工具委派。

Agent 和用户策略都使用 `revision` 检查并发修改。已有配置更新必须提交刚读取的版本；版本不一致返回 409，页面保留未提交内容，由管理员选择重新加载后再编辑，避免覆盖另一个管理员的新配置。

## 用户权限与允许的 Agent

租户、用户 ID 与 JWT 保持一致，均区分大小写。后台目录联合已有认证会话、持久策略和身份阻断记录；可输入尚未建立会话的租户 / 用户 ID 预设策略。目录不提供密码、JWT、恢复 token、完整 profile、会话 ID、客户端流 ID或聊天正文。

普通资源权限的有效值始终是：

```text
有效权限 = 已验证 JWT 中的 scope ∩ 服务端用户权限上限
```

没有策略时继承 JWT；权限数组最多 128 个明确 scope，不支持通配符。空数组表示不允许任何资源权限。后台不能授予 JWT 本身没有的 scope；例如勾选 `memory:write`，但用户 JWT 没有它，用户仍无权写入。服务端在 `identity_json` 保留原始已验证 scope，每次鉴权重新读取策略上限；后来提高上限时可重新使用原 JWT 仍拥有的权限，不需要从被裁剪过的快照中推断授权。

自定义权限保存后，当前页面没有“删除策略并恢复继承全部 JWT scope”的入口；之后需要继续维护明确的权限上限。`permissions=[]` 是拒绝全部，不能用来重置继承。Agent 范围的 `allowedAgents=null` 则始终表示允许全部，二者含义独立。

`allowedAgents` 是另外一层访问范围：

| 值 | 含义 |
|---|---|
| `null` | 允许全部 Agent，包括以后新增的；仍受启停状态和资源 scope 限制 |
| `[]` | 拒绝访问全部 Agent，包括已有会话 |
| `['agent-a', 'agent-b']` | 只允许这些准确 ID，最多 64 个 |

权限降低与任务准入、身份创建 / 刷新共用租户锁，并按 Session ID 顺序取得会话锁。只有该会话实际失去资源权限或其绑定 Agent 访问权时才取消活动任务、递增执行和连接 epoch，拒绝旧 Worker 输出；RUNNING 步骤改为 CANCELLED，已完成或失败步骤保持原记录，STARTED 工具改为 UNKNOWN。已经发出的外部副作用无法撤回，仍需核对工具台账。

策略撤权保留原 resume token：用户恢复授权后，可使用原会话继续；撤权期间，该 Agent 会话的读写、attach 及身份刷新都会被拒绝，旧 JWT 或新建 Session 不能绕过服务端策略。单纯提高上限或修改不影响该会话的 Agent 范围，不会因此取消它的任务。

“禁用用户 / 租户”是更强的身份阻断：它会使已有恢复 token 失效。解除阻断后应重新登录建立新会话，不会恢复此前已撤销的 token；详情见 [身份阻断](security-tenancy.md#管理阻断与审计)。

## 配额、目录与审计

租户配额跨同租户的所有 Session 和 Agent 共享，限制活动 Run、UTC 日 / 月 token 预留；Agent 自己的单请求和 Run 预算同时生效。预留与供应商实际 usage 分开，配额不是账单金额。修改部署默认配额只影响新租户；已有租户在后台修改持久策略。详见 [执行控制](execution-controls.md)。

目录与审计采用稳定排序、`limit + 1` 查询判断下一页，每页 1–100 条、偏移最大 10000。概览只计算已知租户 / 用户及 tenant/user 非空的认证会话和活动任务，不包含匿名会话。用户显示名仅取匹配该租户和用户的 `display_name`；“观测权限”是最近最多 128 个会话身份中最多 128 个有效 scope 的并集，供管理员参考，不能作为新的权限来源。它可能包含旧 JWT 已有的权限，应结合当前用户策略与有效 JWT 判断访问。

Agent 配置、权限、配额和身份阻断的修改与操作审计在同一数据库事务中提交；审计失败时修改回滚。审计展示时间、操作、操作者、租户 / 用户和受控变更信息，旧记录缺少 details 时返回 `{}`。管理目录不承担云端聊天历史同步；审计也没有企业级防篡改归档、长期保留清理或费用结算能力。

旧版 `X-Admin-Key` 运维接口保持兼容，用于全局任务汇总、配额及身份阻断；管理页面使用管理 Cookie 与 CSRF，不会逐次把部署密钥放到这些请求中。生产网络仍应限制旧运维路径，详见 [可观测性](observability.md) 与 [分布式部署](distributed-deployment.md)。

## 验证与现有边界

`UserAccessPolicyTest` 覆盖原始 JWT 保留、旧 JWT 无法绕过、权限 / Agent 收紧的任务与输出 fencing、恢复原会话、审计回滚、并发准入与版本冲突、大小写隔离及损坏策略拒绝。`AdminDirectoryTest` 覆盖目录分页、计数、身份白名单、旧审计与大小写隔离。管理登录、CSRF、Agent 配置快照及浏览器功能另有本次实现的回归测试；实际执行结果以 [验收记录](validation.md) 为准，文档不将待运行测试视为通过。

当前未接入具体生产 IdP、SSO / MFA、租户管理员委派、用户密码管理、跨设备聊天同步、每个 Agent 单独的模型供应商 / 凭据、Agent 删除或多 Agent 编排。部署密钥轮换、HTTPS、管理入口访问控制与数据库备份仍由部署环境负责。
