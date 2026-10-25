# 业务模拟验证分类与结果

本文件是业务示例验证的分类记录，测试入口以源码中的类/方法为准；运行日志与JUnit报告是派生证据，不替代本记录。范围为当前参考业务及直接相关回归，不代表全仓库、真实业务或生产容量验收。

## 环境与结果口径

- Java21、UTC测试JVM、独立H2框架库、随机端口HTTP/WS/gRPC、Python本地模拟业务API、独立SQLite业务库。
- 模型是测试专用确定性规划器；无真实模型调用、邮件/短信投递或真实业务写入。业务端重启复用同一临时SQLite库。
- 场景条目数量不等于JUnit用例数：一个测试方法可以包含多个参数值或恢复步骤。
- 当前状态：已核验。最终专项回归71项，失败/错误/跳过均为0；分类标签`business-scenarios & boundary`单独运行3项通过。
- `COMPLETED`是框架执行状态，`FAILED/UNKNOWN`是工具观察；`PREPARED/APPLIED/QUEUED/REJECTED`是业务回执，彼此不混用。QUEUED不表示已送达，REJECTED也不必导致Run失败。

测试类均在`src/test/java/org/streamagent/`。下表缩写：`S=ScenarioBusinessIntegrationTest`、`B=BusinessAdaptersIntegrationTest`、`C=ReferenceBusinessClientTest`、`T=ReferenceBusinessTransportTest`。下列“通过”表示本轮自动化和对应源码约束已核验，不延伸为真实业务或容量承诺。

## 正常流程与结果契约

| ID | 场景与预期 | 自动化入口 | 结果 |
|---|---|---|---|
| N01 | FAQ返回调用者租户的知识；工单查询走同一内核且保持会话隔离 | B#twoDifferentBusinessesRunThroughTheSameAuthenticatedSessionAndWorkerKernel | 通过 |
| N02 | 正常备注写入完成，重复客户端命令不重复写 | B#duplicateClientCommandDoesNotDuplicateTheExternalBusinessWrite | 通过 |
| N03 | 通知保存登记的收件对象和正文，只入队一次；结果QUEUED | S#notificationIsQueuedOnceWithThePreparedRecipientAndMessage | 通过 |
| N04 | Run完成不把PREPARED或明确拒绝解释为业务成功 | B#completedRunDoesNotTurnPreparedOrRejectedOperationIntoBusinessSuccess | 通过 |

## 权限与业务隔离

| ID | 场景与预期 | 自动化入口 | 结果 |
|---|---|---|---|
| A01 | Agent未允许工具、用户没有写权限时，不访问业务写入口 | B#agentPolicyAndCallerWritePermissionRejectBeforeAnyExternalWrite | 通过 |
| A02 | 工具scope有效仍不能访问其他租户/用户的工单 | B#upstreamChecksTenantAndUserAclEvenWhenFrameworkToolScopesAllowTheTool | 通过 |
| A03 | 其他主体不能查询或应用已登记操作；不存在的操作不能产生写入 | C#arbitraryOperationIdsCannotCreateWritesOrReadAnotherUsersReceipts | 通过 |
| A04 | 新场景校验租户、用户、Agent工具集合以及操作kind；资源工具不能应用通知操作 | S#tenantUserAgentAndOperationKindMustAllMatch | 通过 |
| A05 | 模型不能附带tenant、expected_kind或新载荷扩大权限/改变已登记意图 | S#modelCannotChangePayloadAndPreparationConflictsCannotRedefineIntent；B#rejectsModelSuppliedIdentityAndInvalidBusinessResult | 通过 |

## 并发、幂等与业务拒绝

| ID | 场景与预期 | 自动化入口 | 结果 |
|---|---|---|---|
| C01 | 两个用户竞争room-a的同一名额：一个APPLIED、一个REJECTED/resource_unavailable；重复提交保持原决定 | S#competingResourceReservationsProduceOneWinnerAndOneStableRejection | 通过 |
| C02 | 初始配额5，两笔各扣3：只成功一笔，余额2，不超扣；业务拒绝与Run完成可同时成立 | S#quotaCannotBecomeNegativeAndExactBalanceCanBeConsumedAfterRestart | 通过 |
| C03 | 8个不同工具调用并发提交同一业务操作，只产生一份效果与回执 | C#concurrentCallsCommitOnlyOneBusinessEffectAndReceipt | 通过 |
| C04 | 不同call_id/跨Run/业务服务重启后重提同一operation_id，回执不变、效果不重复 | C#businessOperationDeduplicatesAcrossDifferentToolCallsAndBackendRestarts | 通过 |
| C05 | 同一operation_id重新登记不同载荷返回409，不覆盖原意图 | S#modelCannotChangePayloadAndPreparationConflictsCannotRedefineIntent | 通过 |

