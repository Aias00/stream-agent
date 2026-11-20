# Phase4 本地验证与交付范围

日期：2026-11-20。基线：`b6ab5db`。分支：`feat/phase4-declarative-onboarding-and-sdk`。
本记录覆盖 Phase4 4.1–4.4 的实现和本地检查；最终本地提交由 origin 会话执行，worker 没有提交、推送或部署。

## 已验证行为

- 声明式 retention 和 schedule 加载器保持 API 开关、严格有界 JSON、未知字段／重复键／类型／文件边界校验，环境凭据缺失时失败关闭。仅声明式 usage provider 强制启动可用性，保留旧 Bean provider 的兼容行为。
- schedule 的文件声明与原 Bean 注册共同参与既有目录、认证、配额、freeze/current 和持久 Task／Run 准入；旧构造函数保留。注册 revision 递增撤销已冻结授权和旧排队任务的领取资格。
- `DeclarativeOnboardingIntegrationTest` 单独运行成功：无业务 registration／policy／usage Bean，review 表删除，真实 worker 和工具账本执行直接提交及计划提交的只读能力，结果均为 `42`；附件经真实上下文准备，在活动租约下保留，到期后只回收正文，保留身份、哈希、结果、尝试和工具账本。相同文件重载保留冻结授权，仅 JSON revision 变更即可阻止旧排队 Run 被领取。
- 三语言标准测试均实际消费同一份 `v2-platform.json` 的全部 113 个用例：context 18、v2 Task 31、WorkItem 21、delivery 15、conversation 28。请求方法／路径／查询／正文／身份与幂等头、完整响应、错误、边界和 SSE 均经过实际传输层。v1 fixture 保持不变，Python capacity／pressure 导出及测试保留，Java 运行时没有新增依赖。

## 本地检查

所有执行的 Maven 命令显式使用 `JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home`。

| 检查 | 实测结果 |
| --- | --- |
| `mvn test -Dfrontend.skip=true -Dtest=DeclarativeOnboardingIntegrationTest` | 1 test，0 failure/error/skip |
| 下列 required regression 命令 | 81 tests，0 failure/error，1 skip |
| `mvn test -Dfrontend.skip=true -Dtest=GenericDispatchTest,GenericContextRetentionTest,GenericContextRegistryTest` | 62 tests，0 failure/error/skip；验证旧 Bean 调度和通用 retention 兼容性 |
| TypeScript：在 `sdk/typescript` 执行 `npm test` | 191 tests，全部通过 |
| Java SDK：`mvn -f sdk/java/pom.xml test` | 177 tests，0 failure/error/skip |
| Python：在 `sdk/python` 执行 `python3 -m unittest discover -s tests` | 10 tests，全部通过；其中共享用例逐个 subTest 执行 |
| `python3 scripts/check-backend-packages.py` | 491 Java source files，零违规 |
| Phase4 Java 专用 Spotless apply + check | 精确绝对路径正则只匹配下列 8 个 backend Java 文件，全部通过 |
| `.codex/phase4-onboarding/verify.py preserve` / `sdk` / `format` | 通过；分支／基线祖先／四个保护文件哈希／v1 fixture／三语言读取共享用例均保留 |
| `git diff --check` | 通过 |

```sh
env JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home \
  mvn test -Dfrontend.skip=true \
  -Dtest=DeclarativeContextRetentionPolicyTest,DeclarativeCapabilityScheduleTest,DeclarativeOnboardingIntegrationTest,AcpSettlementVerifierTest,AcpBridgeProtocolTest,AcpContainerEngineTest,MultiProtocolModelProxyTest,EngineToolPolicyTest,DeliveryReconciliationTest
```

跳过项是现有 `DeliveryReconciliationTest.mysql84MigrationLockOrderAndSelfHealEndToEnd`，受 `MYSQL_TEST_URL` 环境开关控制；本次未获得或配置 MySQL，因此不宣称验证了 MySQL 生产锁行为。Maven Flyway 私库 metadata 401 与 macOS Netty native DNS 警告没有阻止本地离线套件成功，不等同于生产环境健康验证。

Spotless 必须按绝对文件路径匹配，不能把只命中零文件的相对路径 check 当作格式证据。本次实际 apply 输出明确报告 8 files，其中新增集成测试被格式化；随后同一绝对路径过滤的 check 仍报告 8 files clean。冻结 helper 的 `format` 检查另行执行，不替代这个非空选择证据。

## 已核实的协议与测试限制

详细说明见 [声明式配置](declarative-onboarding.md)及 [SDK 路由契约](../sdk/platform.md)。

