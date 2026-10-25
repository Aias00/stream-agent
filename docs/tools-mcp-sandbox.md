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

数据库等待也消耗工具预算；获得许可后再次检查有效执行者、权限、截止时间与线程中断，再记录尝试并调用。许可在 invoker 返回后的 finally 中释放，使用随机 permit token 防止旧执行者删除替代许可。只有释放事务提交成功才标记本地许可关闭；失败后同一许可可再次 close，串行化并发 close，并以原 token 安全重试。数据库持续不可用且调用方无法重试时，仍由许可到期回收兜底。任务取消或 Run 租约失效不会提前清空仍可能在运行的许可。Worker 崩溃时，许可保留至原工具预算截止加回收余量，下一次准入回收；没有为已失效 Run 自动延长许可。

这些是应用侧有期限的准入许可，不能保证失联后远端操作已经停止。MCP 使用有界 HTTP；超时或线程中断会取消本地交换，但远端写仍可能继续。自定义 invoker 必须遵守 `deadlineNanos` / `remainingMs()`，禁止返回后继续后台执行；需要远端严格并发或副作用隔离时，还需服务方限流、幂等键 / fencing 与核对。未遵守期限的工具或长时间进程暂停可能超过许可期限；不能将它描述为外部服务的严格互斥锁。

所有 Worker 必须使用一致配置。改变共享限制应停止新任务、排空调用后统一更新并重启 Worker；降额不会强制中断既有调用。当前无管理页面动态配置或按工具名自定义额度，亦不保证各租户严格公平排队；租户上限用于限制单租户占用。MCP 启动时的目录发现及规划模型请求不属于工具执行许可，Sandbox 原有单进程上限仍额外生效。

全局容量行会串行化短小的准入和释放事务，实际吞吐受数据库延迟与锁竞争影响，需在目标工具负载下压测；万连接空闲测试不能替代此项。

配置类已补显式构造绑定，`OperationalSettingsBindingTest` 校验非默认工具总量 / 租户 / 工具名上限和过期余量不会被无参构造忽略，非法覆盖值会阻止启动。部署配置与手工构造设置的测试需分别核验，不能仅依据默认值回归判断覆盖值已生效。

许可释放另记录 `agent_operations_total{operation="agent.tool.release",outcome="released|absent|error"}`：released 为事务提交且删除匹配 token 的行，absent 为事务成功但原 token 已不存在（例如许可过期后被替代），error 为释放事务异常；同一许可成功 close 后重复 close 不重复计数。外层事务内 close 的调用约束错误不计作数据库释放故障。AgentToolPermitReleaseFailures 按 job / instance 的 error 五分钟速率连续两分钟大于零告警；正常 absent 不触发。指标不含 tenant / tool / call 标识。数据库持续不可用时仍依赖修复或租约到期后的清理，不因指标存在而宣称名额已归还。

Prometheus `agent_tools_permits` 使用数据库时间统计未过期许可，默认随持久指标每 5 秒刷新；同一数据库的副本取 max，不能相加。`agent_operations_total` 的 operation=`agent.tool.admission`、outcome=`accepted / global_limited / tenant_limited / tool_limited / duplicate_limited` 为逐实例事件计数，可对速率求和。许可可能覆盖取消后未返回的调用，数值不是供应商确认的运行数；时间新鲜度由 `agent_tasks_aggregate_timestamp` 判断。无 tenant / tool / run 高基数标签。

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
- 只接收文字工具 content；图片、resource 等类型当前明确拒绝。没有 stdio、本地 MCP 进程、sampling、roots、elicitation、服务器主动执行、GET SSE 恢复或 OAuth 自动授权。
- 非 loopback 地址必须 HTTPS，禁止 URL userinfo，不跟随重定向。这里只能约束配置的传输目标，不能替代远程工具自身的网络 / 数据权限控制。
- token_env 读取运行环境的 Bearer 密钥，密钥不写入配置、模型消息或台账。HTTP 404 清除 MCP 会话，当前调用不自动重发；后续允许的调用可以重新握手。
- `_meta` 附带不可由模型覆盖的 Session / Run / call ID。远程服务仍必须验证自己的租户与数据权限，不能把该元数据当作完整的外部用户认证。当前是运维凭证接入，不是用户 OAuth 委托系统。
- read_only_tools 是管理员的权限声明，不直接信任服务端 readOnlyHint。未列为只读的方法还需 allow-writes=true。服务端声称只读不等于可忽略其实际副作用。
- 目录在 Worker 启动时加载；required 默认为 true，缺失 / 错误目录使该 Worker 启动失败。可选服务器失败时降级，不承诺缺失工具可用；变更目录需重启 Worker。Gateway / Runtime 不主动连接 MCP。

