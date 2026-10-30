# 业务 Skill：定义、授权过滤与执行约束

本功能把可版本化的业务指引作为Skill，在传给模型前按Agent、用户权限及依赖工具过滤。Skill不是可执行脚本，也不是工作流引擎，不授予工具、写入或业务资源权限。支持原有单文件 JSON catalog，以及包含 `manifest.json`、`SKILL.md` 和按需参考资料的[本地内容包](skill-packages.md)，默认关闭，Skill 本身无新增数据库迁移。以下示例保留单文件格式；两种格式沿用相同授权与执行约束。

## 配置与启用

示例见[`config/skills.example.json`](../config/skills.example.json)。在Worker/all角色设置：

```text
AGENT_SKILLS_CONFIG=/absolute/path/to/skills.json
AGENT_SKILLS_MAX_CHARACTERS=4000
AGENT_AUTH_ENABLED=true
```

目录在Worker启动时加载，变更文件需重启Worker。Compose/Kubernetes 模板已透传两个 Skill 环境变量，容器仍需显式只读挂载文件或整个内容包目录，模板不会自动挂载本机路径。Gateway/Runtime不读取目录；未配置路径时保持原行为，不要求匿名开发模式改为认证。显式配置目录但未开启认证、配置格式错误或文件不存在时拒绝启动。

定义示例：

```json
{
  "version": 1,
  "skills": [{
    "id": "ticket_followup",
    "revision": 1,
    "name": "Ticket follow-up",
    "instructions": "Use a prepared operation ID. Inspect the receipt; PREPARED is not success. Never invent success or repeat uncertain writes.",
    "enabled": true,
    "allowedAgents": ["ticket-business"],
    "requiredTools": ["example_ticket_operation_get", "example_ticket_add_note"],
    "requiredPermissions": ["tools:write"]
  }]
}
```

字段含义：

| 字段 | 约束与作用 |
|---|---|
| id / revision | ID以字母开头，只含字母/数字/下划线/连字符，不超过64字符，版本为正整数；审计及权限引用，不从用户提示词生成 |
| name / instructions | 名称最多100字符，指引正文最多4000字符，不放服务密钥或外部凭据 |
| enabled | false或未启用时不会装配 |
| allowedAgents | 必填、非空、最多64个明确Agent ID，不支持通配符 |
| requiredTools | 最多16个已授权可用工具；所有依赖均满足才暴露Skill |
| requiredPermissions | 最多32个额外权限，全部满足；只增加要求，不授予权限 |

当前不增加Agent后台的Skill编辑界面，也不改变Agent配置JSON格式。Skill与Agent的绑定由allowedAgents配置；权限通过现有JWT/组织角色/用户上限机制授予并取交集。

## 过滤发生在模型看到内容之前

上面的Skill需要同时满足：

1. 目录中该Skill已启用，当前会话绑定ticket-business。
2. 当前有效权限包含`skill:ticket_followup`及`tools:write`。
3. 部署工具已启用，并允许写操作及两个依赖工具。
4. Agent白名单、用户工具scope及资源权限要求使两个工具都出现在`ToolRegistry.snapshot(session)`中。

例如仅有Skill scope、却缺少`tool:example_ticket_add_note`，不会看到该Skill的ID、名称或正文；关闭部署写开关也会隐藏依赖写工具的Skill。缺少Skill权限不自动撤销原本独立授权的工具。

过滤后的指引在系统上下文中装配，并计入完整上下文预算。它不能覆盖框架白名单、预算、工具Schema、写入开关或业务ACL。模型即使生成未暴露的写工具调用，ToolEngine仍拒绝执行。

## 执行快照与撤权

Worker在打开执行预算作用域时，先固定Agent配置及原提交者权限上限，再选择Skill。一个Run的已选Skill列表固定，新授权不会在执行中途追加Skill；下一Run才重新选择。

新模型轮次、工具执行入口、公共外部请求出口及结果接受前，会复核已选Skill的权限和工具依赖。已选Skill失去授权或依赖工具不可用时，停止继续使用带有该Skill内容的上下文，而不是假装删除了模型已经接收的内容后继续执行。

这些检查不撤回已经发送到Provider的正文，不保证终止正在进行的任意同步Java代码，也不能回滚外部副作用。历史回答中已经包含的信息不会被自动擦除。运行作用域属于框架Worker执行线程，不提供任意异步线程间的自动透传。

