# Agent 中台能力与当前边界

更新：2026-11-19。已部署源码基线为 `deployed-baseline-20261119`（`513825d`）。本地源码整理不代表再次部署；后续维护提交与此 tag 分开。

## 共享执行核心

所有业务通过已发布能力定义与现有 ApiTask/Run/attempt 持久账本执行。WorkItems 与工作流保留自己的输入、节点和交付投影，不另建执行器。ExecutionAdmissions 保存可信适配器身份；通用接收、领取和本地健康不再要求 PR 仓库存在。租户、应用、凭据、预算、队列、租约、epoch、取消和历史准入边界继续生效。

ApplicationScheduleJobs 提供部署方受控、类型化的作业登记。CapabilityScheduleJobs 使用原 Task/Run 执行与稳定 slot 幂等；已有 `reviews:` 别名仍走 PR 适配器。普通调用方不能通过脚本、类名或 URL 扩大登记权限。没有新增或启用第二项真实业务。

RecoveryDecisions 与 RunRecoveryDecisions 在领取、执行、租约恢复及结果收尾处记录有界错误类别、原始错误码、原因和恢复处置；取消、容量等待、瞬时故障、权限/输入错误与 UNKNOWN 外部副作用分别处理，不盲目自动重试外部写入。

ContextResourceUsage、ContextResourceReferences 与 ContextRetentionPolicies 管理通用所有权、引用和正文保留。清理通过可信业务 provider 取得证明，保留活跃、共享、缺失或未知引用及不可变回执。PR 关闭/合并证明属于 review provider，不属于通用领域。任务完成不自动等于 PR 关闭或所有依赖解除。

## 执行、观测与业务适配

原生模型循环与外部 ExecutionEngine 共同受 Java 控制面约束。当前 Runtime 使用 Pi ACP 常驻池，独立进程/session、逐 Run 通道与隔离工作目录；池槽单活，不能将容器常驻误解为所有任务共享同一会话。详见 [Pi执行](execution-engines-pi.md)。

固定 Pi 上报扩展通过现有 perRun 通道发送有界元数据，Java 负责鉴权、关联、存储与查询；上报失败不改变任务结果。模型连接、工具集合、配额、期限和容器边界由发布定义及 Java/容器治理控制。协议有字段不等于远端引擎被授权执行相应操作。

PR/Issue 审阅是已接入业务。当前已启用仓库为 apache/shenyu；aias00/stream-agent 审阅及相关调度已停用。保留既有发布门禁、同 SHA/action 幂等和 630/631/UNKNOWN 隔离；通用能力上线没有扩大发布权限。community MCP 不是当前 PR 链路必需依赖。

管理员与普通业务用户使用同一个个人登录体系；菜单和后端 API 同时校验角色，角色不替代租户、应用与仓库隔离。

## 验证与未宣称的能力

基线通过双角色完整源码编译、所有产物条目分类、类结构/指令比较、每角色511个独立核心用例以及隔离H2/MySQL/ACP/Node夹具。非调试类语义、资源和嵌套依赖分别核对；不宣称整个 JAR 字节完全相同。原广泛历史管理台测试的已知夹具/行为不匹配仍有记录，不宣称所有历史测试通过。

这些技术证据不等于未来业务验收或生产容量认证。真实新业务方向由用户后续确定。通用外部写入审批框架、任意插件动态授权、任意多Agent并行和新的生产业务均不在本次交付范围。ctask 是本机工程任务工具，不是产品的业务执行引擎。

参见 [重建基线](deployed-source-build.md)、[迁移与配置](schema-config-boundaries.md)、[前端与拓扑](frontend-deployment.md)。原11月4日说明保存在 `docs/archive/`，不能用其实现状态覆盖当前源码。
