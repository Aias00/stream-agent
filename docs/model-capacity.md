# 模型路由共享容量

V55 为真实文本模型请求增加跨 Worker 的共享容量控制。它在应用、业务租户、用户及任务预算之外，再限制合计发往同一组上游的并发、每分钟请求数和 Token 预留量。增加 Worker 副本不会增加同一个 bucket 的额度。

默认关闭。启用不改变对外任务协议、发布版本或供应商凭证管理方式。ASR/TTS 不在本轮治理范围；fake 模型不占供应商额度。该功能不承诺供应商已经停止被本地取消的生成，也不能替代供应商侧配额或账单。

## 配置与路由归属

容量配置由部署方维护，管理接口仍只公开路由别名，不接收或返回供应商 URL、Key。bucket 是运营方指定的非敏感配额别名，不从 `provider` 标签、URL、Key 或模型名称自动推导。

默认聊天使用 `agent.models.capacity-bucket`。命名路由分别使用 `agent.models.routes.<route>.capacity-bucket`。两者默认都是 `default`：增加路由别名或模型绑定不会自动获得额外额度。共享同一供应商账户或上游分组额度的路由应指向同一 bucket；确有独立配额的账户可以显式拆分。凭据轮换时保持 bucket 不变。

```yaml
agent:
  models:
    capacity-bucket: default
    capacity:
      enabled: true
      max-call-seconds: 120
      expiry-grace-ms: 5000
      buckets:
        default:
          max-concurrent: 8
          requests-per-minute: 120
          tokens-per-minute: 200000
        independent:
          max-concurrent: 4
          requests-per-minute: 60
          tokens-per-minute: 100000
    routes:
      shared-route:
        enabled: true
        capacity-bucket: default
        # 端点、凭据、协议按部署方的私有模型路由配置声明。
      independent-route:
        enabled: true
        capacity-bucket: independent
```

该示例仅展示容量字段。Worker 仍须为每个启用的命名路由提供有效模型端点；Gateway 可以只声明路由别名和启停状态，无需持有供应商凭据。全部 Worker 必须使用一致的容量策略和路由归属。未配置 bucket 或非法引用会拒绝执行，不回退到其他凭证或额度池。

| 环境变量 | 默认值 | 范围与含义 |
|---|---:|---|
| `AGENT_MODELS_CAPACITY_ENABLED` | false | 启用真实文本生成的共享容量控制 |
| `AGENT_MODELS_CAPACITY_BUCKET` | default | 默认文本路由使用的 bucket |
| `AGENT_MODELS_CAPACITY_MAX_CALL_SECONDS` | 120 | 单次模型请求最长时间，1–3600 秒；任务和生成预算仍取较小期限 |
| `AGENT_MODELS_CAPACITY_EXPIRY_GRACE_MS` | 5000 | 许可期限后的崩溃回收余量，1000–60000 毫秒 |
| `AGENT_MODELS_CAPACITY_DEFAULT_MAX_CONCURRENT` | 32 | default bucket 并发上限，1–1024 |
| `AGENT_MODELS_CAPACITY_DEFAULT_REQUESTS_PER_MINUTE` | 0 | default bucket 每分钟请求数，0 表示不限制，最大 1000000000 |
| `AGENT_MODELS_CAPACITY_DEFAULT_TOKENS_PER_MINUTE` | 0 | default bucket 每分钟 Token 预留量，0 表示不限制，最大 1000000000000 |

其他 bucket 使用 Spring 配置 `agent.models.capacity.buckets.<bucket>`，字段与 default 相同。最多 32 个 bucket；名称匹配 `[a-z0-9_-]{1,64}`。未指定的 bucket 限制为并发 32、RPM/TPM 0。非默认配置同样须通过启动校验，不因总开关关闭而忽略非法字段。

根 Compose、分布式 Compose 和 Kubernetes ConfigMap 均已透传上述 7 个变量，模板保持默认关闭；两份 `.env.example` 提供相同配置。只修改环境变量不会覆盖已经持久化的策略，启停或调额须按下文维护步骤执行。

## 准入与失败语义

