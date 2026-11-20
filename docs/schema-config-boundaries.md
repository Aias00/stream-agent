# Schema 与配置边界

更新：2026-11-19。当前实际数据库 V126；`deployed-baseline-20261119` 的迁移源与安装历史 V102–V126 校验一致。不得为整理代码改历史 checksum、执行 Flyway repair、开启 out_of_order 或重放任务。网关和Runtime当前均显式关闭启动自动迁移，由部署owner在原安全空闲步骤独立迁移；这不是所有环境的默认配置。

| 版本 | 源文件 |
|---|---|
| V102 | `V102__engine_container_ownership.sql` |
| V103 | `V103__engine_create_fence.sql` |
| V104 | `V104__local_capability_gap_resolution.sql` |
| V105 | `V105__local_review_business.sql` |
| V106 | `V106__local_review_evidence_followups.sql` |
| V107 | `V107__local_review_lifecycle_recovery.sql` |
| V108 | `V108__local_review_history_settlement.sql` |
| V109 | `V109__local_review_admission.sql` |
| V110 | `V110__local_review_history_nodes.sql` |
| V111 | `V111__local_review_retention.sql` |
| V112 | `V112__local_review_problem_outbox.sql` |
| V113 | `V113__local_review_history_workflow.sql` |
| V114 | `V114__local_review_replacement.sql` |
| V115 | `V115__pi_observation_snapshots.sql` |
| V116 | `V116__pi_resident_pool.sql` |
| V117 | `V117__unified_browser_authority.sql` |
| V118 | `V118__review_preparation_failures.sql` |
| V119 | `V119__schedule_configuration.sql` |
| V120 | `V120__schedule_configuration_retirement.sql` |
| V121 | `V121__alert_archive.sql` |
| V122 | `V122__business_execution_admission.sql` |
| V123 | `V123__review_execution_admission.sql` |
| V124 | `V124__typed_schedule_dispatch.sql` |
| V125 | `V125__run_recovery_decisions.sql` |
| V126 | `V126__context_reference_owners.sql` |

V122增加通用Run准入身份，V123只回填既有PR身份；V124增加类型化调度/稳定slot和同Task/Run关联，保留旧别名；V125记录恢复处置；V126记录引用/正文退役证明。这些表不是新的业务执行队列。

## 配置来源与作用

`src/main/resources/application.properties` 是项目默认值与环境占位符，不是线上完整配置快照。`@Value`、配置类及只读部署外部配置也参与生效。实际角色命令行/环境和挂载配置在外部私有证据中核对；不要将真实配置或凭据复制进Git。

| 配置域 | 责任和限制 |
|---|---|
| deployment.role / HTTP / RPC | 区分gateway与runtime-worker的装配、端口和网络；角色不是用户权限 |
| API与个人登录 | 凭据、会话、浏览器安全来源、租户及应用授权；管理员角色不等于任意repo授权 |
| published capability / engine / model | 冻结能力定义、引擎和模型绑定、工具范围；注册不等于调用授权 |
| worker / lease / deadline / capacity | 并发、fencing、取消、容量等待；不能清零attempt或未知副作用 |
| Pi / pool / proxy / reporting | 容器所有权、单活session、通道、元数据；不能靠提示词替代强制边界 |
| schedule / recovery | 受控作业类型、稳定slot和恢复规则；不手工回放UNKNOWN |
| context / retention | 按provider证明退役临时正文，保留身份、结果、审计及活跃/未知引用 |
| review / publication | PR适配器自己的仓库/consumer/发布门禁；非中台全局准入条件 |

新增通用登记和保留策略默认不向真实新业务开放。具体开关名及默认值以本基线配置类为准；本次文档和重构不修改任何有效配置或schema。
