# 身份、租户隔离与工具授权

当前实现提供可选 JWT 认证、持久化 Session 身份、权限裁剪及工具输出结构校验。默认 `AGENT_AUTH_ENABLED=false` 保留本地匿名演示；正式启用时所有 Gateway、Runtime、Worker 必须使用一致配置，不能混入关闭认证的副本。

## 身份入口

设置以下变量：

```sh
AGENT_AUTH_ENABLED=true
AGENT_AUTH_ISSUER=https://your-identity-service.example
AGENT_AUTH_AUDIENCE=stream-agent
# 由密钥服务注入至少32字节随机密钥
AGENT_AUTH_JWT_SECRET=...
```

Compose 将认证变量传给全部角色；Kubernetes 在公共 ConfigMap 启用认证、配置 issuer / audience，并从 agent-identity Secret 的 jwt-secret 键读取密钥。未提供有效密钥时，开启认证会启动失败。

JWT 使用标准库 Nimbus / Spring Security 校验，只接受 HS256、指定 issuer / audience、有效时间及必填 exp。当前提供单一发行者共享密钥接入，未实现 OIDC 跳转、JWKS / RS256、账号注册或角色管理控制台；现有 IdP 可在可信后端签发该服务专用 token，不能让浏览器签名。不同服务角色均应读取可信密钥配置。没有内置默认生产密钥。

`POST /api/sessions` 使用 `Authorization: Bearer <JWT>`，正文仅需 client_stream_id；客户端提交的 tenant / user / scopes 不作为身份来源。必要 claims：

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

tenant_id / sub 为 1–128 位标识，仅接受字母、数字、`_.:@-`。scope 是空格分隔的明确权限，不支持通配符或隐式管理员。验证后的身份、权限快照和 JWT 过期时间与 Session 同事务保存。原始 JWT 不入库、不进入 prompt / 日志。开启认证后，旧匿名 Session 不会自动升级成已认证身份。

返回的 resume_token 是绑定该 Session 的**委托凭据**：后续 HTTP 与 WebSocket 恢复使用它，而非再次提交 JWT；其有效期不超过原 JWT。持有它就能按原权限使用该 Session，须按登录凭据保护。HTTP 同时需要 X-Client-Stream，WebSocket resume 需要 client_stream_id。不能用另一个用户的 JWT 或 Session 凭据访问当前 Session。当前不会每次向 IdP 查询用户权限变化：签发权限是快照，变更权限需创建新 Session 或撤销旧 Session。

浏览器首次创建认证 Session 时显示访问令牌输入框，JWT 只用于创建请求，不写 IndexedDB；已有 resume_token 仍按原恢复协议保存在 IndexedDB。生产页面应集成正式登录系统，做好同源脚本与 XSS 防护。当前演示页遇到过期身份需通过清理本站会话数据并重新登录创建新 Session；不静默丢弃离线发件箱或把旧用户的待发消息转交给新用户。

## 权限矩阵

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

工具可用集是注册目录 ∩ 部署 allowlist ∩ 写开关 ∩ 当前 Session 权限。模型不能通过伪造调用名字获取裁剪掉的工具。执行器对每次实际尝试再次检查权限、身份有效期、fence 和 deadline，即使传入旧目录也不能越权。knowledge_search、memory_search / put 同时校验对应资源权限。

Session 所有者可通过已鉴权 `DELETE /api/sessions/{id}` 主动撤销本 Session，无需额外扩大权限。撤销清除 token_hash、递增连接 epoch、使身份过期，并取消 CREATED / RUNNING 任务；不是物理删除历史。JWT 过期后 attach / HTTP 被拒绝，已有连接在下一次检查时关闭，Worker 不再续租或提交结果。已发出的远端模型请求或工具副作用不能撤回；写结果不确定仍需按工具台账核对。业务要实现全用户踢下线、租户封禁或 IdP 实时撤权，需要在此基础上接入可信管理流程，当前没有开放跨用户管理接口。

## 多租户数据边界

Session 表新增 tenant_id、user_id、identity_json、identity_expires_at 和所有者索引。租户及用户来自 JWT 并与 Session 固定绑定；任务、知识分块、记忆、事件、输出、工具台账及 token usage 都通过该 Session 外键和 Session 条件读取。不同 Session 即便属于同一租户，也不会自动共享知识或历史；因此当前是**租户 / 用户身份绑定 + Session 级资源隔离**，不是租户公共知识库。没有租户级知识共享、组织成员关系、跨 Session 列表、租户金额配额或数据库 RLS。

内部 gRPC 仍由服务密钥 / mTLS 保护，用户授权在 Runtime / Worker 同样执行，不依赖 Gateway 单点过滤。数据库及内部服务凭据属于可信运维边界。全局 Prometheus / 管理汇总是运维接口，不暴露为租户查询；`X-Admin-Key` 是独立部署管理凭据，不能由用户 scope 替代。