每次真实文本模型请求按执行选择的 route 确定 bucket。普通聊天、应用能力及多轮模型调用均应经过同一预算与容量入口；启用治理时，没有匹配预算上下文的真实 chat 请求会拒绝，防止绕过许可直接调用上游。模型绑定保留选择后的 route 与 bucket，调用方不能在任务参数中修改它们。

准入依赖持久数据库，跨 Worker 串行检查和预留。请求必须同时满足并发、RPM、TPM 及原有任务和租户预算，提交成功后才能发起模型 HTTP 请求。数据库不可用时拒绝派发，不降级为进程内限流。

RPM 和 TPM 使用数据库时间的 UTC 固定分钟窗口。RPM 对每次获准发起的模型请求计数；TPM 预留输入估算加本次输出上限，不依据最后返回的实际用量退款。请求失败或提前取消也不退还已经提交的分钟预留，避免重试绕过限制；实际供应商用量仍由原用量记录独立统计。没有发起上游调用的拒绝，不应被描述为已消耗供应商账单。

固定窗口不是任意连续 60 秒的滑动窗口：在分钟边界前后，短时间内可能使用两个窗口的额度。长请求占用的并发许可跨分钟保留，其 Token 预留记在获准发起的分钟中。该预留是保守的应用侧控制，不保证与供应商内部 Tokenizer 或供应商 TPM 算法相同。

满额仍以 `model_capacity_exceeded` 拒绝本次模型准入，但 V60 允许尚未产生执行效果的任务持久等待。并发不足时最早 1 秒后重试；RPM 或 TPM 当前窗口不足时等待下一个数据库分钟窗口，实际领取仍至少间隔 1 秒。单次 Token 预留本身超过整个 bucket 的 TPM 上限属于无法通过等待解决的请求，直接失败。拒绝事务回滚本次模型和租户 Token 预留，等待本身不产生供应商请求。

等待复用原 Run、task ID、幂等键和 workflow 子任务关系，状态从 RUNNING 回到内部 `CREATED` / 应用 `QUEUED`，发布 `run.requeued` / `task.queued`。原执行 epoch 失效，关闭本次 attempt 和正在运行的 stage，释放 Worker 和租户执行名额；任务继续占用原应用、租户的 pending 配额。浏览器只更新状态，业务端继续读取原任务和事件，不应重新提交。

首次等待持久化绝对期限：取“当前数据库时间加 60 秒、执行配置的原生成剩余期限、API 原 task deadline”的最早值；普通会话没有 API deadline 时取前两者。后续领取与等待只允许缩短期限，不重新获得完整生成预算。超时维护独立于本机模型策略检查执行：仍在队列中，或再次准入拒绝后确认期限耗尽时，原 API deadline 到期优先产生 `EXPIRED / TASK_DEADLINE_EXCEEDED`，否则产生 `FAILED / MODEL_CAPACITY_WAIT_EXPIRED`。已经获准并运行中的模型仍受冻结后的剩余生成预算限制，耗尽时沿用原执行失败与超时语义。取消、撤权、重启仍走现有持久状态和 fencing。

自动等待必须同时满足：原输入为纯文本；整个 Run 没有任何模型用量预留记录、工具调用记录或已提交输出；运行时与上下文贡献实现明确支持重新准备。即使模型已获准但尚未订阅上游，也保守视为已有模型记录。带原始音频、已执行摘要模型、先前模型轮次或工具的任务不自动重排；自定义生命周期处理器不自动等待，可替换的上下文实现默认也不声明可重放。容量等待与崩溃恢复分别检查，均不承诺所有执行路径的 exactly-once。

V61 进一步把相同安全边界持久用于租约恢复：执行准备前写 PREPARING，已验证的纯文本内置链才能写 REPLAYABLE；崩溃后只有 UNSTARTED / REPLAYABLE 且全 Run 没有模型、工具或输出记录的任务可有界重排。已有模型准入的任务转 RECOVERY_REQUIRED，对外应用仍为 FAILED，不能因为容量许可已经释放或过期就重新请求模型。等待被重新领取后也先重建准备门禁，原持久截止时间继续生效。升级和历史 UNKNOWN 处理见[任务恢复](task-recovery.md)。

