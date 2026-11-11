# 工具、MCP 与 Sandbox 执行

## 受控执行链路

工具默认关闭。设置 AGENT_TOOLS_ENABLED=true 且会话有可用工具时，Worker 在 RAG / Memory 上下文之后，将工具目录附在同一条流式 Chat Completions 请求中，使用 tool_choice=auto。无需工具时直接转发文字增量，只调用一次模型；需要工具时按 index 累积 delta.tool_calls，完整结束并校验后执行工具，将 assistant.tool_calls 与 role=tool / tool_call_id 结果回填，再发起下一轮流式请求。

仅开启实时时钟可设置 `AGENT_TOOLS_ENABLED=true` 和 `AGENT_TOOLS_ALLOWED=clock_now`。时钟返回同一次数据库取时的 `epoch_ms`、`utc_time`、`server_time` 和 `server_timezone`，供模型直接引用带时区的时间。

模型预算预留、数据库写入与工具调用仍在协作式 Worker 线程执行，避免 Reactor 取消中断 JDBC，也不丢失当前用户权限和 Agent 配置作用域。普通聊天一次模型请求；一次工具调用后直接回答通常两次。默认最多 3 轮带工具目录的模型请求、8 个工具调用、20 秒工具预算；上下文、工具和全部流式续轮共用原 90 秒 generation 预算。文字长度、音频片段序号和播放时间跨续轮累计，ASR 仍有单独上限。

工具决策等待和工具调用共用 `AGENT_TOOLS_BUDGET_MS` 的剩余时间，没有额外的固定 10 秒规划上限。较慢的兼容模型可将本地总预算调至 `60000` 毫秒；超时或用户打断仍会取消上游请求。无需工具时直接输出回答，不增加规划请求。

兼容供应商必须支持 `/chat/completions` 的 stream=true、delta.tool_calls、tools、tool_choice、parallel_tool_calls，以及 assistant/tool 消息。普通文字接口兼容不代表工具也兼容。已经开始输出文字的直接回答不受工具决策等待超时截断，仍受模型流空闲超时和 generation 总时限保护。工具调用只在完整响应结束后交给执行器；截断流、异常 finish_reason、无效索引、重复 ID 或超长参数会在执行前失败。

当前按 Chat Completions 函数契约实现，尚未增加 Responses 工具适配器；部分新 OpenAI 模型要求 Responses API，不能宣称支持所有模型。流式工具协议通过 HTTP fixture 校验，并在本地当前兼容接口实测：不调用工具的短回答只产生一次模型请求，clock_now 查询后回答产生两次模型请求。其他供应商的兼容性仍需单独验证。

## 权限和参数校验

工具实际权限由服务器配置决定，模型输出不能注册新工具、修改允许列表或授权副作用。默认允许的只读内置工具为 clock_now、math_calculate、knowledge_search、memory_search。memory_put 还需要同时列入 AGENT_TOOLS_ALLOWED 并设置 AGENT_TOOLS_ALLOW_WRITES=true；Sandbox 同样需要显式启用及允许。

- 每个工具都有 JSON Schema，服务端独立校验对象、必需字段、额外字段、类型、长度与范围，不依赖供应商 strict 模式保证。
- 参数 UTF-8 最多 16 KiB，拒绝重复 JSON key，最大嵌套 24 层。Schema 最多 32K 字符，只支持本地定义，拒绝 $ref / $dynamicRef / $recursiveRef 及未知远程方言，不能借 schema 自动抓取外部 URL。
- 正则使用 RE2/J 线性匹配，部分回溯 / lookaround 语法不支持，会拒绝相应 schema。
- 发送给模型的活动工具最多 16 个，整个目录有大小预算。每个结果默认最多 8000 字符，工具对话 JSON 默认最多 24000 字符；超过上限明确失败，不无限增长上下文。
- 对话预算在加入工具使用系统提示、assistant 工具调用和 tool 结果后校验完整消息 JSON；输入恰好达到上限可通过，超限在下一次模型请求及预留之前拒绝，不截断用户原文。ASR 和各轮流式输出的 Reactor 请求可由协作信号取消；同步 MCP / Sandbox 调用仍受各自超时和执行 fence 约束。
- 数学计算器只解析十进制 + - * / 与括号，有深度、运算数和精度限制；不使用 eval、反射或宿主 shell。
- 知识 / 记忆工具从当前 Run 的 Session 获取作用域，模型参数中不能覆盖 session_id。知识检索还合并该租户对当前用户 / Agent 授权的共享库，登记会话依赖以执行后续撤权；见[共享知识](shared-knowledge.md)。Memory 写入另受当前 Run 的事务 fencing 保护。

提示词明确把工具结果、RAG 引用和 Memory 当作不可信数据。提示层防护无法保证消除 prompt injection，真正的执行权限来自这些服务端限制。没有注册任意 HTTP、文件系统或宿主命令工具。

## 跨 Worker 并发准入

所有经 `ToolEngine` 执行的内置工具、MCP 调用和 Sandbox 调用，均需先获得 MySQL / H2 中的共享许可。限制相互取交集，不随 Worker 副本数增加：

| 环境变量 | 默认值 | 用途 |
|---|---:|---|
| `AGENT_TOOLS_CONCURRENCY_MAX_CONCURRENT` | 32 | 整个部署全部工具的许可总量，1–1024 |
| `AGENT_TOOLS_CONCURRENCY_MAX_TENANT_CONCURRENT` | 4 | 每租户全部工具的许可总量，1–1024 |
| `AGENT_TOOLS_CONCURRENCY_MAX_TOOL_CONCURRENT` | 8 | 每个已注册工具名跨租户的许可总量，1–1024 |
| `AGENT_TOOLS_CONCURRENCY_EXPIRY_GRACE_MS` | 5000 | 工具总预算截止后的崩溃回收余量，1000–30000ms |

