# 企业 OIDC 登录

应用支持内置密码与企业 OIDC 两种登录方式，使用同一账号、组织角色、Agent 范围、用户权限上限和租户配额。OIDC 登录使用授权码流程、S256 PKCE、浏览器绑定的一次性 state 与 nonce；身份源签名校验成功后，应用签发自己的可撤销登录会话。现有外部 JWT/JWKS 直连方式仍可独立使用。

本实现按部署配置一个企业身份源及客户端，支持该身份源下多个租户。身份源地址不能由浏览器指定；不做动态发现、自动注册或按邮箱自动合并账号。

## 配置

在身份源注册应用，授权码响应使用 query 模式，签名算法 RS256，回调地址精确设置为：

```text
https://agent.example.com/api/login/oidc/callback
```

应用配置示例：

```dotenv
AGENT_AUTH_ENABLED=true
AGENT_LOGIN_ENABLED=true
AGENT_LOGIN_COOKIE_SECURE=true
AGENT_LOGIN_PUBLIC_ORIGIN=https://agent.example.com
AGENT_ORGANIZATION_REQUIRE_MANAGED=true

AGENT_OIDC_ENABLED=true
AGENT_OIDC_ISSUER=https://idp.example.com/realms/company
AGENT_OIDC_AUTHORIZATION_URI=https://idp.example.com/realms/company/protocol/openid-connect/auth
AGENT_OIDC_TOKEN_URI=https://idp.example.com/realms/company/protocol/openid-connect/token
AGENT_OIDC_JWK_SET_URI=https://idp.example.com/realms/company/protocol/openid-connect/certs
AGENT_OIDC_CLIENT_ID=stream-agent
AGENT_OIDC_CLIENT_SECRET=由密钥管理服务注入
AGENT_OIDC_CLIENT_AUTHENTICATION=client_secret_basic
```

仅使用内置账号和 OIDC 时，旧的 `AGENT_AUTH_ISSUER`、`AGENT_AUTH_AUDIENCE`、`AGENT_AUTH_JWT_SECRET`、`AGENT_AUTH_JWK_SET_URI` 全部留空。若还需接收外部 JWT，继续配置那套独立校验参数；不要将 OIDC ID Token 当成应用 API 访问凭据。

全部角色使用一致配置。Compose 转发上述变量；Kubernetes 公共 ConfigMap 配置公开参数，`agent-oidc` Secret 的 `client-secret` 字段注入客户端密钥。不要将客户端密钥写入 ConfigMap、代码或页面。

支持 `client_secret_basic` 机密客户端，也支持 `client_authentication=none` 的公共客户端；后者必须将客户端密钥留空。两者均要求 PKCE S256。其他客户端认证方式、JWE 及其他 ID Token 签名算法尚未支持。本地 fixture 可用 loopback HTTP，生产端点和回调使用 HTTPS；端点不接受 userinfo、query 或 fragment。`issuer` 必须与签发值精确一致，包括路径及尾部斜杠。

## 账号绑定

1. 管理员建立组织、成员角色及 Agent 授权，在“登录账号”中创建应用账号。
2. 在该账号的“企业身份绑定”中填写身份源为这个客户端签发的精确 `sub`，保存绑定。
3. 用户在聊天页填写租户，点击“使用企业登录”，在身份源完成认证后返回应用。

subject 区分大小写，以 `(租户, issuer, client_id, subject)` 明确关联应用账号；同一 subject 可以在不同租户绑定不同账号。同一租户、身份源及客户端下，subject 不能重复绑定多个账号。邮箱、名称、身份源 scope 或组名不会自动授予应用权限。组织必须启用成员校验；组织、账号、成员和对应角色均须可用。

可以给同一账号设置密码，两个登录入口共享其历史分区。只使用 SSO 的账号可以不设置本地密码。应用账号的本地“下次改密”只约束密码登录，不代替身份源的密码或 MFA 策略。

身份绑定使用账号 revision 检查并发修改。更改或解除绑定会撤销该账号所有应用登录、隔离旧连接并取消相关活动任务，审计与撤销在同一事务提交。审计不保存原始 subject 或身份源令牌；受控管理接口可以读取已配置的 subject。重新绑定不会恢复已撤销的旧凭据。

## 安全与运行语义

`POST /api/login/oidc/start` 要求同源 Origin，接收租户及可选的预期账号摘要，返回身份源授权 URL。应用建立十分钟有效的流程记录，Cookie 为 HttpOnly、SameSite=Lax，路径 `/api/login/oidc`，默认 Secure。state、浏览器证明和 nonce 仅存摘要；PKCE verifier 在流程表短暂保存，用于服务端兑换，流程过期由 Worker 分批清理。