扩展开发者可在 `Models`、`Retriever`、`Skills`、`ConversationHistory` 上看到 `replaySafeBeforeModelAdmission()`，默认返回 `false`。声明 `true` 意味着模型准入前的准备、读取、校验及清理均可重复，不会产生外部副作用，而且每次模型请求必须先留下当前 Run 的持久用量预留。内置滚动摘要遵守此约束：摘要已经获准时，用量记录会阻止整个 Run 重排。原生运行时还检查实际的工具及模型调用链，自定义 runtime 不能仅靠声明同一个 descriptor 获得重排资格；清理资源时出现异常也禁止重排。

不满足安全条件的容量拒绝继续明确失败；许可的本次调用期限已过使用 `model_capacity_call_expired`，策略漂移使用 `model_capacity_policy_mismatch`，二者均不进入容量等待。应用任务查询及持久 `task.failed` 事件的 `error` 对应为 `MODEL_CAPACITY_EXCEEDED`、`MODEL_CAPACITY_WAIT_EXPIRED`、`MODEL_CAPACITY_CALL_EXPIRED` 或 `MODEL_CAPACITY_POLICY_MISMATCH`；无结果的 `/result` 继续遵循原有 `409 TASK_HAS_NO_RESULT` 协议。终态后另行生成仍须遵守业务幂等与剩余预算。

模型流完成、失败或取消时释放匹配许可；旧执行者的释放不能删除新许可。Worker 崩溃后，由请求期限加余量保留名额，到期后允许回收。取消本地 HTTP 连接不能证明供应商已经停止生成，因此许可是有期限的应用侧准入保护，不是对上游物理执行数的严格证明。

许可释放提交后发送合并的 Worker 唤醒提示；提示不覆盖数据库 `model_not_before`。候选分页、同租户选择和锁内领取都过滤尚未到时的任务，避免忙循环和队头阻塞。进程重启、通知丢失和许可到期由周期扫描兜底，跨实例仍竞争同一数据库准入。

## 多副本一致性与变更

启用时，共享策略包含 enabled、全部 bucket 限制、单次调用时间和回收余量，以及启用的真实 route → bucket 映射。兼容模式的默认路由参与映射，fake 默认路由不参与。关闭时策略只保存 `enabled=false` 与格式版本，关闭期间不要求所有 Worker 的未启用额度配置一致。策略按稳定顺序比较，不受配置文件声明顺序影响；密钥、URL、provider 观测标签不进入策略正文。

持久表包括 `agent_model_capacity_lock` 的单行容量锁、`agent_model_capacity_policy` 的 revision 与规范化 `policy_json`、`agent_model_capacity_window` 的各 bucket 当前分钟计数，以及 `agent_model_permit` 的请求许可、Run/epoch、随机 token 和到期时间。具有真实路由的 Worker 会在检查时初始化不存在的策略，即使本机开关为 false；只有 fake 且无启用命名路由的 Worker 不初始化策略。

V60 在 `agent_run` 增加 `model_not_before`、`model_wait_deadline`、`model_wait_attempts` 与领取、到期索引，保留原状态机；历史行三个字段均为 0。等待不新增开关，不修改 V55 容量策略正文。升级前暂停领取并排空旧 Worker，再执行 V60 并统一升级；旧 Worker 不识别延后时间，不能与新等待任务混用。

策略不一致的 Worker 以 `model_capacity_policy_mismatch` 拒绝准入，readiness 的 `modelCapacity` 为 DOWN。每次准入仍校验策略，不能仅依赖负载均衡是否读取 readiness。已经存在启用策略时，将某个 Worker 的本地开关改成 false 也必须检查持久策略并拒绝漂移，不能由此绕过限制。改变 route 的 bucket 同样属于策略变更，不能让新旧副本分别使用两个池来扩大同一上游额度。