## 异常与恢复

| ID | 场景与预期 | 自动化入口 | 结果 |
|---|---|---|---|
| R01 | 备注已写后断连或返回错误关联回执：原工具UNKNOWN；新Run/重启后核对APPLIED；不改写原观察，不再写一次 | B#uncertainWriteCanBeReconciledAcrossRunsAndBackendRestartWithoutRepeatingTheEffect | 通过 |
| R02 | 通知已入队后断连：重启后查到QUEUED，重提不重复入队 | S#notificationUncertaintyCanBeReconciledWithoutDuplicateEnqueueOrFalseDeliveryClaims | 通过 |
| R03 | 通知返回错误operation_id或谎称DELIVERED：不接受为可信成功，保持UNKNOWN，再查询真实QUEUED回执 | S#notificationUncertaintyCanBeReconciledWithoutDuplicateEnqueueOrFalseDeliveryClaims | 通过 |
| R04 | 配额服务重启不把余额重置到初始5，重提已决定操作不再次扣减 | S#quotaCannotBecomeNegativeAndExactBalanceCanBeConsumedAfterRestart | 通过 |

## 输入与数值边界

| ID | 场景与预期 | 自动化入口 | 结果 |
|---|---|---|---|
| B01 | units为0、负数、1001、布尔、浮点或字符串均拒绝400 | S#malformedPreparationAndPayloadLimitsAreRejectedBeforeEffects | 通过 |
| B02 | units=1000属于允许输入上限，登记成功；余额不足时是业务REJECTED而不是输入错误 | S#malformedPreparationAndPayloadLimitsAreRejectedBeforeEffects | 通过 |
| B03 | 剩余2可恰好扣完；余额0再扣1被拒绝，不出现负数 | S#quotaCannotBecomeNegativeAndExactBalanceCanBeConsumedAfterRestart | 通过 |
| B04 | operation_id长度64接受；空、65、路径样式ID拒绝；模型的65位ID被工具schema拒绝 | S#malformedPreparationAndPayloadLimitsAreRejectedBeforeEffects；S#modelCannotChangePayloadAndPreparationConflictsCannotRedefineIntent | 通过 |
| B05 | 通知正文1000字符接受，空/1001字符/超过HTTP请求体上限拒绝 | S#malformedPreparationAndPayloadLimitsAreRejectedBeforeEffects | 通过 |
| B06 | 非字符串kind、额外身份字段拒绝；模型不能覆盖业务正文 | S#malformedPreparationAndPayloadLimitsAreRejectedBeforeEffects；S#modelCannotChangePayloadAndPreparationConflictsCannotRedefineIntent | 通过 |
| B07 | 非loopback明文HTTP、带userinfo/query/fragment/path的业务地址，以及非法服务凭据拒绝 | C#rejectsUnsafeEndpointAndMalformedCredentials | 通过 |

## 传输与执行生命周期

| ID | 场景与预期 | 自动化入口 | 结果 |
|---|---|---|---|
| T01 | 先返回响应头但响应体不结束，仍受完整响应期限约束 | T#deadlineCoversResponseBodyNotJustHeaders | 通过 |
| T02 | 超过16KiB的响应在解析/模型上下文前拒绝 | T#oversizedResponseIsRejectedBeforeJsonEntersTheModel | 通过 |
| T03 | 2xx但非法JSON：读明确失败，写保持不确定 | T#malformedSuccessResponsePreservesWriteUncertainty | 通过 |
| T04 | 503/429区分读失败与写UNKNOWN；403为明确拒绝 | T#failureStatusDistinguishesDefiniteRefusalFromUncertainWrite | 通过 |
| T05 | 服务端重定向不被跟随，不向重定向目标转发服务凭据 | T#redirectIsNotFollowedWithServiceCredentials | 通过 |
| T06 | 已过期预算不发出任何HTTP请求 | T#expiredBudgetDoesNotSendAnyRequest | 通过 |
| L01 | 模型调用阶段取消/撤销会话，迟到工具计划不写业务 | B#cancelledAndRevokedRunsCannotInvokeALateBusinessWrite | 通过 |
| L02 | 预查询期间取消、撤销会话、收回工具权限或租约失效，后续写请求数为0 | BusinessWriteGuardTest#checksExecutionAndAuthorizationAgainAfterPreflight（4组） | 通过 |