回调要求 state 与浏览器 Cookie 同时匹配，流程在共享数据库中原子消费；成功、身份源拒绝和兑换失败均不能重复使用已消费流程。网络请求在事务外执行，单实例最多 8 个并发兑换；Token 响应最多 64 KiB、JWKS 响应最多 128 KiB，每次网络请求全响应截止时间 5 秒，不跟随重定向。

校验包含 RS256 签名、issuer、单一可信 client audience、可选 azp、必填 exp / iat、nonce、可选 nbf / at_hash / c_hash。iat 允许最多 30 秒未来时钟差，且不能早于本次流程建立时间超过一分钟；部署时保持时钟同步。应用不使用身份源 access / refresh token 调用业务接口，也不保存这些令牌。授权失败仅向页面返回固定错误，不回显身份源错误正文。

Token 接口的 429 / 5xx、兑换网络 I/O / 超时、兑换并发满额，以及回调的数据库准入或连接获取故障，使用固定服务暂不可用提示，页面要求稍后重新发起企业登录，不提示检查账号绑定。回调跳转仅含 login_error=unavailable，页面读取后移除该参数，不回显远端正文或异常；只清除本次 OIDC flow Cookie，不清除已有应用登录 Cookie，也不撤销其他有效登录。已经消费的 state / 授权码仍不可重放；恢复后必须发起新流程，不自动重试兑换。JWKS 来源获取异常同样归为暂不可用；签名不符、未发布的 kid 或声明验证失败仍拒绝认证，不因服务故障改用未验证 token。已有受信缓存公钥可继续用于验证，只有需要获取来源而失败的流程进入该错误分支。这不代表已完成生产身份源接入、所有供应商故障验收或生命周期同步。

成功回调只设置应用 Cookie 并跳转固定根路径，不向页面 URL、HTML 或浏览器存储传递 ID Token、身份源访问令牌或应用访问凭据。页面随后通过 Cookie + CSRF 获取应用短期访问凭据。回调响应设置 `no-store` 与 `Referrer-Policy: no-referrer`；代理访问日志应对回调查询参数脱敏。

应用登录有效期与身份源 ID Token 的验证有效期分别管理。默认应用访问凭据 15 分钟、应用登录绝对有效期 8 小时；具体续期、改密与退出见[用户登录](user-login.md)。退出撤销当前应用登录，不会退出整个企业身份源；再次企业登录仍可能复用 IdP 的认证状态。

尚未接入具体生产 IdP。MFA 由身份源策略决定；已有可选的[身份源后台退出](oidc-backchannel-logout.md)和 [SCIM Users 同步](scim-provisioning.md)，均默认关闭。SCIM 需要独立凭据和明确 subject 扩展映射，目标企业目录尚未联调；未配置同步时不能假定 IdP 停用会自动撤销应用 Cookie。需要立即收回权限时，可停用应用账号 / 成员、解除绑定或使用租户 / 用户阻断。RP 主动发起的全局 SSO 退出仍未实现。

协议依据：[OIDC Core 的 ID Token 校验](https://openid.net/specs/openid-connect-core-1_0.html#IDTokenValidation)、[PKCE RFC 7636](https://www.rfc-editor.org/rfc/rfc7636.html)、[OAuth 安全最佳实践 RFC 9700](https://www.rfc-editor.org/rfc/rfc9700.html)。本地身份源与浏览器 fixture 是实现验证，目标企业身份源及灾备、容量仍需独立验收。

授权码交换成功不等于应用登录已经获准。V28 在流程建立时记录租户登录序号；账号、成员、组织启停，身份绑定变更及密码变更在撤销事务中推进对应身份版本。签名与声明验证完成后，应用在租户事务中重新检查当前绑定、权限以及账号和组织版本。即使兑换期间停用后重新启用、解绑后重新绑定原 subject，变更前的旧流程仍被拒绝，必须重新开始登录。其他账号或租户的变更不取消本账号流程。

组织身份版本存于单条租户策略记录，不逐个改写全部账号版本；已有登录和活动任务的撤销仍按原流程执行，因此不据此声称整个组织停用操作为常数成本。V28 默认值为零，升级保留已有应用登录和未经历身份变更的旧授权流程；第一次相关身份变更后旧流程失效。版本推进、撤销与审计同事务，失败全部回滚。已消费的 state 不可因失败重试再次交换授权码。

可控 IdP 回归在 /token 响应前暂停，提交解绑或停用后返回合法 ID Token，核对无新登录、旧令牌失效及单次流程消费。测试使用本地 IdP 与 H2 / MySQL，不代替目标企业 IdP 联调或持续并发撤权验收。