## Sandbox

默认关闭。使用 sandbox_execute 需要三项：AGENT_SANDBOX_ENABLED=true、允许列表包含 sandbox_execute、AGENT_TOOLS_ALLOW_WRITES=true。只支持固定 Python 镜像，模型只提供 code，不能选择镜像、命令、Docker 参数、挂载、网络或资源上限。

执行边界：无网络、非 root 65534、只读根文件系统、无宿主目录挂载、无 Docker socket、capabilities 全移除、no-new-privileges、默认 Docker seccomp、64 PID、128 MiB 内存 / swap 上限、0.5 CPU、有界 tmpfs。清空 Docker 自动注入的代理环境变量；不向容器传模型 / MCP 凭证。没有宿主 shell 或任意本机 Python fallback。

宿主最多等待 AGENT_SANDBOX_TIMEOUT_MS（默认 3 秒，最多 10 秒）加有限清理时间，输出默认最多 8192 字节。超时 / 输出超额会停止容器。源码通过 stdin 传入容器自己的有界临时目录，因此支持远程 daemon，不依赖宿主路径同名挂载。容器内还运行固定、不可由用户替换的 PID 1 监督程序，限制输入与独立 Python 子进程的总时间；监督进程设为不可 dump，超时结束 PID namespace。因此 Worker / Docker CLI 被 SIGKILL 后也不是依赖原 Worker 的 finally 才能结束代码。脚本退出码和有界 stdout 作为工具结果返回。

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
- SandboxIsolationTest / SandboxAgentIntegrationTest：真实 Docker 的权限、文件 / 网络限制、时间 / 输出预算、模型调用与 Worker SIGKILL 后的独立监督。开发机无 Docker，相关测试仅在 CI 的 SANDBOX_TEST_ENABLED=true 下执行，不能将本地跳过说成已验证。

协议依据：[OpenAI Function calling](https://developers.openai.com/api/docs/guides/function-calling)、[MCP 2025-06-18 Transports](https://modelcontextprotocol.io/specification/2025-06-18/basic/transports)。实际读取官方正文；本实现只覆盖以上声明的兼容子集，不包含文档中的所有新模型 / 新工具能力。

本版完整 CI 已通过全部 66 项后端测试，无跳过，包含真实 Docker 专项；最终版本和运行证据见 [验收记录](validation.md)。

召回质量评测、只读工具重试及持久 token 预算的参数和边界见 [执行控制说明](execution-controls.md)。

JWT 身份、租户 / 用户绑定、权限工具裁剪、结果校验及用户上下文见 [身份与租户隔离](security-tenancy.md)。

## 框架入口加固

工具目录不是唯一准入点，ToolEngine也会复核部署/Agent白名单与写开关，缓存命中仍重新鉴权，参数要求单一完整JSON。Agent工具次数/重试、模型与上下文预算不能扩大对应部署上限；迟到写结果保留不确定语义。MCP实际调用及Sandbox启动前使用可信Invocation执行检查。规则、验证及同步Java调用的能力边界见[框架执行约束](framework-execution-constraints.md)。

业务Skill指引在上下文装配前按权限和依赖工具过滤，机制与工具目录过滤分开；Skill不授予工具权限。配置与边界见[业务Skill](skills.md)。