## 观测、配置与兼容回归

| ID | 场景与预期 | 自动化入口 | 结果 |
|---|---|---|---|
| O01 | 故障模式请求历史保留最新256条，正常模式关闭诊断入口且不收集历史 | ReferenceBusinessDiagnosticsTest（2项） | 通过 |
| O02 | 示例默认关闭；Gateway/Runtime不装配业务客户端；启用但无身份认证时拒绝启动 | ExampleBusinessConfigurationTest（2项） | 通过 |
| G01 | 原工具执行、重试、UNKNOWN、参数与结果校验保持兼容 | ToolExecutionIntegrationTest、ToolValidationTest | 通过 |
| G02 | Agent配置、会话Agent选择和角色模型装配保持兼容 | AgentRuntimeConfigurationTest、AgentSessionTest、ModelRoleIsolationTest | 通过 |
| G03 | 原共享工具并发准入、许可回收和MCP接入保持兼容 | ToolConcurrencyTest、McpIntegrationTest | 通过 |
| G04 | 后端包/角色静态约束、Python语法、Agent JSON配置有效 | check-backend-packages.py及语法/JSON检查 | 通过 |

## 分类执行入口

已有参考业务测试使用`business-reference`标签，新增三场景使用`business-scenarios`标签；具体方法可同时属于authorization、boundary、concurrency、idempotency、normal、recovery、cancellation、contract、transport、observability、configuration等分类。分类重叠有意保留，不能把分类计数相加当成不同用例数。

仅跑新增三场景的边界测试：

```sh
JAVA_TOOL_OPTIONS=-Duser.timezone=UTC mvn -B -Dfrontend.skip=true \
  '-Dgroups=business-scenarios & boundary' test
```

跑全部参考业务分类测试：

```sh
JAVA_TOOL_OPTIONS=-Duser.timezone=UTC mvn -B -Dfrontend.skip=true \
  '-Dgroups=business-reference | business-scenarios' test
```

本轮完整专项命令：

```sh
JAVA_TOOL_OPTIONS=-Duser.timezone=UTC mvn -B -Dfrontend.skip=true \
  -Dtest=ScenarioBusinessIntegrationTest,ReferenceBusinessTransportTest,BusinessWriteGuardTest,ReferenceBusinessDiagnosticsTest,ReferenceBusinessClientTest,ExampleBusinessConfigurationTest,BusinessAdaptersIntegrationTest,ToolExecutionIntegrationTest,AgentRuntimeConfigurationTest,AgentSessionTest,ToolValidationTest,ModelRoleIsolationTest,ToolConcurrencyTest,McpIntegrationTest test
```

结果：14个测试类、71项用例通过，无失败、错误和跳过。后端包/角色检查136个生产Java源文件通过，示例Python语法与5份Agent JSON解析通过，git diff --check通过。MySQL参数化分支本轮未配置，只运行当前H2专项分支；无真实Provider、外部通知或业务压力。


## 尚未执行或未实现

| 范围 | 状态与限制 |
|---|---|
| 真实Provider工具规划、真实业务身份源及动态资源ACL联调 | 未执行；当前规划器与业务端均为fixture |
| 邮件/短信/第三方通知投递、送达回调及回调重复/乱序 | 未实现；本轮仅模拟SQLite通知入队，不承诺外部送达 |
| 库存释放/补货、会议日历/时区/周期预约、真实计费 | 未实现；room-a仅代表同一时段的一个名额，quota是整数单位 |
| 业务库提交中强杀/掉电、磁盘满、数据库损坏与恢复 | 未执行；正常重启复用原SQLite文件不替代崩溃与存储故障演练 |
| 多主机MySQL/Redis、重连风暴、长时间负载与10万在线下业务吞吐 | 未执行；本轮没有容量压力测试 |
| 人工审批、通用Run结果API、无会话业务提交与订阅 | 未实现；仍按框架演进文档分别验收 |
| 全仓库Maven verify与完整浏览器回归 | 本轮未执行；不以专项回归替代 |

框架层部署上限、缓存重新鉴权、严格JSON、迟到结果、模型预算及MCP/Sandbox出口的约束与新增验证统一记录于[框架执行约束](framework-execution-constraints.md)，属于后续加固，不覆盖或替代上面的71项历史验证。

业务Skill的目录过滤、权限快照、撤权、预算及角色隔离另见[Skill分类验证](skills.md#分类验证)，不把Skill指引当作权限或业务成功依据。