V18 添加容量锁与许可表。准入事务按“容量锁 → Session”锁定，校验当前 Run / epoch 与 STARTED 台账归属，使用数据库时间清理过期许可并检查三个上限；提交后才执行工具，不持有事务等待外部 I/O。释放也先取得同一容量锁，避免过期清理、扫描与删除形成 InnoDB 间隙锁死锁。已有外层数据库事务时拒绝准入，避免调用方将外部 I/O 纳入长事务。租户来自 Session，模型参数不能指定；租户及工具键以 SHA-256 保存，保持大小写区分。匿名部署的会话共享空租户额度。

满额返回 `tool_capacity_exceeded`，不建立无界等待队列。只读调用可按既有预算、退避与重试次数重试；每次尝试单独申请，退避期间释放许可。写调用不自动重试，未调用时被容量拒绝记为 FAILED、`outcome_uncertain=false`、attempts=0。同一 Run 内再次请求相同写参数仍复用原台账结果；新 Run 不继承此去重。数据库准入失败时拒绝执行，不降级为进程内限流。

数据库等待也消耗工具预算；获得许可后再次检查有效执行者、权限、截止时间与线程中断，再记录尝试并调用。许可在 invoker 返回后的 finally 中申请释放，使用随机 permit token 防止旧执行者删除替代许可。只有释放事务提交成功才标记本地许可关闭；失败后同一许可可再次 close，串行化并发 close，并以原 token 安全重试。数据库持续不可用且调用方无法重试时，仍由许可到期回收兜底。任务取消或 Run 租约失效不会提前清空仍可能在运行的许可。普通工具在 Worker 崩溃后保留许可至原预算截止加回收余量，下一次准入回收；Sandbox 若清理未确认则继续保留并计数，详见下文持久执行记录。

这些是应用侧有期限的准入许可，不能保证失联后远端操作已经停止。MCP 使用有界 HTTP；超时或线程中断会取消本地交换，但远端写仍可能继续。自定义 invoker 必须遵守 `deadlineNanos` / `remainingMs()`，禁止返回后继续后台执行；需要远端严格并发或副作用隔离时，还需服务方限流、幂等键 / fencing 与核对。未遵守期限的工具或长时间进程暂停可能超过许可期限；不能将它描述为外部服务的严格互斥锁。

工具准入与释放的观测均为尽力记录：指标异常不会丢失已提交许可的返回值，不会替换容量拒绝 / 策略漂移错误，也不会遮蔽数据库释放失败。释放事务失败时保留原异常和同 token 重试能力，成功后不因指标失败重新释放。

V48 增加 `agent_tool_capacity_policy`。第一个启用工具的 Worker 在容量锁内初始化集群的 global / tenant / tool / sandbox 上限及过期余量；后续 Worker 必须与该持久策略一致，配置漂移返回 `tool_capacity_policy_mismatch`，`toolCapacity` readiness 为 DOWN，不会用本机配置覆盖集群策略。纯模型 Worker 不初始化该策略。`AGENT_SANDBOX_MAX_CONCURRENT` 现在同时约束集群沙箱许可总量，原进程内上限仍额外生效；未知清理也计入所有对应额度。

