# 多用户会话与浏览器账号隔离

启用 `AGENT_AUTH_ENABLED=true` 后，会话访问同时校验当前登录身份和会话恢复凭据。只知道 Session ID，或只拿到旧会话的恢复 token，均不能以另一个租户 / 用户读取、恢复或提交任务。匿名开发模式仍保留原有恢复协议，不提供用户身份边界。

身份可来自外部 JWT，也可来自[内置账号登录](user-login.md)签发的短期 opaque bearer。下文以 JWT 表示当前身份凭据的协议位置，内置访问凭据使用相同位置及所有者校验；其服务端撤销、Cookie 恢复与自动续期见登录文档。

## 身份与会话访问

`GET /api/identity` 使用 `Authorization: Bearer <JWT>`，服务端验证签名、issuer、audience、有效期及身份阻断后返回：

```json
{
  "tenant": "tenant-a",
  "user": "alice",
  "displayName": "Alice",
  "expiresAt": 1792598400000,
  "accountKey": "服务端计算的账号摘要"
}
```

`accountKey` 为 `SHA-256(tenant + NUL + user)`。租户 / 用户 ID 不允许 NUL，避免拼接歧义，大小写保持精确。浏览器使用这个已验证结果选择账号存储，不能只解码一个未验证 JWT 来选择并展示旧数据。该接口与所有 Session HTTP 响应使用 `Cache-Control: no-store`。

| 请求 | 启用认证后的凭据 |
|---|---|
| `GET /api/identity` | `Authorization: Bearer <当前 JWT>` |
| `POST /api/sessions` | `Authorization: Bearer <当前 JWT>`；服务端绑定 tenant / user / Agent |
| `GET/POST/PUT/DELETE /api/sessions/{id}/...` | 原 `Authorization: Bearer <resume_token>`、`X-Client-Stream`，另加 `X-Identity-Token: Bearer <当前 JWT>` |
| `POST /api/sessions/{id}/identity` | `Authorization: Bearer <新 JWT>`、`X-Session-Token`、`X-Client-Stream`；新的 JWT 本身也作为当前身份凭证 |
| WebSocket / gRPC 恢复 | 原 Session ID、resume token、client stream、游标，另加 `identity_token` |

WebSocket 恢复示例：

```json
{
  "type": "session.resume",
  "session_id": "Session UUID",
  "resume_token": "创建会话时返回的恢复凭据",
  "client_stream_id": "客户端流 ID",
  "last_server_seq": 0,
  "identity_token": "Bearer 当前有效JWT"
}
```

原始 JWT 不放 URL、不进入 IndexedDB、日志或模型上下文。HTTP 首先校验当前 JWT 的租户 / 用户与会话所有者完全一致，随后仍执行原有恢复 token、流 ID、Session 权限和资源权限校验。不同账号返回 401；已确认所有者但当前 JWT 缺少资源权限返回 403。没有为旧认证客户端保留仅使用恢复 token 的回退通道；启用认证时必须一起升级 Gateway、Runtime 和客户端。

Runtime 在恢复时刷新同一所有者的 Session 身份并建立连接。新的 JWT 缩小权限时，沿既有刷新逻辑取消活动任务并 fence 旧执行；每次读取事件和接受命令还检查该连接身份的有效期和当前服务端策略。JWT 到期后不能靠持续心跳延长登录。

## 每个任务的权限上限

V12 为 Run 保存提交时已验证 JWT 的权限数组，不保存原始 JWT。任务执行时将这个上限与当前 Session 权限、用户策略及 Agent / 部署工具范围共同检查，自动 RAG、Memory 和工具执行都使用这份上限。

因此，旧 Session 曾经拥有写工具权限，不代表新的低权限登录仍能使用它；反过来，任务排队后 Session 换成更高权限 JWT，也不会把已提交任务的权限扩大。执行线程结束或失败时清理权限作用域，防止复用工作线程时串到其他任务。权限策略的后续收紧和身份阻断仍会 fencing 已接受任务。

## 浏览器登录、切换与退出

认证页面在验证当前 JWT 之前不打开或展示聊天数据库。登录成功后，当前账号的历史、任务、发件箱和音频状态才会进入工作空间。未提交草稿只在页面内存中保存，退出或刷新后清除。新对话复用当前页面内存中的身份，不能通过新建对话把另一个用户混入当前账号。

不同账号使用独立的 IndexedDB 分区、会话目录和写入租约。刷新页面需要重新验证有效身份，外部 JWT 需重新提供；内置登录可通过 HttpOnly Cookie 获取新访问凭据。验证为相同账号后再恢复该账号最后选中的会话，业务访问凭据不随页面刷新持久化。账号切换必须经过明确的退出 / 切换流程，身份刷新不能悄悄改为另一个租户或用户。

退出清除内存中的 JWT、已加载聊天状态、草稿展示与播放队列，关闭 WebSocket、录音和未完成 HTTP 请求；迟到响应不能重新展示旧账号内容。已持久化的历史、恢复凭据和未确认命令保留在原账号分区，供同账号重新登录恢复。恢复凭据单独不再足以访问认证服务；本地账号分区没有做磁盘加密。

退出或切换账号不会删除服务端聊天历史。外部 JWT 模式退出不主动取消已经接受的任务，也不会撤销 IdP 的 JWT；内置登录退出会撤销对应登录会话并取消由它绑定的相关活动任务。未确认消息仍属于原账号、原 Session 和原命令 ID / 序号，新账号不能发送它们。任务执行仍受身份有效期、权限撤销与现有执行恢复规则约束。

## 旧浏览器数据迁移

匿名开发继续使用原 `stream-agent-v2` 数据，不会为了启用账号分区而删除已有匿名历史。

旧版本可能在这个全局数据库中保存了多个认证账号的会话。迁移器在内部读取旧记录，但不会将整个旧目录直接展示或传给页面；它对每个待迁移 Session 请求 `GET /api/sessions/{id}/owner`，同时提交当前 JWT、原恢复 token 和流 ID。服务端验证所有者后仅返回 tenant、user、accountKey，不返回聊天内容。该接口允许原 Session 身份过期后，由同一所有者的新 JWT 证明归属；已撤销的恢复凭据仍不能使用。

仅已验证属于当前账号的数据可复制到该账号分区，未确认命令和音频一并保留。目标分区提交成功前不删除旧数据，已有目标记录不会被旧副本覆盖。归属服务暂时失败、网络超时或旧页面占用写入锁时，保留来源并退避重试，不静默创建空白会话替代旧记录。旧匿名 Session 没有认证所有者，不能被首次登录的用户自动认领。

## 部署与边界

Gateway、Runtime、Worker 使用一致的 JWT / JWKS 配置；设置方式见[身份与租户治理](security-tenancy.md)。平台管理后台仍使用独立管理 Cookie 和 CSRF，与普通用户登录分开。

当前提供外部 JWT 手动登录、内置账号密码、OIDC 授权码登录和可撤销会话；尚无自助注册或本地 MFA，企业 MFA 由身份源策略配置。页面退出不会撤销 IdP 已签发的 JWT 或整个 IdP 登录，但会撤销对应的应用 OIDC / 密码登录。需要立即阻断身份时使用账号停用、成员限制、用户 / 租户封禁或服务端权限策略。撤销读取权限不会擦除此前已经交付的本地缓存；同一所有者验证身份后仍可能查看自己的缓存，缓存没有磁盘加密。会话目录仍仅在当前浏览器保存，不提供跨设备同步。
