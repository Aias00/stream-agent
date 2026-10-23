# 企业身份源发起的后台退出

支持身份源向本应用发送 OpenID Connect Back-Channel Logout 通知，撤销对应 OIDC 应用登录及其短期凭据，并通过现有数据库 fencing 隔离连接、取消相关在途任务。密码登录保留。它是身份源到本应用的退出通知，不是用户主动退出整个企业身份源，也不提供 SCIM、账号停用或组织角色同步。

协议参照 [OpenID Connect Back-Channel Logout 1.0（errata set 1）](https://openid.net/specs/openid-connect-backchannel-1_0.html)。本实现只使用当前配置的单一 issuer / client 与 RS256 公钥来源，不根据通知中的 URL 动态选择可信身份源。

## 启用与注册

```dotenv
AGENT_OIDC_BACKCHANNEL_LOGOUT_ENABLED=true
```

默认 false。启用时必须同时启用并正确配置 OIDC 和内置应用登录，否则启动失败。根 Compose、分布式 Compose 与 K8s ConfigMap 已转发开关；所有 Gateway 必须使用一致配置。

在身份源的当前应用注册中，将 backchannel_logout_uri 配置为：

```text
https://your-agent.example/api/login/oidc/backchannel-logout
```

在身份源侧允许 sub-only 及 sid 会话标识，backchannel_logout_session_required 应为 false。此处是手工注册，不是动态注册 / discovery 实现；需验证具体生产 IdP 的行为与网络可达性。生产使用 HTTPS。该入口接收 application/x-www-form-urlencoded POST 的单个 logout_token 参数，不要求浏览器 Cookie、Origin 或 CSRF；授权完全来自签名与声明验证，不从请求参数接受租户、用户或权限。

V27 增加登录 sid_hash、后台退出锁及退出事件表。先升级全部 Gateway 并排空旧版本登录请求，再统一启用、注册通知地址；旧版 Gateway 不参与新的退出 / 登录互斥和竞态保护，不能混用并宣称保护成立。迁移保留既有登录，旧 OIDC 登录没有 sid 时仍可用 sub-only 通知撤销，sid-only 匹配需要重新登录后保存的标识。

## 验证与匹配

- 验证 RS256 签名、固定 issuer、包含当前 client 的 audience、iat、exp、非空 jti、退出 events 对象，拒绝 nonce；至少存在 sub 或 sid。支持缺省 typ、JWT 或 logout+jwt，不支持 JWE 或其他算法。
- iat 不能早于当前数据库时间 5 分钟，未来时钟差最多 30 秒，exp 必须未过期且不早于 iat。sub / sid / jti 使用非空、最多 255 字符的可打印 ASCII 标识；Token 本文最多 32768 字符。
- sid-only 撤销当前 provider 下具有该 sid 的 OIDC 登录；sub-only 撤销该 provider / subject 在本库各租户的 OIDC 登录；两者都有时必须同时匹配。不影响其他 subject、sid 或密码登录，不授予任何业务权限。
- 不向通知方返回匹配的账号 / 租户 / 会话明细，不设置或清除浏览器 Cookie。成功和已经退出均返回 200；非法或处理失败返回 400，功能关闭返回 404，响应 no-store。网关未收到请求、网络故障或协议层请求拒绝不在事务成功保证内。

签名或密钥来源失败不会绕过验证。来源已缓存的受信公钥仍按原策略使用；不把来源停机等同于所有受信缓存公钥被吊销。上线前仍需验证目标 IdP 的签名、时间、重发和轮换策略。

## 原子撤销、防重放与并发

事件只保存 provider / jti / subject / sid 的摘要及时间，不保存 Logout Token、原始 sid 或 subject。相同 provider / jti 的重复通知幂等成功，不再次撤销后来的登录。事件保留 15 分钟，覆盖允许的通知时差和旧授权流程窗口；每次接收在事务内最多清理 1000 条过期事件，全库最多 10000 条，满额拒绝本次操作。

SSO 最终发放登录与后台退出按同一数据库全局锁 → 租户锁的顺序互斥，外部 token / JWKS 请求在事务外进行。退出事件和登录撤销、任务 / 连接 fencing、审计在同一事务提交；中途失败整体回滚，通知方可按协议在有效时间内重发。旧 ID Token 不能在对应退出事件后完成登录；真正重新认证且 iat 更晚的新流程可登录。最终发放时重新检查授权流程期限和 ID Token exp，数据库锁等待不能延长它们。

撤销状态与业务会话 fencing 按最多 250 个登录 ID 一批执行，整个通知仍只有一次事务提交。审计继续逐登录记录；跨批次任一审计失败会回滚所有批次。匹配条件整体受“活跃连接或活动任务”限制，已断开且只有完成历史的会话保持原连接 epoch。

每次最多处理 4096 个未撤销登录、512 个租户，超限整体拒绝，不默默只退出部分用户。全局锁会串行化短暂的 SSO 发放与退出事务；本机有限并发验证不代替目标身份源退出风暴、数据库吞吐及延迟验收。通知与登录发放共用每进程 8 个 OIDC 网络 / 验证名额及现有 HTTP 数据库准入。

密码登录凭据保留，不表示所有与旧 SSO Run 相关的业务连接都保持在线：旧 SSO 任务仍会被取消，相关连接会 fencing。外部工具 UNKNOWN 或已发生的副作用仍须核对，退出不回滚远端操作。无法收回已交付给客户端的内容；浏览器会在凭据校验 / 连接维护时发现撤销，不承诺瞬时删除其他设备的本地存储。

加密备份包含 V27 表并校验指纹；隔离恢复保留事件摘要与锁行、撤销全部旧登录并清除 OIDC 授权流程，不自动开放恢复库。收到通知不等于账号已停用，重新登录仍由身份源认证与当前应用成员 / 角色 / 账号政策决定。

## 处理结果指标

HTTP 入口在 `agent_operations_total{operation="agent.oidc.backchannel.logout"}` 中记录固定 outcome：accepted（新事件事务成功，包括没有待撤销登录的情况）、duplicate（已处理的 jti）、invalid（无效表单 / Token 或时间失效）、disabled、busy（HTTP 准入 / 执行器、兑换验证并发或事件容量不足）、unavailable（公钥来源、数据库或审计等内部故障）。处理失败对外仍遵循上述 400 约定，不把系统错误伪装成成功；内部异常不再归为坏 Token。指标按通知请求计数，不是撤销账号数，也不保证通知方收到响应。

标签只有固定 operation / outcome，没有 Token、jti、tenant、subject、sid 或异常文本。无通知时部分序列可能尚未创建，不能据此证明身份源通知已接通。AgentOidcBackchannelLogoutFailures 按 job / instance 的五分钟 busy / unavailable 速率大于零、持续两分钟告警；accepted / duplicate / invalid / disabled 不触发此故障规则。无效或关闭分类可用于配置排查，不代表告警会自动识别所有 IdP 配置错误。实际 Alertmanager 接收方仍需单独配置并验证投递。
