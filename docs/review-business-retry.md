# 业务审阅的显式技术重试

业务账号不应为了恢复一次已失败的审阅额外登录管理员或申请带 reviews scope 的密钥。此修复沿用业务登录、仓库映射和部署已有的 native work credential；管理配置和普通应用 API 的授权契约保持原样。

## 浏览器

在现有业务审阅页面打开原生事件详情，FAILED、RECOVERING、RECOVERY_BLOCKED 状态显示“重试执行”，必须填写操作原因。请求为：

```
POST /api/business/reviews/events/{event}/retry?scope={scope_key}
Idempotency-Key: <本次操作的稳定标识>
X-CSRF-Token: <当前业务会话 CSRF>
Content-Type: application/json

{"reason":"明确的技术重试原因"}
```

原控制器的 `/api/admin/console/reviews` 别名也支持同一路径，但身份仍是业务账号会话。控制器依次执行 `UnifiedBrowserSecurity.authenticate(request, true)`、`BrowserReviewAccess.event` 和 native 适配，不调用管理员认证。无登录、会话撤销、错误 Origin、缺失 CSRF、仓库映射缺失、跨仓库均不能执行。

前端会为同一事件及原因复用同一 Idempotency-Key，包括错误后刷新详情再提交；读取详情和刷新页面本身只发 GET。成功后先显示服务器返回的新任务状态，再刷新详情；后续读取失败仍保留已返回的新状态。页面重新加载不自动写入；服务器的原有幂等和重试状态限制仍是最终防线。

PREPARATION_HELD 显示需通过原恢复准备流程处理的说明，不提供会静默无效的推进或技术重试。“恢复后续消费”仍仅改变暂停策略，不能代替技术重试。

## 配置 work-key 的窄机器入口

```
POST /api/v1/reviews/{event}/native-retry
X-API-Key: <现有配置 work-key，仅从受保护文件在内存读取>
X-Agent-Tenant: <该仓库已有 business_tenant；无业务范围时省略两项>
X-Agent-Subject: <该仓库已有 business_subject>
Idempotency-Key: <稳定标识>
Content-Type: application/json

{"reason":"明确的技术重试原因"}
```

先由现有 ApiTransport 正常验证传输和 API key 的 work:read 权限、撤销、有效期、客户端和业务范围，再按已认证 principal 的 scope 查找目标事件。native 适配从配置 work-key 文件重新认证已有凭据，并要求两个 principal 完全相同（包括 keyId、clientId、业务 tenant/subject 和当前有效 scope 集合）。相同 client 的另一把 key 也不允许借用此入口。配置的 work-key 不可用、native 未启用、事件不属于该 scope、仓库未启用或非 JAVA consumer 均拒绝。入口不会制造 principal、修改 client/key scopes 或将管理员身份当成仓库授权。

原 `POST /api/v1/reviews/{event}/retry` 仍要求 reviews:control；原 advance 仍要求 reviews:write。此机器入口专门执行下面的复合动作，使已有合法 work-key 不会在重试后再遇到缺少 reviews:write 的 403。

## 复合操作和幂等

`ReviewNativeExecution.retry` 只在当前同步、显式 manual-retry 调用内允许 reviews:control。读取、普通 intake/advance、定时调度及终态收尾均没有该权限，ThreadLocal 在 finally 清理。控制权限适配仍检查 work:read/write/execute/report、tasks:create/read、context:read/write、仓库 capability grant 及原业务准入。

在原授权事务中调用 `ReviewRecovery.retry`，继续使用其 command journal 和 `WorkItems.retry`。相同标识且不同原因是幂等冲突，相同请求返回已有 receipt。只有该 receipt 指向的后继 input 尚无 task 且为 DISPATCHING 时，才调用原 `ReviewBusiness.advance`；不会在重放时收取已终态 task、触发后来的自动恢复或推进另一个 input。响应是 `{"retry":原重试receipt,"event":当前事件}`。

原失败 task/run、请求及错误证据保留；使用唯一关联后继 input 和新的 attempt/task/run。新任务使用原 frozen request。创建和推进使用原事务、租约、consumer epoch、配额、最新证据、work deadline、活动 attempt、open attention、未知 tool write、未结 delivery、暂停和导入保护。推进异常回滚本次事务，不能留下部分创建且无法确认的后继。

本入口不调用 publish。发布开关、仓库发布策略、PlanB 默认 OFF、Pi 镜像与 pi.pool 未改；没有新增 DDL。

## 验证

`ReviewBusinessRetryAuthorizationTest` 使用隔离 H2 的真实 WorkItems/ApiTasks/ReviewRecovery/ReviewBusiness 事务和 WebFlux 路由，覆盖业务浏览器会话+CSRF+真实仓库映射、已配置 key、其他 key/client/scope、关闭 native、不可用/过期/撤销凭据、执行/context/task 权限、capability、consumer、导入、新证据、过期 work、运行中、attention、未知写入/投递、暂停、并发幂等、后继失败后的重放及自动调用权限隔离。外部采集/模型/GitHub 均未执行。

前端回归在真实 Chromium 中挂载 JavaReviewWorkspace 和原 createAdminApi，验证原因、CSRF、幂等 header、读取无副作用、失败可见、刷新、成功后的读取失败与准备挂起提示。状态和业务错误文案有 Node 单测。规范源码及严格 java/runtime 全源码装配均须执行相同后端回归；具体计数、原始 JUnit 和构建回执在本次 OUT 中记录。

本地验证不能代表生产已经交付或 PR 已实际重试。origin 必须独立审查并完成应用替换、健康验证、指定单次真实 retry 与只读终态观察。
