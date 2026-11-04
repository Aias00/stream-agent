# Agent Autoloop 参考改造

参考 [agent-autoloop](https://github.com/KKKKhazix/agent-autoloop)，核对提交 `cecec75be3ca26e6ca1d6833b50152ee9450088d`。本轮采用回合后续办、结果回执修复和因果链控制的设计，落在现有 Java 中台。外部协议继续使用现有 API Key、业务作用域、Task/WorkItem JSON 与 SSE/WebSocket。

## 已实现

| 能力 | 实现位置 | 保证边界 |
|---|---|---|
| 结果回执修复 | `worker/execution/StructuredResultRepair`、`ResultRepairEquivalence` | 只处理最终候选，不重新进入 Agent/工具/检索/ASR/TTS 循环 |
| 修复审计 | V67 `agent_result_original / agent_result_repair` | 保留原始候选、epoch、尝试、模式、状态与固定错误码；原文不上传 Trace |
| 持久预约复查 | `domain/access/WorkWakeups`、`worker/execution/WorkWakeupMaintenance` | 到期事务中只创建一条输入；多个 Worker、响应丢失、替换和取消不会重复唤醒 |
| 有界因果链 | WorkInput 的 root、parent、depth | 自动唤醒和转交递增，人工回答继承；同一链最多 8 层 |
| 可观测与管理 | Task 修复摘要、WorkItem 预约列表、后台展示、指标及告警 | 能区分格式修复、业务完成、等待复查和续办受阻 |

相关能力没有把 GitHub、菜单、面试或 CLI 概念加入中台核心。应用后端仍负责决定何时执行、绑定何种能力，以及校验业务结果。

## 只修结果，不重做业务

默认关闭，通过 `AGENT_RESULT_REPAIR_CLIENTS` 明确允许应用，最多两次，默认一次。仅适用于已发布结构化任务的 Native runtime。其他应用与普通聊天不受影响。

1. 原候选先按冻结的结果 Schema 严格校验，合法时直接完成。
2. 非法时保存原文，先尝试规范单个 JSON 代码围栏、单引号、未引号字段名与尾逗号，再按 Schema 删除明确禁止的额外字段、为缺失必填字段补入显式发布的默认值。递归处理对象和数组，不做类型转换、不覆盖已有 null。结果必须通过原 Schema 和事实一致性检查；重复键和附加 JSON 值不被接受。简单 Schema 中缺失无默认值的必填事实直接标记 UNREPAIRABLE，不发起无效模型调用；组合 Schema 保守留给既有校验。
3. 必要时单独发起无工具模型调用，只提供 Schema 和原候选，不提供原业务会话、工具清单或工作区。执行器、工具和上下文贡献器不重跑；当前模型包装策略、模型准入、取消、期限和用量计量仍生效。
4. 模型结果不仅要符合 Schema，还要通过事实一致性检查：原有契约字段值、数组顺序和数量必须保留。只能移除 Schema 明确禁止的字段，或补入发布 Schema 已明确规定的默认值。缺失业务事实、无法可靠解析的候选、值被改写、超时或工具调用均不作为成功修复。
5. 修复结果继续经过现有结果验收处理器和最终事务校验。修复成功不等于业务批准；失败仍按原来的结果无效路径结束，原候选保留，不自动重跑业务。

原始候选和修复尝试受 Run 身份、epoch、租约和实时权限保护。开始记录先于模型调用；未知尝试不被自动重复。崩溃恢复继续遵守既有保守门禁，不宣称具备任意 token 或外部副作用续跑能力。额外调用沿用实际 usage 统计，observe-only 应用不因此恢复成本预算。

配置：

```properties
AGENT_RESULT_REPAIR_CLIENTS=repo-triage-development
AGENT_RESULT_REPAIR_MAX_ATTEMPTS=1
AGENT_RESULT_REPAIR_TIMEOUT_SECONDS=30
```

超时不延长原 Run/Task 的期限。Task GET 可选返回 `result_repair={attempts,mode,status,error_code?}`；未发生修复时不增加该字段。终态任务的未完成修复记录投影为 UNKNOWN，不能误认为还在执行。SSE 预览仍不是最终结构化结果，调用方以 result 接口的已校验数据为准。

## 预约复查与因果链

接口详见 [WorkItem 协议](work-items.md#持久预约复查)。调用方提交 key、到期时间、复查说明和本工作项的源输入。相同 key 的新预约替换旧预约，旧版本记录保留；接口命令继续校验 revision 和幂等键。

Worker 默认每秒扫描最多 32 条到期预约，数据库应用门禁与工作项锁保证单次生效。重启后扫描逾期记录，不要求进程一直占用执行槽。到期生成新的 PENDING 输入，继承因果根和父输入、增加深度；调用方下一次派发仍需用当前有效凭证核对能力、身份、配额与上下文资源。

停用应用或业务身份会推迟唤醒，保存固定原因并每 60 秒复查；超期、STOP、源输入退回/忽略/转交会取消相应预约。链深度或工作项尝试上限耗尽时受阻，不继续发输入。人工回答不清零因果深度，显式新的外部输入形成新的根。此机制不把持有业务凭证的后端视作不可信沙箱：后端仍可提交新的外部业务意图。

等待期间无模型调用。预约不携带执行授权、不克隆旧模型会话、不自动恢复已释放的上下文资源；后续任务所需的新鲜业务证据由调用方重新准备。

## 验证

- `StructuredResultRepairTest`：无需模型的格式规范与结构投影、模型无工具调用、原文保留、改写事实/缺失事实拒绝、取消、应用关闭、超时审计及内容进度 Trace 标记。
- `ResultRepairEquivalenceTest`：嵌套对象/数组、显式默认值、允许的未知字段保留、缺失事实与已有 null 不被改写。
- `ResultRepairHttpTest`：真实 HTTP/SSE fixture 返回多余字段，确定性修复后完成，业务请求一次、额外模型请求零次，usage 只统计真实调用；另一路类型错误仍走无工具模型修复，改写事实则保持失败。
- `WorkWakeupsTest`：两个 Worker 竞争、重建服务对象后的扫描、替换、取消、跨作用域、实时停用、过期、STOP、输入处置和人工回答谱系。
- `WorkItemsHttpTest`：真实 Worker、到期自动生成输入、等待阶段无额外模型调用、取消重放。
- `AutoloopMigrationTest`：V66 升级 V67 保留输入正文和原转交深度，不凭空生成任务或预约。
- 管理后台浏览器回归验证预约列表；Prometheus 规则覆盖后台唤醒失败，并保留对预期策略阻塞的区分。

统一事件源/规则路由、多通道通知、远程 CLI 执行器和全量事件溯源重构未包含在这次实现中；现有业务采集器、标准 Task 执行器和事务数据库继续承担各自职责。参考的确定性测试思路用于新增行为回归，没有用第三方单机基准替代本工程的分布式验证。

## 本机部署验证（2026-11-03）

已备份配置和停机后的数据库，升级 V67 并启动本机服务。结果修复仅对 `repo-triage-development` 开启；没有调整 Food、Interview 或模型路由。相关 80 项 Java 测试无失败，管理界面浏览器回归和前端构建通过。

真实服务的无模型探针验证：预约到期只追加一条输入，父输入关联和深度 1 正确，执行数为 0；取消命令重复提交返回相同回执，探针工作项最终 STOPPED。真实模型网络行为由 HTTP/SSE fixture 验证，没有为线上测试刻意制造模型错误。PR 采集调度已恢复，平台与 Collector 采集目标均为 UP，23 条告警规则已加载。

## 本地优先修复与超时定位

真实修复 Trace 已确认等待上限超时会取消模型订阅，但这不能单独证明上游服务故障。修复超时现在返回 `result_repair.error_code=RESULT_REPAIR_TIMEOUT`，工具调用或输出超限分别为 `RESULT_REPAIR_TOOLS_FORBIDDEN` / `RESULT_REPAIR_OUTPUT_LIMITED`；其他异常继续使用 RESULT_REPAIR_FAILED。原 Task 的最终错误仍可能为 RESULT_SCHEMA_INVALID，保留两层语义。

修复 Span 新增 `repair.content_chunks`、`repair.first_content_ms`（未收到为 -1）、`repair.content_received` 和失败时的 `repair.error_code`，不记录候选正文。这里只统计内容 chunk，不把心跳、工具 delta 或模型内部推理等同首个内容 token；没有内容也不能直接区分网络等待和模型推理。超时后仍取消上游订阅，不把不完整候选当最终结果，不延长原 Run 截止时间。

30 秒默认值、最大修复次数和应用白名单未调整；本次通过本地契约允许的结构修正减少额外模型调用，并为下一次真实模型修复提供诊断依据。历史修复记录不回填进度，不自动重跑。

已进一步确认历史 7 份候选的错误均包含字符串 maxLength。对于明确的字符串 minLength / maxLength 违约，保留原字段值与满足 Schema 无法同时实现，因此在模型调用前返回 `UNREPAIRABLE / RESULT_REPAIR_VALUE_CONSTRAINT`。不会通过截断、生成摘要或放宽已发布契约把失败变为成功；该分支只避免不可能成功的额外修复调用。字符串长度按 Unicode code point 而非 UTF-16 代码单元检查。
