# 声明式上下文保留与周期能力目录

部署者可以用两个 JSON 文件注册上下文保留策略和 `capability.call` 作业，无需为每个应用编写 Java policy/registration Bean。它们复用现有保留检查和周期任务执行栈；不创建应用、签发 Key、发布能力或自动创建／启用数据库中的周期计划。先按[应用接入](application-onboarding.md)完成应用、能力和授权配置。

两个加载器仅在 `agent.api.enabled=true` 时启用；默认路径都是空字符串，表示没有声明。已有 Java Bean 继续有效。配置在进程启动时读取，修改文件后需要重启相应实例；没有文件监控或热更新。

```properties
agent.api.enabled=true
agent.api.context.retention-policies-file=/etc/stream-agent/retention-policies.json
agent.schedules.capability-registrations-file=/etc/stream-agent/capability-schedules.json
```

也可通过 `AGENT_API_CONTEXT_RETENTION_POLICIES_FILE` 和 `AGENT_SCHEDULES_CAPABILITY_REGISTRATIONS_FILE` 设置路径。文件由部署系统管理，不接受 API 请求上传为配置。

## 上下文保留策略

`retention-policies.json` 示例：

```json
{
  "schema_version": 1,
  "policies": [
    {
      "client": "example-app",
      "created_after": 1795000000000,
      "orphan_ms": 86400000,
      "success_ms": 3600000,
      "failure_ms": 86400000,
      "cancel_ms": 86400000,
      "usage_providers": []
    }
  ]
}
```

所有策略字段必填。`created_after` 是非负的 Unix epoch 毫秒，只允许该时间之后创建的资源进入此策略范围；部署时应选择明确的接入边界。`client` 为 1–64 个字母、数字、`_` 或 `-`。四个窗口均为整数毫秒：`0` 关闭对应回收条件，非零值必须在 `1000..31536000000` 之间。所有适用终态窗口中采用最保守结果；任何适用窗口为零均保留正文。

`usage_providers` 是最多 16 个不同 ID 的数组，每个 ID 匹配 `[a-z][a-z0-9.-]{0,63}`。声明的 ID 必须对应启动时已安装的 `ContextResourceUsage`，否则启动失败。空数组仍执行平台已有的任务、运行、事件、快照、交付等安全检查，不会绕过活跃／未知状态保护。需要额外业务边证明时，应安装相应的通用 SPI 实现并列出 ID。

文件内同一 `client` 只能有一条策略，与已有 Bean 同名也会导致启动失败。为了兼容现有部署，旧 Bean 对缺失 usage provider 的行为保持原样：检查时保守失败，受影响资源保留，其他应用仍可清理。只有文件声明新增启动时的 provider 存在性检查。

此配置只登记策略。已有 `agent.api.context.cleanup-dry-run` 默认 `true`，实际回收仍需部署者明确设为 `false`，并沿用既有 cleanup 开关、批次、角色和运行条件。回收只退在线正文，不删除身份、哈希、事件、结果或交付回执。详见[上下文资源](context-resources.md)。

## 周期能力目录与环境变量凭据

`capability-schedules.json` 示例（引用的能力须已发布且授予应用）：

```json
{
  "schema_version": 1,
  "registrations": [
    {
      "job_key": "capability:read-only-example",
      "client_id": "example-app",
      "business_tenant": "team:example",
      "business_subject": "service:scheduled-reader",
      "label": "只读资料检查",
      "capability_id": "read-only.example",
      "capability_version": "1",
      "registration_revision": 1,
      "enabled": true,
      "required_features": ["read_only_tools"],
      "deadline_seconds": 120,
      "api_key_env": "EXAMPLE_SCHEDULE_API_KEY"
    }
  ]
}
```

除 `deadline_seconds` 可省略外，示例中所有字段必填；任何字段都不接受 JSON `null`。无业务身份时，`business_tenant` 和 `business_subject` 必须同时为 `""`，有身份时必须同时非空，并沿用现有身份规则：首字符是字母或数字，后续允许字母、数字、`._:@/-`，每个字段最多 128 字符。