改变限制应停止新的工具任务、排空调用并核对未清理沙箱，在同一容量锁事务中更新持久策略、递增 revision，再统一更新 Worker 配置后恢复接单，操作步骤见[分布式部署](distributed-deployment.md#共享工具额度变更)。降额不会强制中断既有调用。当前无管理页面动态配置或按工具名自定义额度，亦不保证各租户严格公平排队。MCP 启动时的目录发现及规划模型请求不属于工具执行许可。

全局容量行会串行化短小的准入和释放事务，实际吞吐受数据库延迟与锁竞争影响，需在目标工具负载下压测；万连接空闲测试不能替代此项。

配置类已补显式构造绑定，`OperationalSettingsBindingTest` 校验非默认工具总量 / 租户 / 工具名上限和过期余量不会被无参构造忽略，非法覆盖值会阻止启动。部署配置与手工构造设置的测试需分别核验，不能仅依据默认值回归判断覆盖值已生效。

许可释放另记录 `agent_operations_total{operation="agent.tool.release",outcome="released|absent|cleanup_pending|error"}`：released 为事务提交且删除匹配 token 的行，absent 为事务成功但原 token 已不存在（例如许可过期后被替代），error 为释放事务异常；同一许可成功 close 后重复 close 不重复计数。外层事务内 close 的调用约束错误不计作数据库释放故障。AgentToolPermitReleaseFailures 按 job / instance 的 error 五分钟速率连续两分钟大于零告警；正常 absent 不触发。指标不含 tenant / tool / call 标识。数据库持续不可用时仍依赖修复或租约到期后的清理，不因指标存在而宣称名额已归还。

Prometheus `agent_tools_permits` 使用数据库时间统计未过期许可，并计入尚未确认清理的过期沙箱许可，默认随持久指标每 5 秒刷新；同一数据库的副本取 max，不能相加。`agent_operations_total` 的 operation=`agent.tool.admission`、outcome=`accepted / global_limited / tenant_limited / tool_limited / sandbox_limited / duplicate_limited / policy_mismatch` 为逐实例事件计数，可对速率求和。许可可能覆盖取消后未返回的调用，数值不是供应商确认的运行数；时间新鲜度由 `agent_tasks_aggregate_timestamp` 判断。无 tenant / tool / run 高基数标签。

## 持久台账与失败语义

V5 的 agent_tool_call 在外部操作之前写 STARTED，保存 Run / Session / epoch、ordinal、provider_call_id、工具名、schema / 参数哈希、状态和有界结果，不保存原始参数 / Python 源码。只允许当前有效执行者提交结果。

| 状态 | 语义 |
|---|---|
| STARTED | 已持久记录，调用尚未确认结束 |
| COMPLETED | 当前执行者确认调用成功；可能是复用的既有写结果 |
| FAILED | 验证 / 允许列表 / 已知执行失败；不等同于外部事务回滚 |
| UNKNOWN | 副作用结果不确定，或任务取消 / 租约失效时仍在调用 |

同一 Run / ordinal 重复调度复用已提交结果。写工具还按标准化参数哈希去重（对象字段顺序和 1 / 1.0 等价），重复的已完成写返回原结果并标记 deduplicated_write；前一相同写处于 STARTED / UNKNOWN 时停止，不自动再调用。该保护只在同一个 Run 内成立。

外部写超时、结果不确定或写操作完成后结果无法确认时，停止工具循环并让任务失败，提示先检查工具历史。任务取消、Worker 强杀、epoch 丢失均把在途条目标记 UNKNOWN；不会提交旧执行者结果。显式 run.retry 是新 Run，可能重复此前外部副作用，必须先人工核对 / 调用服务方幂等能力，不能把它当作跨服务 exactly-once。

读取 `GET /api/sessions/{id}/runs/{run_id}/tools`，需要原 Session 凭证。返回台账、哈希、状态和结果；不能跨 Session 读取。结果可能包含业务数据，当前随任务审计持久保留，尚未自动归档 / 清理；数据库容量及数据保留策略需部署方管理。

工具进度 tool.started / tool.reused / tool.completed / tool.failed / tool.unknown 进入可靠 Session 日志，不带原始参数或完整工具结果，断线后按 server_seq 补发。取消和租约恢复产生任务终态，最终工具状态以台账为准。进度进入业务 Outbox，不把大正文塞入 Kafka。

## MCP Streamable HTTP

通过 AGENT_MCP_CONFIG 指定运维配置文件，参考 [config/mcp.example.json](../config/mcp.example.json)。文件由管理员控制，不能是模型输入。

根 Compose、分布式 Compose 与 Kubernetes ConfigMap 已转发工具开关、允许列表、调用 / 轮数 / 时间 / 结果 / 上下文预算、重试和共享并发参数。`AGENT_MCP_CONFIG` 只指定容器内路径；使用 MCP 时还须将配置文件以只读方式挂载到 Worker，并单独注入 `token_env` 指定的密钥。模板不会把宿主路径或凭据文件自动挂入容器，亦未启用 Sandbox broker。

```json
{
  "servers": [{
    "name": "docs",
    "url": "https://mcp.example.com/mcp",
    "token_env": "DOCS_MCP_TOKEN",
    "allowed_tools": ["search"],
    "read_only_tools": ["search"],
    "required": true
  }]
}
```

同时将 mcp_docs_search 加入 AGENT_TOOLS_ALLOWED。服务器方法名转换为 mcp_<alias>_<tool>，不合法字符换为下划线；重名和超过 64 字符会拒绝。默认不接入任何远程服务器，配置中未允许、模型未声明的工具不能调用。

- 支持协议 2025-06-18 / 2025-03-26 的 initialize、notifications/initialized、tools/list（有限分页）、tools/call；校验 JSON-RPC ID、会话头和协商后的 MCP-Protocol-Version。
- POST Accept 包含 application/json 与 text/event-stream，支持有界 JSON / SSE 响应。整体响应（包括 body）有超时和 1 MiB 上限，不能用持续不结束的 SSE 绕过时间预算。
- 初始化排队、握手、目录分页或工具调用共用入口的绝对截止时间，获得初始化锁后不重新计时。工具调用取自身剩余预算与 5 秒中的较小值；等待锁时每轮最多等待 50ms 并复核执行有效性，期限已过或已取消的调用不会在解锁后补发请求。复核仍受数据库等待和线程调度影响，50ms 不是端到端取消保证。
- 只接收文字工具 content；图片、resource 等类型当前明确拒绝。没有 stdio、本地 MCP 进程、sampling、roots、elicitation、服务器主动执行、GET SSE 恢复或 OAuth 自动授权。
- 非 loopback 地址必须 HTTPS，禁止 URL userinfo，不跟随重定向。这里只能约束配置的传输目标，不能替代远程工具自身的网络 / 数据权限控制。
- token_env 读取运行环境的 Bearer 密钥，密钥不写入配置、模型消息或台账。HTTP 404 清除 MCP 会话，当前调用不自动重发；后续允许的调用可以重新握手。
- `_meta` 附带不可由模型覆盖的 Session / Run / call ID。远程服务仍必须验证自己的租户与数据权限，不能把该元数据当作完整的外部用户认证。当前是运维凭证接入，不是用户 OAuth 委托系统。
- read_only_tools 是管理员的权限声明，不直接信任服务端 readOnlyHint。未列为只读的方法还需 allow-writes=true。服务端声称只读不等于可忽略其实际副作用。
- 目录在 Worker 启动时加载；required 默认为 true，缺失 / 错误目录使该 Worker 启动失败。可选服务器失败时降级，不承诺缺失工具可用；变更目录需重启 Worker。Gateway / Runtime 不主动连接 MCP。

## Sandbox

默认关闭。在工具总开关开启后，使用 sandbox_execute 还需要 AGENT_SANDBOX_ENABLED=true、部署 / Agent 允许列表包含 sandbox_execute、AGENT_TOOLS_ALLOW_WRITES=true，以及当前身份的工具权限。只支持固定 Python 镜像，模型只提供 code，不能选择镜像、命令、Docker 参数、挂载、网络或资源上限。

应用 API 另需 `AGENT_SANDBOX_APPLICATION_ENABLED=true`，并配置 `AGENT_SANDBOX_POLICY_ID` / `AGENT_SANDBOX_POLICY_VERSION`，默认分别为 `python` / `1`。应用模式要求 `AGENT_SANDBOX_IMAGE` 固定到有效 `@sha256:` 摘要。后台通过管理目录选择部署预置策略，发布时冻结完整沙箱工具契约；后续创建、派发及执行检查当前策略与授权。应用只能获得该能力版本的沙箱权限，不能调用任意写工具。单 Agent、固定工作流、多 Agent 成员与后台试运行复用同一 v2 基础能力，具体发布流程见[应用 Sandbox](agent-tasks.md#发布-sandbox-能力)。

执行边界：无网络、非 root 65534、只读根文件系统、无宿主目录挂载、无 Docker socket、capabilities 全移除、no-new-privileges、默认 Docker seccomp、64 PID、128 MiB 内存 / swap 上限、0.5 CPU、有界 tmpfs。清空 Docker 自动注入的代理环境变量；不向容器传模型 / MCP 凭证。没有宿主 shell 或任意本机 Python fallback。

执行预算受 AGENT_SANDBOX_TIMEOUT_MS（默认 3 秒，最多 10 秒）与工具剩余时间共同限制，之后还有有界 I/O 收尾和容器清理。输出默认最多 8192 字节；返回值还受工具整体 JSON 结果和模型上下文预算限制，沙箱输出上限不替代这些限制。超时 / 输出超额会发起终止与清理。源码通过 stdin 传入容器自己的有界临时目录，因此支持远程 daemon，不依赖宿主路径同名挂载。容器内还运行固定、不可由用户替换的 PID 1 监督程序，限制输入与独立 Python 子进程的总时间；监督进程设为不可 dump，超时结束 PID namespace。因此 Worker / Docker CLI 被 SIGKILL 后也不是依赖原 Worker 的 finally 才能结束代码。脚本退出码和有界 stdout 作为工具结果返回。

启动前及运行期间复验当前任务、租约 / epoch、应用授权和冻结策略。运行循环约每 100ms 发起一次复验；实际响应还受数据库等待及线程调度影响，不承诺取消后恰好 100ms 内结束。取消、撤权或期限失效时停止本地 Docker CLI 并尝试删除容器；清理共用 2 秒等待预算。线程在运行或清理期间被中断也会继续有界清理，释放本地并发名额并恢复中断标志。普通用户会话仍要求原来的工具和写权限，应用沙箱的特殊授权不扩大到其他写工具。

V47 的 `agent_sandbox_execution` 在启动 Docker 前独立提交，记录 call / Run / epoch / owner、真实 daemon ID、每次物理尝试唯一的容器名、截止时间及清理状态。容器带 attempt / backend 标签，实际删除前检查标签并取得不可变 container ID；不会对同名异归属容器执行删除。监督程序采用绝对截止时间，CLI / daemon 延迟启动不会重新获得完整执行预算。

后台 reconciler 只处理本 daemon 上的 `CLEANUP_PENDING` 或已经失去对应活租约的记录，领取清理有独立 token / lease，旧清理者不能覆盖新领取结果。状态仅为 `STARTING → RUNNING → CLEANUP_PENDING / CLEANED`；清理只处理物理资源，不重放代码，也不将工具 UNKNOWN 改成成功。`--rm` 后正常退出、已观察 container ID 后确认缺失或明确未启动可确认 CLEANED。若 Worker 崩溃后从未观察到容器，只查询到空列表不足以排除迟到创建：保留 PENDING，不能自动归还名额。

清理不确定时返回 `sandbox_cleanup_failed`，工具台账进入 UNKNOWN、停止后续工具循环；取消 / fencing 异常保留主因。`agent.sandbox.cleanup` 的 `removed|absent|error|not_started` 指标分别表示已删除、已确认不存在、未确认与未启动。未 CLEANED 的共享许可在 close 时标记 `release_requested=1`，即使租约过期仍占额度；清理确认后由下一次准入回收。`agent.tool.release` 新增 `cleanup_pending`，本地信号量释放不代表共享许可或远端资源已经释放。

无法自动确认时，运维必须连接记录中相同 daemon、核对 attempt 标签及进程/容器确实结束，再经受控维护代码调用 `SandboxExecutions.manualCleanupConfirmed(executionId, backendId, operator, reason)`。该方法拒绝仍有活 Run / 清理租约的记录并保留操作者与依据；未提供面向应用的解锁 API。不要直接删除 journal 或 permit 行。记录当前随工具审计保留，尚无自动归档清理。

启用 Sandbox 的 Worker 每 10 秒异步探测 Docker CLI / daemon、注册 runtime 及已预拉的镜像，单轮默认 3 秒、缓存 30 秒过期。未探测、失败或缓存过期时不领取 Sandbox 任务，普通任务仍可领取；`sandbox` readiness 为 DOWN。`AGENT_SANDBOX_BACKEND_ID` 可留空自动使用真实 daemon ID，显式配置必须与其一致；运行中 daemon 身份改变会拒绝后续沙箱操作，修复后须重启 Worker。探测不拉镜像、不启动容器，不能替代真实隔离验收。

新执行准入和已有资源清理分别判断健康状态。探测确认仍是同一 daemon 后，即使镜像缺失 / digest 不符或 runtime 不可用，已有容器仍可清理；本轮成功核对的 daemon 身份使用独立的新鲜度期限，不沿用旧准入时间或仅凭历史 backend ID 删除。CLI / daemon 失联、身份不符 / 改变、身份探测过期或 Worker 关闭时拒绝清理，保留 journal 和共享许可。清理确认只解除资源占用，不修改工具 UNKNOWN，也不会恢复新任务准入。Sandbox 配置关闭时仍不自动探测或清理，应在停用前完成清理，或由连接相同 daemon 的启用 Worker 接管。

实际启动和清理时还会在各自预算内用 `docker info` 核对本次端点的 daemon ID；不把缓存视为物理归属证据。Docker endpoint 必须稳定指向单个 daemon，禁止负载均衡到多个 daemon 或透明切换后端。独立 CLI 请求之间任意切换仍有检查与使用的时间窗口，前置探测不能替代该部署约束。

Worker 与 Docker daemon 宿主须保持时间同步，容器监督程序的绝对期限依赖该条件；进程内检查仍使用单调时钟，监督程序同时限制剩余相对预算。时钟偏差不能用作已清理证据，物理状态不确定时共享许可继续保留。

普通应用镜像不含 Docker CLI，不应把生产宿主 docker.sock 挂载给 Worker。可选构建 `docker build --target sandbox-worker -t stream-agent:sandbox-worker .` 提供可信 CLI broker，指向专用隔离主机的 Docker daemon，使用 DOCKER_HOST / DOCKER_TLS_VERIFY / DOCKER_CERT_PATH 保护传输。运维需预先拉取固定镜像 / digest，避免镜像下载占用任务时限；当前默认 python:3.12-alpine 用于演示，生产应验证并锁定 digest。

容器共享宿主内核，不等同于虚拟机安全边界。高风险代码建议部署到专用 gVisor / Kata 等隔离运行时，AGENT_SANDBOX_RUNTIME 可选择已配置的 Docker runtime。本仓库不部署 Docker daemon、不授予 Kubernetes 管理权限，也未提供托管沙箱服务。K8s / Compose 默认均不启用 Sandbox；启用前必须提供独立 broker，不能直接把宿主控制权限交给面向公网的应用。

## 配置与观测

.env.example 列出全部限制。工具默认关闭、写工具默认禁止、MCP 默认为空、Sandbox 默认关闭。工具启用后需确认模型支持本契约；fake 模型不生成工具计划，HTTP fixture 用于无凭证验证。

Span 包含 agent.model.turn、agent.tool.call、agent.mcp.catalog / call、agent.sandbox.run，只有工具名和关联 ID 等元数据，不记录参数 / 结果。持久汇总 API 增加 tool_groups，Prometheus 增加 agent_tools_persisted{status}；共享数据库副本仍取 max。台账统计包含复用请求，执行 span 计数不包含直接复用，不能把两者混为外部操作次数。

## 验证与来源

- ToolExecutionIntegrationTest：校验、允许列表、截断 / 重复 JSON、循环预算、不确定副作用停止及审计。
- ToolLedgerStoreTest：H2 / MySQL 的事务回滚、fencing、相同调用 / 标准化写参数去重和 UNKNOWN 拒绝重做。
- ToolConcurrencyTest：H2 / MySQL 双节点共享总量 / 租户 / 工具上限、并发释放与再次准入、释放事务失败后重试及同许可并发 close、大小写隔离、预算内锁等待、取消不提前回收、过期许可和旧 token、数据库故障拒绝调用、只读退避释放、写拒绝无副作用及 V17→V18 升级保留。
- BoundedHttpCancellationTest：线程中断取消在途 HTTP 交换并保留中断状态。
- CompatibleToolPlanningTest：普通聊天单次 SSE 和首片实时交付、工具分片拼装及两次请求完成、tool_call_id 回填、每轮预算统计、截断 / 无效调用拒绝和取消。
- McpIntegrationTest：真实 HTTP MCP 服务，握手、Bearer / 版本 / Session 头、分页、SSE、元数据作用域、相关性校验、超时、大正文、重定向拒绝，以及与 RAG / Memory 的组合上下文。
- McpDeadlineTest：真实 HTTP 与初始化门闩，覆盖三个入口排队超时不发请求、取消等待者不影响持有者、失败初始化后的剩余预算、并发只初始化一次、404 后重新握手及关闭会话。
- DockerSandboxLifecycleTest：用受控 Process 检查冻结策略参数、取消 / 撤权、时间 / 输出上限、并发许可、中断恢复和清理不确定性；不执行宿主 Python，不将进程替身当作容器隔离验收。
- SandboxIsolationTest / SandboxAgentIntegrationTest：真实 Docker 的权限、文件 / 网络限制、时间 / 输出预算、运行中取消、模型调用与 Worker SIGKILL 后的独立监督。仅在提供 Docker 环境且设置 SANDBOX_TEST_ENABLED=true 时执行，不能将本地跳过说成已验证。

协议依据：[OpenAI Function calling](https://developers.openai.com/api/docs/guides/function-calling)、[MCP 2025-06-18 Transports](https://modelcontextprotocol.io/specification/2025-06-18/basic/transports)。实际读取官方正文；本实现只覆盖以上声明的兼容子集，不包含文档中的所有新模型 / 新工具能力。

历史 CI 证据和当前版本实际运行 / 跳过的范围见[验收记录](validation.md)，早期容器验收结果不能替代本轮代码的目标环境回归。

召回质量评测、只读工具重试及持久 token 预算的参数和边界见 [执行控制说明](execution-controls.md)。

JWT 身份、租户 / 用户绑定、权限工具裁剪、结果校验及用户上下文见 [身份与租户隔离](security-tenancy.md)。

## 框架入口加固

工具目录不是唯一准入点，ToolEngine也会复核部署/Agent白名单与写开关，缓存命中仍重新鉴权，参数要求单一完整JSON。Agent工具次数/重试、模型与上下文预算不能扩大对应部署上限；迟到写结果保留不确定语义。MCP实际调用及Sandbox启动前、运行期间使用可信Invocation执行检查。规则、验证及同步Java调用的能力边界见[框架执行约束](framework-execution-constraints.md)。

业务Skill指引在上下文装配前按权限和依赖工具过滤，机制与工具目录过滤分开；Skill不授予工具权限。配置与边界见[业务Skill](skills.md)。

### 长读取 MCP 调用

MCP 服务配置可用 `call_timeout_ms` 单独设置调用上限（100–600000 ms，默认 5000 ms）。调用始终受当前工具尝试和 Run 剩余期限约束，不能通过 MCP 配置绕过它们；初始化及目录读取仍使用独立短期限。长读取还需为对应规范工具名配置 `agent.tools.timeouts.<name>.timeout-ms`（最多600000 ms），其余工具保持原配置。

对可能超过单次调用的分页采集，适配器应返回持久检查点和显式 `IN_PROGRESS`，仅在检查点增长时续接，不把未完成数据当作全量结果。Skill 不授予工具权限，部署允许列表、Agent 工具绑定、用户 scope 和 Agent ACL 仍须同时通过。

长读取的 `_meta.stream-agent/remaining-ms` 由中台根据当前工具尝试的剩余期限生成，适配器须在该期限前返回；不能把服务端长超时当作突破 Run 期限的授权。贡献采集工具本机单独使用540000 ms，其他工具保留各自较短超时。


### 模型提案容量与工具执行容量

`AGENT_MODELS_MAX_TOOL_PROPOSALS` 控制单轮协议解析最多接收的工具提案数，默认 64、可配置 1–256。它不授予工具权限，也不扩大实际工具预算。工具索引按非负整数标识拼接，允许稀疏/累计值；数量按不同索引计数，参数仍需完整 JSON 校验。

模型一次提出超过 4 个调用时，运行时先反馈一条紧凑的 `TOOL_BATCH_LIMIT`（带 proposed_calls），该批次不执行、不消耗已执行调用额度，也不将整批参数重新塞入上下文，再允许模型分批规划。拒绝次数、参数总量、整个 Run 工具预算与执行期限仍独立生效，避免解析层的低提案上限直接中断任务。


原生对话与应用任务复用只读工具上下文窗口，按实际调用判定读写性质：未执行写入时可归档旧只读结果；发生写入或出现未知工具定义后保守保留。最新并行交换内可归档较早的只读正文，保留每个 call/result ID 配对、最新完整结果及原始指令。完整结果仍在持久台账中，归档标记提醒模型按需重读，不将缺失正文解释为没有贡献证据。

### Read-only review recovery

Read-only tool histories retain public assistant notes and compact page metadata when
old observations leave the model window. `ENGINE_READ_PROGRESS` tracks contiguous
coverage by immutable resource version **and path**; archived bodies are not a signal
to restart the scan. Full observations remain in the tool ledger. Finalization keeps
tool schemas but explicitly sends `tool_choice: none` on compatible routes. The
validator still rejects tool calls or unexecuted provider tool markup in final text.
This improves recovery; it does not guarantee a provider will finish every large review.

WorkItem admission separates live `OPEN` records (with an unexpired deadline) from
retained audit records. Defaults are 1024 live / 8192 retained per application and
128 live / 1024 retained per business identity. Configure `AGENT_API_WORK_MAX_OPEN`,
`AGENT_API_WORK_MAX_SCOPE_OPEN`, `AGENT_API_WORK_MAX_RETAINED`, and
`AGENT_API_WORK_MAX_SCOPE_RETAINED`. Resume uses the same live admission check;
idempotent replays do not consume another slot. Capacity pressure returns
`WORK_CAPACITY_LIMITED`; retained storage pressure remains `WORK_STORAGE_LIMITED`.
No history is deleted by this change.

The PR adapter reconciles accepted single-task failures before new admission. This
phase does not submit retries or publish GitHub reviews; normal processing retains
those responsibilities. Scope storage/capacity pressure does not increase the
scheduler's global failure backoff.


### Corrective final generation

A forced final answer containing unexecuted provider tool markup is rejected
before delivery. One correction may run on the owning Worker within the existing
Run deadline and authorization checks. The corrective request keeps verified tool
receipts but omits tool definitions; proposed calls are never executed. A second
invalid answer fails explicitly. This is a bounded recovery mechanism, not a
guarantee that an upstream model will obey the final-answer contract. Historical
failed Tasks remain unchanged and business retries retain their existing
idempotency and write-effect reconciliation rules.


### Model self-healing boundaries

Native chat and v2 Agent tasks retry the current model turn only before any text
or completed tool-call proposal has been exposed. HTTP 429, 5xx, request transport
failures, first-response/idle timeouts and protocol failures use one shared finite
classification. Authentication, rejected requests, content filtering, output
limits, explicit cancellation and whole-generation deadlines do not retry here.
Verified tool receipts remain in the conversation; an earlier tool is not rerun.

`AGENT_WORKER_MODEL_TURN_RETRIES` defaults to 2 (0–3 additional attempts).
`AGENT_WORKER_MODEL_RETRY_BASE_MS` defaults to 1000 and
`AGENT_WORKER_MODEL_RETRY_MAX_WAIT_MS` to 10000 (maximum 60000). Exponential delay
includes jitter. Standard `Retry-After` seconds and HTTP dates are respected;
a requested wait beyond the configured bound or remaining generation deadline
ends the inline attempt rather than retrying early. Cancellation and authorization
are rechecked at intervals of at most 100 ms while waiting. Each real model
request retains its own usage record, including failed/missing-usage calls;
`agent.model.retry_wait` records attempt, safe error code and planned delay.

Long recovery still uses the existing durable parent: Workflow batch retry policy
or the business WorkItem recovery journal. These have their own attempt/deadline
limits and write-effect reconciliation. Standalone chat does not acquire a new
persistent retry scheduler, and an exhausted inline retry is not silently reported
as success. Provider fallback requires a separately authorized routing policy;
this change does not switch providers automatically. A durable parent currently
uses its configured backoff, not the original HTTP Retry-After header.


### Streaming completion compatibility

Identical repeated `stop`/`tool_calls` finish markers without new text or tool
deltas are accepted. Conflicting/unsupported markers, post-completion deltas,
missing completion and incomplete tool turns remain protocol failures. Logs use
finite `error.protocol_reason` codes, never arbitrary provider finish values or
response bodies. These failures share the model recovery classification; inline
retry still requires no text/call proposal exposed in the failed turn. Already
streamed text is not silently restarted, and tools remain private until validation.


### Structured result correction

Published structured tasks can use up to two result-only correction attempts (configure
`AGENT_RESULT_REPAIR_MAX_ATTEMPTS`, 0–2). Both share one
`AGENT_RESULT_REPAIR_TIMEOUT_SECONDS` window and the execution deadline. A second
format correction receives the finite previous failure code and the immutable
original candidate, not the changed facts from the rejected answer. Existing fact
preservation and schema checks remain mandatory. Result-only finalization from
verified conversation context remains limited to one attempt. No tools, context
rebuild, or business actions are replayed. Unique schema-valid repaired objects
wrapped in prose/fences can be normalized before acceptance. Evidence parsing now
uses the current 65536-byte JSON bound instead of the obsolete 16000-character
bound; original and each rejected attempt remain in the durable repair journal.


PR review v11 adds three synthetic, schema-validated output examples (PASS,
NEEDS_CHANGES, INCONCLUSIVE). They demonstrate shape and verdict boundaries;
example evidence, paths and commit IDs must never be reused as real findings.
The implementation borrows the typed-contract plus output-example approach from
[PR-Agent reviewer prompts](https://github.com/The-PR-Agent/pr-agent/blob/main/pr_agent/settings/pr_reviewer_prompts.toml)
and its [parse/render separation](https://github.com/The-PR-Agent/pr-agent/blob/main/pr_agent/tools/pr_reviewer.py),
without copying upstream prompt text or changing our JSON/business contracts.
New publication snapshots use the examples; accepted historical tasks retain
versions and retry identities. Provider JSON mode supplements prompts and local
validation; it does not replace evidence checks or enable model-side GitHub writes.


### Default automatic result correction

Native published tasks with a result Schema receive correction automatically;
applications no longer enroll in a client allowlist. `AGENT_RESULT_REPAIR_CLIENTS`
is deprecated and ignored, including old deployment values. Plain chat without a
published result contract remains unchanged. Global max-attempt/timeout defaults
remain bounded; max-attempts=0 is an operational disable override. Correction never
invents missing facts, relaxes Schema acceptance or replays tools/business actions.


### Routed problem handoff

Applications report bounded problems to `POST /api/v3/incidents`; GET the same
collection or `/{id}` for scoped status, and POST `/{id}/retry` after correcting
routing/permissions (bounded to three explicit retries). Authentication uses the
existing API key and business tenant/subject; reporting needs tasks:create and
reads need tasks:read. Event identities are immutable and deduplicated within the
application/business scope. Different evidence under one event key is a conflict.
Original source Task/CI references, Router decisions and handler Task IDs remain
linked; source inputs never grant tool or resource permissions.

The application TaskRouting engine evaluates versioned explicit rules and dispatches
through existing v3 executions. Incidents reject a default conversational fallback.
No match/ambiguous/revoked targets block durably. Admission errors use bounded
durable backoff; handler failures do not create recursive incidents. Handler
completion becomes AWAITING_VERIFICATION, not RESOLVED. GET status remains separate
from the source task status. Route classifier and automatic repair are distinct:
this release installs only a no-tools diagnosis Agent (`examples/incident-router`),
which returns NEEDS_EVIDENCE when logs are unavailable. It cannot restart, deploy,
edit code or post GitHub changes. Operators can route categories to other explicitly
authorized execution definitions later.

PR CI sources are observed only in the existing review/evidence and delivery
paths; no independent GitHub polling job is added. A failed Actions run is checked
against the current workflow attempt/head and deduplicated by repository/run/attempt.
Only failed/timed_out/action_required/startup_failure runs qualify, not cancelled,
skipped, queued or already successful reruns. Only bounded check metadata is copied;
raw logs, prompts, secrets and hidden reasoning are not ingested. The adapter's
`problem_handoffs` outbox survives platform outages, exposes its receipt in business
status, retries with the same event identity, and never fails the original review
because delivery is unavailable. A complete passing CI observation on the same head
can POST `/{id}/recovered` with the original evidence reference; the platform records
RECOVERY_OBSERVED_BY_SOURCE. This trusts the authenticated source adapter's factual
observation; it is not an independent platform query of GitHub.

The gateway also reconciles failed/invalid application Tasks from the last hour
(excluding handler workflow leaves and superseded successful attempts) into scoped
execution.failure incidents. It uses finite error codes and durable timing only.
Adapter errors use service.failure and the same handoff. This does not claim to
capture every native-chat error, OS crash, database outage or process failure;
a stopped platform needs an external detector/source outbox. Unknown service
errors can use the same API without adding business-specific platform routing.
The 5-second maintenance scan advances durable records; it is not a CI collector.

OpenAPI: `docs/api/incidents-openapi.json`. Initial Router publication migrates the
schema to V82 and adds the repeatable incident table. Routing remains disabled by
default until deployment enables `AGENT_ROUTING_ENABLED`; per-application grants
and explicit policy bindings are required even when globally enabled.


### Incident workbench and human handoff

Management workbench `view=incidents` integrates discovery, source Task status,
Router decision, handler output, every handler attempt and operator history in a
single application-selected view. The administrator API is
`/api/admin/console/integrations/clients/{client}/incidents` (list, `/{id}` detail,
and POST `/{id}/actions`). It uses existing management authentication, origin and
CSRF mutation checks; application keys alone confer no management access. Lists
cover the latest 100 records and the UI states that bound explicitly.

When automation cannot complete, BLOCKED is a human todo with a next-step hint.
CLAIM assigns the current authenticated management actor; NOTE preserves progress
and evidence references; RETRY resumes after corrected configuration/evidence,
within existing retry and uncertain-write guards. A result declaring NEEDS_EVIDENCE
becomes BLOCKED/HANDLER_NEEDS_EVIDENCE. Explicit retried handlers receive the latest
human note/reference as untrusted evidence, not authorization. Original report and
prior decision/Task IDs remain immutable in the handler-attempt ledger. Oversized
supplements block explicitly instead of silently truncating evidence.

RESOLVE requires a nonempty verification reference and explanation and records
MANUAL_VERIFICATION. DISMISS records a reason for ending followup without claiming
recovery. Neither can close an active handler. All manual actions use an optimistic
revision and append actor, action, note, evidence and time. Missing privileges,
revoked original credentials, active handlers and unknown write effects remain
explicit blockers. Human closure is an operator attestation, not proof fetched
independently by the platform. This UI does not send external notifications or
create unapproved repair actions.


### 问题自主推进

问题诊断先由 Agent 决定下一步，经 Router 匹配显式授权的 `evidence.collect`、`repair.execute`、`recovery.verify` 能力。缺证据不直接变成人工待办；先请求补证据能力，收集完成后回到原诊断。每次处理任务、路由与前后关联保留在问题链路中。最多自动推进四次，重复相同请求停止；外部写入结果未知或已完成时先对账，不重复执行。

人工仅作为授权缺口、用户独有信息、未知外部效果、能力不可用或自动推进耗尽的兜底。等待外部结果单独显示 WAITING_EXTERNAL；诊断完成不等于修复完成，恢复仍需来源验证。当前示例提供诊断与只读证据采集。采集 Agent 使用 `incident_evidence_read@1` 分页读取当前问题绑定的业务元数据，以及关联中台任务的状态、错误码和最近五次执行尝试。绑定由平台从实际执行链路解析，调用方不能指定其他任务、URL 或文件路径。超出任务输入信封的证据以同一业务作用域下的不可变上下文资源传递。部署需启用该工具并为采集 Agent 授权，发布工具任务能力与对应执行定义，再绑定显式路由。外部 CI 原始日志和自动修复执行器尚未接入；没有对应能力时会显示能力缺口。人工操作在问题处理页折叠展示。

当启用的 Router 对诊断或恢复验证任务返回无匹配规则时，平台在原问题下保存候选 Agent 配置、输入输出契约及单 Agent 执行定义。管理员可在问题详情查看；同一问题和任务类型只保存一份。候选使用模板，不嵌入问题正文。草稿不会自动注册 Agent、授予工具权限或绑定路由；可通过现有管理流程预检和发布。缺少采集或修复工具时仍按能力缺口处理。

可通过 `AGENT_INCIDENTS_DERIVED_AGENT_CLIENTS` 指定允许自动发布的应用 ID（逗号分隔，默认空）。启用后，在上述无匹配规则的场景，CI、执行和服务失败共用每个应用的一个无工具诊断 Agent；恢复验证按独立契约使用另一个处理器。所有任务均用原问题的应用身份经 Router 派发。后续同类问题优先走显式规则，无匹配时复用已发布版本。发布时仅为该应用增加该版本的调用授权；复用时仍检查授权，撤销授权不会被自动补回。诊断结果可推进到等待验证，不能直接标记恢复。