- 当前 ContextResources `/content` 控制器导出完整有界正文，没有 HTTP 分页参数。SDK 按真实控制器实现；工具侧分页与 WorkItem list 游标另有协议。
- recovery decisions 从既有 Task／WorkItem read view 返回。delivery 的 optional synthetic reconciliation 字段证明 SDK 不丢字段，不能据此承诺当前服务端总会返回该字段或新增了 reconciliation read URL。
- 集成使用真实 H2、Spring 通用注册表和 worker/tool 实现；既有核心 fixture 手动组装依赖，Agent／Capability 是管理配置数据。外部 engine/model 是确定性进程内 fixture，测试 env 使用产品构造函数解析 seam。没有自定义业务 Bean、真实进程环境修改或额外调度器。
- 同 JVM 中重建注册表复用同一账本，due index 由测试推进；不覆盖完整 HTTP 服务启动、OS 进程重启、生产 timing wheel、Agent ACL 部署策略或 MySQL／多节点竞争。模型调用、真实 CLI／容器／MCP、模型计费和生产四重 ACP 结算不由本集成测试证明。
- Linux 生产资格及各 CLI 生产实测属于独立 Phase3 后续任务。没有升级 acpx、替换既有引擎、移除 legacy 或进行任何生产操作。

## Origin 本地提交清单

以下路径是审阅过的 Phase4 文件，包含本记录，共 39 个。origin 最终复查后仅选择这些路径；不得使用无过滤的 `git add .`。

```text
docs/application-onboarding.md
docs/declarative-onboarding.md
docs/phase4-verification.md
sdk/README.md
sdk/conformance/README.md
sdk/conformance/v2-platform.json
sdk/java/README.md
sdk/java/src/main/java/org/streamagent/sdk/v1/AgentHttp.java
sdk/java/src/main/java/org/streamagent/sdk/v1/ApplicationConversations.java
sdk/java/src/main/java/org/streamagent/sdk/v1/ContextResources.java
sdk/java/src/main/java/org/streamagent/sdk/v1/PlatformGroup.java
sdk/java/src/main/java/org/streamagent/sdk/v1/PlatformHttpException.java
sdk/java/src/main/java/org/streamagent/sdk/v1/PlatformRoutes.java
sdk/java/src/main/java/org/streamagent/sdk/v1/TaskDeliveryTools.java
sdk/java/src/main/java/org/streamagent/sdk/v1/V2Tasks.java
sdk/java/src/main/java/org/streamagent/sdk/v1/WorkItems.java
sdk/java/src/test/java/org/streamagent/sdk/v1/PlatformConformanceTest.java
sdk/platform.md
sdk/python/README.md
sdk/python/pyproject.toml
sdk/python/stream_agent/__init__.py
sdk/python/stream_agent/client.py
sdk/python/stream_agent/platform.py
sdk/python/tests/test_platform.py
sdk/typescript/README.md
sdk/typescript/src/index.ts
sdk/typescript/src/platform-routes.ts
sdk/typescript/src/platform.ts
sdk/typescript/src/transport.ts
sdk/typescript/test/platform.test.mjs
src/main/java/org/streamagent/domain/access/CapabilityScheduleJobs.java
src/main/java/org/streamagent/domain/access/CapabilityScheduleRegistration.java
src/main/java/org/streamagent/domain/access/DeclarativeCapabilityScheduleRegistrations.java
src/main/java/org/streamagent/domain/access/DeclarativeConfiguration.java
src/main/java/org/streamagent/domain/access/DeclarativeContextRetentionPolicyProvider.java
src/main/resources/application.properties
src/test/java/org/streamagent/DeclarativeCapabilityScheduleTest.java
src/test/java/org/streamagent/DeclarativeContextRetentionPolicyTest.java
src/test/java/org/streamagent/DeclarativeOnboardingIntegrationTest.java
```

本阶段新增／修改的是集成测试及相邻范围／验证说明；其余 Phase4 实现来自此前已验证阶段，本阶段重新审阅并重跑三语言标准套件及必要 backend gates。

`.codex/` 和四个受保护 review 文件保持原样、排除提交。worker 开始时已有的 `docs/pi-sdk-multi-session-plan.md` 是独立设计草案，也保持原样、排除 Phase4 提交。冻结 `verify.py delivery` 会把这份独立草案计作未提交项。origin 以命令级临时 `core.excludesFile` 精确排除 `/docs/pi-sdk-multi-session-plan.md` 后执行最终 host checks；不修改冻结检查、持久 Git 配置或其他忽略规则，不将草案移走或纳入提交。另以 SHA-256 验证该草案在宿主交付前后保持不变，Phase4 的 39 个文件仍须全部提交且无未提交改动。宿主清单、草案哈希和最终日志保存在本机 `.codex/phase4-onboarding/` 与总任务 evidence 中。

本地复核日志（便于 origin 查阅，未纳入提交）：`/tmp/phase4-integration-test-6.log`、`/tmp/phase4-required-regression.log`、`/tmp/phase4-adjacent-regression.log`、`/tmp/phase4-typescript-tests.log`、`/tmp/phase4-java-sdk-tests.log`、`/tmp/phase4-python-tests.log`、`/tmp/phase4-spotless-apply-absolute.log`、`/tmp/phase4-spotless-check-absolute.log`、`/tmp/phase4-frozen-format.log`。这些临时日志不是生产证据；最终验收以 scheduler／origin 收集的检查记录为准。