Worker 在每次候选任务领取前额外检查共享模型策略，不缓存成功结果。策略不匹配或检查失败时暂停新领取，任务保留原状态和 epoch，可由健康副本领取；失败检查至少间隔 1 秒，后续周期扫描或唤醒会重试。恢复后继续处理原排队任务，不需要重新提交。暂停领取不停止已执行任务的续租、协调、容量等待超时和清理；已执行任务后续的模型调用仍须通过实际准入，不能保证中途变更策略后原调用一定成功。该检查与容量不足等待分开处理，不替代排空和统一升级要求。

领取暂停和恢复分别记录 `agent_operations_total{operation="worker.admission",outcome="model_policy_unavailable"}` / `model_policy_recovered`，仅在状态变化时计数；观测失败不改变领取资格。检查日志只记录异常类型，不返回策略内容或数据库异常详情。

当前不提供管理页面在线编辑，也不支持不同容量策略混合运行时的无损滚动变更。修改限制、路由映射或启停时，应执行以下步骤：

1. 停止接受新模型任务，并排空全部 Worker 的活动模型调用；保留未完成任务和事件数据。
2. 核对共享许可、正在执行的 Run 及供应商侧情况，确认可以更新策略。不要通过直接删除许可行来制造空闲名额。
3. 在受控数据库维护事务内执行 `SELECT lock_id FROM agent_model_capacity_lock WHERE lock_id=1 FOR UPDATE`，核对许可已排空，以原 revision 为条件更新 `agent_model_capacity_policy` 的完整规范化 `policy_json`、`updated_at` 并递增 revision；确认恰好更新一行。JSON 必须与目标配置的稳定排序序列化一致；不能只修改某一台机器的环境变量，也不能清空分钟计数来提前恢复当分钟额度。
4. 统一更新全部 Worker 的容量配置和路由归属，重启后确认 `modelCapacity` readiness 恢复，再恢复接单。配置错误应修正配置或按相同步骤回滚策略，不能删除持久策略绕过检查。

首次引入 V55 时先应用数据库迁移并统一升级 Worker，再在上述维护窗口启用容量控制。旧版本 Worker 不理解新许可，不能与启用治理的新 Worker 混用并声称额度已经全局生效。Gateway/Runtime 不执行模型调用，不初始化 Worker 容量策略。

readiness 只公开固定故障原因，不返回供应商端点、凭据或原始数据库异常。`agent_operations_total` 的 `operation=agent.model.admission` 使用固定 outcome：`accepted`、`concurrency_limited`、`rpm_limited`、`tpm_limited`、`policy_mismatch`；`operation=agent.model.release` 使用 `released`、`absent`、`error`。`accepted` 在准入事务提交后计数；`absent` 表示旧 token 对应许可已经不存在，不等同于释放失败。指标不携带 bucket、模型名、任务/租户标识或供应商秘密；逐实例事件计数的速率可求和。应用侧模型调用数、活动 Run 数、连接数和供应商结算用量是不同口径，运维时分别判断。

## 验证边界

`agent_models_permits` 是数据库共享快照中的当前有效许可数，不带租户或路由标签；同一数据库的多个实例应取最大值，不应求和。快照采集时间由 `agent_tasks_aggregate_timestamp` 表示，旧快照缺少模型许可字段时显示 0，等待新版 Worker 下一次采集后更新。

配置回归覆盖默认值、Spring 真实绑定、非法参数、bucket 数量和命名限制、模型绑定后的 route/bucket 保留，以及 Gateway 无凭据场景。health 回归确认有 Worker 时始终委派策略检查，失败内容只返回固定原因。

共享数据库与模型 HTTP fixture 已覆盖多 Worker 实例和独立 Session 的同桶准入、多路由汇总、不同桶隔离、固定分钟窗口、TPM 预留、配置和开关漂移、取消及许可到期、旧 token 释放，以及拒绝后上游请求数保持为零。新增 44 项回归通过，后端全量执行与修复补跑后最终为 1555 通过、40 跳过，见[验证记录](validation.md#2026-10-28-v55-模型路由共享容量代码回归)。数据库用例本轮执行 H2，未配置 MySQL 测试环境，不能代替 MySQL 验收。上述功能回归不等同于目标吞吐压测，也不宣称已部署或已启用。
