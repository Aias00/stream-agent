# 身份、租户治理与工具授权

当前实现提供可选 JWT 认证、持久化 Session 身份、服务端用户权限上限与 Agent 访问范围、工具输出结构校验，以及租户并发和 token 预留配额。可通过默认关闭的[管理后台](admin-console.md)配置多个 Agent 与用户权限。默认 `AGENT_AUTH_ENABLED=false` 用于本地匿名演示；正式启用时所有 Gateway、Runtime、Worker 必须使用一致配置，不能混入关闭认证的副本。

## 身份源与 Session 凭据

服务使用 Nimbus / Spring Security 校验 JWT，支持两种互斥配置：

```sh
AGENT_AUTH_ENABLED=true
AGENT_AUTH_ISSUER=https://your-identity-service.example
AGENT_AUTH_AUDIENCE=stream-agent

# 方式一：生产身份源提供 RS256 公钥；共享密钥留空
AGENT_AUTH_JWK_SET_URI=https://your-identity-service.example/.well-known/jwks.json
AGENT_AUTH_JWT_SECRET=

# 方式二：留空 JWK_SET_URI，由密钥服务注入至少 32 字节的 HS256 密钥
# AGENT_AUTH_JWT_SECRET=...
```

JWKS 只允许 HTTPS，本地测试允许 loopback HTTP；连接和读取超时均为 3 秒。Spring 的 JWKS 缓存按 `kid` 更新公钥，RS256 和 HS256 不能交叉使用。服务检查签名、algorithm、issuer、audience、有效时间和必填 exp；没有默认生产密钥。`AGENT_AUTH_TENANT_CLAIM`、`AGENT_AUTH_SCOPE_CLAIM` 可映射上游 claim 名称，默认分别为 `tenant_id`、`scope`。

Compose 将认证参数传给全部角色；Kubernetes 从公共 ConfigMap 和 agent-identity Secret 读取参数。启用 JWKS 时应清空 Secret 中的 jwt-secret，避免同时配置两种验证方式。身份源 URL、issuer、audience 和密钥都由可信部署配置提供，客户端不能指定。

`POST /api/sessions` 使用 `Authorization: Bearer <JWT>`，正文包含 client_stream_id 和可选 agent_id；客户端提交的 tenant / user / scopes 不作为身份来源。Agent 必须已启用且在当前用户允许范围内，同事务固定绑定 Session。省略时优先使用可用的 default，否则选择首个有权使用且启用的 Agent。必要 claims 示例：

```json
{
  "iss":"https://your-identity-service.example",
  "aud":"stream-agent",
  "sub":"user-123",
  "tenant_id":"tenant-123",
  "exp":1900000000,
  "scope":"runs:read runs:execute runs:cancel knowledge:read tool:math_calculate",
  "display_name":"用户称呼",
  "locale":"zh-CN",
  "timezone":"Asia/Shanghai"
}
```

tenant_id / sub 为 1–128 位标识，仅接受字母、数字和 `_.:@-`，并且区分大小写，例如 `Tenant-A` 与 `tenant-a`、`Alice` 与 `alice` 是不同身份。V9 将 MySQL 的身份列显式设为 `utf8mb4_bin`，避免数据库默认排序规则合并租户配额或阻断对象；H2 保留原有区分大小写的行为。scope 支持空格分隔字符串或字符串数组，只接受明确权限，不支持通配符或隐式管理员。验证后的身份、权限快照和 JWT 过期时间与 Session 同事务保存；原始 JWT 不入库、不进入 prompt 或日志。开启认证后，旧匿名 Session 不会自动升级。

返回的 resume_token 是绑定该 Session 的恢复凭据。启用认证时，它必须与当前同一所有者的有效 JWT 配合使用：Session HTTP 请求另带 `X-Identity-Token: Bearer <JWT>` 和 `X-Client-Stream`，WebSocket / gRPC resume 另带 `identity_token` 与 client_stream_id。仅持有旧 token 不能换账号访问。当前 JWT 的资源权限、Session 权限和用户策略共同限制操作，详见[多用户账号隔离](user-isolation.md)。

快照、会话指标、知识 / 记忆、任务上下文和工具台账在同一 Session 事务内鉴权并读取或修改。租户用量查询先取租户锁，再取 Session 锁后鉴权；管理阻断与这些操作串行：已取得锁并通过授权的操作先完成，等待阻断提交的请求取得锁后重新检查身份并拒绝访问。