## 数量、字符预算与审计

- 目录文件最多128KiB，最多32个Skill，JSON深度最多24；拒绝未知字段、重复ID、重复字段、引用格式错误及尾随JSON。
- 每个Run最多选8个Skill；指引连同名称、ID、版本和JSON包装整体计入`AGENT_SKILLS_MAX_CHARACTERS`，范围256–16000，默认4000。
- Skill预算和Agent/部署上下文预算独立检查，超限在Provider调用前拒绝，不静默截断指引或必需输入。
- 任务上下文provenance增加`skills`数组，仅含id、revision、sha256，不另存Skill原文；关闭时清理作用域，重复关闭不清除其他Run的作用域。

审计不替代运行所需的模型上下文：授权Skill正文会发送给所选Provider，仍需遵守业务的数据使用要求。

## 分类验证

新增测试统一使用`skill-policy`标签：

```sh
JAVA_TOOL_OPTIONS=-Duser.timezone=UTC mvn -B -Dfrontend.skip=true \
  -Dgroups=skill-policy test
```

| ID | 类别 | 测试入口 | 预期 | 结果 |
|---|---|---|---|---|
| S01 | 暴露前过滤 | WorkerSkillsTest#filtersUnauthorizedGuidanceBeforeExposure（5组） | 缺Skill scope、额外权限、依赖工具、Agent绑定或enabled时不暴露 | 通过 |
| S02 | 审计与隔离 | WorkerSkillsTest#exposesOnlyAuthorizedGuidanceAndHashesItsProvenance | 仅暴露授权内容、审计仅哈希、不接受其他会话作用域 | 通过 |
| S03 | 撤权 | WorkerSkillsTest#revocationStopsUseOfAlreadySelectedGuidance（2组） | 撤回Skill权限或工具依赖后停止使用 | 通过 |
| S04 | 快照 | WorkerSkillsTest#newGrantsCannotAddGuidanceMidRunAndRepeatedCloseCannotClearAnotherRun | 不因新授权扩权，不因重复close清掉新Run | 通过 |
| S05 | 字符预算 | WorkerSkillsTest#selectionBudgetIsEnforcedWithoutLeakingAScope | 超限不暴露、不留下作用域 | 通过 |
| S06 | 配置边界 | WorkerSkillsTest#rejectsMalformedCatalogsAtStartup（9组） | 非法版本、重复ID、未知字段、错误引用、超长正文/文件、尾随/重复字段拒绝 | 通过 |
| S07 | 数量上限 | WorkerSkillsTest#catalogAndPerRunSelectionCountsAreBounded（2组） | 33个目录项、9个已选项分别拒绝 | 通过 |
| S08 | 角色/兼容 | WorkerSkillsTest的认证与角色2项 | 默认关闭不影响匿名模式，Gateway/Runtime不加载Skill文件 | 通过 |
| S09 | 模型输入过滤 | SkillExposureIntegrationTest#onlyEligibleSkillsReachTheModelAndDoNotGrantAdditionalTools | 真实HTTP/WS/Worker链路中已授权内容进入确定性模型，其他内容不进入 | 通过 |
| S10 | 禁止权限扩大 | SkillExposureIntegrationTest#writeSkillCannotBypassAgentOrDeploymentWriteRestrictions | Skill不能暴露或执行被Agent/部署禁止的写工具 | 通过 |
| S11 | 完整上下文预算 | SkillExposureIntegrationTest#skillGuidanceCountsTowardContextBudgetAndFailureDoesNotLeakScope | 预算失败前无模型调用，后续Run不串用Skill | 通过 |
| S12 | 后续请求复核 | SkillExecutionGuardTest（2项） | 已选Skill撤权后不再请求模型或执行工具 | 通过 |

本轮不声称支持Skill热更新、后台Skill管理、脚本执行、模型主动选择/加载Skill、跨线程上下文传播或完整编排。真实Provider、生产目录联调、长期容量及任意插件隔离仍需分别验收。

首版结果：新增Skill专项28项通过；与原业务/框架约束综合回归141项通过，另有原上下文集成兼容2项通过，共143项相关测试无失败、错误和跳过。该次未运行全仓verify、真实Provider、MySQL参数化分支或容量压测，后端包/角色检查138个生产Java源文件通过。内容包增加后的最新回归见[验收记录](validation.md)。
