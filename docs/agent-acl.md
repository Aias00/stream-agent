# Agent 资源授权（ACL）

本工程采用直接授权：Agent 是主体，授权记录描述可访问资源和允许动作。不新增角色体系、属性表达式或 policyRef。现有后台用户的组织角色继续负责人的管理权限，不与 Agent 的执行授权混为一体。

## Agent 与授权分别管理

Agent 定义只引用工具：

```json
{
  "id": "repo-triage",
  "revision": 12,
  "tools": [{"ref": "github_review_submit@1"}]
}
```

工具可以使用，不代表已经拥有资源权限。资源授权是独立记录，以 Agent、应用、业务租户确定归属：

```json
{
  "agentId": "repo-triage",
  "clientId": "repo-triage-development",
  "businessTenant": "development",
  "revision": 0,
  "permissions": [{
    "resource": "github:repository:apache/shenyu",
    "actions": ["pull_request:comment", "pull_request:approve"]
  }]
}
```

`development` 是示例，必须替换为该应用实际使用的 X-Agent-Tenant；未采用业务租户的应用使用空字符串。原生会话 clientId 为空，businessTenant 为实际会话 tenant_id；匿名会话的两者都为空。空值不是通配符。授权不会跨应用、跨租户继承。

ACL 不写入 Agent 定义，不随提示词或模型配置更新。ACL 有自己的并发修改版本，Agent revision 不因此变化。permissions=[] 撤销该范围内的全部授权；没有记录也表示拒绝。资源、动作精确匹配，不支持 *、前缀匹配、角色继承或显式 deny 列表。

## 管理接口与页面

接口使用现有管理员会话，写操作要求 CSRF、同源校验，响应禁止缓存。

| 接口 | 用途 |
|---|---|
| GET /api/admin/console/agents/{id}/permissions?clientId=…&businessTenant=… | 读取指定应用、租户下的 ACL；不存在时 revision=0、permissions=[] |
| PUT /api/admin/console/agents/{id}/permissions | 携带当前 revision 完整替换该范围的授权，冲突返回 409 |
| GET /api/admin/console/agents/{id}/permissions/scopes | 查看该 Agent 已配置的授权范围，最多 100 条 |
| GET /api/admin/console/tools | 查看工具及部署方声明的权限映射 |

Agent 管理页包含两个独立部分：工具选择随 Agent 保存；“资源授权（ACL）”选择应用、租户后显式读取并单独保存权限。切换范围会清除旧范围的编辑状态；冲突保留草稿并要求重新读取。新 Agent 创建后再配置授权。

## 权限由可信工具契约确定

模型和调用方不能自行选择所需权限。外部适配器的安装配置声明映射：

```json
{
  "resourceField": "repository",
  "resourcePrefix": "github:repository:",
  "operationField": "event",
  "actions": {
    "COMMENT": "pull_request:comment",
    "APPROVE": "pull_request:approve",
    "REQUEST_CHANGES": "pull_request:request_changes"
  }
}
```

此配置放在工具目录的 authorization 中。中台先校验输入 Schema，再从 repository 解析资源；请求中的 resource 必须与实际参数一致，event 必须匹配所调用操作，避免声明低权限操作却提交高权限参数。缺少映射的外部工具禁止执行，不能退回“只要绑定工具就允许”。GitHub 样例见 [安装配置](../examples/repo-triage/github-delivery-tools.example.json)。

原生模型工具在 V78 使用 `resource=tool:<注册名称>`、`action=invoke`；V79 已将内置工具与数据检索细化，具体见下表。例如 math_calculate 对应 tool:math_calculate / invoke。原生工具内部已有的 Session、用户、知识库及连接权限检查继续执行；本轮没有把每个原生工具内部的业务资源都重写为新的资源命名体系。

## 执行与冻结

Run 接收事务中写入授权快照，包含 Agent、应用、租户、该范围的权限及已绑定工具引用。Worker 无法先于快照提交领取 Run。缺少授权也会保存空快照，不能因之后增加权限而获得授权。

每次工具执行必须同时满足：

1. 工具在接收时和当前 Agent 的绑定中均存在。
2. 动作、资源同时被接收时快照和当前 ACL 允许。
3. 原有应用、Key、用户、发布契约、部署限制均通过检查。
4. 外部适配器的安装契约哈希与接收时一致。

同一次任务内增加权限不会扩大旧 Run 的能力；撤权或解绑工具会阻止后续调用。模型工具在调用、重试及缓存结果返回前检查；外部写操作在 prepare 和 start 两个边界检查。已发生的业务写入不会因撤权或取消而撤销，回执仍允许补录。写入状态未知时继续沿用原操作台账对账，不重新 POST。

作用域使用长度前缀编码的 SHA-256 标识存储，避免 MySQL 大小写不敏感排序规则把 TenantA 和 tenanta 合并。策略修改记录管理员审计，不记录凭证。