| 字段 | 约束 |
| --- | --- |
| `job_key` | `[A-Za-z0-9_.:/=-]{1,128}` |
| `client_id` | `[A-Za-z0-9_-]{1,64}` |
| `label` | 非空白字符串，最多 256 字符 |
| `capability_id` / `capability_version` | `[A-Za-z0-9_.-]{1,100}` / `[A-Za-z0-9_.-]{1,32}` |
| `registration_revision` | `1..9223372036854775807` 的 JSON 整数 |
| `enabled` | JSON 布尔值；关闭的声明仍须通过配置和凭据引用检查 |
| `required_features` | 不重复的数组；当前支持 `read_only_tools`、`sandbox_execution`、`tool_progress`，最多 16 项 |
| `deadline_seconds` | 可省略；提供时为 `1..3600` 的 JSON 整数 |
| `api_key_env` | `[A-Z][A-Z0-9_]{1,63}`，必须在进程环境中存在且非空白 |

`required_features` 和 deadline 还受现有能力协议及应用／能力上限检查：v1 不支持这些扩展，v2 只允许能力声明支持的 features，期限不能超过能力或应用上限。配置文件登记不保证后续 freeze／任务准入成功。

仅 `api_key_env` 可引用凭据。`api_key`、`secret`、`token`、Key 文件路径或其他未知字段都会导致启动失败。实际 Key 仅来自 `System.getenv`，不会从同名 Spring property、文件内容或注册合同中读取；错误信息不回显配置内容或凭据。部署者应通过已有秘密管理机制将 Key 放入进程环境，不把它写进 JSON、示例、日志或版本库。测试可向普通构造函数注入环境解析函数，无需修改真实进程环境或添加业务 Bean。

注册只提供目录和可信身份来源。列举／冻结／执行继续调用既有 `ApiAccess.authenticate(key, "schedules:execute", tenant, subject)`，核对实际 `client_id`、业务身份、`schedules:execute`、`tasks:create`、`tasks:read` 权限和能力 grant，并消耗既有请求配额。随后通过现有 schedule lease、receipt 和 Task/Run 原子准入执行，不新增定时器或重试队列。

文件内以及与 Java Bean 合并后的 `(client_id, job_key, business_tenant, business_subject)` 必须唯一，关闭的声明也不能重复。文件最多 128 条；包括 Bean 在内总共最多 256 条。不同业务身份可以使用相同 `job_key`。合并目录时会验证引用的能力定义可用，不存在或不可用的能力以配置异常阻止启动。

更改能力、身份、features、deadline 或凭据引用时递增 `registration_revision`，并重启加载新配置。已存周期计划冻结了注册指纹、revision、Key ID、能力定义与输入哈希；revision 改变后，旧 authority 的 `current()` 返回 false，旧排队任务也不能继续领取。需要按现有计划修订协议重新保存／启用计划以冻结新授权。不要靠恢复旧 revision 重启来绕过撤销。Key 轮换也应撤销旧 Key 并更新注册修订；`current()` 故意不读取秘密或消耗配额，执行前仍重新认证并核对冻结 Key ID。

## 文件限制与验证范围

每个非空路径必须是现存的绝对普通文件，大小最多 256 KiB。读取本身有界，即使文件在初始大小检查后增长也会拒绝超限内容。顶层是严格的 JSON 对象：只允许 `schema_version: 1` 和对应的 `policies`／`registrations` 数组，数组长度必须为 `1..128`；要禁用声明，应清空路径，而非配置空数组。

未知字段、重复 JSON 对象键（包括嵌套键）、重复声明、尾随内容、类型强转、缺失／错误字段、非法数值、缺失环境变量均失败关闭。字符串数值、浮点数形式的整数和字符串形式的布尔值不被接受。解析深度上限 32，不记录原始文件内容。配置不能通过引用任意类、脚本或 URL 扩展执行权。