当前提供 JWT / JWKS 接入契约与平台管理后台，尚未对接具体生产 IdP，也没有 OIDC 浏览器跳转、账号注册、组织成员管理或租户管理员委派。登录系统负责签发本服务所需的 bearer token，不能让浏览器自行签名；管理后台也不签发用户 JWT。

## 身份刷新、过期与撤销

`POST /api/sessions/{id}/identity` 使用 `Authorization: Bearer <新的 JWT>`、`X-Session-Token: <resume_token>` 和 `X-Client-Stream` 刷新身份。新的 tenant_id / sub 必须与原 Session 一致，原 Session 不得已被撤销。已过期身份可用同一所有者的新 JWT 刷新；不能借此换用户、跨租户接管 Session 或恢复已撤销凭据。刷新递增连接 epoch，现有连接需重新 attach，以最新权限继续工作。新权限移除任一原有权限时，同事务取消该 Session 的活动任务并 fence 在途结果，避免旧权限下构建的上下文继续被后续模型请求使用；仅延长有效期或增加权限不会因此取消任务。

服务不逐请求向 IdP 查询权限变化，也没有逐 token 的撤销清单。identity_json 保留已验证 JWT 的原始 scope，每次鉴权将其与持久用户策略取交集，并校验会话绑定 Agent 是否仍允许。没有用户策略时继承 JWT，空权限数组拒绝全部 scope；allowedAgents=null 允许全部 Agent，空数组拒绝全部 Agent。服务端策略不能授予 JWT 没有的权限，旧 JWT、刷新或新建 Session 都不能绕过该上限。要立即收紧访问，可在后台降低用户策略或执行身份阻断；仅在 IdP 新发低权限 JWT 不会主动通知服务；客户端用新 JWT 恢复连接时刷新 Session 身份。每个新 Run 还保存提交者的权限上限，避免较窄的当前 JWT 沿用旧 Session 的高权限，或排队任务因后续扩权而获得新权限。

降低用户策略时，同事务取消实际失权会话的活动任务并 fence 在途结果，保留已完成步骤；工具 STARTED 标记 UNKNOWN。权限策略撤权保留 resume_token，恢复授权后可继续原会话；失去该 Agent 访问权期间，读取、attach 和身份刷新都会拒绝。身份阻断则会使旧 token 永久失效。身份过期后 HTTP / attach 被拒绝，已有连接在后续 owns / heartbeat 检查时关闭，Worker 停止继续执行和提交结果。过期的在途任务不会自动从模型输出中间续跑，仍遵循租约恢复和显式重试协议。

Session 所有者可通过已鉴权 `DELETE /api/sessions/{id}` 撤销本 Session，无需额外权限。撤销清空 token_hash、使身份失效、递增连接 epoch 并取消 CREATED / RUNNING 任务；历史记录仍保留。已发出的远端模型请求或工具副作用不能撤回，写结果不确定时仍需核对工具台账。

浏览器只在页面内存保留 JWT，在当前用户身份校验、Session HTTP 请求和 WebSocket 恢复时使用，不写 IndexedDB。登录前不展示聊天存储；验证后的 tenant / user 决定独立账号分区。退出清理内存、连接和音频，原账号发件箱与恢复凭据保留在其分区，不能交给新账号。旧数据逐 Session 验证归属后迁移，见[多用户账号隔离](user-isolation.md)。

## 权限矩阵与工具裁剪

| 权限 | 服务端控制点 |
|---|---|
| runs:read | 快照、会话指标、任务上下文 / 工具台账、WebSocket attach 与持续持有连接 |
| runs:execute | 提交文字 / 音频任务、显式创建重试任务 |
| runs:cancel | 打断任务 |
| knowledge:read | 知识列表 / 搜索、自动 RAG；knowledge_search 还需工具权限 |
| knowledge:write | 上传、删除知识 |
| memory:read | 记忆列表、自动记忆上下文；memory_search 还需工具权限 |
| memory:write | 写入、删除记忆；memory_put 还需工具权限和写开关 |
| tool:具体工具名 | 允许模型看到并执行这个工具，如 tool:math_calculate |
| tools:write | 所有写工具的额外权限；仍需单工具权限与部署写开关 |
| tenant:usage | 当前 Session 所属租户的配额和 token 预留汇总 |