## 升级边界

V78 新增 ACL 及 Run 授权快照表，授权记录初始为空。旧工具选择可以兼容读取，但旧工具绑定中携带的 operations/resources/clients 不自动转化为 ACL，旧管理接口也不能据此增加 ACL 权限。

升级前应排空旧 Run；新版本对缺少 ACL 快照的旧 Run 拒绝新的工具动作。恢复调度之前，必须安装含 authorization 映射的工具目录，并按真实应用、租户明确保存所需授权。不要通过创建一个跨租户通配授权来绕过迁移。本地服务已于 2026-11-06 完成部署，数据库迁移到 V79。旧 Run 不补授历史权限。

GitHub PR、diff、源码仍由业务适配器预取，没有迁移为中台工具；本次不会声称对这些平台外的读取已经实施 Agent ACL。凭据仍在可信业务适配器中，持有原始凭据的宿主程序不属于此授权边界。可见工具、Agent 授权和真正通过受控入口执行，是三个分别需要满足的条件。

## 数据访问与编排授权上限（V79）

原生工具的注册契约可以声明 `ResourceAccess(resource, argument, action)`。argument 为空表示固定资源，否则从已校验参数的指定字符串字段拼接资源；所需动作来自可信注册代码，模型不能自行选择。受控读工具可通过 registerAuthorizedReadOnly 注册此映射。声明写入效果的工具仍使用原写操作执行器、用户权限和 UNKNOWN 台账。

| 能力 | Agent ACL 资源与动作 |
|---|---|
| 时钟、计算器 | 只要求工具在接收时与当前绑定中存在，没有外部数据资源 |
| Session Memory 读取／写入 | memory:session:self / read、write |
| 用户跨会话 Memory | memory:user:self / read、write；作用域仍由持久会话身份确定 |
| 会话上传资料 | knowledge:session:self / read |
| 租户共享／应用知识库 | knowledge:library:<library-id> / read；继续叠加用户、应用、租户及知识库既有授权 |
| 尚未声明具体资源契约的扩展工具 | 仍使用 tool:<name> / invoke，逐项迁移，不自动放宽权限 |

self 表示当前持久会话／用户身份，不是任意资源通配符。knowledge_search 和 memory_search 会分别过滤无权读取的数据源；没有读权限时返回空结果。Memory 写入在工具执行前检查 write，不能因拥有 read 而写入。自动 Context 构建复用相同的按 Run 检索入口，不要求绑定搜索工具，但必须具有对应资源读取权限。

读取结果会按 context 或工具调用 ID 保存资源引用，不保存正文。后续模型节点、搜索工具缓存返回及工具结果返回再次校验这些引用；权限被收紧后，已缓存资料不能继续通过后续模型节点复用。旧搜索缓存缺少资源引用时拒绝返回。资源引用记录受 Run epoch、状态和租约保护，过期 Worker 不能清空当前记录；每 Run 最多 32 个记录所有者，每份最多 256 个资源。

V79 新增父流程的 Agent 授权快照、子会话关联及读取资源记录。v2 工作流、批量工作流、v3 固定／编译子流程、Supervisor 声明成员均在父流程接受时冻结其各自授权上限。子任务、节点重试与恢复将当前权限和工具绑定与父快照取交集，成员之间不相互继承权限；新增权限、增加工具不能扩大已接受流程。后续撤权继续生效。没有父快照的旧流程不能创建新的受控子 Run，应在升级前排空，而非运行时补授。

当前仍需后续增强的边界：业务侧 GitHub 预取未迁移；尚未逐项声明资源契约的第三方工具使用调用级授权；正在进行的外部请求不能通过 ACL 撤销已发生的副作用。此次不新增 RBAC／ABAC 引擎。

读取追踪当前按 Run 保存，不把引用自动传递到跨 Run 的历史回答、摘要及业务复制的文本。已经持久化的回答可能包含此前合法读取的数据；要实现资料撤权后连带阻止历史／摘要再次注入，还需补跨 Run 的来源传播和保留期治理。此机制不承诺撤回已经发给上游模型或客户端的内容。

## 本地部署验证（2026-11-06）

中台、PR 业务页面及小时调度器已重启恢复。repo-triage Agent revision=13，工具引用 github_review_submit@1；独立 ACL revision=1，仅对 repo-triage-development 应用、engineering 租户授予 apache/shenyu 的评论、批准、请求修改权限，保持原授权范围。其他租户未获得授权。GitHub 凭证未变更，未触发真实审阅提交或重跑旧任务。旧完成任务的交付准备请求返回 403 AGENT_PERMISSION_SNAPSHOT_MISSING，未创建或启动操作。

发布基于线上隔离源码构建，53 项发布验证全部通过；数据库离线备份并流式校验 SHA-256，服务 readiness=UP。