MCP 调用在 _meta 中增加可信 tenant-id、user-id，连同 session-id、run-id、call-id 传递；不传 JWT、resume_token 或用户 profile。MCP 服务必须落实自己的资源授权，不能把这些元数据当成签名令牌；现有服务端凭据仍是部署级配置，未提供每用户 OAuth 授权交换。对尚未实现租户授权的 MCP 服务，不应给不同租户开放敏感工具。

## 用户上下文填充

Worker 从持久身份读取 tenant_id / user_id，以及 display_name、locale、timezone 三个可选字段。每个 profile 字段最多 128 字符、禁止控制字符。将它们序列化为明确标记的“数据而非指令”系统消息，计入字符和模型输入预算；不填入邮件、原始 claims、角色列表、JWT 或密钥。

这些字段用于称呼、语言和时区等个性化，不参与权限决策。授权只读服务端权限快照。模型提示不是安全边界；涉及业务资源的工具仍需校验资源所有权。当前不自动调用外部用户信息服务，需由可信发行者提供白名单 claims。

## 工具结果校验

结果先做 JSON 可序列化、非空、深度 ≤24 及已有结果字符 / 字节限制；内置工具有对应输出 schema，math_calculate 保持精确十进制字符串协议。自定义工具通过 register 的 outputSchema 参数声明输出结构；没有声明的自定义工具只做通用 JSON / 预算检查，不假装已验证业务语义。

MCP catalog 声明 outputSchema 时在启动发现阶段编译并校验，调用必须返回符合该 schema 的 structuredContent；结果 content 仍限于已支持的文字类型。JSON Schema 禁止外部引用，并使用 RE2 避免不受控正则回溯。schema 不符、结果超限或非法 JSON 不会作为成功结果写入模型上下文，也不会因校验失败自动重试。只读调用记录 FAILED；已经调用的写工具可能产生副作用，校验失败保守记 UNKNOWN 并停止任务。

schema 只能证明结构，不能证明外部事实正确、内容可信或没有提示注入。工具结果依然是 untrusted data；业务需要时可增加事实核验工具或领域校验器。

## 验证

SessionSecurityTest 覆盖签名 / issuer / audience / exp、白名单 profile、持久身份及结果 schema。TenantAuthorizationIntegrationTest 运行真实 HTTP / WebSocket，覆盖跨租户凭据拒绝、读写权限、工具目录裁剪、绕过目录仍被执行器拒绝、上下文隔离及 Session 撤销。ToolExecutionIntegrationTest 验证非法结果只尝试一次、失败结果不含非法正文。迁移为追加 V7，不修改 V1–V6。

## 生产身份源和租户治理补充

生产建议配置 `AGENT_AUTH_JWK_SET_URI=https://idp.example/.well-known/jwks.json`，此时使用 RS256/JWKS，不能同时配置共享 HS256 密钥。JWKS 只允许 HTTPS（本地测试允许 loopback HTTP），远端连接超时 3 秒；Spring 的 JWKS 缓存和 key rotation 负责按 `kid` 更新公钥。`AGENT_AUTH_TENANT_CLAIM`、`AGENT_AUTH_SCOPE_CLAIM` 可映射现有 IdP claim，但 claim 名称来自配置，claim 值仍按服务端格式校验。JWT issuer、audience、exp、签名及 algorithm 都必须匹配。当前没有 OIDC 浏览器登录跳转，仍由上游登录系统签发 bearer token。

每个租户首次出现时创建默认治理行，默认参数：`AGENT_TENANT_MAX_ACTIVE_RUNS=16`、`AGENT_TENANT_DAILY_TOKENS=1000000`、`AGENT_TENANT_MONTHLY_TOKENS=20000000`。提交任务前在租户锁下检查跨 Session 活跃任务数；每次模型请求在同一租户锁下预留输入估算 + 输出上限。预留不因请求失败返还，按 UTC 日 / 月累计；重放或 ACK 不重复计数。`PUT /api/admin/tenants/{tenant}/quota` 使用独立 `X-Admin-Key` 更新上限，`GET /api/sessions/{session}/tenant-usage` 需要 `tenant:usage` scope。超过上限返回 `tenant_quota_exceeded` 或任务失败，不会静默排队或突破预算。

`PUT /api/admin/tenants/{tenant}/identity-block` 可阻断整个租户（user_id 为空）或单个用户。阻断会撤销其 Session token、递增连接 epoch、取消活动任务并把进行中的工具调用标为 UNKNOWN；审计写入 `agent_admin_audit`。解除阻断不会恢复旧 Session，用户需重新登录建立新 Session。管理员接口目前以部署级 `X-Admin-Key` 保护，未提供租户管理员委派和细粒度管理角色。

Session 身份刷新接口 `POST /api/sessions/{id}/identity` 需要当前 resume token、client stream 和新的 JWT；新的 tenant_id / sub 必须与原 Session 一致，且原 Session 未撤销。这样 JWT 短期过期可更新权限和 profile，但不能换用户或跨租户接管 Session。撤权后的现有连接会在下一次 owns / heartbeat 检查断开；离线发件箱中的命令保留在客户端，重新登录后不会自动转交给另一身份。