工具可用集是注册目录 ∩ 部署 allowlist ∩ Agent 执行配置允许列表 ∩ 写开关 ∩ 当前 Session 有效权限。模型不能通过伪造调用名字获取裁剪掉的工具。执行器对每次实际尝试再次检查权限、身份有效期、fence 和 deadline，即使传入旧目录也不能越权。knowledge_search、memory_search / put 同时检查对应资源权限。

## 租户并发与 token 配额

每个租户首次出现时创建持久化治理行，初始默认值由以下配置给出：

```sh
AGENT_TENANT_MAX_ACTIVE_RUNS=16
AGENT_TENANT_DAILY_TOKENS=1000000
AGENT_TENANT_MONTHLY_TOKENS=20000000
```

修改部署默认值仅影响新租户，已有租户通过管理接口更新策略。提交任务时持有租户行锁，再锁定 Session，检查跨 Session 的 CREATED / RUNNING 数量；同 Session 的新任务替代旧任务。每次兼容模型请求发送前，在同一租户锁下预留输入估算 + 输出上限，与单任务 token 预算及 usage 记录一起提交。配额按 UTC 日 / 月累计，失败预留不返还，重放和 ACK 不重复计数。日/月数值是保守的 token 预留上限，不是供应商实际账单或金额配额；供应商返回的 actual usage 单独记录，详见 [执行控制说明](execution-controls.md)。

超出任务并发上限返回 `tenant_quota_exceeded`，超出模型 token 预留上限使任务失败；不会静默排队。`GET /api/sessions/{session}/tenant-usage` 需要该 Session 凭据及 `tenant:usage`，返回该租户策略和最近的预留统计，不能指定其他租户。认证关闭时不启用租户配额，租户用量及身份刷新接口返回 404。

## 管理阻断与审计

新管理页面使用独立管理会话、HttpOnly Cookie、准确 Origin 和 CSRF token；需显式开启 AGENT_ADMIN_CONSOLE_ENABLED，用户 scope 不能替代管理凭据。首次部署、HTTPS / HTTP 开发与密钥要求见[管理后台](admin-console.md)。页面配置 Agent 可用于匿名开发，用户策略、租户配额和身份阻断则要求启用用户认证。

以下既有运维接口继续使用 `X-Admin-Key`，仅在启用认证并配置 `AGENT_ADMIN_KEY` 时开放。管理密钥只能保留在可信运维环境，不应交给普通聊天客户端；管理页面登录后不会在这些接口反复传部署密钥。

| 接口 | 作用 |
|---|---|
| `PUT /api/admin/tenants/{tenant}/quota` | 正文为 maxActiveRuns、dailyTokens、monthlyTokens，更新持久化租户策略 |
| `PUT /api/admin/tenants/{tenant}/identity-block` | 正文为 user_id、blocked；user_id 为空阻断整个租户，否则阻断该用户 |

阻断与 Session 创建、刷新和任务准入共用租户锁，防止并发绕过。阻断会清空目标 Session 的 token_hash、递增连接 epoch、取消活动任务，并将进行中的工具调用标为 UNKNOWN。只有 RUNNING 步骤改为 CANCELLED；已完成或失败步骤的状态和时间保留，避免覆盖真实执行审计。阻断、解封和配额变更写入 `agent_admin_audit`。解封不会恢复旧 Session，用户需重新登录建立新 Session。当前未提供租户管理员委派或细粒度管理角色，审计记录也不等同于完整的企业审计平台。

## 多租户数据边界

租户及用户来自 JWT，并与 Session 固定绑定。任务、知识分块、记忆、事件、输出、工具台账和模型 usage 通过该 Session 外键及 Session 条件访问。不同 Session 即便属于同一租户，也不会共享知识或历史；当前资源授权边界是 **Session**，租户身份用于归属、阻断和跨 Session 配额。尚无租户公共知识库、组织成员关系、跨 Session 列表、数据库 RLS 或金额配额。

内部 gRPC 由服务密钥 / mTLS 保护，Runtime / Worker 同样执行用户授权，不依赖 Gateway 单点过滤。数据库和内部服务凭据属于可信运维边界。全局 Prometheus / 管理汇总属于运维接口，不暴露为租户查询。

