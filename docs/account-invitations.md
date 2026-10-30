# 本地账号邀请

平台管理员和具有 accounts 能力的租户管理员可创建待接受账号，生成一次性邀请链接，由管理员通过可信渠道自行发送。当前没有邮件服务、邮件地址验证或自动通知。临时密码创建入口继续保留；内置密码与企业 OIDC 可以同时启用。

## 使用流程

在账号管理中填写登录名、显示名称和已启用角色，生成链接后复制并妥善交付。链接仅在签发响应和当前页面内存中出现，关闭页面后不能查询原链接，只能重新生成。管理员点击“完成并刷新账号”后刷新账号版本。

受邀人打开 `/invite.html#密钥`，页面先删除地址栏片段，再检查邀请、让用户设置密码。查看邀请不消耗密钥，接受成功才消费。接受操作不创建应用登录、不设置登录 Cookie，也不切换浏览器已有账号；受邀人随后显式登录。当前浏览器已有其他账号时，应退出或使用独立浏览器上下文。

Kubernetes Gateway API 的基础 `HTTPRoute` 显式发布 `/invite.html`、`/invite.js`、`/invite.css` 三个精确路径，邀请 API 使用已有 `/api/login` 路由；S3 和 SCIM 覆盖继承这些入口，配置见[分布式部署](distributed-deployment.md)。自定义反向代理需同时转发页面、资源和 API，邀请密钥仍只放在 URL 片段中，不作为代理查询参数。

链接有效期 24 小时，一次性使用。数据库只保存密钥摘要；页面不把密钥写入浏览器持久存储。页面使用 no-store、no-referrer 和限制性 CSP。检查与接受需要匹配 Origin，并共用数据库尝试限流；密码计算受并发上限保护，在租户事务之外执行，提交时再次复核授权。

## 授权与失效

租户管理员只能在当前委派的业务权限、角色与 Agent 范围内邀请普通账号，不能维护受保护管理员；仅有 credentials 能力不能发出邀请。角色和授权在事务内再次检查，签发、撤销及接受均写审计，审计失败回滚。

邀请保存账号、成员、组织和角色定义版本，以及目标账号的管理员委派版本。租户委派发出的邀请还绑定签发人的成员和委派版本。密码设置、账号或授权版本变化、角色策略变化、签发人授权撤销、目标获得管理员权限等均可能令原邀请失效；重新启用原授权不会恢复旧邀请。签发人单纯退出登录不使邀请失效。

重新生成要求当前权限和账号版本，旧链接立即失效。撤销可清理已经过期或因授权变化失效的链接。普通已有密码账号、OIDC 已绑定账号，以及从未通过邀请创建的 SSO-only 账号不能通过重新生成邀请增加本地密码。

每租户最多保留 1000 条带摘要且尚未到期的邀请；即使其他版本变化使链接失效，只要摘要未撤销且未到期仍计入额度。达到上限拒绝创建新待邀请账号，不留下半成品；已有邀请可重新生成，过期或撤销释放额度。未接受账号保留，不自动删除；该额度不是账号表总行数上限。

## 接口与存储

| 入口 | 操作 |
|---|---|
| `POST /api/admin/console/tenants/{tenant}/accounts/invitations` | 平台管理员创建 |
| `GET /api/admin/console/tenants/{tenant}/accounts/{user}/invitation` | 查询状态，不返回密钥 |
| `POST /api/admin/console/tenants/{tenant}/accounts/{user}/invitation` | 携带 revision 重新生成 |
| `DELETE /api/admin/console/tenants/{tenant}/accounts/{user}/invitation?revision=...` | 撤销 |
| `/api/tenant-admin/accounts/invitations`、`/api/tenant-admin/accounts/{user}/invitation` | 相同操作，租户从当前委派身份推导 |
| `POST /api/login/invitation` | 携带 token 检查 |
| `POST /api/login/invitation/accept` | 携带 token、password 接受 |

平台写接口使用管理员 Cookie、Origin 和 CSRF；租户接口使用当前 Bearer 与委派授权。V26 在账号表增加邀请摘要、到期与授权版本字段及索引，没有新增邀请历史表。隔离恢复清除所有邀请摘要，复制前的链接不能用于恢复库。

此功能覆盖本地密码账号入驻。自助找回密码、邮件投递、企业身份源生命周期同步、SCIM 和全局 SSO 退出仍待补齐。验证范围见[验收记录](validation.md)。