`DeclarativeContextRetentionPolicyTest` 覆盖严格解析、文件／字段边界、provider 可用性、Bean 冲突和兼容性。`DeclarativeCapabilityScheduleTest` 使用本地合成环境解析与现有 H2 fixture，覆盖目录、resolve、freeze/current、真实周期任务准入／Task 领取与完成、修订撤销、现有权限和配额约束。外部引擎／生产调度不在这两组测试的验证范围内。三语言 SDK 的公开入口、113 个共享 HTTP conformance 用例和限制见 [SDK 路由说明](../sdk/platform.md)。

### 零业务 Java Bean 集成

`DeclarativeOnboardingIntegrationTest` 从已有通用测试 fixture 的迁移后 H2 数据库开始，删除 review 表，使用既有 Agent／Capability 配置 API 发布只读能力数据。测试没有新增业务能力实现、`CapabilityScheduleRegistration` Bean、业务 retention Provider 或 usage Provider；目录只来自 retention JSON 和 schedule JSON。注册加载器使用公开测试构造函数解析合成的 `PHASE4_TEST_KEY`，不修改真实进程环境。`agent.execution.engines.tool-mode=read-only-registered` 由 Spring 绑定到真实 `EngineToolPolicy`。

测试提交一个带上下文附件的 v2 Task，并通过现有 `ApplicationSchedules` 冻结、启用、派发一个周期计划。重复提交和重复派发仍各只有一个 Task／Run。真实 `RunWorker`、`ExternalEngineExecutor`、`WorkerEngineTools`、`ToolRegistry`、`ToolEngine`、`ToolLedger` 和共享工具并发许可执行已有 `math_calculate` 工具；两次执行均通过实际工具返回 `6 * 7 = 42`，并保存经过结果 schema 校验的结果。引擎 fixture 必须消费工具返回值后才能结束；原生 runtime 和远程模型没有被调用。

附件被准备进真实 worker 上下文。排队和活动租约期间不能回收；真实末次 worker 租约及 JSON 声明的成功保留窗口到期后，清理器只移除正文，保留资源身份／哈希、Task 结果、Task-context 绑定、执行尝试和工具账本。重复清理不再删除，原幂等提交仍返回原 Task。

随后创建尚未领取的计划 Task，在同一持久账本上重建 Spring 通用注册表。文件内容不变时冻结授权仍为 current；仅把 JSON 的 `registration_revision` 从 1 改为 2 后，旧 authority 失效，既有排队 Run 不能被领取、不能新增 attempt 或执行工具。

这是本地 H2、手动推进既有 due 索引、同一 JVM 内注册表重建的集成验证。它不覆盖完整 HTTP 服务启动、真实进程重启、MySQL 锁行为、真实系统环境注入、生产 timing wheel、Agent ACL 部署策略或多节点竞争。唯一外部引擎是确定性的进程内 fixture；没有启动实际 CLI、容器、模型服务或 MCP 服务，也不证明模型计费／四重 ACP 结算已在生产通过。Phase3 Linux 生产资格、各 CLI 实测和 legacy 移除继续独立排期。

```sh
env JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home \
  mvn test -Dfrontend.skip=true \
  -Dtest=DeclarativeOnboardingIntegrationTest
env JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home \
  mvn test -Dfrontend.skip=true \
  -Dtest=DeclarativeContextRetentionPolicyTest,DeclarativeCapabilityScheduleTest,DeclarativeOnboardingIntegrationTest,AcpSettlementVerifierTest,AcpBridgeProtocolTest,AcpContainerEngineTest,MultiProtocolModelProxyTest,EngineToolPolicyTest,DeliveryReconciliationTest
python3 scripts/check-backend-packages.py
```

独立的 exact-test 命令必须成功运行，不能用包含其他匹配测试的命令掩盖集成测试缺失。交付核验与范围见 [Phase4 验证记录](phase4-verification.md)。