MCP 调用在 _meta 中加入可信 tenant-id、user-id，并传递 session-id、run-id、call-id；不传 JWT、resume_token 或 profile。MCP 服务必须执行自己的业务资源授权，这些元数据不是签名令牌。当前 MCP 凭据仍是部署级配置，没有每用户 OAuth 授权交换。不能向多个租户开放尚未实现租户授权的敏感 MCP 工具。

## 用户上下文与工具结果校验

Worker 从持久身份读取 tenant_id / user_id，以及 display_name、locale、timezone 三个可选字段。profile 字段最多 128 字符且禁止控制字符，序列化后作为明确标记的“数据而非指令”系统消息，计入字符和模型输入预算。不填入邮件、完整 claims、角色列表、JWT 或密钥，也不自动查询外部用户信息服务。

这些字段用于称呼、语言和时区等个性化，不参与权限决策。模型提示不能替代授权；涉及业务资源的工具仍需检查所有权。

工具结果先检查 JSON 可序列化、非空、深度 ≤24 和结果字符 / 字节限制。内置工具声明输出 schema，math_calculate 使用精确十进制字符串协议。自定义工具通过 register 的 outputSchema 参数声明输出结构；未声明时只检查通用 JSON / 预算。

MCP 声明 outputSchema 时在发现阶段编译，调用须返回符合 schema 的 structuredContent，content 仍限于支持的文字类型。JSON Schema 禁止外部引用，使用 RE2 避免不受控正则回溯。schema 不符、结果超限或非法 JSON 不会作为成功结果进入模型上下文，也不会因校验失败自动重试。只读调用记 FAILED；已调用的写工具可能已有副作用，保守记 UNKNOWN 并停止任务。

schema 仅验证结构，无法证明事实正确或防止提示注入。工具结果仍按 untrusted data 处理；业务可增加领域校验器或事实核验工具。

## 验证范围

`SessionSecurityTest` 覆盖签名 / issuer / audience / exp、白名单 profile、持久身份和结果 schema。`JwksIdentityTest` 使用本地 HTTP 公钥服务覆盖 RS256、kid 轮换、claim 映射及错误 algorithm 拒绝；不代表已验收实际生产 IdP。

`TenantAuthorizationIntegrationTest` 使用 HTTP / WebSocket 覆盖跨租户凭据拒绝、资源读写权限、工具裁剪、绕过目录的执行拒绝、上下文隔离、Session 撤销及同所有者刷新。`TenantGovernanceTest` 覆盖跨 Session 并发预留、重新打开后的累计、月额度回滚和管理阻断。`ToolExecutionIntegrationTest` 验证非法结果仅尝试一次且不包含非法正文。

`IdentityCollationTest` 在 H2 / MySQL 上验证大小写不同的租户具有独立策略、usage、并发准入和阻断范围，大小写不同的用户可分别阻断和解封。

身份及治理分别追加 V7、V8 迁移，V9 Java 迁移修正 MySQL 身份列排序规则；V10 增加管理会话、用户策略、多 Agent 配置与会话绑定字段，V11 为新增身份字段设置 MySQL 区分大小写的排序规则；V12 增加 Run 提交者权限上限，已发布迁移保持不变。`AuthenticatedDeploymentTest` 单独运行双 Gateway、Runtime、双 Worker 五个进程，全部启用认证，验证跨 Gateway 身份刷新 / 恢复、资源隔离、租户 admission 及管理阻断后的远端输出 fencing；本地使用 H2，CI 另用真实 MySQL。Compose 六副本冒烟也显式开启认证，仍不代表真实生产 IdP 已完成接入。


资源 API 的身份 / 权限检查与知识、记忆读写在同一 Session 事务内完成，避免操作等待锁期间发生撤权后仍按旧权限提交。已经发送给外部模型或工具的数据无法收回；写结果不确定仍保留 UNKNOWN。

浏览器会在重连前检查原 Session 身份。网络失败或身份检查 5xx 使用退避重试；401 提示输入新的 JWT，刷新只允许原 tenant/sub。用户切换或会话已撤销时会停止并显示重新登录入口，保留原待发命令；不会新建另一个用户的 Session 来发送它们。配额或权限拒绝后，待发命令可在条件恢复后由用户点击“重试未确认命令”。JWT 只用于认证请求，不写入 IndexedDB。
