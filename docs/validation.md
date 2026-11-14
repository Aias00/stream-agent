# 企业级能力首版验收记录

## 2026-11-02 Langfuse真实接入与链路修复

独立Colima环境`colima-otel`（4CPU/6GiB、30GiB容器数据盘，外置存储）部署Langfuse **4.72.0 ARM64**、Postgres、ClickHouse、Redis、MinIO与OTel Collector。新模板、变量样例和已验证镜像摘要位于`deploy/observability/`，私有凭证0600，不进入Git。原业务VM和Tailscale443/8080/8443入口保持，新增HTTPS9443代理Web3100，Collector4318仅绑定回环。

真实联调首次发现WorkItem派发跨数据库线程未传HTTP parent，入口和执行成为两条trace；另发现协议已完成后重入dispose使成功模型误标取消。补齐parent捕获/传递、work/input/attempt ID元数据，以及协议完成标志；幂等重放保留旧parent，事务回滚不计提交，真实取消/错误不被完成标记覆盖。定向回归 **51/51**；随后完整`mvn verify` **1,842项：1,802通过、40环境跳过、0失败/错误**，H2与独立Redis，耗时9分23秒；测试Redis已停止，没有据此宣称MySQL验收。

修复版已部署为`20261102-153652-langfuse-tracing`，JAR SHA-256 `186fdfcb3db9bda58a5c73f50768322d7abeb8242687e6121af696dad08e8fcb`，与完整验证产物逐字节一致，771个类/资源逐项核对。数据库V64不变，保留原模型路由、资源授权和业务配置；仅显式开启OTLP导出、Collector地址、采样1.0及正文off。升级前离线备份数据库与配置。

两条独立合成任务分别用于发现断链与修复后验收，均结果VALIDATED并显式结束工作项，无GitHub写操作、无Food/Interview新增模型任务。修复后trace `210a634c1b454b20846b56e724df9aca`、Task `778e3b4b-da85-43fb-a839-45c3d6b60a05`共21个观测：SPAN17、GENERATION/AGENT/CHAIN/RETRIEVER各1，HTTP/work.dispatch/queue/run/model/output/complete/SSE同trace；generation父节点存在，work/task/Run元数据可关联，模型状态DEFAULT、用量1881 tokens，输入输出均为空，密钥扫描通过。

原生HTTPS登录及Langfuse公共API通过；真实浏览器渲染链路树并截图。本机自动化Chromium直连原平台443和新9443均被环境网络关闭，UI渲染使用Playwright API transport代理，不宣称直连浏览器网络已验收。浏览器错误日志曾包含临时会话，已清理、更换NEXTAUTH_SECRET并确认旧会话失效，项目API密钥保持不变；后续浏览器脚本只输出受控结果。

14项业务数据/配置保留、18条历史结果及终态SSE、38份历史资料正文保留均通过；平台、Food、Interview、Langfuse健康，原仓库调度恢复。私有证据：`observability/live-verification-v2.json`、`ui-verification.json`、`business-preservation.json`、`resource-preservation.json`、`session-rotation-verification.json`、`release-verification.json`、`langfuse-full-verify.log/.json`与`langfuse-sdk-live-verification.json`。旧任务历史spans不补写，未来任务按当前配置导出；SQL仍为业务审计依据。

## 2026-11-02 版本化资源本机部署与业务接通

完整 Maven verify **1,838项：1,798通过、40环境相关跳过、0失败/错误**，H2及独立Redis，耗时9分52秒；测试Redis已停止。本轮没有全量MySQL验收。Python业务回归 **29/29**，缓存运维工具 **2/2**，包括显式复核幂等、保留采集去重基线、bootstrap不隐式扩权，以及缓存固定来源/提交、重放不重复fetch、保留引用和拒绝软链接。完整日志/回执为私有`versioned-resources-full-verify.log/.json`。

补充通用运维工具`scripts/resources/prepare_git.py`，固定HTTPS远程、精确SHA、跨进程锁、64版本/时间/容量预算及保留引用；只继承代理设置，不把平台/应用/模型凭证传给Git。首次真实准备因未继承本机代理而超时，补充代理白名单后成功。业务适配器新增`reanalyze`显式追加意图，不伪造GitHub事件、不自动重跑失败任务；`bootstrap --resource-access`只显式申请context范围，已有漂移/旧Key不足仍拒绝自动扩权。

已离线备份数据库、原配置和独立业务运行状态，升级至`20261102-143834-versioned-resources`（V64），JAR SHA-256 `696a856066996622e3ee4e86d773b8dd0b43723170c52b7291c67726014b06d0`。部署仅新增开启资源功能和私有来源配置加载，模型路由、v2/v3开关、共享容量与资料清理设置保持原值。本机/Tailscale readiness/liveness均UP。

真实PR #8289源码复核：新增1个明确意图的Task，base/head两份快照、COMPLETED、VALIDATED、业务DONE；实时SSE87段预览，单次首预览18,672ms。旧Key未获得context权限；另签发一枚范围精确的新Key并保存到0600文件，重复bootstrap复用，无重复签发或模型任务。两项错租户/用户的源码访问被拒绝。已采集PR共14个版本共享13,588,066字节缓存，没有checkout。未来新SHA仍需运维准备，不宣称已实现自动远程同步。

Food/Interview与其他应用的14项数据/配置保留检查通过；18条历史结果和终态SSE（Interview17/Food1）、38份历史上下文正文保留及三个服务健康检查通过，没有向Food/Interview新增模型任务。原Shenyu工作项保留，不批量重跑历史失败或绕过人工待办。独立常驻仍使用原数据库，追加Shenyu资源别名映射后恢复。私有证据：`versioned-resources-live-verification.json`、`versioned-resources-preservation.json`、`versioned-resources-credential-verification.json`、`versioned-resources-sdk-live-verification.json`与`versioned-resources-context-preservation.json`。

## 2026-11-02 通用版本化资源首版

方案及分阶段边界记录在[版本化资源与任务隔离](versioned-resources.md)。平台新增通用provider接口、资源快照API、V64快照定位表及resource_list/read/search只读工具；复用已有context_refs、应用/租户/用户精确所有权、正文配额、幂等和保留机制。Git只是首个离线只读连接器，使用共享本地bare对象库，不checkout、不运行仓库代码、不访问网络。监听仓库、选择base/head和变更文件、生成分诊任务仍只在repo-triage业务适配器中。

Java定向回归最终 **44/44** 通过，使用H2、真实本地HTTP/Worker及确定性模型，包含V63→V64保留迁移、同缓存两个版本并发隔离、跨应用/业务用户拒绝、命令重放/并发创建、来源停用、删除后拒绝额外读取、不可变已接受摘录、路径穿越/软链接/二进制拒绝和取消。真实HTTP验证v1源码摘录进入模型；v2实际resource_read工具结果进入下一推理轮；独立Python业务进程用同一标准API为一个PR绑定base/head两个快照并生成通过校验的报告。原上下文、工作项、工具及repo-triage业务回归保持通过。Python **27/27**、后端包边界、OpenAPI内部引用、CLI和diff检查通过。没有将专项测试当作全库回归，也未验证MySQL或供应商模型。

首轮HTTP发现新Controller未加入ApiProblems白名单，已修复；工具HTTP fixture最初把v1配置成带工具Agent，被既有准入规则拒绝，修正为独立v1/v2 Agent后验证通过，没有放宽生产限制。相关失败日志保留，最终证据为私有 `versioned-resources-integration-final.log`。功能门禁调整后，3项HTTP回归复验与JAR打包通过（`versioned-resources-feature-gate-package.log`）；关闭资源功能时不注册资源工具。

功能默认关闭，提供私有来源配置模板。当前运行中的Shenyu常驻仍为V63/API证据模式，没有修改既有业务Key权限、来源配置或创建额外真实模型任务。代码与集成fixture已落地；上线源码模式需发布V64、运维准备目标Git提交、配置精确来源授权，并显式给予应用/Key的context权限、同步业务运行副本。后续远程获取、缓存回收/分发、索引及可写工作区属于独立阶段，未宣称完成。

## 2026-11-02 接入 Apache Shenyu

现有同一常驻调度新增 `apache/shenyu`，保留 `Aias00/stream-agent` 的原采集范围和数据。GitHub 读取时该仓库有354条未关闭 Issue/PR，超过示例本地128条容量；本机显式配置 `--repo-latest-items apache/shenyu=5`，只采集按更新时间排序的最近5条（Issue/PR混合，含已关闭），不是全历史接入或无损变更流。默认300秒采集、30秒推进任务。旧收件箱、调度数据库和启动配置均已备份。

适配器增加全局/逐仓库最近窗口配置、快照范围说明和 `collection_complete=false`，保留原全量列表达到页预算即报不完整的行为。窗口外快速变化可能漏采；入库条目持续累积仍受原容量/配额约束。Python回归 **26/26** 通过，覆盖范围标注、请求边界、参数校验及仅改变目标仓库的任务装配；CLI帮助和 `git diff --check` 通过。本次未修改 Java 或重建中台服务。

真实验收：5条采集、5个Task，**4个COMPLETED且结果VALIDATED、1个FAILED**；业务结果为 **3 DONE、1 WAITING、1 FAILED**。失败PR #8280 的日志源为 `ChatStreamValidator.accept:38`（模型流结束合法性校验），公开错误 EXECUTION_FAILED；日志没有记录确切上游finish_reason，不能据此确定是长度截断、其他结束原因还是重复完成。保留任务与失败报告，不自动重试或放宽协议校验。原仓库仍只有原先1条事件，没有因新范围重复派发。中台健康，GitHub写操作0。私有回执 `repo-triage-shenyu-verification.json` 只保存状态及标识，不保存模型草稿。

## 2026-11-02 真实仓库持续只读运行与首段延迟定位

本轮成果提交 `d4d1a1e` 并推送 GitHub main。真实仓库 `Aias00/stream-agent` 的持久收件箱派发首条任务，模型已完成；只读取 GitHub，分析报告保存在业务适配器及中台，不发送评论、不修改仓库。默认 300 秒采集、30 秒推进已有任务。

已复核此前实时 SSE 探针的服务端日志：同一 Run 的 `model_request` → `model_first_text` 为 **23,821.37ms**，首文本 → 首次输出事务提交为 **13.30ms**；首文本观测至 SSE 服务端首次预览日志约 **14ms**。客户端原测量为派发返回后 **23,848ms**。不同测量边界不能直接相加，SSE onNext 不等于客户端已经消费。当前证据把主要等待定位在模型请求观测边界至首文本之间，而非持久输出或 SSE 出站；仍未区分 HTTP 建连、Magpie 路由/排队、供应商及模型推理，不据此推断其根因或 P95。历史 SSE 重放的年龄不能当成实时首 token 延迟。

常驻采用当前用户的 launchd LaunchAgent `org.streamagent.repo-triage`。实测 launchd 读取外置卷脚本返回 EPERM（当前终端可读），因此运行副本、0600 应用凭证与唯一活动 SQLite 位于 `~/Library/Application Support/stream-agent/repo-triage/`，日志位于 `~/Library/Logs/stream-agent/`；原外置卷收件箱通过 SQLite backup 迁移后保留，不再调度。没有更改磁盘授权，也不将该问题归因于磁盘损坏。运行副本以源提交和文件散列记录版本，后续更新源码需同步发布副本。

最终运行验证：launchd 状态 running；常驻进程实际采集成功，连续处理轮次正常。唯一真实 Issue 的 Task 为 COMPLETED、结果 VALIDATED、业务判定 RECOMMENDATION，本地 DONE；仅表示建议已生成，工作项尚未人工 END。后续轮询未重复派发，仍只有一个真实模型 Task；中台 readiness UP。回执位于私有 `repo-triage-continuous-verification.json`，不包含原始正文或回复草稿。

## 2026-11-02 自动接入与结构化执行过程

repo-triage 新增管理员 Cookie/CSRF 自动登记与重复运行核对，生成 0600 私有应用环境文件；已有配置漂移拒绝覆盖，签发结果未知时保留 ISSUING 并停止，不反复产生新 Key。真实 HTTP 回归连续运行两次 bootstrap，只生成一个凭证，再以独立 Python 进程完成 Issue/PR 分诊、澄清、积压更新与验收。

v1/v2 原任务事件增加 PROCESSING 投影，v3 节点增加组件/父子关系和 Plan 计数，事件类型及序号不变。后台试运行新增父/子 SSE 管理端入口，持续校验管理会话并复用应用流额度与原事件源；浏览器只持管理 Cookie，不下发 API Key。Plan、子 Agent、内部工具及未校验文本预览实时展示，切换任务清理旧流，REST 保留兜底。

工具增加默认 8000ms 的单次期限及逐工具超时/重试上限，期限不超过原总预算。只读临时错误可退避重试并回传 Agent；写不确定仍 UNKNOWN，不盲目重试。达到 ReAct 工具轮次或调用上限转一次无工具收尾，结果继续受 Token/任务期限/Schema 限制，不伪造业务成功。已有顺序依赖、并行上限与取消 fencing 通过针对性回归；顺序计划需显式前驱依赖和 maxParallel=1，不改变已有 DAG 的合法并行语义。

Python **23/23**、管理端浏览器 **84/84**、新增实时过程单独浏览器回归、前端类型检查/构建通过；定向 Java **78 项，77 通过、1 MySQL 环境跳过**。补充原契约和工具预算边界后专项 **36/36** 通过；OpenAPI 内部引用解析通过。最终全量与本地发布结果如下。

系统盘在本轮验证期间可用空间降至约100MiB，导致 zsh 无法创建临时文件；工程外置盘仍有1.6TiB。通过 `go clean -cache` 清理约3.2GiB可再生编译缓存后恢复，后续验证临时目录改到外置盘，未删除业务数据、凭证或部署备份。

最终完整 `mvn verify` 成功：**1,832 项，1,792 通过、40 环境相关跳过、0 失败 / 错误**。测试使用 H2 与独立 Redis；MySQL 以此前 V63 专项为准，跳过未计为通过。验证 JVM 使用 2GiB 堆、外置临时目录，Redis 已停止。先前失败/中断日志独立保留，没有以专项重跑覆盖最终全量结论。配置与客户端 Node 回归 **33/33**、前端构建及静态制品逐字节核对通过。

全量中额外定位并修复：gRPC 在页末已有待发音频等待 ACK 时仍多读一次日志的问题；新增待发队列阻断，19 项相关专项通过。Redis 领取准入测试隔离了有意独立运行的启动回收；只读诊断历史测试对临时 HTTP EOF 采用有界、同调用身份重试。将单次工具期限与整个工具预算耗尽分开，保留原 tool_deadline_exceeded 与写不确定语义。1GiB 测试堆曾导致内存压力和验证中断，后续提升至2GiB；这些中断未计作通过。

已完成离线数据库/配置备份并升级到 `20261102-031647-repo-triage`，数据库 **V63**，JAR SHA-256 `296823d64564e775928a638b393ff99b843f6300582dbe7e72a7b186777cb5cd`。本机与 Tailscale readiness/liveness 均 UP。部署配置仅新增显式启用工作项入口，保持共享模型容量和自动资料清理原设置。旧业务数据保留检查 **14 项**、历史任务结果/SSE **18 条**、业务接口检查 **78 项**、资料正文保留 **38 份**均通过，Food/Interview 无新增模型任务。

本地自动登记实际应用 `repo-triage-development`、能力 `repo.triage@1`、Agent 及租户策略，后端私有配置保存在 `data/repo-triage/adapter-env.json`（0600，Git 忽略）。连续运行 bootstrap 复用同一 Key，没有重复模型任务；两条合成样例均通过真实模型及 Schema 验证，结果 **1 DONE / 1 WAITING**。两条完成任务 SSE 重放分别包含62、76条预览及3条 PROCESSING 消息。

另创建一个独立合成实时 SSE 探针：执行仍为 RUNNING 时已收到预览，最终结果验证通过；46 条预览，首次预览单次等待 **23,848ms**。该数字只代表此验证请求从派发返回后到预览的等待，不是吞吐基准或P95，尚未定位这段等待在各阶段的分布。探针已显式验收 END。应用当前共 **1 Key、3 WorkItem、3 个已完成 Task**；没有 GitHub 写操作，定时调度未启动。当前业务样例为单Agent，工具/多Agent/Plan展示通过对应HTTP与浏览器回归，未据此自动开启其他执行模式。

私有证据：`repo-triage-full-verify.log/.json`、`repo-triage-release-verification.json`、`repo-triage-bootstrap-final-verification.json`、`repo-triage-realtime-verification.json` 及 `repo-triage-post-bootstrap-preservation.json`。原始凭证与模型草稿不写入本验收文档。


## 2026-11-02 PR / Issue 定时调度

独立适配器新增 `scheduler.py`：默认 300 秒采集仓库、30 秒处理/查询已有任务，支持多仓库、固定延迟、持久调度时间及失败次数、单实例锁、`--once` 外部定时触发，以及 systemd 服务模板。每个子任务有超时；SIGINT/SIGTERM 结束子进程，不取消已持久创建的中台任务。收件箱锁只在单轮采集/处理期间持有，允许人工操作在轮次之间接入。

失败指数退避并抖动，尊重数字/HTTP 日期 Retry-After 以及 GitHub 配额重置时间；一轮处理中遇到 429/503 后停止继续请求该作用域。采集失败不阻断旧队列处理，调度日志只输出元数据与计数，不输出模型草稿。调度状态与业务输入库分开保存，重启不补跑每一个历史时点。

Python 回归 **18/18** 通过，包含原有 10 项及 8 项调度场景：重启后到期判断、无追赶风暴、退避重置和服务端等待时间、双实例互斥/人工收件箱锁独立、采集失败后继续处理、真实子进程超时/停止清理，以及日志不泄露模型草稿。真实中台 HTTP / Worker + Python 业务进程端到端 **1/1** 再次通过。`git diff --check`、CLI 帮助和文档链接检查通过。

没有安装系统服务、启动常驻调度或开启真实模型调用；部署说明和 Linux unit 位于 [repo-triage 指南](../examples/repo-triage/README.md#定时调度)。此调度是业务适配器单机调度，不宣称具备多副本分布式调度能力。

## 2026-11-02 PR / Issue 收集与分诊示例

新增独立业务示例 [repo-triage](../examples/repo-triage/README.md)，通过 GitHub 只读 REST 采集 Issue / PR、讨论、评审、行内评论、补丁片段和检查状态。SQLite 保存快照、变化事件、工作项/任务关联及稳定命令回执；只通过已有 WorkItem/Task 标准 API 接入，不新增中台 GitHub 领域实体。模型输出分类、优先级、证据、下一步及回复草稿；人工澄清产生新输入，回答优先于积压仓库事件；人工接受后 END，仓库更新可在原期限内 RESUME。

Python 标准库回归 **10/10** 通过，覆盖真实本地 HTTP 采集、PR 识别、检查权限不足、head 变更拒绝、分页预算、凭证不随重定向转发、限流 Retry-After、跨进程去重与锁、事件回退、人工回答后重复采集、未知结果时固定命令恢复、CAS 冲突刷新和异常数据形状。

真实中台 HTTP / H2 / Worker + 独立 Python 业务进程的回归已通过，使用确定性模型 fixture：导入一个 Issue 和一个 PR → 两次执行 → Issue 待办 → 收集新更新 → 人工回答（重复提交幂等）→ 答案先执行、积压更新再执行 → 两个工作项人工结束，共四个 Task。关联工作项测试共 **12/12** 通过。该验证不代表真实模型的评审质量或完整源码审计，也没有执行 GitHub 写操作。

另对 `Aias00/stream-agent` 进行了真实 GET 采集，收集 **1 个 Issue，0 个 PR**；快照保存在私有运行目录，未提交模型、未发送评论或修改仓库。真实 PR 数据采集仍以本地 HTTP fixture 为证据，不宣称已在该仓库实测真实 PR。采集使用有界证据并明确截断，当前没有 Webhook、多副本协调、自动修复、评论发送、合并或关闭操作。

此轮业务示例未修改 Java 生产逻辑；前一阶段全量 1,830 项记录不含新增场景测试，本轮结论以以上专项为准。运行实例未重启，工作项入口仍维持原部署状态；使用前需部署支持 V63 的版本并显式开启。默认不自动创建应用或签发 Key，配置示例须由管理员登记。

## 2026-11-02 持久工作项 P1 显式协调

新增 V63 工作项、持久输入、唯一当前归属、退回/转交、执行尝试、结构化报告、人工待办与回答、结束/续办/停止，以及管理员只读面板。工作项与 Task/Run 分离，显式派发复用原 v1 能力授权、配额、事务、Worker 唤醒和结果协议。新 work:* scope 不会自动授予既有应用或凭证，功能默认关闭。

定向验证：H2 + MySQL 8.4.13 的工作项、真实 HTTP/Worker（模拟模型）和 V62→V63 升级保留性 **21/21** 通过；关联应用 API 与业务租户专项先行 **50/50** 通过。覆盖私有幂等命名空间、六路并发只派发一次、跨业务作用域隐藏、转交后旧拥有者失去正文读取权、最终报告不可覆盖、人工回答不自动执行、停止取消、过期停止、期限收束与事务回滚。临时 MySQL 测试 schema 剩余为 0，容器及匿名卷已清理。

管理端浏览器回归 **83/83**、Node 回归 **33/33**、前端类型检查与构建通过，新增页面覆盖按需加载、分页及应用切换后清除旧详情。OpenAPI 的 10 处内部及主协议引用均可解析。

首次全量发现两项原有认证返回码问题：封禁或非成员身份在创建会话时先经过 Agent 筛选，错误返回 403。现先检查身份有效性、封禁和成员资格，再选择 Agent；身份失效保留 401，真实 Agent 权限不足仍为 403、仅有的 Agent 停用仍为 409。不把当前角色的权限裁剪结果替换原始身份快照。修复后会话、组织、跨角色认证、应用任务及工作项定向回归 **31/31** 通过。

最终 `mvn verify` **1,830 项，1,790 通过、40 环境相关跳过、0 失败 / 错误**，耗时 8 分 17 秒。全量使用 H2 与独立 Redis，MySQL 以以上专项记录为准；跳过未计为通过，测试 Redis 已停止。首次失败日志独立保留，没有用定向重跑覆盖全量结论。

候选 JAR `target/stream-agent-0.1.0-SNAPSHOT.jar` 的 SHA-256 为 `4989ce200021089ccd48b71f27c19ef5c900b7ba6cd5f059650aa011a7da5aab`。包内 15 个静态资源与源码及本次前端构建逐字节一致，V63 与源码一致，工作项类及默认关闭配置均存在；清除了旧构建残留的五个前端散列文件。私有证据为 `work-items-full-verify.log` / `.json`、`work-items-final-mysql-tests.log`、`work-items-identity-tests.log` 及浏览器/Node 构建日志。

本阶段没有调用真实模型、修改 Food/Interview 工程或开启运行实例的新入口。报告与 END 是可信业务后端判断，不代替 P2 的版本绑定审批与外部动作回执；主动订阅、自动调度和原生工作项事件流尚未实现。接口、状态及容量边界见[工作项指南](work-items.md)。

## 2026-10-30 检索策略目录选择

能力发布增加按应用选择已启用检索策略版本，支持应用分页、目录刷新和清除绑定。切换应用清空策略引用，按应用原文再次过滤目录响应，停用版本不提供选择。保留手填入口及服务端发布授权检查。16 项浏览器回归与前端构建通过，包含跨应用切换和停用版本过滤。本轮仅前端修改，后端测试沿用 V62 全量记录；打包使用 skipTests。

已备份并重启至 `20261030-021208-application-rag`，数据库仍 V62，SHA-256 `2520f8809799dfcb0c0cb5f10efc39124e32966998a25858f98514e0d5a8a06d`；本机及 Tailscale readiness / liveness 正常，38 份历史资料仍保留正文，两个业务后端健康。

## 2026-10-30 应用知识管理页面

接入应用页面新增知识库创建与修改、Agent 白名单、三种资料范围、文档导入删除、策略 JSON 发布、复制新版本及启停。切换资料范围会清除旧选择，写入携带当前库 revision；策略所属应用不能在页面越权修改，变更继续由管理员 Cookie / CSRF API 校验。删除与停用提供影响确认。

浏览器回归 12/12、前端类型检查及构建通过；本轮仅前端改动，后端沿用此前全量 1,812 项验证，打包使用 skipTests，没有将打包记为测试。已备份并重启至 `20261030-015343-application-rag`，数据库仍 V62，SHA-256 `9d56211648be2ba03452361ed7ab0ccac1c4ce55cf07340f4d131a29972bb9b0`。本机与 Tailscale 健康正常，38 份上下文资料仍保留正文，两个业务应用知识目录保持为空；未自动导入真实业务资料或改绑能力。

## 2026-10-30 应用知识库与版本化检索策略

V62 新增应用知识库、资料与分块、不可变检索策略版本、任务知识依赖表。资料按 APPLICATION / TENANT / SUBJECT 分区，先用应用及业务身份过滤，再在有界分块集合内做 BM25。业务身份通过摘要定位并精确比较原文，避免 MySQL collation 混淆大小写。管理员通过独立 Cookie / Origin / CSRF 管理资料和策略；业务任务沿用既有 API Key 和请求字段，不接受任意知识库或策略覆盖。

能力发布冻结完整策略，v1/v2、三种 v3 模式与展开子流程均保留绑定；旧无绑定定义的 JSON/hash 保持。父流程受理、子任务派生和执行会话门禁均检查实时授权。停用策略、收紧库授权或删除资料，在应用门禁内终止已绑定依赖的活动叶子 Run；删除按资料作用域过滤，父流程及已完成子结果保持既有恢复与复用语义。新策略版本或新增文档不取消已受理任务，实际检索使用当时可见资料并记录库版本。受理时保存依赖，执行时校验依赖完整性，查询由显式会话索引支持。

文档按标题、来源、正文及业务作用域对活跃记录去重；响应丢失后可用原 revision 重放完全相同输入。删除清正文和分块、保留有界墓碑，当前 revision 可以显式重导为新 ID。配额、revision、文档和索引处于同一事务；不改变原生知识权限和 `context_refs`。检索组件缺失或 RAG 总开关关闭时明确失败，最终上下文裁掉的引用也从来源映射移除。trace 包含应用检索策略 ID/版本，持久审计保存来源与摘要而不保存正文或查询。

第一批相关后端回归 **60/60** 通过；数据库、发布、真实 HTTP、上下文、身份和分布式部署专项 **50/50** 通过。最后增加依赖索引并减少实时授权的重复查询后，存储与上下文专项 **22/22** 通过，其中存储包含 H2 + MySQL 8.4.13 的 18 次数据库场景及 1 项配置校验，另有 3 项 H2 上下文边界。各轮存在重复用例，不合并为独立总数。MySQL 测试 schema、独立容器和匿名卷已清理。

真实 HTTP 模型 fixture 验证 v1/v2/v3 子任务实际携带授权资料、租户大小写和用户隔离、任务幂等不再次调用模型；模型已收到资料后停用策略，会取消上游响应、拒绝滞后输出及完成，并只发布一次公开终态。所有资料和模型响应均为合成内容，没有调用真实供应商。新增 Context 专项还覆盖组件缺失、总开关关闭及实际命中被最终预算裁空。发布表单浏览器回归 **14/14** 通过，前端类型检查、构建与许可证收集成功；四份 OpenAPI 的 **503** 个本地引用及路径参数校验通过。

首轮全量发现新增策略校验对旧执行能力探测使用的无绑定局部定义过严，导致 4 项旧测试错误。已恢复无绑定的构造器行为，同时保留策略引用与快照必须匹配的约束；相关兼容与发布回归 **26/26** 通过。首轮日志单独保留为 `application-rag-full-verify-initial.log` / `.json`。

最终全量 `mvn verify` 成功：**1,812 项，1,772 通过、40 环境相关跳过、0 失败 / 错误**，耗时 8 分 16 秒，独立 Redis 已停止。第二轮全量曾出现 SandboxApplicationHttpTest 6 项队列等待超时；同一代码单独重跑 7/7、最终全量 7/7 均通过，偶发超时原因尚未确定，原日志保留为 `application-rag-full-verify-second.log` / `.json`，不将重跑视为已定位根因。

中台已备份并升级至 **`20261030-005105-application-rag`**，数据库 **V62**，JAR SHA-256：`3419bfeb1f426cd7cbcd84d15cb9a0d8efd03bfd12bc8e3af08fe65db0f426ab`。本机和 Tailscale HTTPS readiness / liveness 均为 UP，原配置与启动参数保持；18 条历史任务结果与 SSE 终态、78 项业务检查和 14 项数据 / 配置保留检查通过，38 份资源元数据一致且仍保留正文。两个应用的新知识目录可读且为空，没有自动配置或改绑业务能力，没有新增真实模型任务。最终回执为 `application-rag-final-verification.json`，离线备份位于 `backups/pre-application-rag-20261030-005105`。

实现、配置示例和首版边界见[应用 RAG](application-rag.md)。本轮只实现托管词法检索；向量、重排、外部检索连接器、业务侧资料写入 API 以及完整知识管理页面尚未实现。策略冻结不等于资料快照，已送往模型的正文无法撤回，历史完成结果不因资料删除而重写。

## 2026-10-29 执行准备门禁与模型准入后的崩溃恢复

V61 为 Run 增加 `recovery_mode`。Worker 在打开模型预算、技能或执行扩展前先持久标记 PREPARING；只有纯文本、实际 Native 运行时及模型 / 工具 / 上下文链均声明可安全重放后才标记 REPLAYABLE。未进入执行准备的 UNSTARTED 任务仍可自动恢复；已有任何模型预留（包括摘要、旧 epoch 或尚未订阅请求）、工具记录、输出或未知准备状态时转 RECOVERY_REQUIRED，保留原现场与许可，不从头调用模型。模式变更均受 owner / epoch / 活跃租约校验，容量等待不能清除不安全的准备标记。

迁移将旧 RUNNING 与已领取过的旧 CREATED 标为 UNKNOWN；后续恢复或领取会保守隔离，真正未领取的旧队列仍可执行。应用 API 保持原任务 FAILED / task.failed，SDK 与业务端不自动创建新意图；原生显式重试创建新 Run，界面提示可能再次调用模型和计费。没有应用任务适配器或事件投影器的节点跳过应用终态处理；组件齐全但模型不兼容的节点仍优先处理原 task deadline，避免漏发公开终态。

相关既有回归 **71/71** 通过，新增 Worker 场景 **5/5** 通过：技能打开前门禁已提交、安全上下文可由另一 Worker 恢复、真实 ASR HTTP 在途禁止重跑、失去执行权后不调用扩展、异常清理阶段仍保留不安全门禁。单独的真实子 JVM 强杀测试 **1/1** 通过：同一 compatible HTTP fixture 重启后请求总数仍为 1，原任务进入 RECOVERY_REQUIRED，没有自动重排、输出或伪造完成。

最终持久化专项在 **H2 + MySQL 8.4.13 共 20/20** 通过，覆盖 V60→V61 迁移、模式事务和 fencing、全部模型历史阻断、许可与预留保留、独立事务准入 / 恢复竞争、缺失 API 投影器、原期限优先与唯一公开终态；API 期限专项另 **12/12** 通过。并发场景使用受控数据库时钟推进租约，不通过更新被外键锁住的 Run 来模拟时间。测试 schema、独立 MySQL 容器及匿名卷已清理。前端类型检查、构建与许可证收集成功。

最终全量 `mvn verify` 成功：**1,777 项，1,737 通过、40 环境相关跳过、0 失败 / 错误**，耗时 9 分 24 秒。全量使用 H2 和独立 Redis，MySQL 以以上专项证据为准；跳过未计作通过，测试 Redis 已停止。JAR 内 V61 迁移、持久客户端脚本及全部前端制品与当前构建一致，无旧版本前端散列文件混入。全量日志及回执为私有运行目录下的 `replay-guard-full-verify.log` / `.json`。

中台已备份并升级至 **`20261029-230715-replay-guard`**，数据库 **V61**，JAR SHA-256：`6351687aaddd4c765c9aa012a1231aaa7e491fc44d47b7dcbcce64f26752ede0`。原环境文件与启动参数已核对，共享模型容量治理和正文回收仍关闭；本机及 Tailscale HTTPS readiness / liveness 均为 UP。18 条 Interview / Food 历史任务的正式结果与 SSE 终态、78 项业务 API 检查和 14 项数据 / 配置保留检查全部通过，38 份历史上下文资源元数据一致且仍保留正文。没有创建新的真实模型任务，也没有重启两个业务后端。最终回执为 `replay-guard-final-verification.json`，离线备份位于 `backups/pre-replay-guard-20261029-230715`。

该能力阻止已知或未证明安全的整任务自动重放，不是模型 Token 检查点，也不保证供应商 exactly-once。扩展必须如实声明安全能力，模型与工具仍须先经过持久准入；显式新 Run 重试仍可能产生新的调用。原生会话恢复语义、应用映射及升级限制见[任务恢复](task-recovery.md)。

## 2026-10-29 共享模型容量持久等待

V60 在原 Run 保存最早领取时间、首次等待的绝对截止时间和等待次数。临时并发满额至少退避 1 秒，当前 RPM / TPM 耗尽等待持久窗口结束；单请求预留超过整个 TPM 立即失败。仅在首次请求尚未获准、没有历史模型预留 / 工具 / 输出 / 原始音频、且实际执行器及扩展调用链明确可重放时，才把原任务退回 `CREATED` / `QUEUED`。保持 task ID、幂等键及父工作流引用，关闭旧 attempt / stage 并提升 epoch；释放执行名额，保留 pending 配额。

等待期限取首次等待后 60 秒、原生成期限与 API 原 deadline 的最早值，重启或重新领取不延长。许可释放提交后发送提示，延后时间仍由数据库控制；独立有界超时维护不依赖本机模型配置是否可用。仍等待时到期返回 `MODEL_CAPACITY_WAIT_EXPIRED`，原 API deadline 已到则优先 `TASK_DEADLINE_EXCEEDED`；已获准执行的流继续受冻结的剩余生成预算约束。生命周期资源清理失败、自定义模型 / 上下文没有安全声明或已有摘要请求时均不重排。

首轮定向后端回归 **83/83** 通过；随后增加并发续租的最终 fence 回归，最终持久化专项在 **H2 + MySQL 8.4.13 共 30/30** 通过，HTTP / Worker / 重放安全专项 **29/29** 通过。后两组包含前轮用例，不应相加作独立测试总数。真实本地 HTTP fixture 证明拒绝时没有供应商请求或用量、同任务恢复后只调用一次、工具与摘要后不从头执行、取消撤权后不恢复、持续 SSE 也不能重置持久期限；所有请求使用合成内容，不访问真实模型。新增 Chromium 协议回归 **1/1** 通过，验证 `run.requeued` 和 IndexedDB 状态、事件游标原子提交，不触发重新提交。临时 MySQL 的测试 schema、容器与匿名卷已清理。

最终全量 `mvn verify` 成功：**1,762 项，1,722 通过、40 环境相关跳过、0 失败 / 错误**，耗时 9 分 36 秒。全量使用 H2 和独立 Redis，MySQL 以以上专项证据为准；环境跳过未计作通过，测试 Redis 已停止。全量日志及回执为私有运行目录下的 `capacity-wait-full-verify.log` / `.json`。

中台已备份并升级至 **`20261029-213019-capacity-wait`**，数据库 **V60**，JAR SHA-256：`8c8ab35e1fe58f6b6d5a020254085dccc64c84a05a0c3f8181f444b4faeea587`。共享容量治理仍关闭、正文回收仍关闭，原环境文件与启动参数已逐字节核对；本机和 Tailscale HTTPS readiness / liveness 均为 UP。18 条 Interview / Food 历史任务的正式结果与 SSE 终态、78 项业务 API 检查和 14 项数据 / 配置保留检查全部通过，38 份历史上下文资源正文及元数据保持。没有创建新的真实模型任务，也没有重启两个业务后端。最终回执为 `capacity-wait-final-verification.json`，离线备份位于 `backups/pre-capacity-wait-20261029-213019`。

实现及升级边界见[模型容量](model-capacity.md)。不增加配置或修改已持久化的容量策略正文；旧 Worker 不识别延后领取时间，部署时须统一升级。此保证只覆盖容量等待路径，不改变已有崩溃租约恢复规则。

## 2026-10-29 上下文资源正文生命周期

V59 为外部上下文资源增加正文回收时间和扫描水位。未绑定资源按上传时间计算可选 TTL；已绑定资源按上传时间与所有引用完成时间的最大值计算保留期。只有全部原 Run 为 `COMPLETED` / `FAILED` / `CANCELLED`、全部父工作流为这些状态或 `EXPIRED`，并且完成时间有效、Run 租约已结束时才可回收。`RECOVERY_REQUIRED`、人工等待、仍可派生节点的父流程、未知状态和缺失关联保留正文。

清理逐资源使用独立 READ COMMITTED 事务，按 tenant → client → resource 顺序获得非阻塞锁，锁后重新检查数据库时钟、绑定及状态。每批最多配置数量的候选，固定扫描截止时间避免被跳过的前缀因活跃后缀不断更新而永不回访。任务受理、工作流派生与清理共享应用租户门禁，多 Worker 不能重复回收或删除刚提交的引用。

回收只清空正文并记录 `deleted` / `purged_at`，保留资源 ID、摘要、大小、原任务引用和上传幂等回执。释放正文数量 / 字节配额，元数据 4096 / 1024 条上限继续生效。新增 `body_retained` / `purged_at` 元数据；已有任务结果仍可查询，同 key 上传仍返回原回执，新引用已回收资源返回 410。

两个保留期默认均为 0，不执行扫描；启用后默认 dry-run，只更新扫描水位和候选计数。定时任务限定 `worker` / `all`，指标只带 `mode` 标签；正文数和字节数仅在事务提交成功后计入回收指标。全部部署模板已透传配置，首次启用流程和边界见[上下文资源](context-resources.md#删除取消与保留)。

定向验证 **31/31 通过，0 失败 / 错误 / 跳过**，包含真实 MySQL 8.4.13 与 H2 的核心回收、租约、缺失引用、并发受理、多清理者、扫描回访、配额和 V58→V59 迁移；另外覆盖真实人工等待与回复派生、父工作流过期、实际 HTTP 和 Worker 角色隔离。部署配置测试 **17/17** 通过，包含两份 Compose 的实际渲染；三份 OpenAPI JSON 与本地引用检查通过。MySQL 验收使用独立临时容器，测试 schema 已清空，容器及其匿名卷已移除。

随后增加配置边界与真实 HTTP 元数据断言，最终全量 `mvn verify` 成功：**1,726 项，1,686 通过、40 环境相关跳过、0 失败 / 错误**，耗时 8 分 16 秒。该轮使用 H2 和独立 Redis，MySQL 专项以此前定向结果为准；音频维护 / 数据库恢复、部分 MySQL 并发及 Docker Sandbox 的环境跳过未计作通过。测试 Redis 已停止。

中台已备份并升级至 **`20261029-202010-context-retention`**，数据库 **V59**，JAR SHA-256：`128cadb2c76b92d05273d4b5afa88978495e2a8dae223f4f3a559308dafe7437`。两个保留期仍为 `0`、dry-run 为 `true`，六个清理计数均为零。38 份历史资源原元数据一致且全部保留正文；18 条 Interview / Food 历史任务的正式结果与 SSE 终态、78 项业务 API 检查和 14 项数据 / 配置保留检查全部通过。本机及 Tailscale HTTPS readiness / liveness 均正常，两个业务后端健康；本轮没有创建真实模型任务或清理真实资料。

全量日志及回执为私有运行目录下的 `context-retention-full-verify.log` / `.json`、`context-retention-final-verification.json`；升级前离线数据库与配置备份位于 `backups/pre-context-retention-20261029-202010`。此实现不回收资源墓碑、任务结果、模型供应商留存或历史备份，也不保证数据库文件立即缩小。

## 2026-10-29 Java 与 TypeScript SDK 及业务接入

新增独立 Java 21 SDK `org.streamagent:stream-agent-java-sdk:0.1.0` 与 Node.js 服务端 SDK `@stream-agent/client@0.1.0`，均无运行时第三方依赖，不进入中台服务的依赖树。实现 v1 任务 / 结果绑定、固定版本及 Schema 摘要校验、有界 HTTP/SSE、显式业务身份和持久操作适配。Java 通过宿主 `JsonCodec` 与 `OperationStore` 组合现有调度；TypeScript 提供 `ensureTask` / `observe`。详见 [SDK 边界与使用](../sdk/README.md)。

Interview 的实际 HTTP/SSE、任务回执、恢复判定和结果提交接入 Java SDK，保留 JPA journal、owner 校验、短事务和原事件表。Food 的派发及流消费接入 TypeScript SDK，保留 Prisma 事务、家庭权限、Worker 租约与 fencing。未知提交使用原 key，已知任务只恢复原 task；SSE 回调提交成功后才推进持久游标。API Key 轮换不改变业务意图，历史应用级身份不因新配置自动切换为业务租户身份。末尾带 `/` 的合法 origin 可兼容恢复，不接受不同主机、业务路径或 URL 规范化隐藏的路径。

业务仓库保存固定 JAR / npm tarball、源文件摘要及制品校验和；默认构建不依赖相邻 checkout、绝对路径或 `mavenLocal()`。打包先清理并重建，核对前后源文件一致；两套制品重复构建字节相同。新增独立 SDK CI job，使用 Java 21 / Node 22；本机 TypeScript 实际运行环境为 Node 24，未将尚未运行的远端 CI 计作通过。

验证结果：

- 两端均执行同一份 **48 项**共享协议用例，包括 task/result 绑定、恢复动作、UTF-8/SSE、事务提交失败、410 和取消。另有网络、路径、身份及存储适配边界回归；Java **57/57**、TypeScript **61/61** 全部通过。
- Interview 全量 `:app:test :app:bootJar`：**653 项，603 通过、50 环境相关跳过、0 失败 / 错误**。新增真实 JPA adapter 回归验证原 key、task、owner、游标和锁后刷新。业务 JAR 中的 SDK 与 vendor 字节相同。
- Food 工作区类型检查、API / Web / 小程序构建通过；最终固定包在独立临时 PostgreSQL 上运行完整测试，**35/35 通过，0 跳过**。包含真实子进程中断恢复、跨实例通知重连、撤权、旧能力版本与旧身份恢复、非法结果拒绝。修复了 SDK 接入后两类错误提示丢失原断开 / 关联错误语义的问题，保留原测试断言。
- 最终制品只读调用本机中台：Interview **17 条**、Food **1 条**历史任务的任务绑定、正式结果和 SSE 终态全部通过；Interview 另有 **78 项**业务 API 检查通过，涵盖账号隔离、进度、历史报告及创建意图。升级前后 **14 项**数据与配置保留检查通过，业务行、应用授权、能力与任务记录保持。

Interview 后端已备份并重启为 JAR `605df0038fdf25df09a86fb861e9ad49b511969b04e7c91d22b64e794365d6cf`，Food 仅重启 API；两者与中台健康检查均为 200。中台继续使用 `20261029-173103-review-fixes`，本轮无数据库迁移、能力重新发布或新模型任务，Food 网站未启动。临时测试 PostgreSQL 已停止。

Java SDK JAR SHA-256：`0f7b2ae72d6b1750b92bc6b5cf05630427e2e879d8138d36039d2ea58f59257d`；TypeScript tarball SHA-256：`6f6117ef8199ed6fa827b8d1c7f8f44b027f61fd2168f08ebe3fa82f04e42540`。本机测试日志为 `/tmp/interview-sdk-full.log`、`/tmp/stream-agent-typescript-sdk-tests.log` 和 `/Volumes/data/.stream-agent-runtime/sdk-food-full-tests.log`；只读验收及保留检查回执位于同一私有运行目录。制品尚未发布公共仓库；SDK 首版不包含 v2/v3、WebSocket、Webhook 或自动业务 ACK。

## 2026-10-29 Worker 路由准入、任务时钟与 RPC 就绪修复

API Worker 在列出候选、领取和恢复过期租约前，使用任务冻结的 `modelBinding` 解析本节点模型配置。缺少命名路由、路由停用、空或非法端点、协议不兼容时，该节点不领取、不推进执行 epoch，也不将任务标记失败；具备相应配置的 Worker 可继续领取和恢复。检查仅解析本地配置，不探测上游模型。Gateway 仍可加载不含执行端点的路由元数据；默认路由必须启用兼容模型模式并提供有效端点才能执行。

API 内部服务身份的到期时间来自数据库创建的任务期限，`bind`、`readIdentity`、`allowsAgent` 和 `requireCaller` 现统一用数据库时间判断，不再受 Worker / Gateway JVM 时钟领先或落后的影响。普通 JWT 和本地登录身份保留原到期语义；现有应用授权、任务期限、续租和结果写入 fencing 继续生效。

Gateway readiness 改为调用带内部鉴权的标准 gRPC `Health/Check`，指定 SessionService，并复用 service key / mTLS。500ms 总期限内允许冷连接或 IDLE 通道建立连接；错密钥、未实现 Health、服务未就绪、不可达或超时均为 DOWN。探针不创建业务会话，Runtime 启动后发布 SERVING、关闭前撤销。分角色升级须先升级全部 Runtime，再升级 Gateway；一次探针只验证实际选中的后端，见[分布式部署](distributed-deployment.md)。

本轮定向验证 **92 项全部通过，0 失败 / 错误 / 跳过**，分为两次独立运行：

- 路由及身份时钟相关 10 个测试类 **83/83**：`WorkerModelRouteEligibilityTest` 在共享隔离 H2 上配置两个独立 Worker，覆盖 v1/v2 的缺路由、空端点、停用和非法端点，验证不可执行节点不消耗领取 / 恢复机会，正确节点可接手并完成；`ApiServiceIdentityClockTest` 覆盖数据库相对 JVM 领先 / 落后 5 分钟、v2 一秒期限、到期前续租及到期后拒绝迟到结果，另验证普通身份仍依 JVM 时间到期。相关模型配置、权限、恢复、应用任务及登录回归一并通过。
- RPC 健康及启动资源清理 **9/9**：`GrpcHealthTest` 覆盖冷连接、IDLE、服务状态变化、断开、错误 / 缺少凭据、旧 Runtime、挂起响应的期限及 Worker 无 RPC 依赖；`GrpcStartupCleanupTest` 验证端口冲突、TLS 配置错误和非法远程绑定的资源清理。

验证使用 Java 21、`-Dgrpc.codegen.version=1.78.0 -Dfrontend.skip=true`；路由与时钟运行显式移除 `MYSQL_TEST_URL`，日志为 `/tmp/stream-worker-route-clock-tests.log`。定向用例使用隔离数据库，不访问真实模型；不将其视为目标环境容量验收。随后中台全量 `mvn verify` 通过：**1,712 项，1,670 通过、42 跳过、0 失败/错误**。跳过项为 MySQL、Docker Sandbox 及需显式 Redis 测试端口的用例，未计作通过。

### Interview 并发状态与评估恢复

Interview 的进度及创建意图在行锁后刷新 JPA 实体，防止迟到请求回退已交卷状态或复活已删除会话。新增 owner 授权的创建意图与持久进度 GET；复制创建链接恢复原参数，提交响应失败时先核对数据库进度，错误可见且不添加重复成功气泡。异步回调按组件存活和请求代次隔离，旧会话响应不能跳转新页面。

交卷和评估意图同事务提交；Redis Stream 作为通知，由数据库扫描补投。评估使用 attempt、租约及续租，报告和完成态原子提交；过期 attempt / 已删除资源不能回写。报告 GET 改为纯持久读取，历史失败不自动重做。完整语义与新迁移见 Interview 的 `docs/stream-agent-integration.md`。

Interview 全量 `:app:test :app:bootJar` 通过：**650 项，601 通过、49 既有跳过、0 失败/错误**；前端构建及最新 **21/21** mocked-HTTP 浏览器用例通过，覆盖原文字/SSE入口、创建恢复、未知提交核对和跨页面迟到响应。新增真实 H2/JPA 与消费模板测试覆盖 OSIV 竞争、进程重启等价恢复、通知失败、重复领取、续租丢失取消和终态保护。现有 PostgreSQL 副本执行 V20261103 后，旧业务列逐行相同；副本已删除。

### 本地部署与只读验收

中台已更新至 `20261029-173103-review-fixes`，SHA-256 `7af2ca1220d03d88d8412fca0d5820ef16004cf5aa612438899a937b72f9ac38`，数据库仍为 V58。停止空闲实例后已校验离线数据库备份，位于运行目录 `backups/pre-review-fixes-20261029-173103`。Interview 后端 SHA-256 `3d9f1346b6bf96b2700b825b7253bfd174f6e3e21c48dbf7ac90489f89ca97c5`，数据库迁移至 V20261103，备份位于业务 `.local/backups/pre-review-fixes-20261029-172208`；前后端均重启。

部署后 **79/79** 真实接口及数据核对通过：两个现有账号恢复各自冻结意图、持久答案/进度和报告，拒绝跨 owner 读取；相同原始 requestId 仍按账号命名空间区分。5 场面试、30 条答案、24 条 operation、2,255 条业务事件及已有材料保持不变。中台历史能力、任务、配额及授权保持一致（授权集合按集合语义比较）。中台本地/HTTPS、Interview 前后端和 Food 健康检查均返回 200。没有创建模型任务、重发能力或调整应用密钥。本轮验证故障恢复机制及升级兼容，不新增真实模型中断/容量验收结论。

测试及部署回执在中台私有运行目录的 `review-fixes-{full-verify,deployment,live-verification}.json`，Interview 的 `.local/runtime/review-fixes-{full-verify,migration-check,deployment}.json`；浏览器日志为业务 `.local/runtime/frontend-recovery-final.log`。服务账号和业务数据不写入仓库。

## 2026-10-29 简历结果契约与版本恢复修复

此前简历输出把评分维度“结构、表达”用于建议分类，触发原 Schema 的 `RESULT_SCHEMA_INVALID`。完整嵌套 Schema 已传到模型，未发现传输裁剪；业务提示词未明确区分评分维度和建议分类。中台为新发布定义补入通用规则：enum/const 按原值选取，核对必填项、额外字段和数值/文本/数组边界。没有扁平化条件 Schema，也没有启用供应商 `response_format` 或自动重做任务。

Interview 使用独立 Agent 发布 `interview.resume.analyze@2`，明确四种建议分类及归类规则。结果 Schema 与摘要均保持原值，非法“结构/表达”仍被拒绝。原七份 `@1` 制品与远端定义保留，应用只增加 `@2` 授权，API Key、配额及其他客户端配置保持。客户端按精确 catalog 路径加载各版本契约，在 journal 行锁内选择已有冻结版本或新操作的首选版本；原输入摘要算法、身份、材料回执和幂等键保持，涵盖已完成、失败、运行中和提交结果未知场景。其余六类能力仍使用 `@1`。

中台全量 `verify` **1,691 项：1,649 通过、42 跳过、0 失败/错误**；跳过为 MySQL 35、Docker Sandbox 5、需要指定隔离 Redis 的输出通知测试 2。新协议定向回归 40/40 通过，覆盖 v1/v2 嵌套中文枚举到实际 HTTP 模型请求、合法/非法枚举及 const/字段/数值边界、旧定义字节与 hash 保留及预算。Interview 全量 **636 项：587 通过、49 跳过、0 失败/错误**；Python 验收脚本 23/23 通过。脚本支持逐能力版本覆盖并保持旧参数和旧计划的版本语义，不以当前默认值解释旧验收记录。

中台已更新至 `20261029-094456-schema-contract`，JAR SHA-256 为 `6168fc7a93c18051a29accfca89e5468063ed2a21c60ec8111c36d471f8416f4`，无数据库迁移，仍为 V58。停止空闲实例后的数据库备份位于 `/Volumes/data/.stream-agent-runtime/backups/pre-schema-contract-20261029-094456`。重启前后全部历史发布定义及 Food/Interview 任务记录相同。Interview 后端 JAR 为 `b6cf73133228eaf562fb9244799772f959546c7d438979fef6cbc6acf6a2422e`，独立 PostgreSQL 备份为业务 `.local/backups/pre-resume-v2-20261029-094654`；仅将新简历首选版本设为 2，其余配置保持。发布回执为中台运行目录的 `resume-v2-publication.json`，测试与部署回执分别保存于两边私有运行目录。

原失败简历在同账号、同简历下显式推进至 generation 3，仅新建一个 `@2` 分析任务，现已 `COMPLETED` / `VALIDATED`；分类全部符合原枚举，原两个 `@1` 失败回执保持。另以 B 账号在自己的空间上传新材料，首次分析使用 `@2`，后续出题、两批评分及汇总继续使用 `@1`；新上传到报告共 6 个任务全部通过，12 份回答、首题后刷新恢复、报告展示与再次刷新一致性均通过。该新流程收到 959 条模型增量、626 次可见预览更新。两段合计 7 个任务，没有随机换 ID 重试或调整配额。

真实验收回执为业务 `.local/runtime/browser-resume-v2-reanalysis/report.json` 和 `.local/runtime/browser-new-resume-flow/browser-new-resume-20261029-01/report.json`。材料与答案为合成样本，仅用于协议和业务闭环验证；不把自然语言约束解释为供应商严格约束解码保证，最终 Schema 和业务校验仍决定能否进入业务结果。

## 2026-10-29 Interview 账号隔离与流式接入

本轮调整业务接入方，中台仍运行 V58 的 `20261029-042338-context-resources`，未重发能力、轮换应用密钥或打开 v2/v3。Interview 新增管理员预置本地账号、Cookie 会话、Origin/CSRF 校验和个人空间；资源按可信登录态中的 tenant/user 隔离。新中台调用声明 `workspace:<tenantId>` / `user:<userId>`，浏览器身份头不能覆盖它。历史 8 条操作显式归属既有账号，并保留原 `interview/interview-backend` 中台身份用于重放。

Interview 应用租户策略修订由 1 升为 2，允许登记 16 个租户、每租户 1 个主体。应用总额度保持未完成 8、运行 2、RPM 1000、日预留 100 万 Token、任务上限 300 秒；个人空间及主体分别受未完成 4、运行 1、RPM 300、日预留 25 万、月预留 775 万 Token 约束。该设置支持当前个人空间演示，不代表企业组织共享或 SSO 已接入。

上游任务事件通过 SSE 接收，完整事件和游标先提交业务数据库，再经已登录用户的 `/api/agent/events` 推送到浏览器。事件序号、重连快照、预览缓冲和慢连接限制均有边界。`task.completed` 与业务验收成功分开：固定 Schema 摘要及结果类型检查通过后才记录 `operation.completed` / `VALIDATED`；预览不写入题目、分数或报告。关闭浏览器流不会取消持久任务。当前未增加业务 ACK。

最终 Interview 后端全量回归 **609 项，560 通过、49 跳过、0 失败/错误**；前端构建、5 项预览解析测试、3 项浏览器交互测试和 17 项 Python 脚本测试通过。上游终态事件已经携带验过摘要的结果时直接消费，缺少结果或事件历史过期才查询原任务；原已完成任务只读重放 5/5 通过，没有发起新模型任务。后端已重启至不可变 JAR，SHA-256 为 `a4b0a40189f5eb5fa3a6a7a60444cbe355ca4a7715c243c24d7785e16b79f6e5`；独立 PostgreSQL 迁移至 `20261102`，部署前备份位于业务 `.local/backups/pre-account-sse-20261029-145800`。测试跳过项和真实模型失败均保留，不计作通过。

真实双账号验收共 47 项，46 项通过、1 项模型结果失败。通过项覆盖双向列表/详情/修改/删除/导出/引用权限、匿名和伪造身份、CSRF/Origin、SSE 操作与游标隔离、同文件分账号存储、同 requestId 跨账号独立及同账号幂等重放。B 账号仅新增两个任务：简历分析因 `RESULT_SCHEMA_INVALID` 失败；方向出题最终完成并通过结果校验。出题首次读取返回业务码 7003，使用原创建意图恢复成功，任务 ID 未增加；首次瞬态失败的精确原因未确认。私有证据为 `/Volumes/data/interview/.local/runtime/account-isolation-report.json`。

随后 A 账号浏览器创建在 `RESULT_COMMIT` 阶段复现失败。真实 JPA/OSIV 跨线程回归确定：SSE 已提交完成状态，但 HTTP 请求的行锁查询仍返回一阶缓存中的旧实体。业务适配器已为操作行、事件序号行增加锁后刷新，并刷新快照游标与预览；多事件跨线程完成后序号连续、结果验证落库的回归通过。保留现有 OSIV 以兼容业务 LAZY 读取，不扩大数据库事务覆盖外部模型调用。

真实 Chromium 已验证模型增量通过页面展示。新上传的简历及一次显式重新分析均因模型建议分类包含 Schema 未允许的“表达”等值失败，分别保留原任务，不自动换 ID 重做；该失败不能记录为“新上传到报告全链路通过”。前一次八任务成功基线仍见下节，与本轮新样本分开。

OSIV 修复部署后，浏览器用原创建意图恢复，复用原已完成的简历题任务，再执行方向出题、两批评分和汇总；总计严格为 5 个任务，全部 `COMPLETED` / `VALIDATED`。同一会话的 12 份回答、首题后刷新恢复、最终报告展示与再次刷新均通过；累计 637 条模型增量、371 次可见预览更新，包含修复前原任务的 43 条增量和 30 次更新。本次复用既有成功分析的简历，未重新分析上述失败样本。私有证据为业务 `.local/runtime/browser-existing-resume-flow/browser-existing-resume-20261029-01/`，不用于模型评分质量或容量结论。

Food 同轮固定兼容能力版本 2/3/4 的 Schema 摘要，版本 5 的结果结构尚不兼容，因此拒绝新任务配置；当前仍使用 `food.recipe.generate@4`。SSE 完成/快照及历史过期后的结果恢复使用同一固定摘要，并保留历史任务能力版本。隔离原生 PostgreSQL 上 33 项测试通过，API 类型检查与构建通过；Food API 已重启，未执行 seed，网站未启动。这不替代当前菜谱新生成的真实模型验收。

## 2026-10-29 V58 部署与面试业务真实联调

中台已升级至 `20261029-042338-context-resources`，运行 JAR 的 SHA-256 为 `c6dcb2df2432f42945a3688d2f8d2cfaed15c60a5697f9376d7a04df02c69458`。首次部署完成 V54→V58 迁移；主机重启后再次启动时确认 schema 已为 58，无重复迁移。仍仅运行统一实例 `127.0.0.1:18080` / `19090`；本机与既有 Tailscale HTTPS 的 liveness/readiness 均为 200/UP。

升级前离线备份位于 `/Volumes/data/.stream-agent-runtime/backups/pre-v58-20261029-042338`，重启恢复前再次校验数据库备份，位于 `backups/pre-restart-20261029-131211`。发布元数据仍由系统盘的 `~/Library/Application Support/stream-agent/current-release.json` 记录。运行目录的 `interview-publication.json` 和 `interview-integration-verification.json` 保存发布及本轮验证回执，凭据仅存在私有配置中。

独立 `interview` 应用已授予 `tasks:create/read`、`context:read/write`、`capabilities:read`，绑定 `interview` 租户与 `interview-backend` 主体。7 份固定 `@1` 制品的远端 Schema 摘要均与业务 manifest 一致，使用中台 `group/free-models` 路由和独立执行配置。原有 Food 客户端配置和 37 条历史任务逐字段保持不变。Interview Key 读取 Food 任务返回 404；错误租户/主体在本地单租户、单主体的登记额度门禁返回 `BUSINESS_TENANT_LIMITED` / `BUSINESS_SUBJECT_LIMITED`，合法身份仍返回 200。这项检查不能替代多租户已登记身份之间的行级隔离和容量测试。

业务独立 PostgreSQL `5434/interview`、Redis `6382`、RustFS `9100/9101` 健康，12 个 Flyway 迁移成功。业务后端 `8082` 与前端 `5176` 已启动，修复启动器缺少 pnpm 时使用本地 Node/Vite，并为实际前端 Origin 补充私有 CORS 配置。该环境使用单独的 `colima-interview`，未启动旧 default 虚拟机或改动 Food 服务。

使用合成简历和答案，通过真实业务 HTTP API 完成八个中台任务，覆盖全部七类已发布能力：

| 能力 | 本轮任务数 | 验证 |
|---|---:|---|
| `interview.resume.analyze` | 1 | 上传原文、分析状态、分项及总分一致 |
| `interview.questions.direction` | 2 | 独立方向面试及简历混合面试中的方向题 |
| `interview.questions.resume` | 1 | 简历题、追问、连续题号与父题关联 |
| `interview.evaluation.batch` | 1 | 六个持久回答、原始题号、评分及参考答案 |
| `interview.evaluation.summary` | 1 | 汇总反馈与按题评分计算的报告均分 |
| `interview.jd.extract` | 1 | 合法开放分类、唯一键、标签及优先级 |
| `interview.schedule.parse` | 1 | 实际走 AI 路径，日期、时间、第二轮及电话形式匹配 |

主流程 `demo-20261029` 的七个任务全部通过业务数据库的 `stream_agent_operations` 关联检查；日程单独一条同样完成关联。随后以 Interview 原 Key 逐条读取中台结果，八条均为 `VALIDATED`、固定版本和 Schema 摘要匹配。业务回执保存在 `/Volumes/data/interview/app/build/reports/interview-smoke/demo-20261029/{report,schedule-report}.json`，包含冻结操作和任务 ID；没有通过更换业务 ID 重试失败任务。

此前单独 JD 测试把 `categoryCatalog` 误当作封闭分类白名单，属于验收假设错误。已发布协议及原业务语义允许合法新分类，只有服务器参考文件路径受可信映射限制。补充 Gateway/Skill 的 12 项 Java 回归和 16 项 Python 烟测回归通过；历史 JD 结果按正确契约复核通过，未覆盖或重新发布 `@1`。

真实 Chromium 对当前 5176 的模拟面试、历史记录、简历页面和创建弹窗完成只读验收，16 次页面 API 均 HTTP 200 / 业务码 200，JS、控制台和网络错误为 0。未在浏览器中再提交模型任务；证据位于业务 `.local/runtime/browser-review/`。

八个任务全部完成后，仅重启 Interview 后端，再用原始请求正文和 `requestId` 回放方向、简历两次创建请求，均返回原会话及原六道题。简历会话的六条回答、已完成评分和反馈保持一致；业务操作仍为八条，所有任务 ID 不变。证据为业务 `.local/runtime/restart-idempotency-report.json`。这验证完成后重启的幂等回放，不包含任务执行中断或提交结果未知时的故障恢复。

本次结论仅为本机文字业务闭环及持久关联通过，不是模型质量、延迟分位数或生产容量基准。此历史基线执行时，页面仍使用业务 HTTP 等待与查询，尚未接入 SSE 流式呈现和本地账号；后续实现及验证见上节。企业 SSO、实时语音和知识库迁移仍属于后续范围。下节保留代码阶段的测试记录，其“未部署”描述对应当时状态，不代表当前运行情况。

## 2026-10-29 外部上下文资源与独立面试业务接入

中台新增 V58 [受授权上下文资源](context-resources.md)：应用通过固定协议上传不可变文本，以有序 `context_refs` 绑定 v1/v2/v3 任务。所有权精确到应用、业务租户、主体；版本与 SHA-256 在接收时冻结，已接收任务在资源软删除后仍能完成。短 `input` 的 4,000 UTF-16 长度限制保持不变。材料数量、字符、UTF-8 字节及应用/主体存储配额分别限制；没有新增任意 URL/文件读取，也没有放开原生 Session、知识库、Skill 或 Memory 权限。

新业务位于独立 `/Volumes/data/interview`，从参考工程复制 Git 历史并保留许可。面试提示词、Schema、题目分配、回答和报告逻辑留在业务工程，中台没有新增面试领域 Controller 或表。7 套固定能力使用当前中台的真实 `previewPublication/register` 路径在隔离 H2 中发布并回读，全部 Schema 摘要一致；本地假模型 SSE 的 HTTP → Worker → VALIDATED 结果闭环通过，材料正文/名称注入、短输入不变、元数据审计及幂等回放均符合契约。该结果证明协议兼容，不代表真实模型质量或目标中台已经发布。

新增资源 Java 回归 **10/10 通过**。使用独立临时 Redis 执行中台全量 `verify`：**1,687 项，1,647 通过、40 跳过、0 失败/错误**。跳过项仍为 MySQL 35 和 Docker Sandbox 5；V58 本轮验证 H2，未做目标 MySQL 迁移或容量压测。Nginx/部署配置测试 **16/16**、三份 OpenAPI 本地引用检查、管理前端类型检查及构建通过；后台客户端表单可单独授予 `context:read/write`，默认不勾选。

最终 JAR 为 `target/stream-agent-0.1.0-SNAPSHOT.jar`，SHA-256 `c6dcb2df2432f42945a3688d2f8d2cfaed15c60a5697f9376d7a04df02c69458`。663 个编译 class、V58 迁移和本轮重建的全部前端产物与包内字节一致。证据：`/tmp/stream-agent-context-resources-full-verify.log`、`/tmp/stream-agent-context-resources-results.json`、`/tmp/interview-capability-compatibility-report.json`；跨工程临时复现入口为 `/tmp/run-interview-capability-compatibility.sh`。

独立面试前端完成构建与 Chromium 两项交互回归，覆盖创建、逐题回答、刷新恢复、完成及未迁移入口关闭。业务后端的配置、凭据、启动与验收边界见其 `README.md` 和 `docs/stream-agent-integration.md`。本轮未部署/重启现有中台或 Food，未写入实际业务数据库、未在目标中台发布能力、未提交或推送；参考目录未修改。

## 2026-10-29 参考工程能力整合与回归

本轮将参考工程中的可复用机制接入现有权限、执行与预算体系：

- [质量评测](quality-evaluation.md)：6 份合成文档、20 条 dev / holdout 样本、证据覆盖与拒答统计、JSON / Markdown 报告及版本比较。保留旧评测入口；在线检索和离线导入分别标记，合成样本不作为真实模型效果结论。
- [Skill 内容包](skill-packages.md)：manifest、主指引、按有效问题匹配的参考资料、启动快照与实际内容哈希；保留原有 catalog、权限过滤和撤权语义。macOS 使用受控只读目录兼容路径。当前外部应用没有 `skill:*` 授权与发布绑定，不宣称 Food 任务自动使用这些内容。
- [增量摘要](conversation-summaries.md)：V56 持久化同 Session 摘要、覆盖游标与来源；默认关闭，零历史任务不启用。为主生成保留预算与时间，输入同时服从字符和真实模型请求字节估值；超长输入先缩批、再显式截断并累计审计标志。摘要失败不推进游标，取消 / 失权 / 过期仍遵守原执行契约。
- [知识索引版本](knowledge-indexing.md)：V57 原文、revision、索引参数版本、UTF-8 文本 / Markdown 导入、CAS 替换和原子重建，命中携带实际版本。保留旧引用及可验证的旧文档恢复；未增加 PDF / Office 解析、Embedding 或异步索引队列。
- [批量执行](batch-execution.md)：v1 客户端逐项保存幂等键、任务 ID 和结果，支持有限并发与中断续跑；失败终态不自动重做。独立可选 `result.items@1` 验收固定 ID、数量和状态一致性，默认 allowlist 不变；没有新增服务端批次协议或自动业务写入。

新增 Java 回归 **64 项**：内容包 32、知识版本 10、增量摘要 11、辅助预算 4、逐项结果验收 7。使用隔离 Redis 执行后端全量 `verify`，最初 **1,676 项**发现两个旧夹具不再匹配当前实现：MCP 撤权用例假设固定检查次数，V19 升级用例在升级前调用了依赖 V57 字段的新知识服务。分别改为在真实握手完成后撤权、按旧表结构准备数据再升级验证。最后定向 `verify` **54/54 通过**，包含上述修复、摘要累计截断标记和逐项验收的有界权限复核优化，并完成打包。

全量加定向补跑后，各测试类最终报告合计 **1,677 项，1,637 通过、40 跳过、0 失败 / 错误**。40 项为 MySQL 35、Docker Sandbox 5；本轮数据库新增用例运行 H2，不代表已完成 MySQL 迁移、目标容量或真实供应商质量验收。未修改前端，构建复用已有前端产物。

Python 评测 **21/21**、批量客户端 **18/18**；部署配置 **16/16**（包含真实 Compose 配置渲染）、Kubernetes 路由 **10/10**、预算 **5/5** 通过。这些测试没有调用当前运行服务或真实模型。包边界检查覆盖 242 个生产 Java 源文件；使用文档本地文件链接及新增 / 修改文件空白检查通过。

JAR 为 `target/stream-agent-0.1.0-SNAPSHOT.jar`，SHA-256：`f39daf2379ea312e101c946b6d953207e53e8ff55c0d509ebf5fe92b67078edb`。658 个 class 与最终编译产物一致，V56 / V57 迁移与源码一致。日志及合计：`/tmp/stream-agent-interview-integration-verify.log`、`/tmp/stream-agent-interview-integration-final.log`、`/tmp/stream-agent-interview-integration-results.json`；批量日志为 `/tmp/stream-agent-interview-batch-tests.log`。

本轮未修改 Food、参考工程、实际数据库或运行配置，未部署、重启、提交或推送。最近确认运行发布仍为下文 V54；新增数据库结构和开关尚未应用到该实例。

## 2026-10-28 架构 review 四项缺陷修复

- Worker 在领取前检查共享模型策略。配置不一致或检查失败时保留排队任务的状态 / epoch，由健康副本领取；暂停后至少间隔 1 秒重试，恢复检查成功前不继续推进候选游标。已有执行的续租、协调和清理保持运行，实际模型准入仍再次复核策略。
- 根 Compose、分布式 Compose、Kubernetes ConfigMap 及两份环境示例补齐 7 个 V55 容量变量，默认关闭；持久策略变更仍需维护窗口，环境变量不会覆盖已有策略。
- MCP 初始化锁等待、握手、目录及调用共享原始截止时间；等待期间检查执行取消，过期等待者不会在解锁后补发请求。保留 404 当前调用失败、后续调用重新初始化及关闭会话语义。
- 工具许可观测改为尽力记录。指标失败不再丢失已提交许可，不替换原始拒绝或数据库释放错误；释放失败后仍可用原 token 重试。

新增 Java 回归 **18 项**：`WorkerModelAdmissionTest` 6 项、`McpDeadlineTest` 8 项、`ToolConcurrencyTest` 4 项。使用真实本地 HTTP、H2 和隔离 Redis，最终定向 `verify` **167/167 通过，0 失败 / 错误 / 跳过**，覆盖全部 `Worker*Test`、`ModelCapacity*Test`、共享模型 HTTP、MCP 和工具并发。初次执行发现关闭测试的旧 mock 预期需允许领取前检查，同时 Redis 缺少本机工具路径；更新断言并配置隔离测试 Redis 后完成上述回归。未重复执行后端全量；本轮未运行 MySQL、Docker Sandbox 或容量压测。

部署配置测试 **16/16 通过**，包含真实 `docker compose config` 渲染；Kubernetes 路由 **10/10**、预算 **5/5**，4 套 Kustomize 渲染后的路由、预算、容量默认值及凭证角色边界检查通过。这些为离线配置检查，未连接集群或启动容器。包边界检查（235 个 Java 源文件）、修改文档本地文件链接与空白检查通过。README 与架构 / 部署文档已区分源码能力、当前 V54 发布和历史验收。

已完成 JAR 打包，SHA-256 为 `9db9f29f02d3fa323443424369bb5338489b78bfbfa3bb42cf49a30f9b83e380`，修改的四个主类与编译产物一致；前端未改动，构建复用已有前端产物。日志和摘要：`/tmp/stream-agent-review-fixes-verify.log`、`/tmp/stream-agent-review-fixes-artifact.json`。本轮未修改 Food、实际数据库或运行配置，未部署、重启、提交或推送；运行服务仍为下文 V54 发布。

## 2026-10-28 V55 模型路由共享容量代码回归

在已有应用、业务租户及用户额度之上，补充真实 chat 的共享并发、固定分钟 RPM 与 TPM 预留。默认和命名路由通过显式 bucket 汇总，多个 Worker 使用同一持久策略及许可；策略漂移包含开关和 route→bucket 映射。预算与准入同事务提交，拒绝已有外层事务，数据库失败不降级。每轮关闭流后释放许可，再执行工具；取消、绝对截止、未订阅和重复订阅均有保护。容量失败通过任务查询和持久失败事件的 `MODEL_CAPACITY_*` 错误码返回。ASR/TTS 不在本轮范围，配置和维护要求见[模型容量](model-capacity.md)。

新增 **44 项**回归：`ModelCapacityTest` 12、`ModelCapacitySettingsTest` 16、`ModelCapacityHealthTest` 2、`SharedModelCapacityHttpTest` 9、`ModelCapacityFailurePublicationTest` 4、`ModelCapacityMigrationTest` 1。覆盖两个治理实例共享数据库、同桶多路由、独立桶、并发争抢、分钟与 Token 边界、回滚、配置漂移、旧许可释放、观测失败、HTTP 取消和装配竞态、工具轮间释放、任务失败投影及 V54→V55 历史数据保留。

使用隔离 Redis 执行后端全量 `mvn -Dgrpc.codegen.version=1.78.0 -Dfrontend.skip=true verify`，执行 **1,595 项**。发现普通 Worker 异常误走新增失败方法，影响 3 个既有故障处理回归；修复为仅容量异常使用新方法后，补跑全部 `Worker*Test`、`ModelCapacity*Test`、共享模型 HTTP 与既有工具/传输集成，**140/140 通过**并完成 JAR 打包。各测试类最终报告合计 **1,555 通过、40 跳过、0 失败/错误**；这是全量执行加修复后定向补跑的结果。40 项跳过为 MySQL 35、Docker Sandbox 5；新增数据库用例本轮只执行 H2，不代表 MySQL 或目标容量验收。前端未改动，构建复用已有前端产物。

包边界检查、文档本地链接和空白检查通过。JAR 已确认包含 V55 迁移与模型容量组件，迁移内容与源码一致；SHA-256 为 `abee0b94792797e7c3fc6f518b5dde23d0462684ce22b8ac96a68968b3b7711b`。日志与汇总：`/tmp/stream-agent-model-capacity-verify.log`、`/tmp/stream-agent-model-capacity-final.log`、`/tmp/stream-agent-model-capacity-results.json`。

本轮未修改 Food、生产数据库或运行配置，未重启服务。Agent 与 Food 直连健康检查正常，当前运行包仍为下文 V54 发布。新增容量治理默认关闭；部署 V55 后必须核对共享策略并统一升级 Worker，才能启用并声称额度跨实例生效。

## 2026-10-28 V54 与 Food 业务租户接入部署

按用户授权完成中台、Food API、网站和本地 PostgreSQL 重启。此前 `/Volumes/data` 一度被 macOS 系统访问策略拒绝，内核日志包含 Node 和 PostgreSQL 的 `deny file-read-data`，而卷挂载和普通目录权限正常；访问随后恢复，未修改系统授权或目录权限。具体触发原因尚未确定。

停止业务服务后，离线备份 Food PostgreSQL 至 `/Volumes/data/food/.local/backups/pre-business-tenants-offline-20261028-190855`；中台数据库、音频、配置及旧发布元数据备份至 `/Users/aias/Library/Application Support/stream-agent/backups/pre-business-tenants-20261028-190855`。目录 0700、文件 0600，保留原 API Key 与旧发布包。未执行 Food seed。

中台发布 `/Users/aias/Library/Application Support/stream-agent/releases/20261028-190855-business-tenants/stream-agent.jar`，SHA-256 `31c79c16e8aed926603522f49ee2fe73dedc27fcc173bf4ba4ccbb146c65cdbe`，PID `76825`；启动迁移 V51→V52→V53→V54 成功。仍为单个统一实例，HTTP/gRPC 为 `127.0.0.1:18080` / `127.0.0.1:19090`，旧 18081/19091 无监听。Food 已应用 `202610280003_agent_business_tenancy`，API 管理进程 PID `80444`、网站 PID `80445`，PostgreSQL PID `76814`。

`food-development` 业务租户策略已启用且 `required=true`，Food 已设置 `STREAM_AGENT_BUSINESS_TENANCY_ENABLED=true`。应用总额继续为未完成 16 / 运行 4 / RPM 120 / 日预留 100 万；家庭为未完成 8 / 运行 2 / RPM 60 / 日预留 25 万，家庭内用户为未完成 4 / 运行 1 / RPM 30 / 日预留 10 万。切换前没有未完成任务，3 条 Food 历史记录保持双空 legacy 身份，不回填。

本机与 Tailscale HTTPS readiness/liveness、Food API、Tailscale 网站与其 API 代理均返回 200。原 Key 可读取全部 37 条历史中台任务；Food 3 条历史结果仍为 2 个 `VALIDATED`、1 个预期失败。通过公开 HTTPS 重放 108 条历史 SSE 事件；WSS 收到 109 帧、终态后 1000 正常关闭。成对业务头访问能力目录成功，缺一个头返回 400，带新身份读取旧 legacy 任务返回 404，而原无头访问仍成功。Food 实际客户端模块的身份透传及历史快照访问通过；本轮未创建新模型任务，不作为新菜谱生成到草稿保存的全链路验收。

完整验证记录保存于两边备份目录的 `verification.json`；中台当前发布元数据已更新。

## 2026-10-28 应用内业务租户、用户配额与 Food 适配

V54 增加应用内业务租户政策、租户与用户登记、Session 身份绑定、日/月预留账本，并给工作流和委派持久绑定两级身份。应用原有总额度保留，子级准入、Worker 执行、请求频率与模型预算同时受限。公共 v1/v2/v3 HTTP、SSE、WebSocket、ACK、人工回复和委派操作严格校验冻结身份；后台支持 CAS 配置。协议、限制与协调升级步骤见[应用内业务租户](application-business-tenants.md)。

- `ApplicationTenantsTest`：默认关闭/required 与 legacy 兼容、大小写精确隔离、不可重绑、并发准入、两个 DurableStore 争抢三级名额、容量释放、批量候选过滤、跨 Key RPM、预算失败三层整体回滚、登记数量限制；另提供 MySQL RR 旧快照专项回归。
- `ApplicationBusinessScopeHttpTest`：v1/v2 任务和 v2/v3 父派生、私有身份隔离、同幂等键跨身份互不冲突、legacy 双向不可见、SSE/WS/ACK、人工回复及回执、关闭新建后已接受流程继续、scoped 委派正向执行与跨身份拒绝。
- `ApplicationTenantsMigrationTest`：V53→V54 既有任务、结果、幂等和委派记录逐字段保留；不从历史业务字段或 subject 推断归属，新增 scope 为空，重复迁移无变更。
- 管理 HTTP 回归验证身份、CSRF、严格类型、未知字段及 CAS；前端新增 4 项真实浏览器回归，完整后台套件 **76/76**，TypeScript 和生产构建通过。
- Food 增加 `AiAttempt` 身份快照和成对数据库约束，创建、SSE 重连、历史过期后的查询与结果恢复都复用快照。隔离 `food_test` PostgreSQL 上完整 **24/24** 通过，API 类型检查通过；默认开关关闭，未修改实际运行配置或业务数据库。

Java 全量执行 **1,551 项**。初次执行中 5 个 Redis 用例因测试进程未包含本机工具路径报错，修正测试环境后与最终协议/迁移回归一并补跑 **12/12**；另使用独立临时 Redis 补跑通知测试 **2/2**。当前各测试类最终报告汇总 **1,511 通过、40 跳过、0 失败/错误**；这是全量执行加定向补跑的结果。40 项跳过为 MySQL（35）及 Docker Sandbox（5），不代表真实 MySQL 多实例或目标容量已验收。最后两次定向 `verify` 均成功并完成打包。

日志：`/tmp/stream-agent-business-tenants-verify.log`、`/tmp/stream-agent-business-tenants-final.log`、`/tmp/stream-agent-business-tenants-redis-notifications.log`、`/tmp/stream-agent-business-tenants-admin-tests.log`。JAR 与编译目录、前端产物逐文件校验一致，包含 V54；明细及 SHA-256 见 `/tmp/stream-agent-business-tenants-artifact.json`。包边界、修改文档中的本地链接、OpenAPI JSON 内部引用及空白检查通过。

本轮完成代码和构建，尚未重启或部署两边服务。启用必须统一升级中台角色，随后迁移 Food 并开启 `STREAM_AGENT_BUSINESS_TENANCY_ENABLED`；旧无头任务及模糊提交重试处理完之后，再要求新任务必带身份。业务头由受信后端声明，Food 仍负责成员权限；本轮不提供每家庭的独立工具/流连接额度、CPU/内存硬隔离或供应商级 RPM/TPM 限流。

## 2026-10-28 多任务并发上下文与消息隔离

本轮补齐此前缺少的组合并发回归，并明确 `LifecycleProcessor` / 工具 `Invoker` 的共享实例、只读参数、调用局部状态、异步上下文与取消清理契约。机制、接入约束及执行入口见[并发隔离](concurrency-isolation.md)。本轮没有修改生产执行逻辑，也没有新增数据库迁移、修改 Food、重启或部署服务。

- `ConcurrentTaskIsolationHttpTest`：24 个真实 v2 HTTP 工具任务跨 6 个应用共用同一 Agent / 模型 / 工具。8 个 Worker 槽位在实际上游 SSE 门闩处重叠，至少 4 个工具调用同时进入；首轮响应内验证分片交错。每个运行故意收到同一个上游 tool-call ID，但持久工具调用 ID、Session、Run 和结果独立。
- 24 条公共 SSE 均在首次预览后断开，再按各自 Last-Event-ID 重连；合并后逐项比较持久日志的 ID、事件类型及完整 JSON，包括无 ID 快照在内的所有帧均检查外来任务标记。模型请求还复核应用身份，工具返回与账本核对租户、Session、Run、唯一输入标记。
- 其中 4 个任务在工具完成、最终 JSON 首片持久后经真实 HTTP CAS 取消，释放迟到的模型尾片并验证旧执行写入被拒绝；其他 20 个任务完成。检查取消任务不能产生最终结果、各任务最终输出无外来标记、跨任务游标拒绝及跨应用读取拒绝。
- `ConcurrentTaskWebSocketIsolationHttpTest`：6 个同应用 / 同 Agent 的 v1 任务，真实 HTTP、数据库与 WebSocket，替换 Worker 调度后直接驱动已领取 Run 的 fenced 输出。一个连接断开期间其余继续接收；重连补齐该任务日志，另一个任务取消后拒绝迟到写入，其余完成；各自完整载荷核对、观察租约清理和拒绝路径均通过。该用例专测传输，不记作真实模型调用。
- `ProcessorConcurrencyTest`：16 个作用域共享处理器注册表，验证配置贡献、输出限制计数、单流取消及超限隔离；另验证跨线程使用 / 关闭 scope 被拒绝，同一 Worker 线程在异常后执行新任务不会残留旧 scope。

新增 4 个测试均通过。相关定向回归覆盖上下文、处理器、工具任务、SSE / WebSocket、模型流背压、取消、执行写入 fencing、工作流并行绑定与竞争：**106 项，105 通过，1 跳过，0 失败 / 错误**，耗时 39.473 秒。跳过的是缺少 `MYSQL_TEST_URL` 的 MySQL Repeatable Read 竞争用例。最后另补模型请求应用身份归属断言，仅重跑变更后的组合测试，1/1 通过（12.679 秒）。

验证命令使用 Java 21、`-Dgrpc.codegen.version=1.78.0 -Dfrontend.skip=true`，通过 Maven `-Dtest` 选择上述新增测试及 16 个相关测试类。未重复执行上轮全量构建；本轮未改前端代码或生产运行行为，无新增打包发布。包层级检查（230 个 Java 源文件）、文档本地链接和 `git diff --check` 通过。

日志：`/tmp/stream-agent-concurrency-final.log`、`/tmp/stream-agent-concurrency-identity.log`；初次新增组合验证见 `/tmp/stream-agent-concurrency-combined.log`。全部模型 / 工具为本地确定性夹具，数据库为 H2；这些结果不证明 MySQL 多实例、真实 Magpie / Food、任意第三方插件线程安全、全协议组合或目标并发容量。现有运行服务保持原版本。

## 2026-10-28 应用后端委派与连接登记

本轮补入 V53，源码与接口说明见[应用委派与连接管理](application-delegations.md)。每个应用显式启用受信后端委派策略后，持 API Key 的后端可签发应用内主体、能力、scope、精确资源与连接范围的限时记录；v3 三种模式冻结引用并复核当前授权，人工回答须携带原委派。该模式不提供独立用户登录证明，任务读取仍按应用授权，业务用户 ACL 由接入方验证。

已覆盖：

- 签发权限交集、跨应用与大小写隔离、确定性幂等、Key 轮换、到期、策略及连接 revision 失效；历史命令回执不因撤销而改写。
- 原生 `service` 身份保持隔离；授权主体、资源与凭据引用不进入模型请求或进度事件。连接目录固定目的地 / 凭据来源摘要，配置漂移拒绝旧授权；真实密钥值不入库或审计。
- 委派撤销、策略保存、连接保存与活动 Session 输出串行化：并发测试分别持有输出事务，确认撤权等待其提交，返回后旧 Run 无法继续写出；精确连接 / 委派撤销不取消无关委派，普通无委派任务保持可用。
- 真实 Spring HTTP → 委派 → 人工输入 → 回复 → Worker / 模型 SSE → 完成；公开重复 / 未知字段、后台 Cookie / Origin / CSRF / CAS、标量强转、浮点修订和集合重复值均有拒绝回归。
- V52 → V53 增量迁移保留旧任务、人工回答和幂等数据，不为历史任务虚构用户授权。此次该迁移测试只运行 H2，未提供 MySQL 环境。

最终 `mvn -B -Dgrpc.codegen.version=1.78.0 clean verify` 成功：**1,529 项，1,490 通过，39 跳过，0 失败 / 错误**，耗时 12 分 11 秒。包含前端依赖安装、TypeScript、生产构建与 JAR 打包；使用独立临时 Redis，结束后清理，未修改现有服务端口。39 项跳过来自未配置的 MySQL（34）及 Docker Sandbox（5），不代表生产多实例、目标容量或真实业务连接验收。

后台完整回归 **72/72**；之后仅对“启用策略必须包含 tasks:create”做局部调整，对应 **4/4** 浏览器回归及 TypeScript 再次通过。新增后端测试为 `ApplicationDelegationsTest` 12 项、`DelegatedExecutionTest` 12 项、`DelegationsHttpTest` 3 项、`ApplicationDelegationsMigrationTest` 1 项，全部包含在最终全量验证内。

包边界检查通过（230 个 Java 源文件）；v3 与后台试运行 OpenAPI 共 186 个引用可解析，试运行 Schema 明确拒绝 `delegation_id`。最终 JAR 中 675 个编译 / 资源文件、6 个前端文件和 4 个前端资产与构建输出逐字节一致，包含 V53；SHA-256：`e2c3771d77d4cdf64069b661f8297401313ed87353b666e0cb68bf97c25fca68`。

日志：`/tmp/stream-agent-delegations-verify.log`、`/tmp/stream-agent-delegation-admin-full.log`、`/tmp/stream-agent-delegation-admin-final.log`。本轮没有重启或部署；原运行实例仍为 V51，V52 / V53 未迁移到运行库。连接部分仅实现登记、授权与可信适配器凭据解析，不会自动将模型 / MCP 改路由，也没有新增 Food HTTP 工具或业务写入。部署前需统一升级全部角色；后续仍需受控调用适配器、业务操作幂等与回执、MySQL 并发 / 恢复验证及授权数据保留策略。

## 2026-10-28 持久人工输入与节点恢复

v3 `WORKFLOW` 新增 `HUMAN_INPUT` 节点，可位于固定版本子流程内，使用冻结的请求输入、回答 Schema 和独立交互期限。人工节点不创建 Task / Run、不占 Worker 名额；有效回答作为持久节点结果供下游绑定或最终结果使用。图仍最多 8 个展开节点、3 层引用且至少有一个普通 TASK。单个交互最多等待 1 天，根等待预算最多 7 天并覆盖各交互期限之和，活动执行预算仍最多 300 秒；总期限在受理时固定。

V52 新增交互 / 回答命令表、活动期限、等待起点及节点交互摘要。等待只在没有在途或可运行普通任务时暂停活动计时；并行模型继续消耗活动预算。回答事务创建后续已就绪人工请求并维持纯等待；协调器停机后从已提交子完成时间和交互创建时间重建等待起点，迟到子完成不能借等待预算取得成功。恢复针对固定图节点，不恢复中断模型对话；native Runtime 的 interaction / checkpoint / handoff 声明保持不变。

新增详情 / 回答 HTTP 接口，回答同时要求 `tasks:read` 与 `tasks:respond`，以及归属、当前执行授权、请求摘要、CAS、Schema 和期限校验。回答命令有独立幂等空间，已接受命令可由同应用新有效 Key 重放；取消、撤权和超时阻止续跑。父事件复用同一 seq / ACK 源并新增 `node.awaiting_input`，只带交互 ID、期限和链接，不广播标题、请求、回答或 Schema。后台只代理已登记的试运行，沿用 Cookie / Origin / CSRF，记录一次回答审计；输入草稿不写 localStorage。

最终定向后端回归 **170 项，169 项通过、1 项 MySQL 专项按环境跳过，0 失败、0 错误**，日志 `/tmp/stream-agent-interactions-targeted-final.log`。包含 V51 → V52 迁移、旧 JSON / hash 兼容、嵌套等待预算、同命令 / 不同回答竞争、取消竞争、回答回滚、Key 轮换、跨应用 / scope 隔离、并行与串行等待恢复及迟到子完成拒绝。真实 HTTP → Worker → 模型 SSE fixture 验证回答传递、人工最终结果、后台代理和 SSE / WebSocket / ACK 隐私边界。首轮两处测试直接比较 Java 数字节点类型而失败，改为比较实际序列化 JSON 后重跑上述完整定向集；没有放宽生产序列化或幂等规则。

前端类型检查通过；完整管理后台 Chromium 回归 **68/68** 通过，日志 `/tmp/stream-agent-interactions-admin.log`。新增 4 项覆盖详情按需加载、双 scope、回答大小、CAS 冲突、未知结果原命令重试及迟到响应隔离。224 个 Java 源文件包边界、两份 OpenAPI 的 155 处本地 / 跨文件引用检查通过。

Java 21 完整 `mvn -B -Dgrpc.codegen.version=1.78.0 clean verify` 通过，包含前端依赖安装、类型检查、生产构建与干净打包：**1501 项测试，1462 项通过、39 项按环境跳过，0 失败、0 错误**，耗时 **7 分 39 秒**。日志 `/tmp/stream-agent-interactions-verify.log`。39 项跳过为 34 项 MySQL 专项和 5 项真实 Docker Sandbox 场景；隔离临时 Redis 的全部适用回归已执行，测试结束后实例已关闭。以上不代替真实业务审批人、供应商、MySQL / Docker 或目标集群容量验收。

最终 JAR 为 `target/stream-agent-0.1.0-SNAPSHOT.jar`，SHA-256：`109bd7a8e185ea9d3360abdc66cc5d1fee537b238bedb22f96b4708deefdcb43`。662 个编译类 / 资源与包内逐字节一致（许可文件位于 JAR 根 META-INF），V52 已打包；6 个前端构建文件一致，4 个 assets 无遗漏或多余文件。9 份说明文档的 268 处本地文件链接通过（不含标题锚点）；最终 `git diff --check` 通过。

本轮没有重启、迁移运行库、启用 v3 或提交远程，运行实例仍为下方记录的 V51 发布。部署前需先应用 V52 并统一升级相关角色，见[持久人工输入](executions.md#持久人工输入与等待恢复)与[升级要求](distributed-deployment.md#持久人工输入升级)。最终用户审批身份、连接凭据、外部业务写入和独立交互正文保留策略仍属后续能力；交互 `expires_at` 不代表正文删除。

## 2026-10-28 本机条件与子流程版本部署

统一实例已发布为 `20261028-071950-workflow-expressions` 并重启，启动时 PID 为 `80447`。运行 JAR SHA-256：`7f8f4034d32a3d59be5567345555f651bfe28c79dcbe1f99ba7d992cc4f90031`。该产物在下方工作流全量回归之后，另包含服务身份重复鉴权与纯文本输出重复预检优化；持久化事务内的授权、owner / epoch / lease 检查保留，音频前置检查不变。新增及相关定向回归为 **18 类、124 项全部通过，零失败、错误或跳过**，不能将此前全量结果等同于该最终包重新完成全量测试。659 个编译类 / 资源与最终包一致，包含 V51。

正常停止旧 PID `29980` 后，离线备份数据库、音频、配置和旧发布元数据至 `/Users/aias/Library/Application Support/stream-agent/backups/pre-workflow-expressions-20261028-071950`，备份数据库摘要与停机源文件一致；旧发布包保留。新实例启动时成功完成 V50 → V51 迁移，仍为一个 `all` 实例，HTTP / gRPC 监听 `127.0.0.1:18080` / `127.0.0.1:19090`，旧 18081 / 19091 端口无监听。

本机和 Tailscale HTTPS readiness / liveness 均为 `200 / UP`。原 Food Key 能力目录与重启前一致，全部 **33 个历史任务**可读取（API 状态为 31 个 `COMPLETED`、2 个 `FAILED`），抽查结果与重启前完全一致且为 `VALIDATED`。HTTPS SSE 重放 3 条事件并包含 `task.completed`；严格 TLS 校验的 WSS 握手返回 101，收到 4 条消息（包含控制消息），终态为 `task.completed`，关闭码 1000。证据保存在该备份目录的 `verification.json`。

运行 `.env` 与备份逐字节一致，v2 / v3 及动态协作开关仍关闭，未重新签发 Key，也没有创建新的模型任务或重新验收网页登录。本轮部署没有提交或推送代码。入口与部署状态见[本机统一部署](application-api.md#2026-10-28-条件与子流程版本部署)。

## 2026-10-28 条件节点与静态子流程

v3 固定工作流新增受限 `when` 条件与经过结果 Schema 校验的 `skippedResult`。比较使用已组装的节点输入、JSON Pointer 与固定运算，不执行脚本。条件为假时持久保存 `SKIPPED / CONDITION_FALSE`、结果和完成时间，不创建叶 Task / Run；下游可以绑定该结果。父取消造成的跳过没有替代结果，不能作为成功依赖。派发入口复核依赖、完整输入与条件，完成事务复核所有节点的真实完成时间和最终 Schema。

`subflow` 引用已发布的 `SINGLE_AGENT / WORKFLOW` 版本，发布时展开并冻结传递定义、叶能力及输入上下文，保持一个父任务、事件序列、预算和绝对期限。整对象 JSON Pointer 可组合静态值、上游结果与嵌套输入；最大嵌套 3 层、展开最多 8 个真实执行节点。根并发及期限不得放大子定义限制，当前仍最多 4 路并发、300 秒；不支持动态多 Agent 子流程、循环或子流程 slot 自身的条件，子流程内部叶节点可以配置条件。

V51 新增节点结果、完成时间、跳过原因与来源路径列；旧节点不伪造结果或来源，活跃旧任务由协调器从已校验子结果回填执行事实。旧定义 hash、请求幂等指纹、原始 v2 工作流语义与原三种模式保持兼容。SSE / WebSocket 复用 `node.skipped`，按需公开 `source_path / skip_reason`，不广播输入或替代结果正文。独立审查补齐了静态输入预检，往返回归修复可选 JSON null 的重读兼容。

定向后端回归 **134 项，133 项通过、1 项 MySQL 专项按环境跳过，0 失败、0 错误**，日志 `/tmp/stream-agent-workflow-expressions-targeted.log`。包含 V50 → V51 迁移、协调器重建、条件派发防绕过、取消 / 到期 / 事务回滚、旧完成事实恢复、冻结与传递授权；真实 HTTP → Worker → 本地模型 SSE fixture 验证两层子流程、整对象输入映射、条件两分支、SSE / WebSocket 回放与 consumer ACK。

前端类型检查通过，完整管理后台 Chromium 回归 **64/64** 通过，日志 `/tmp/stream-agent-workflow-expressions-admin.log`；新增来源路径和条件跳过说明，保持旧节点及提交命令兼容。223 个 Java 源文件包边界、v3 OpenAPI 的 114 处本地引用，以及本轮 7 份说明文档的 186 处本地文件链接检查通过；链接检查不含标题锚点。

Java 21 完整 `mvn -B -Dgrpc.codegen.version=1.78.0 clean verify` 通过，包含前端依赖安装、类型检查、生产构建和干净打包：**1466 项测试，1425 项通过、41 项跳过，0 失败、0 错误**，耗时 **7 分 43 秒**。日志 `/tmp/stream-agent-workflow-expressions-verify.log`。其中 34 项需要 MySQL、5 项需要真实 Docker，另 2 项 Redis 专项因未传 `REDIS_TEST_PORT` 跳过；随后启动隔离临时 Redis，补跑该测试类 **5/5** 通过（包含这 2 项），日志 `/tmp/stream-agent-workflow-expressions-redis.log`，临时实例已关闭。以上不代表真实供应商、MySQL 多进程、容器隔离或目标集群容量验收。

最终 JAR 为 `target/stream-agent-0.1.0-SNAPSHOT.jar`，SHA-256：`5e8c621349ae53454875d06ffa82ca84d53cad1c3d9cce30f2ac554d87c05dcb`。659 个编译类 / 资源与包内逐字节一致（许可文件位于 JAR 根 META-INF），V51 已打包；6 个前端构建文件一致，4 个 assets 无遗漏或多余文件。最终 `git diff --check` 通过。

上述代码回归阶段未重启服务、迁移运行数据库或提交远程；随后已按上方部署记录完成本机整体升级与 V51 迁移，v3 仍关闭。其他环境使用新定义前须完成 V51 迁移并统一升级相关角色。限制、配置示例与升级要求见[统一执行](executions.md#条件与子流程)和[分布式部署](distributed-deployment.md)。

## 2026-10-28 本机定义治理版本部署

完整回归后的 JAR 已发布为 `20261028-050001-definition-governance`，统一实例成功重启，启动时 PID 为 `29980`。实际发布 SHA-256：`52b1060791e26840ce9ccbd6960c1976959d5fa6b2e79e137413137302a32545`，与下方定义治理验收产物一致；运行 H2 数据库已由 V38 迁移至 V50。

发布及离线备份位于 `/Users/aias/Library/Application Support/stream-agent` 下，备份标识为 `pre-governance-20261028-050001`。统一实例继续监听 `127.0.0.1:18080` / `127.0.0.1:19090`；本机和 Tailscale HTTPS readiness / liveness 均返回 `200 / UP`，原 Food API Key 能力目录返回 200。

使用原 Food Key 读取全部 15 个历史任务成功，状态为 13 个 `COMPLETED`、2 个 `FAILED`；抽查历史结果为 `VALIDATED`。Tailscale HTTPS SSE 重放 3 条业务事件并包含 `task.completed`；本机 WebSocket 重放 3 条业务事件，正常关闭码为 1000。严格 TLS 校验的 Python 客户端直连 WSS，握手 101，收到 4 条 JSON 消息（含流控制消息），终态 `task.completed`，关闭码 1000。验证证据保存在本次备份目录的 `verification.json`。本轮没有重新验收网页登录，也没有创建新的模型生成任务。

现有 `AGENT_API_AGENT_TASKS_ENABLED=false`、`AGENT_API_EXECUTIONS_ENABLED=false` 保持不变，v2 / v3 及依赖 v3 开关的定义治理入口未启用。原有各轮隔离回归和“当轮未部署”的历史边界保留，不代表当前实例仍运行旧包。运行方式见[统一部署记录](application-api.md#本机统一部署)。

## 2026-10-28 统一执行定义治理

v3 统一定义新增持久 JSON 草稿、CAS 保存、版本差异、无写入预检和原子发布。发布再次校验修订及冻结摘要，相同发布命令可安全核对 / 重放；旧版本不可覆盖。草稿允许分次完成，最多 256 个活动草稿；差异限制 128 项、单路径 4096 UTF-8 字节和完整响应 131072 字节。数值 Schema 在草稿保存、预检、发布及重读时保持既有冻结格式，不改变旧 Definition hash 算法。

应用活动绑定支持显式切换、停用、历史回滚与 CAS，并复核当前顶层及基础能力授权。v3 新选择器 `capability_binding` 与显式 ID / 版本二选一：先查幂等，再解析新请求的绑定，已接受任务保持原冻结定义。V50 只新增草稿、绑定与历史表。HTTP 入口要求管理员会话、Origin / CSRF，已纳入统一 problem 响应；业务目录仅公开当前应用可调用的绑定。

最终定向后端回归 **148 项，147 项通过、1 项 MySQL 专项按环境跳过，0 失败、0 错误**，日志 `/tmp/stream-agent-definition-governance-targeted-final.log`。覆盖草稿与绑定 CAS / 回滚 / 隔离、冻结摘要、旧指纹、发布重试、浮点 Schema、差异预算，以及真实 V49 → V50 迁移。真实管理 / 应用 HTTP → Worker → 本地模型 SSE fixture 完成草稿发布、绑定切换、历史回滚、原任务幂等重放和结果读取；不是实际供应商质量验收。

前端类型检查通过，完整管理后台 Chromium 回归 **63/63** 通过，日志 `/tmp/stream-agent-definition-governance-admin.log`。新增用例覆盖不完整草稿、预检失败、修改后预检失效、未知结果按原 ID 核对、冲突保留编辑、迟到响应隔离、绑定创建 / 切换 / 停用 / 回滚和切换应用。原直接发布入口保留为折叠兼容表单。222 个 Java 源文件包边界、两份 OpenAPI 的 JSON / 134 处引用 / 安全方案，以及所核对 10 份说明文档的 296 处本地文件链接检查通过；链接检查不含标题锚点。

Java 21 完整 `mvn -B -Dgrpc.codegen.version=1.78.0 clean verify` 通过，包含前端依赖安装、类型检查、生产构建和干净打包：**1445 项测试，1406 项通过、39 项按环境跳过，0 失败、0 错误**，耗时 **7 分 30 秒**。日志 `/tmp/stream-agent-definition-governance-verify.log`。39 项跳过为 34 个 MySQL 专项与 5 个真实 Docker Sandbox 场景；隔离临时 Redis 已在结束时清理。这不代表真实供应商、目标集群并发或容量验收。

最终 JAR 为 `target/stream-agent-0.1.0-SNAPSHOT.jar`，SHA-256：`52b1060791e26840ce9ccbd6960c1976959d5fa6b2e79e137413137302a32545`。647 个编译类 / 资源与包内逐字节一致（许可文件位于 JAR 根 META-INF）；V50 已打包；6 个前端构建文件一致，4 个 assets 无遗漏或多余文件。最终 `git diff --check` 通过。

使用及升级见[定义治理](execution-governance.md)与[分布式部署](distributed-deployment.md#定义治理升级)。本轮代码回归阶段没有迁移运行数据库、切换应用活动版本或重启现有服务；后续已按上方部署记录升级本机实例和运行库，v3 开关仍关闭。其他环境须先迁移 V50、升级相关 Gateway，再使用绑定选择器；其他角色继续遵循原 V49 与执行能力升级要求。当前没有自动灰度、发布审批、质量评估，也未实现持久人工交互或条件 / 循环 / 子流程。

## 2026-10-28 统一执行父事件与应用 WebSocket

v3 三种执行模式新增父级持久进度日志，父 / 节点状态与事件在同一事务提交，提交后通知订阅读取。每个父任务使用独立连续序号，重复协调不追加重复事件，同一事务的节点变化排在父终态前。事件白名单只含状态、节点摘要和链接，不复制输入、提示词、业务引用、规划器决策或结果正文。V49 保留旧父任务、节点、结果和幂等记录；历史活跃任务在后续协调时建立持久基线，旧终态只返回非持久快照，GET 不补写历史。

v3 提供 SSE、可选 consumer ACK 和事件保留；v1/v2/v3 新增 Header API Key 鉴权的应用 WebSocket，复用同一持久源、游标、额度、续租、授权复验与写入预算。ACK 仍走 HTTP，断开订阅不取消任务。修复 WebSocket 握手完成时过早释放租约，以及 SSE 准入取消后的迟到租约清理；JDBC 不因 HTTP 取消被中断。仅启用 v1/v2 的部署无需启动编排器。

定向后端回归 **150 项，149 项通过、1 项 MySQL 专项按环境跳过，0 失败、0 错误**，日志 `/tmp/stream-agent-execution-streams-targeted-final.log`。真实 HTTP → Worker → SSE / ACK / WebSocket 覆盖单 Agent、固定工作流、动态多 Agent 三种模式；模型使用本地确定性 HTTP fixture。额外覆盖握手前拒绝、跨应用与协议隔离、凭据轮换 / 撤销、共享订阅额度、慢写预算、租约取消竞争、保留与累计 ACK。Python SSE 示例回归 **11/11** 通过（含 v3 baseline、envelope 校验、事务提交后 ACK），日志 `/tmp/stream-agent-execution-streams-client-final.log`。

Java 21 完整 `mvn -B -Dgrpc.codegen.version=1.78.0 clean verify` 通过，包含前端依赖安装、类型检查、生产构建和干净打包：**1418 项测试，1379 项通过、39 项按环境跳过，0 失败、0 错误**，耗时 **8 分 10 秒**。日志 `/tmp/stream-agent-execution-streams-verify.log`。真实 V48 → V49 Flyway 迁移回归验证旧记录完整保留、初始水位、无补造历史或提前过期、外键 / ACK 约束及重复迁移；三模式真实 HTTP 链路和新传输取消竞争也在全量回归中通过。

最终 JAR 为 `target/stream-agent-0.1.0-SNAPSHOT.jar`，SHA-256：`385bce97fffa8171b4f22f6209a3241da24b3d921c8f3bad5b4cbd5f0fc613f2`。639 个编译类 / 资源文件与包内逐字节一致（许可文件位于 JAR 根 META-INF），V49 已打包；6 个前端构建文件一致，4 个 assets 无遗漏或多余文件。219 个 Java 源文件包边界及 `git diff --check` 通过；四份 OpenAPI 的 JSON、318 处内部引用及安全方案引用检查通过；14 份文档的 341 处本地文件链接检查通过，未校验标题锚点。现有 Nginx Upgrade / SSE 配置与 Gateway API 的 v1/v2/v3 路径已覆盖新增入口；此项为配置核对，不等于代理环境冒烟。

39 项跳过为 34 个 MySQL 专项和 5 个真实 Docker Sandbox 场景；临时 Redis 已随全量验证结束清理。本轮没有执行真实供应商、Docker 隔离、代理 / 分角色集群或容量验收。正常断开订阅时，既有通知 Watch 仍可能记录 `onErrorDropped` 关闭噪声；本轮未修改该行为，已通过的生命周期回归未发现对应的消息丢失或租约泄漏。

升级步骤见[分布式部署](distributed-deployment.md#统一执行事件升级)：备份后暂停受理并停止旧父任务写入者，应用 V49、统一升级各角色再恢复。旧版本不会追加父日志，混合版本不保证事件完整性。本轮没有修改运行配置、应用生产数据库迁移或重启现有服务。管理后台试运行仍采用轮询；人工交互、定义完整治理、条件 / 循环 / 子流程和其他协议适配仍为后续范围。

## 2026-10-28 深度审查四项修复

模型 SSE 与 TTS 正文读取改为按未满足的下游需求计算首响应 / 空闲超时。需求耗尽和同步处理帧期间暂停计时，追加需求不延长已经启动的计时，取消和终态释放计时器；不增加预取、数据队列、重试或订阅。Worker 的生成绝对期限保持生效。回归覆盖健康 SSE 暂停 20 秒后恢复、TTS 暂停 30 秒后恢复、真正空闲仍超时、重入 / 并发 request、取消竞争及池化 PCM 缓冲释放。

Sandbox 分开维护执行准入和清理所需的健康状态。同一 daemon 身份已重新确认时，镜像 / runtime 故障不再阻断已有容器清理；失联、身份变化或缓存过期继续拒绝删除。使用 H2 持久 journal 和模拟 Docker 进程验证 `CLEANUP_PENDING → CLEANED`、下一次准入回收共享许可、工具 UNKNOWN 保持不变，以及物理 daemon 切换时拒绝删除和释放许可。

v1 / v2 发布将内部输出协议与 Schema 从业务系统指令中分离，保留业务 8,000 字符上限，固定上下文不足返回 `422 PUBLICATION_CONTEXT_EXCEEDED`。实际模型 HTTP 请求、字符 / Token 预算、旧快照 JSON / 摘要和 v3 三种模式的快照复制均有回归。分角色 Nginx 为私有与委派共享知识上传共同配置 1 MiB 请求限制，保留其他接口默认 64 KiB 和管理接口隔离；共享上传的真实代理冒烟用例已补入脚本。

定向后端回归 **189/189** 通过，日志 `/tmp/stream-agent-review-fixes-targeted.log`。前端类型检查、浏览器管理回归 **54/54**、部署配置回归 **12/12** 及冒烟脚本语法检查通过，对应日志为 `/tmp/stream-agent-review-fixes-typecheck.log`、`/tmp/stream-agent-review-fixes-admin.log`、`/tmp/stream-agent-review-fixes-deployment.log`。213 个 Java 源文件包边界及所核对六份文档的 172 处本地文件链接通过；链接检查不包含标题锚点。

Java 21 完整 `mvn -B -Dgrpc.codegen.version=1.78.0 clean verify` 通过，包含前端依赖安装、类型检查、生产构建及干净打包：**1379 项测试，1340 项通过、39 项按环境跳过，0 失败、0 错误**，耗时 **7 分 28 秒**。日志 `/tmp/stream-agent-review-fixes-verify.log`。最终 JAR 为 `target/stream-agent-0.1.0-SNAPSHOT.jar`，SHA-256：`309d22183bbd4a4f98bab67224308a668c7aeee04dd3c90dc54d75071b1a2e91`。全部 622 个编译类 / 资源文件与包内内容逐字节一致；6 个前端构建文件一致，4 个 assets 无遗漏或旧文件残留。最终 `git diff --check` 通过。

39 项跳过为 34 个 MySQL 专项和 5 个真实 Docker Sandbox 场景；隔离临时 Redis 已在验证结束后关闭。本轮没有执行完整 Compose 代理冒烟、真实供应商或容器隔离验收，也没有新增数据库迁移、修改运行环境、推送或重启现有服务。发布新能力前须先升级所有相关 Worker；旧定义仍保持兼容。实现与升级说明见[应用协议](application-api.md#schema-与执行限制)、[Sandbox](tools-mcp-sandbox.md#sandbox)和[分布式部署](distributed-deployment.md)。

## 2026-10-28 处理器管理与发布预检

管理后台新增处理器目录、四类内置规则表单、受控扩展 JSON 配置和顺序编辑。目录失败或版本缺失时保留草稿；仅停用且其他配置不变的 Agent 可在本机缺少插件或工具时完成撤销，仍受当前 revision 检查。保存前预检不写配置或审计，最终保存重新检查；并发冲突、未知写入结果和预检期间离开页面均不会自动重复写入。

v1 / v2 能力新增无副作用发布预检，正式发布可携带 `expectedAgentRevision`，防止预检后 Agent 改动被意外冻结。对必需非空字段与结果 Schema 的明确矛盾、无法容纳 JSON 对象的输出限额返回 422；保留旧发布正文及不传前置条件的兼容性。自定义 Runtime 必须显式声明模型包装、工具策略支持；API Worker 还需满足 `native@1` 契约，原生会话不兼容时在 ASR / 模型调用前拒绝。处理器目录不代表在线 Worker 清单，预检也不是完整的 Schema 可满足性证明。

定向后端回归 **63/63** 通过，日志 `/tmp/stream-agent-processor-management-targeted.log`。Java 21 完整 `mvn -B -Dgrpc.codegen.version=1.78.0 clean verify` 通过，包含前端依赖安装、类型检查、生产构建及干净打包：**1341 项测试，1302 项通过、39 项按环境跳过，0 失败、0 错误**，耗时 **7 分 42 秒**。日志 `/tmp/stream-agent-processor-management-verify.log`。新增回归覆盖目录元数据隔离、登录 / CSRF / Origin、预检无写入、纯停用例外、发布修订冲突、结果契约矛盾和执行器扩展点支持。

浏览器管理回归 **54/54** 通过，日志 `/tmp/stream-agent-processor-management-admin.log`；覆盖规则添加 / 删除 / 排序、缺失版本保留、目录故障、预检失败、重复提交、离开页面的迟到响应，以及 v1 / v2 预检后的发布版本检查。212 个 Java 源文件包边界检查、134 个文档本地链接及 `git diff --check` 通过。README、管理控制台与架构扩展说明已同步。

最终 JAR：`target/stream-agent-0.1.0-SNAPSHOT.jar`，SHA-256 为 `8a07a8518b345235d1d71f4cd5eb94b1b9a4e5922bd8176a2efc1efa159cb4b3`。全部 619 个编译类 / 资源文件与包内内容逐字节一致，4 个前端 assets 无多余或遗漏文件。

39 项跳过为 34 个 MySQL 专项和 5 个真实 Docker Sandbox 场景；Redis 使用隔离临时实例，完成后已关闭。没有将 fixture 或 H2 验证等同于真实供应商、MySQL 多进程竞争、容器隔离或容量验收。本轮没有新增数据库迁移、修改运行环境、推送或重启现有服务。完整草稿 / 版本差异 / 活动绑定回滚、持久人机协同、handoff 及条件循环子流程仍属后续范围。使用方法见[处理器管理](admin-console.md#执行处理器与保存前检查)与[执行扩展](framework-architecture-direction.md#已落地的执行扩展与声明式装配)。

## 2026-10-27 分布式执行修复与生命周期扩展

已分离持久授权与节点可执行性：关闭本机协议、工具或 Sandbox 不再撤销已接受任务；Worker 按冻结契约、处理器版本及缓存后端健康筛选，候选分页可越过不兼容前缀，协调器仅因本机缺少能力而延后派发。真实撤权、取消及任务期限仍生效。

V47 持久化 Sandbox 物理尝试、真实 daemon ID、owner / epoch、截止时间与清理状态；实际启动和删除前再次核对后端，清理使用 attempt 标签、完整 container ID 及独立 token / lease。无法确认清理时保留 PENDING 和共享许可，过期也继续计数；后台清理和带依据的人工确认不会将工具 UNKNOWN 改成成功。V48 将共享额度持久化，配置漂移的工具 Worker 拒绝准入并失去对应 readiness；纯模型 Worker 不初始化该策略。数据库快照恢复保留未清理资源的许可，恢复后的远端物理状态仍须核对。

新增四类 `LifecycleProcessor` SPI、受 allowlist 控制的 `ExecutionProcessors` 与有序 `ProcessorPlan`：上下文贡献、模型流包装、工具前置否决和结果接受。内置四个有界规则，可通过管理 API 配置 Agent 后发布新版本；发布冻结 ID / 版本 / 顺序 / 配置，来源审计只新增哈希和引用。旧 Agent 没有 plan 时保留原序列化和行为。`AgentRuntime` 主入口使用不依赖 `DurableStore.Run` 的 `ExecutionContext`，native 适配层校验执行身份；能力描述明确流式、取消、结构化结果与工具支持，以及尚未支持的交互、checkpoint、handoff。当前不支持任意外部热加载，完整定义治理及持久人机协同仍属后续范围。

Java 21 完整 `mvn -B -Dgrpc.codegen.version=1.78.0 clean verify` 通过，包含前端类型检查、生产构建及干净打包：**1320 项测试，1281 项通过、39 项按环境跳过，0 失败、0 错误**，耗时 **7 分 45 秒**。日志 `/tmp/stream-agent-distributed-processors-verify.log`。新增覆盖不兼容 Worker 与协调器、候选饥饿、健康及 daemon 切换、清理租约 fencing、未知资源额度保留、额度漂移、恢复隔离，以及处理器冻结 / 校验 / 来源审计 / 流式需求与取消 / 禁止重复模型订阅 / 工具缓存否决 / 结果拒绝不误完成。全量复验已同步“本机协议关闭应延后”的旧测试预期，保留父子记录不变检查。

浏览器管理回归 **33/33** 通过，日志 `/tmp/stream-agent-processors-admin.log`；部署配置 **11/11** 通过，日志 `/tmp/stream-agent-distributed-deployment.log`，包含空 processor allowlist 的明确转发。211 个 Java 源文件包边界检查、`git diff --check`、175 个文档本地链接及 v2 OpenAPI 引用检查通过。

最终 JAR：`target/stream-agent-0.1.0-SNAPSHOT.jar`，SHA-256 为 `69f17553dcf1bf010dbb0e8c154be5f4df8624e06dbb6e97a298bd027ced174f`。逐字节核对全部 614 个编译类 / 资源文件与包内容一致，V47 / V48 均已打包，4 个前端 assets 无旧文件残留。

39 项跳过为 34 个 MySQL 专项和 5 个真实 Docker Sandbox 场景；本轮 Redis 使用隔离临时实例并已关闭。模型与进程边界由确定性 fixture 验证，不代表真实供应商、Docker runtime 或目标集群容量验收。本轮没有修改运行环境、应用数据库迁移或重启现有服务。升级需停止旧 Worker 后应用 V47 / V48；操作步骤与恢复边界见[分布式部署](distributed-deployment.md#共享工具额度变更)、[Sandbox](tools-mcp-sandbox.md#sandbox)，处理器配置见[架构说明](framework-architecture-direction.md#已落地的执行扩展与声明式装配)。

## 2026-10-27 应用 Sandbox 接入

新增部署预置的 `SandboxPolicy` / 策略目录，将精确 `sandbox_execute@1` 契约冻结到 v2 基础能力，供直接 v2 任务、单 Agent、固定工作流、多 Agent 成员和后台试运行复用。后台“应用接入 → 受控工具基础能力（v2）”可选择专用 Agent、策略、模型及执行配置并发布；没有新增执行模式或任务创建协议。应用按能力版本授权，服务身份只获得冻结沙箱工具的专用权限，没有通用 `tools:write`。旧只读契约的 JSON 和 fingerprint 保持兼容，新增策略保存在原有能力快照中，无新增数据库迁移。

应用沙箱默认关闭，额外要求 `AGENT_SANDBOX_APPLICATION_ENABLED=true`、原工具 / Sandbox / 写开关、部署与 Agent 允许列表，以及固定 digest 的 Python 镜像。策略 ID、版本、镜像、runtime、执行 / 输出限额与固定隔离边界共同进入契约 hash；发布、受理、派发、Worker 目录、缓存读取、准入、执行及结果返回复验权限和策略。普通用户会话保留原工具权限要求。当前部署只接受一个策略快照，改变配置需排空并统一更新各角色、发布和授权新能力版本，旧任务不会静默切换策略。

容器运行期间约每 100ms 检查取消、撤权与期限，保留固定无网络、非 root、只读根、无宿主挂载及资源限制。清理总预算为 2 秒，确认移除或不存在后才认定清理成功；无法确认时普通失败升级为不确定结果，工具台账 UNKNOWN 并停止自动续轮。取消 / fencing 保留原异常，清理失败作为附加原因和指标记录。所有退出路径释放本地许可并恢复中断标志。追踪新增策略 ID / 版本和有限维度清理指标，不采集代码或 stdout。

补齐两项协议边界：v2 `required_features` 可要求 `sandbox_execution`，并按所选能力实际冻结特性验证；不满足时返回 `422 FEATURE_UNSUPPORTED`，幂等重放仍沿用原任务。SSE 工具投影只接受匹配冻结契约 hash 的 Sandbox 写型台账，继续过滤普通写工具、伪造和跨任务记录。可信 Sandbox 的 UNKNOWN 投影为 `tool.failed`，携带 `status=UNKNOWN`、`error=TOOL_OUTCOME_UNCERTAIN` 和 `outcome_uncertain=true`；原只读工具与普通 FAILED 形状不变，公开工具事件不携带源码、stdout、镜像或内部错误。

Java 21 完整 `mvn -B -Dgrpc.codegen.version=1.78.0 clean verify` 通过，包含前端依赖安装、类型检查、生产构建和干净打包：**1250 项测试，1211 项通过、39 项按环境跳过，0 失败、0 错误**，耗时 **7 分 49 秒**。日志 `/tmp/stream-agent-sandbox-verify.log`。新增覆盖策略 / 旧 fingerprint、Worker 精确契约与撤权、容器进程生命周期、直接 v2 特性协商及 SSE、三模式与后台试运行、取消释放、UNKNOWN 和事件伪造过滤。HTTP 集成使用真实管理 / 应用接口、持久任务、Worker 和工具台账，模型及容器 invoker 为明确的测试替身；运行层使用受控 Process 检查 Docker 参数与清理，不在宿主执行 Python。

跳过项为 **34 个 MySQL 专项和 5 个真实 Docker 场景**，本机只读检查确认没有可用 Docker daemon；没有将模拟进程验证或历史 CI 结果当作本轮容器隔离验收。Redis 使用隔离临时实例，完成后关闭。浏览器管理回归 **33/33** 通过，日志 `/tmp/stream-agent-sandbox-admin.log`；部署默认值及两套 Compose 的真实配置渲染回归 **11/11** 通过，日志 `/tmp/stream-agent-sandbox-deployment.log`。198 个 Java 源文件包边界、208 个文档本地文件链接、14 个 JSON 示例及 `git diff --check` 通过；v2 / workflow OpenAPI 的引用和新增失败分支已核对。

最终 JAR SHA-256：`66dc4e10f3aaa89911f58aef8c10c66bc8a8709965ee037c6c2a3a6b3ce07b07`。44 个相关编译类、6 个前端构建文件和 application.properties 与包内内容一致，无旧前端 assets 残留。使用方法见[发布 Sandbox 能力](agent-tasks.md#发布-sandbox-能力)、[执行边界](tools-mcp-sandbox.md#sandbox)及[v2 OpenAPI](api/agent-tasks-openapi.json)。

本轮未提交、推送、部署或重启现有服务，也未修改真实部署环境变量或开启 Sandbox。真实启用仍需配置隔离 Docker 运行环境、可用固定镜像和一致的各角色策略；本次结果不包含真实供应商效果、目标 MySQL、多进程容量或容器隔离验收。

## 2026-10-27 后台三模式试运行

管理后台“应用接入”新增试运行：选择已有应用、有效 Key ID 和已授权的统一能力版本，填写 JSON 后显式执行 `SINGLE_AGENT`、`WORKFLOW` 或 `MULTI_AGENT`，查看节点状态、最终结果和近期记录，并按任务 revision 取消。使用现有真实任务 / Worker / 模型链路，计入应用 RPM、活动任务、Token 与租户配额；不签发新凭证，也不要求输入原始 Key。V46 保存试运行归属，与父任务和创建审计在同一事务提交。后台创建使用独立幂等命名空间，查询 / 取消仅接受登记为当前应用后台试运行的任务。

管理员 Cookie 负责登录，写操作校验 Origin 与 CSRF；`key_id` 仅选择应用当前权限，不能代替登录，并拒绝混用 `X-API-Key` / `Authorization`。当前有效 Key 和应用 scope 取交集，创建同时要求 `tasks:create` 与 `tasks:read`，并在事务内复验撤销竞态。共享 RPM 独立提交，失败受理不返还已消耗的请求额度。创建及后续派发沿用当前统一 / 基础能力授权；历史查询 / 结果和取消依当前 scope 与任务归属执行，能力撤权后仍可查看历史，Key 轮换后可换同应用有效 Key 操作。审计仅记录管理员、Key ID、任务及命令元数据，不记录原始密钥、输入或输出正文。

浏览器保留结果未知的原创建 / 取消命令，显式重试沿用原幂等键、正文和 revision；成功轮询不会覆盖变更结果未知的提示。应用 / Key / 能力切换丢弃旧响应，历史记录支持刷新页面后重新打开。前台串行轮询 2 秒，失败逐步退避至 30 秒，隐藏页面暂停、终态停止。没有自动执行、自动取消、父 SSE 聚合或本地输入 / 结果持久缓存；本轮按选择只补后台试运行，未新增强制评审完成规则。

完整 `mvn -B -Dgrpc.codegen.version=1.78.0 verify` 通过，包含前端锁定依赖安装、类型检查、生产构建和打包：**1208 项测试，1170 项通过、38 项按环境跳过，0 失败、0 错误**，耗时 **7 分 36 秒**。其中新增试运行控制器 6 项、领域 9 项、真实 HTTP / Worker / 模拟供应商 8 项，覆盖三种模式、CSRF / 身份混用、隔离、幂等并发、撤权、审计原子性、共享 RPM / 活动任务 / Token 配额及历史游标。跳过项为 34 个 MySQL 专项和 4 个容器 Sandbox 场景；Redis 使用隔离临时实例，完成后已关闭。日志 `/tmp/stream-agent-trials-verify.log`。

浏览器管理回归 **29/29** 通过，日志 `/tmp/stream-agent-trials-admin.log`。196 个 Java 源文件包边界检查及 `git diff --check` 通过。试运行 OpenAPI 的 6 条路径、15 个不同的传递引用，以及两份使用文档的 27 个本地文件链接、4 个 JSON 示例校验通过。详见[后台试运行使用说明](executions.md#后台试运行)和[管理接口](api/execution-trials-openapi.json)。

全量回归后，使用相同代码执行 `mvn -B -Dgrpc.codegen.version=1.78.0 -DskipTests clean package`，清除增量构建残留的旧前端资源并重新编译 / 打包；该步骤不重复运行测试，日志 `/tmp/stream-agent-trials-package.log`。最终 JAR SHA-256：`5373ca14a406695b1ad9b1949624c561f34d35d0a225c1352096ddf32c14de11`。核对 15 个相关编译类、V46 迁移和 6 个前端构建文件均与包内内容一致，包内没有残留的旧前端 assets。

本轮未提交、推送、部署或重启现有服务，未开启统一执行 / 动态协作开关。上线需包含 V46 并满足原有管理控制台、应用 API 与统一执行开关条件；动态试运行还需动态协作开关。上述验证不代表真实供应商效果、目标 MySQL 部署或容量验收。

## 2026-10-27 统一三种执行模式

新增默认关闭的 `/api/v3/capabilities` 与 `/api/v3/tasks`：`SINGLE_AGENT` 引用一个 v1/v2 基础能力，`WORKFLOW` 发布版本化固定图及业务输入绑定，`MULTI_AGENT` 通过持久规划子任务在冻结成员范围内进行多轮委派。调用方仅指定能力 ID、版本、input 和可选业务引用；运行策略、Schema、限额及基础能力快照由已发布版本决定。V44 保存不可变定义和独立授权集合 / CAS revision，V45 扩展父任务模式、动态状态与节点类型。管理页已支持三模式发布、版本复制、启停及应用独立授权。

顶层授权与全部基础能力授权取交集，内部继续执行不复验已轮换的原始 Key；每次派发和 Worker 会话授权仍检查当前权限。v2 原始图与 v3 父任务按入口隔离。动态规划器只能选择成员名和输入，不能自选能力版本、权限或图；每批同时预留下一规划器的 Token 和步骤，父任务等待不占 Worker Run。完整规划上下文包含业务 input、最终 `result_schema`、成员 Schema 和结果投影，共同受 4000 UTF-16 代码单元 / 16000 UTF-8 字节限制。关闭动态派发仍可投影持久失败、合法完成及处理超时 / 撤权。静态模板结果与外部输入绑定合计每节点最多 16 项。

真实本地 HTTP → Worker → 模拟供应商 SSE 回归分别完成单 Agent 1 次调用、模板工作流 2 次调用、动态协作 3 轮规划加 2 次成员调用；验证第二轮确实使用第一轮结果、最终 Schema、幂等、子任务链接、单一 trace 及关闭正文采集时的隐私边界。原始 workflow 开关保持关闭时，三种 v3 模式均可执行；单模式还覆盖了 v2 只读工具能力及其冻结工具身份。动态领域回归覆盖重建协调器、并发决策去重、未知成员、输入 / 结果错误、步骤 / Token / 期限、上下文溢出、取消和撤权。

完整 `mvn -B -Dgrpc.codegen.version=1.78.0 verify` 通过，包含重新安装前端锁定依赖、类型检查、生产构建和 JAR 打包：**1185 项测试，1147 项通过、38 项按环境跳过，0 失败、0 错误**，耗时 7 分 13 秒。跳过项为 34 个 MySQL 专项和 4 个容器 Sandbox 场景；Redis 测试使用隔离临时实例。日志 `/tmp/stream-agent-executions-verify.log`。

最后调整动态父任务的刷新顺序，避免以较早的刷新时间覆盖终态更新时间。调整后重新编译、运行相关工作流 / 动态协作 / 三模式 HTTP / 并发回归并打包：**44 项，43 项通过、1 项 MySQL 专项跳过，0 失败、0 错误**，日志 `/tmp/stream-agent-executions-final.log`。此结果与前述全量运行分开记录，不声称最后改动后又完整运行全部 1185 项。

浏览器管理回归 **24/24**、Node 回归 **17/17**（含部署配置 11 项）、Kubernetes 路由回归 **10/10** 通过；base / S3 / SCIM / S3+SCIM 四套 Kustomize 渲染的公共路由、TLS 和隔离检查通过。194 个 Java 源文件包边界及 `git diff --check` 通过。四份 OpenAPI 的 **232 个本地引用**、所核对文档的 **227 个文件链接**有效；规划器两份 Schema 与运行代码精确相等，三种发布示例及统一请求均经实际 DTO 校验。

最终 JAR SHA-256：`53a41aeae94f6b60708266cd1a8315f2ca6847179158abbec1a50a25b598030e`。核对 12 个相关编译类、V44/V45 迁移和 6 个前端构建文件均与包内内容一致。详见[统一执行指南](executions.md)、[v3 OpenAPI](api/executions-openapi.json)及[三模式追踪](langfuse.md#三种执行模式的关联)。

本轮未推送、部署或重启现有服务，也未自动开启两个新开关。没有声称验证真实供应商效果、目标 MySQL 多进程部署、容量或 Langfuse UI。父任务仅提供查询 / 结果 / CAS 取消；SSE 和可选业务 ACK 仍位于已派发的 v1/v2 子任务，未新增父级聚合流。人工交互、写工具、递归委派、定时任务和图形化流程编辑器不在本轮范围。


## 2026-10-27 有界多 Agent 工作流

新增默认关闭的 `/api/v2/workflows` 创建、查询、结果和 CAS 取消接口。固定图包含 1–8 个已发布能力节点，可混合 v1 无工具能力与已启用的 v2 只读能力；最多 4 个并发子任务，依赖结果经 Schema 校验后绑定到汇总节点。父工作流不建立占用 Worker 名额的 Run，V43 持久保存图、能力快照、节点到子任务的唯一映射和取消回执；原有子任务 SSE、可选业务 ACK、租约与 epoch 机制继续生效。

每个节点的固定 token 分配采用已发布 Agent 的 `maxRunTokens`，总和不得超过父预算；重启/自动恢复沿用同一子 Run，不通过换 ID 释放预算。Key 轮换不撤回已受理工作，当前应用授权与能力启停仍控制派发。创建及子终态在外层事务提交后发送有界本地/Redis 唤醒，250ms 扫描兜底。已在截止时间内完成的节点事实优先于迟到的父状态投影或取消；`RECOVERY_REQUIRED` 会使工作流失败，而不是永久占据派发名额。输入绑定按前驱缓存，并逐字段检查大小，单节点最多 16 个绑定。

首批针对性 Maven 回归 **111 项全部通过**，日志 `/tmp/stream-agent-workflows-targeted.log`；另 **4 项事务通知与取消竞争回归通过**，日志 `/tmp/stream-agent-workflows-races.log`。真实 HTTP/本地模拟 Provider 场景以两个 Worker 名额同时承载两个不同 Agent，再由第三个 Agent 接收已校验结果并汇总；验证幂等、权限隔离、失败后停止依赖派发、子任务 SSE 重放/ACK，以及共享 Trace 与 workflow/node metadata。H2 场景还覆盖独立协调实例恢复、并发扫描、外层回滚、队列饱和、Schema/绑定失败、期限和租约恢复。

Java 21 完整 `mvn -B -Dfrontend.skip=true -Dgrpc.codegen.version=1.78.0 verify` 成功：**1,142 项，1,104 项通过、38 项跳过，0 失败、0 错误**，耗时 **6 分 43 秒**，日志 `/tmp/stream-agent-workflows-verify.log`。本轮使用隔离 H2 与独立临时 Redis，结束后 Redis 进程已关闭。跳过的 **34 项依赖 MySQL、4 项依赖 Docker Sandbox**；其中新增 MySQL 专项会先建立可重复读旧快照，再让另一连接完成子任务，验证父取消读取最新完成事实。本机未配置 MySQL，因此没有把 H2 并发验证等同于 MySQL 竞争验收。

最后对等待子会话锁及派发期间跨越父截止时间的状态归类做了修正，随后重跑工作流领域、并发和真实 HTTP 的 `verify`：**20 项，19 项通过、1 项 MySQL 专项按环境跳过，0 失败、0 错误**，重新打包成功；日志 `/tmp/stream-agent-workflows-final.log`。上述全量运行与最后针对性运行分别保留归属，不把它们描述为一次覆盖最终代码的完整运行。

部署开关的 Node 回归 **9 项通过**，包括 Compose 的实际配置渲染；187 个 Java 源文件的包边界与空白检查通过。三份 OpenAPI 的 **192 个本地引用**及文档链接/JSON 示例检查通过。最终 JAR SHA-256 为 `09a79bbe3092d39e478df1c6e9f1b5f87ce324cd6bb87e2109fa51d9376b80ea`，核对 8 个工作流/任务/观测类及 V43 迁移与编译输出一致。接入方式及限制见[工作流指南](workflows.md)。

本轮未重建前端，未做真实供应商、多进程 MySQL、容量、业务质量或 Langfuse UI 验收，也未推送、部署、重启服务或开启工作流开关。当前实现是固定依赖图编排；动态规划、自主 Agent 转交、人工交互、写工具、循环、定时执行及父工作流聚合 SSE/ACK 仍不在本次范围。

## 2026-10-27 工程内应用任务 Trace 补齐

应用 API v1 / v2 在切换数据库线程前捕获 HTTP Observation，上下文随 Run 同事务持久化，串联受理、排队、Worker、模型 / 工具 / RAG、聚合输出落库、终态持久化、SSE 订阅与可选业务 ACK。幂等重试保留原 parent，重新领取按 execution epoch 区分；队列 span 使用数据库记录的实际区间，输出按执行尝试汇总，避免逐 token 增加 span。SSE 统计止于 Publisher 交付，ACK 成功以外层事务提交为准；fencing 拒绝与结果校验失败不会误报为成功落库。

针对性回归 **71 项全部通过**，日志 `/tmp/stream-agent-task-tracing-targeted.log`。新增真实 HTTP 场景验证 v1 / v2 的入站 W3C parent、数据库 parent、模型及工具调用、未 ACK 重放、业务 ACK 使用同一 Trace，并检查关闭正文采集时无凭据、请求或结果原文泄漏。另覆盖事务回滚、幂等重试、异步模型 metadata 隔离、旧 epoch 拒绝、错误结果、订阅取消与新增观测边界故障隔离。测试显式启用 `@AutoConfigureObservability`，避免 Boot 默认禁用测试环境上下文传播；OTLP 网络导出仍关闭。

Java 21 完整 `mvn -B -Dfrontend.skip=true -Dgrpc.codegen.version=1.78.0 verify` 成功：**1,082 项，1,045 项通过、37 项跳过，0 失败、0 错误**，耗时 **6 分 27 秒**，日志 `/tmp/stream-agent-task-tracing-verify.log`。使用隔离 H2 和本轮独立临时 Redis，Redis 相关条件测试已执行，结束后临时进程关闭；跳过项依赖未配置的 MySQL（33）或 Docker Sandbox（4）。182 个 Java 源文件的包边界检查、文档 102 个本地链接目标及空白检查通过。

JAR SHA-256 为 `ec068eb3c2a672a8f11e345bb4c7d630c41064325836d8258b11494187916b82`；核对 TaskTelemetry、API parent 捕获、SSE 交付、Worker 和模型观测五个边界的打包类与编译输出一致。README、[Langfuse 追踪契约](langfuse.md#应用任务的工程内追踪契约)与观测说明已同步。本轮未重建前端、未做容量压测或真实 Langfuse UI / Collector 联调，未开启运行实例导出，也未推送、部署或重启服务；旧任务缺失的历史 parent 和 spans 无法追补。

## 2026-10-27 模型协议适配与应用业务 ACK

新增 connect 0.1.0 协议适配，默认 Chat Completions / Magpie 路由保持原行为。Responses、Anthropic、Gemini 的普通文本和函数工具流经过本工程的 HTTP/SSE、累计预算、超时、取消与工具终态校验。响应最终工具集合不一致、源流截断、未支持的 thinking 等均拒绝执行工具；失败终态中合法的用量仍会记录。

应用 v1/v2 新增可选持久 consumer、状态查询与累计业务 ACK。V42 将确认与出库水位保存到数据库；重连不允许用 `Last-Event-ID` 跳过未确认事件，终态清理受所有已注册 consumer 的最小 ACK 约束。回归覆盖实例更换、密钥轮换、并发及重复 ACK、事务回滚、租户/协议隔离、固定预览投影、清理竞态及被阻塞任务不饿死其他清理任务。

完整 Java 21 `mvn -B -Dfrontend.skip=true -Dgrpc.codegen.version=1.78.0 verify`：**1,050 项，1,011 项通过、39 项跳过，0 失败、0 错误**，耗时 7 分 33 秒，日志 `/tmp/stream-agent-connect-ack-verify.log`。随后用独立临时 Redis 补跑 `RedisOutputNotificationTest` **5 项全部通过**（包含先前跳过的 2 项），日志 `/tmp/stream-agent-connect-ack-redis.log`。合计该套件已有 **1,013 项通过，剩余 37 项依赖未配置的 MySQL（33）或 Docker Sandbox（4）**。模型转换 45 项、真实 HTTP 模型协议 40 项、新增 ACK 领域 10 项及两个真实 HTTP ACK 场景均通过。使用隔离 H2 与临时 Redis，没有对演示业务库执行迁移或创建真实模型任务。

模型配置的 Node 回归 7 项、包边界检查及四套 Kubernetes 清单的路由/数据库预算检查通过。Python SSE 示例的 8 项回归验证事务后 ACK、丢失响应后的终态重放/快照、去重、残缺帧和本地 checkpoint 丢失拒绝恢复；已加入 CI。v1/v2 OpenAPI JSON 与本地引用检查通过。参考业务 HTTP 服务的监听队列增至 32，避免 8 路幂等并发测试在进入 HTTP 处理前因默认队列过小重置连接；相关 5 项回归通过。

打包 JAR 包含 connect 0.1.0、Gson 2.13.2、MIT 许可文件及 V42 迁移，SHA-256 为 `c15b6cfc3f45ba7b9b107a1b5cd7907b2ea4615c78d68573e33e5682e5f724c2`。本轮未重新构建未变更的前端、未做真实供应商凭据联调、MySQL 迁移验收或容量压测，也未推送、部署或重启当前服务。ACK 保证至少一次交付，不能代替业务方的原子更新与幂等；未处理 consumer 不会自动失效。

## 2026-10-22 同步远端并合并企业化实现

main 从 ee25385 快进到 origin/main 的 fe41ed0，纳入重连提示清理、服务端心跳探测及文字 / 工具选择共用流式请求。恢复全部本地企业化实现，处理 SessionRuntime、WebSocketConfig 和两份说明的四处冲突：保留批量 checkpoint / 续租和身份关闭 4401，同时接入服务端 heartbeat.ping，不重新引入每连接轮询的逐项数据库检查。184 个原有未跟踪文件与同步前备份逐字节一致；无未解决冲突，空白检查通过。

合并工作树的完整后端 verify：**743 项，0 失败、0 错误、7 跳过**，11 分 08 秒，日志 upstream-sync-verify.log。随后使用新冻结 JAR 补跑 AudioGcTest 14、AudioTransferTest 9、ScimMultiProcessTest 1，**24 项全部通过，无跳过**，50.970 秒，日志 upstream-sync-packaged.log，覆盖首轮依赖打包产物而跳过的三个场景。另四项容器沙箱测试仍因本机无 Docker 未执行。完整 Chromium **129 项全部通过**，6.6 分钟，日志 upstream-sync-browser.log，包含新心跳、重连、账号隔离与企业登录流程。

新冻结包 upstream-sync-fe41ed0-final.jar SHA-256 **52e43ce5d00d064709527eca9c20ad4a166e256a235a8fba24a9fc4e50c49167**，385 个应用 / 资源条目与 target/classes 逐字节一致；浏览器与双 JVM 使用相同摘要。双 JVM 共享预算、重启、跨节点 OIDC、任务取消和 WS 4401 通过，单次撤权观测 144ms 不作为 SLO。临时测试 MySQL / Redis 已关闭。

本轮未重跑万连接容量，之前 ef6a26b2 构建的容量与演示交付目录仍归属原摘要，不作为新构建的容量证据。没有向生产环境发布；代码同步和本机验证不能替代目标环境、真实身份源、容器及长期稳定性验收。

## 2026-10-22 万连接重复批次延长验证

当前冻结应用 ef6a26b2042694292832dd2d51bb7b23b1148ee93412189e515d9ad41ca490eb，原生六 JVM / MySQL / Redis，10000 条认证连接、200 租户，180 秒在线保持后，三个阶段各十批、每批 64 任务、阶段至少五分钟。16:37:37 至 16:56:11 UTC，约 18 分 34 秒，**1920 个任务全部完成**，100 次跨入口重连，意外断连 / 协议错误为零。

健康 / Redis 实际停机 / 重启恢复各完成 640 任务。30 个逐批数据库断言全部通过：热点峰值均为 2，48 个普通任务均在已接受热点仍排队时完成。538 次采样无错误，连接池等待峰值 8、超时计数为零。退出输出提示 pending=0，4214 条待释放连接租约在 263ms 排空，最终两个 Runtime 名额均零。cleanup.json 确认自有进程退出、库删除、凭据移除，外层测试 MySQL 正常关闭、13306 无监听。

证据目录 native-capacity-n_xuew1g，日志 capacity-10k-repeated.log。runnerSha256 为 8d191c7604b82223ec1d00371366d40dd989ee658e784ef96891c5ec530537d1，harnessSha256 为 174c842ed72615978a1953a519f11acecffb5d3087a879aff11f8e76ef9f31f3。已同步[容量报告](capacity.md#2026-10-22-万连接三阶段重复批次验证)及 JSON，JSON 和空白检查通过。没有应用或工具变更，不重跑无关功能测试。

本次为顺序重复有限批次，剩余窗口只保持连接；不是恒定到达负载。fake 模型 / 测试 JWT、单主机 loopback 不代表生产身份源、模型吞吐、TLS / 代理、跨主机或小时 / 天级 soak 完成，企业部署目标与外部联调仍未完成。

## 2026-10-22 有界重复批次负载工具

原生与 Node 入口增加 activity-rounds（默认 1，范围 1–100），阶段内顺序重复活动批次，总数断言、阶段报告和数据库逐批公平性核对同步更新。报告保留单批 cohorts，多批用 activityBatches，不混淆最后一批与阶段聚合。CI 的热点原生场景改为两批，未运行远端 CI。

默认 100 连接三阶段单批 24 任务通过，证据 native-capacity-lr37beua；1000 连接、每阶段两批、每批 32 任务共 192 任务通过，证据 native-capacity-9mnuel8k。六批数据库核对热点峰值均 2、16 个普通任务均在已接受热点排队时完成；两次意外断连 / 协议错误为 0，Redis 实际停机 / 重启。清理记录均确认自有进程退出、库删除、凭据移除，外部 MySQL 正常关闭。

应用仍使用 ef6a26b2042694292832dd2d51bb7b23b1148ee93412189e515d9ad41ca490eb。runnerSha256 为 8d191c7604b82223ec1d00371366d40dd989ee658e784ef96891c5ec530537d1，harnessSha256 为 174c842ed72615978a1953a519f11acecffb5d3087a879aff11f8e76ef9f31f3。两个入口均验证零、超限及小数轮数在访问服务前拒绝；Node 语法、Python 编译和空白检查通过。只改压测工具、CI 与文档，未改变应用；没有声称新工具已完成万连接长期负载或持续到达公平性验收。

## 2026-10-22 数据库连接池持续等待告警

新增 AgentDatabasePoolWaiting：hikaricp_connections_pending 大于零持续五分钟，保留实例和连接池维度，不将健康副本平均后掩盖故障。新增两个时序组，覆盖五分钟前不触发、持续等待触发、恢复清除、其他实例 / 池隔离、瞬时高等待及间断等待重置。

promtool 3.2.1 检查 **15 条规则**，完整 **25 组时序回归全部通过**，git diff 空白检查通过。规则由现有 CI promtool 步骤加载，未运行远端 CI。本轮仅修改告警和说明，没有应用或依赖变更；没有部署 Prometheus 或配置通知接收方。告警只证明各次观测存在排队，不证明同一请求等待五分钟或实际数据库故障，排查边界见[说明](observability.md#数据库连接池持续等待)。

## 2026-10-22 S3 与 SCIM 联合 Kubernetes 覆盖

提取共享 SCIM Kustomize Component，原 kubernetes-scim 引用该组件；新增 kubernetes-s3-scim 基于既有 S3 覆盖引用同一组件。重构前后 SCIM 渲染资源逐项完全相同。联合覆盖实际渲染通过：S3 backend 保留、本地音频 PVC / 三角色音频卷及挂载移除、三角色只读同步 Secret 与附加配置入口保留，邀请 / 登录 / SCIM / WS 路由齐全，未新增管理或 actuator 路由。

联合清单通过数据库预算检查，CI 增加渲染与预算步骤，未运行远端 CI。git diff 空白检查通过。只改部署、CI 和文档，没有应用或依赖变更；没有访问真实 S3、迁移音频、创建 Secret 或向集群发布，不将渲染检查作为云身份 / 网络 / 运行权限证明。

## 2026-10-22 独立 YAML 同步配置的双进程验证

ScimMultiProcessTest 将同步开关、共享额度、三个租户的凭据摘要与固定角色从 SPRING_APPLICATION_JSON 移到独立只读临时 YAML，通过 SPRING_CONFIG_ADDITIONAL_LOCATION 由两个实际 JVM 及重启进程加载。其余测试依赖仍在私有进程环境中；文件不含原始同步凭据，报告仅新增固定 configuration source。

冻结构建 ef6a26b2042694292832dd2d51bb7b23b1148ee93412189e515d9ad41ca490eb 的场景 **1 项通过，0 失败 / 错误 / 跳过**，测试 13.32 秒，Maven 17.950 秒，日志 scim-external-yaml-multi.log。12 次并发写入仍为 5 成功 / 7 限流，轮换 / 重启保额、租户隔离、跨节点 SSO、两端旧登录拒绝、任务取消、4401 和重新启用后新登录均通过。停用至观察关闭单次 81 ms，不作为 SLO。

子进程、私有 JAR 快照和临时 YAML 均已清理，测试 MySQL 正常关闭，git diff 空白检查通过。只修改测试与文档，没有应用或依赖变更。实际文件加载证明不能代替 Docker UID / Kubernetes Secret 权限或真实部署验收；未重新运行全量测试。

## 2026-10-22 渲染部署与连接预算一致性

增加只读 check-kubernetes-budget.py，在原预算计算通过后，将仓库渲染清单中的角色、副本 / HPA 上限、ConfigMap / 显式环境连接池和滚动 surge 与声明预算比较；不访问数据库、集群或 Secret。新增 5 组回归，覆盖当前预算、扩容 / 池 / surge 漂移、HPA、显式池覆盖及角色缺失 / 重复，全部通过。基础、S3、SCIM 三套实际 Kustomize 渲染均通过核对，当前稳态 72、含终止和预留的需求 212，不超过示例 256。

CI 添加固定 PyYAML 6.0.2、回归和三套清单检查，未运行远端 CI。空白检查通过。未修改应用、重跑功能测试或改变线上参数。该工具不证明实际 MySQL 限额、运行时配置覆盖或终止中副本上界，不能单独批准生产发布；支持范围见[数据库预算](database-budget.md#渲染清单与预算一致性)。

## 2026-10-22 Kubernetes 邀请页面路由补齐

发现基础 Ingress 缺少已实现的 /invite.html 及 /invite.js、/invite.css，导致按原白名单部署时邀请入口不可达。新增三个 Exact 路径到 agent-gateway:http，不扩大为根路径 Prefix；邀请 API 继续使用原 /api/login Prefix。应用和邀请协议未改。

kubectl 1.34.1 实际渲染基础、S3、SCIM 三套 Kustomize 清单，按 invite.html 中 href / src 提取的资源逐项检查：页面及两个依赖各存在一个 Exact 路由，后端正确，登录 API 与 TLS 保留，未暴露 /api/admin 或 /actuator。git diff 空白检查通过。没有运行真实集群 / Ingress 控制器，也没有重跑应用或浏览器；此前邀请浏览器场景证明应用行为，本轮仅证明清单路由配置。

## 2026-10-22 Kubernetes SCIM 入口与配置覆盖

新增可选 deploy/kubernetes-scim，以基础清单为资源，为三个应用 Deployment 挂载必需 agent-scim Secret 的 scim.yml，设置只读挂载与 0440 文件权限，使用原 fsGroup 10001；在原 TLS Ingress 增加 /api/scim/v2 前缀。默认基础清单不新增同步入口。Secret 内容由部署者提供，不包含默认摘要或原始凭据。

kubectl 1.34.1 kustomize 实际渲染成功。逐项比较基础与覆盖结果：原环境变量、卷和挂载完整保留，三个角色使用相同必需 Secret；TLS 保留，SCIM 路径仅一个，未新增 /api/admin 或 /actuator 路由。git diff 空白检查通过。CI 加入该覆盖的渲染步骤，未运行远端 CI。操作及轮换说明见[部署说明](scim-provisioning.md#kubernetes-可选入口与配置挂载)。

只修改部署、CI 和文档，未改应用或重跑功能测试。未向集群应用清单，渲染不能验证 Secret 实际读取权限、集群准入、Ingress 路由或目录可达性；S3 与 SCIM 的组合由站点另行叠加，不将本覆盖描述为已经验证的联合部署。

## 2026-10-22 最新 SCIM 构建万连接故障容量复测

冻结构建 ef6a26b2042694292832dd2d51bb7b23b1148ee93412189e515d9ad41ca490eb 完成原生六进程试验：两个 Gateway / Runtime / Worker，真实 MySQL、独立 Redis，10000 条认证连接、200 租户，180 秒在线保持，健康 / Redis 实际停机 / 重启恢复各保持 30 秒。负载阶段为 16:13:35 至 16:18:47 UTC。工具正常退出并报告 passed，证据目录 /tmp/stream-agent-toolchain/native-capacity-h43uumft，入口日志 enterprise-current-capacity.log。

三阶段共 192 个任务全部完成，100 次跨入口重连，意外断连和协议错误均为 0。每阶段热点租户 16 个、48 个普通租户各 1 个。数据库时间线逐阶段确认热点运行峰值 2，48 个普通任务均在热点仍有已接受任务排队时完成。负载结束 pending 为 0；退出时数据库待释放连接租约 1375 条，145 ms 排空，运行时连接名额最终均为 0。不能将正常退出瞬间的待释放租约当作泄漏，也不能据此证明任意故障下的回收延迟。

runnerSha256 为 e0e1a5122898487e9cb97fe6b263dc6906e7e3274dce0829ad3d219f2901e96e，harnessSha256 为 661e578b1db480f5dfac9232a323a77da041e93c87d1313319eb381915a5c4ac。cleanup.json 确认全部自有子进程退出、隔离库删除、临时凭据移除，外部测试 MySQL 已正常关闭。应用和压测工具未改。

本轮仍为单主机 loopback、fake 模型及测试 JWT，在线连接不是并发模型调用；没有真实 IdP、TLS / 代理、跨主机、持续到达公平性、同步或撤权风暴以及长期 soak 结论。结果只补齐最新版短时万连接验证，不代表生产容量验收完成。

## 2026-10-22 完整浏览器回归与跨账号恢复关闭码

完整 Chromium 回归使用冻结 scim-read-snapshot-final.jar，摘要 ef6a26b2042694292832dd2d51bb7b23b1148ee93412189e515d9ad41ca490eb，共 126 项：**125 通过、1 失败**，5.4 分钟，日志 enterprise-current-full-browser.log。失败位于 user-isolation 的跨账号盗用恢复凭据场景：旧断言要求 command.nack 拒绝，当前身份失效协议会关闭连接。不能把此轮描述为全量通过。

仅更新该测试为严格要求 WS **4401**，不接受任意连接关闭或网络错误；仍验证 HTTP 拒绝、无 session.ready / text.delta 泄露、Bob 无旧历史，以及切回 Alice 后待发消息恢复。整个 user-isolation spec 修正后通过，日志 enterprise-isolation-browser-final.log。未修改应用、依赖或冻结 JAR，未再次运行完整 126 项；其他 125 项的结果归属首轮，修正后的隔离专项归属后轮。未证明生产身份源、目标环境部署或持续容量。

## 2026-10-22 当前工作树完整后端回归

当前工作树执行 Maven verify，Java 21、frontend.skip=true、ARM 本机 grpc.codegen.version=1.78.0。启用独立原生 MySQL 13306、Redis 13379，并显式提供 REDIS_TEST_BIN、age 和 MySQL CLI；三个打包测试入口 AGENT_SCIM_TEST_JAR / AGENT_TRANSFER_TEST_JAR / AGENT_GC_TEST_JAR 均指向上一已核对的 scim-read-snapshot-final.jar，摘要 ef6a26b2042694292832dd2d51bb7b23b1148ee93412189e515d9ad41ca490eb。日志 /tmp/stream-agent-toolchain/enterprise-current-full-verify.log。

**738 项，0 失败、0 错误、4 跳过，BUILD SUCCESS，11 分 07 秒**。即 734 项实际通过，不能称 738 项全部通过。跳过的是 SandboxAgentIntegrationTest 1 项、SandboxIsolationTest 3 项：本机未设置 SANDBOX_TEST_ENABLED，未运行 Docker 容器沙箱。其余涵盖账号邀请 / 登录 / OIDC 撤权、SCIM 双 JVM 和列表并发、租户权限与资源、数据库恢复、音频迁移 / GC、真实 Redis 停机恢复、输出重放、工具及 Worker；此前完整回归中的 Redis 二进制缺失错误本次未出现。

本次跳过前端重新构建，没有重新运行浏览器、万连接或生产身份源；不能代替目标环境容量、容器部署和沙箱隔离验收。仅生成本地构建结果，未发布或修改生产系统。完成后关闭本轮 MySQL / Redis，临时多进程测试 JAR 已清理。

## 2026-10-22 SCIM Compose 配置交付

新增本地与分角色可选覆盖清单，使用必填 AGENT_SCIM_CONFIG_FILE 将仓库外配置只读挂载到 /run/secrets/scim.yml，禁止自动创建源路径目录。分角色清单覆盖 Gateway / Runtime / Worker，保证相同启动配置；不改变默认关闭状态，也不提供原始凭据。操作步骤见[配置挂载](scim-provisioning.md#compose-配置文件挂载)。

使用独立 Docker Compose v2.39.4 二进制执行真实 config 合并，两套清单均通过；逐项比较合并前后的环境变量和卷，确认全部原有值及音频卷保留，新增挂载只读且关闭 create_host_path。移除 AGENT_SCIM_CONFIG_FILE 后，两套清单均明确拒绝解析。PyYAML 语法 / 挂载约束和 git diff 空白检查通过。Verify 工作流加入两套覆盖的 config --quiet 检查，未运行远端 CI。

仅配置和文档变更，未重新构建应用或重跑后端 / 浏览器。Compose config 不验证源文件可读性、容器 UID 权限、应用绑定或实际容器启动；本机未安装 Docker Engine，尚未执行容器运行验收。生产身份源和目标环境容量仍待验证。

## 2026-10-22 SCIM 列表快照与变更隔离

目录列表改为一条只读 SQL，在同一语句快照返回总数和当前页，不再持有租户策略写锁，也不因读取创建策略记录。候选集合仅含资源 ID，有限分页后连接响应字段，外层连接显式限定租户。空页和 count=0 保留正确总数；内部 API 拒绝继承已有写事务。与变更重叠的读取允许返回变更前的完整快照，不保证跨分页请求的一致快照；提交后新读取反映新状态，旧 ETag 更新仍返回 412。

旧实现的暂停读取阻塞停用、导致写操作三秒超时，保留 scim-read-lock-before.log。首轮 H2 HTTP / 用户 / 并发组合 26 项通过。最终原生 H2 / MySQL 组合 ScimHttpTest 11、ScimMutationLimitsTest 10、ScimReadConcurrencyTest 6、ScimUsersTest 28、ScimAccessTest 7、ScimProtocolTest 6、ScimRequestsTest 3，共 **71 项，0 失败、0 错误、0 跳过**，package 成功，48.692 秒，日志 scim-read-snapshot-native.log。覆盖暂停读取时停用和新增仍提交、读取自身总数与内容一致、旧登录立即拒绝、跨租户资源 ID 碰撞不串页、空页和无策略读取不写库。

补充旧快照 ETag 不能重新启用账号后，并发组合 6 项及冻结包双 JVM 场景 1 项，共 **7 项通过**，24.911 秒，日志 scim-read-snapshot-final.log。双 JVM 验证 12 次写入共 5 成功 / 7 限流、重启保额、跨节点 OIDC、两端撤权、待执行任务取消、WS 4401 和重新启用后新登录。停用到观察关闭的本机单次值 73 ms，不代表延迟 SLO。OIDC / 用户登录两个 Chromium spec **35 项通过**，2.3 分钟，日志 scim-read-snapshot-browser.log。

冻结 JAR /tmp/stream-agent-toolchain/scim-read-snapshot-final.jar SHA-256 **ef6a26b2042694292832dd2d51bb7b23b1148ee93412189e515d9ad41ca490eb**，383 个应用 / 资源条目与 target/classes 逐字节一致，183 个依赖与上一过滤构建一致；双 JVM 和浏览器使用同一摘要。没有 schema 或前端变更。测试 JAR 私有快照已清理，测试 MySQL 已关闭，13306 / 13379 无监听。未重跑全量后端 / 浏览器或万连接，未联调生产身份源；只读查询仍占用数据库连接和扫描资源，不能据此证明大目录查询容量。

## 2026-10-22 有界 SCIM 组合过滤与时间精度

ScimProtocol.filter 由单项 eq 正则替换为有界词法 / 语法解析。支持 and / or / not、括号和标准优先级；userName / externalId / id / 显式 OIDC subject 的 eq / ne / co / sw / ew / pr，active 的 eq / ne / pr，以及 meta.created / meta.lastModified 的相等和时间范围。核心 schema 限定前缀可用于字段。固定字段表产生 SQL 标识符，用户值始终参数绑定，Filter 参数列表不可变且字符串表示脱敏。

最多 1024 字符、256 Token、32 属性判断、16 层括号和 255 字符比较值；类型、字段、操作符、JSON 字符串、非法 Unicode、日期、结构或预算不符均拒绝为 invalidFilter。存在性与否定使用确定的布尔语义，允许查询缺失 externalId。字符串通配字符作为字面子串，userName 按既有 ASCII 账号规则折叠，其他支持字段精确匹配；额外长度比较避免 MySQL VARCHAR 尾部填充使用户名误匹配。时间按持久化毫秒和请求的实际小数精度比较，不将亚毫秒值截断后当作相等。

scim-filter-before.log 保留旧实现拒绝组合表达式的失败。首轮 H2 组合触发 REVERSE 函数不可用，保留 scim-filter-first.log；改用 H2 / MySQL 均支持的 LOCATE / RIGHT / CHAR_LENGTH，不引入通配符转义或数据库函数扩展。随后原生 ScimHttpTest 11、ScimMutationLimitsTest 10、ScimUsersTest 26、ScimAccessTest 7、ScimProtocolTest 6、ScimRequestsTest 3，共 **63 项，0 失败、0 错误、0 跳过**，package 成功，44.413 秒，日志 scim-filter-native.log。验证逻辑优先级、空值与存在性、字面百分号 / 下划线 / 反斜杠、尾部空格、时间范围 / 时区 / 亚毫秒、深度和判断数量边界、参数注入与真实 HTTP。带 OR / NOT 的表达式不能越过租户、删除墓碑或人工接管条件。

补充 Unicode 子串场景在 H2 / 真实 MySQL **2 项通过**，6.607 秒，日志 scim-filter-unicode.log，验证重音大小写与重音差异、emoji 和中文后缀及尾部空格。后一次仅改测试，生产类与冻结包保持一致。表达式预算只约束解析和 SQL 大小，不证明任意租户数据量的扫描成本；包含、否定和时间范围仍需目标数据量验收。

冻结包双 JVM MySQL 场景 **1 / 1 通过**，测试 16.88 秒、Maven 21.721 秒，日志 scim-filter-multi.log，保留共享写预算、重启保额、跨节点 SSO 与 4401 撤权链路。完整 OIDC / 用户登录 Chromium 两个 spec **35 / 35 通过**，2.3 分钟，日志 scim-filter-browser.log；没有 SCIM 专用浏览器管理页，过滤入口由实际 HTTP 测试覆盖。

只读 JAR /tmp/stream-agent-toolchain/scim-filter-final.jar SHA-256 **71c85d19a52933852b2be009b85be8fae54c96bc0169b5e02dad9171a5461b74**。382 个应用 / 资源条目与 target/classes 一致，183 个依赖与上一身份关闭构建一致；双 JVM 与浏览器使用相同冻结摘要。没有 schema 或前端变更。测试 MySQL 正常关闭，13306 / 13379 无监听，私有测试 JAR 快照已清理。未重跑全量后端 / 浏览器、万连接或大数据查询压力；未联调生产目录。字符串顺序比较、Groups、多值 valuePath 等仍未支持，当前范围见[过滤说明](scim-provisioning.md#http-支持范围)。

## 2026-10-22 SCIM 故障与身份分类持续回退告警

新增 AgentScimServiceFailures，按 job / instance 合并 HTTP busy / unavailable 与共享变更准入 unavailable 的五分钟失败速率，条件持续两分钟后告警。同一实例双来源只产生一条告警，预算事务故障即使尚未形成 HTTP 响应仍能被检测。success / limited / unauthorized / invalid / conflict / not_found 及准入 accepted / limited 不触发；没有加入身份、租户或凭据标签。

新增 AgentIdentityVerificationFallback：按实例检测 runtime.identity_check / deferred 五分钟平均速率大于每秒 1 次并持续五分钟。它关注持续分类名额不足，不把回退当作授权绕过；单次集中撤权回退、低速回退和其他 operation 在用例中均不触发。两条规则保留实例范围，健康副本不掩盖故障；只有滚动条件的 for 时长得到验证，不声称每个请求连续失败。

新增五组时间序列，覆盖 SCIM 实例隔离、HTTP / 准入双信号去重、无 HTTP 信号的准入故障、正常拒绝 / 结果排除、进程计数器重置、恢复清除，以及身份分类 for 延迟、持续高回退、低回退、单次突发与无活动。首轮身份分类测试提前在 6m 期待触发，实际五分钟 rate 在初始样本不足时需要预热；修正为 7m 尚未触发、8m 已触发，不修改规则或缩短 for。

promtool 3.2.1 最终检查全部 **14 条规则**，完整 **23 组规则回归全部通过**。Docker 与 Kubernetes 两份 Prometheus 配置的 syntax-only 检查通过；它不验证本机不存在的容器挂载路径或真实服务发现。规则本身已单独加载检查，git diff 空白检查通过。Verify 工作流原有同版 promtool 步骤会执行更新后的同一文件，未运行远端 CI。

本轮仅修改告警、时序回归及说明，没有修改或重打包应用，上一冻结 JAR **9359edc4e07c20849422129cf9bf28a1ba1114482f44f103d6ba336736162b5d** 的归属保持不变。未启动 MySQL / Redis、重跑后端 / 浏览器或万连接；没有启动 Prometheus / Grafana 或接入真实 Alertmanager 通知接收方。触发条件与排查边界见[告警说明](observability.md#scim-与身份续验告警)。

## 2026-10-22 身份失效关闭语义与有界续验

Runtime 明确确认当前身份失效时，以专用 gRPC trailer 标记的 UNAUTHENTICATED 结束流；Gateway 仅识别状态与标记的组合，丢弃该流尚未发送的排队输出，以应用私有 WS 4401 关闭。无标记的内部 RPC 鉴权失败、存储异常和普通断线不进入该分类。初始所有者证明失败与无效恢复凭据分开处理，后者保留原协议拒绝；合法只读用户的执行权限拒绝仍保持 command.nack。没有新增数据库迁移或持久身份字段。

客户端收到 4401 后以 HTTP 续验已有证明，只有明确的 HTTP 拒绝才进入同账号认证。续验遇到 503 / 超时后，保留续验要求并退避重试，待发命令 ID / 序号不变，不新建替代 Session。失效连接的额外分类查询有独立无队列名额，默认 4、随 maintenance concurrency 配置（1–16）；满额直接关闭并回退普通 HTTP 恢复，数据库故障不伪装成身份拒绝。稳定连接批量 checkpoint 的工作预算不变。

旧冻结包分别复现服务端关闭码 1005（期望 4401，ws-identity-close-before.log）和浏览器没有触发身份续验（renewals=0，ws-identity-client-before.log）。首个后端组合 13 项有一个旧测试仍等待拒绝帧，现改为验证明确 4401、无私有内容、无 session.ready 且 epoch 不变；保留 ws-identity-close-first.log。另补合法身份但恢复凭据无效仍为原协议拒绝的负向断言。新增并发分类夹具曾误用 TransportSettings 默认构造器，编译失败保留 ws-identity-close-bounded.log；修正夹具后重新运行完整本轮组合。

最终 ConnectionCheckpointTest 8、ConnectionGovernanceTest 7、ConnectionReleasesTest 2、CurrentUserOwnershipHttpTest 4、GatewaySetupFailureTest 1、IdentityFailureTest 1、OidcBackchannelTest 18、OidcLifecycleEpochTest 12、OrganizationHttpTest 3、RunCallerPermissionsTest 2、RuntimeSchedulingTest 6、ScimHttpTest 11、TransportIntegrationTest 5、UserLoginHttpTest 10，共 **90 项，0 失败、0 错误、0 跳过**，package 成功，1 分 46 秒，日志 ws-identity-close-final.log。含 H2 / 真实 MySQL 的 checkpoint、fencing 与生命周期；9 个受控并发失效连接仅 4 个进入额外身份查询，其余直接关闭，存储异常后名额完整归还；错误状态或缺少 trailer 不被标为身份拒绝。这不是目标规模撤权压测。

最终冻结包的双 JVM MySQL 场景 **1 / 1 通过**，14.73 秒、Maven 19.964 秒，日志 ws-identity-close-bounded-multi.log。保留 12 写入总计 5 成功 / 7 限流、重启保额、跨节点 OIDC、两端旧 Token 拒绝、CREATED 任务取消与重新启用后的新 SSO；实际 WS 关闭码为 **4401**。从发起停用请求到完成两端授权检查并观察关闭的本机观测为 135 ms，仍不作为延迟 SLO。

完整认证、客户端生命周期、OIDC、用户登录四个 Chromium spec **54 / 54 通过**，3.0 分钟，日志 ws-identity-close-bounded-browser.log。新增 4401 后先遭遇续验 503、随后再次续验成功的场景：不重复询问仍有效的身份，不丢待发命令，不创建第二个 Session，同一消息最终只执行一次。原登录恢复、Cookie / 用户切换、邀请、会话管理及委派继续通过。中间包 54 项也通过，日志 ws-identity-close-browser.log；最终结果使用下述新摘要重跑。

只读 JAR /tmp/stream-agent-toolchain/ws-identity-close-bounded-final.jar SHA-256 **9359edc4e07c20849422129cf9bf28a1ba1114482f44f103d6ba336736162b5d**。376 个应用 / 资源条目与 target/classes 一致，durable-client.js 与源文件一致，183 个依赖与上一共享预算构建一致；最终双 JVM 与浏览器使用相同冻结摘要。测试 MySQL 正常关闭，13306 / 13379 无监听，私有多进程 JAR 快照已清理。未重跑全量后端 / 浏览器、万连接或生产 IdP，没有证明大规模撤权时效、真实模型执行中取消或新关闭码的生产代理互通，协议与回退语义见[连接治理](connection-governance.md)。

## 2026-10-22 打包 JAR 的双 JVM 同步预算与跨节点撤权

新增 ScimMultiProcessTest：两个独立打包应用 JVM，各含 Gateway / Runtime / Worker、独立 HTTP / gRPC 与连接池，共用真实 MySQL 的随机隔离测试库。使用本机签名 OIDC fixture、fake 模型、关闭 Redis / Kafka，Worker 轮询延长以保留 CREATED 任务。独立随机同步凭据只经子进程环境提供，报告不含身份 / 凭据。对外只监听 loopback，不连接企业目录或付费模型。

额度 5 的同一租户经两个入口并发提交 12 个不同账号，验证 **总计 5 个 201、7 个 429**，数据库仅有 5 个同步资源且计数为 5。轮换密钥仍 429；另一个租户可独立创建，跨租户凭据 401。停止再启动一个 JVM，逐项比较数据库时间窗口与计数不变，窗口内新写入继续 429。三个租户的同步凭据互不共用。

从节点 A 发起授权流程、节点 B 回调、节点 A 换取应用 Token，两个入口都能识别登录；在节点 B 建立真实 WebSocket 和已接收未执行任务。节点 A 的 SCIM 停用事务后，两个入口均立即拒绝旧 Token，任务变为 CANCELLED、连接 epoch 推进，节点 B 的 WebSocket 实际关闭。经另一入口重新启用，旧 Token 仍被两端拒绝，新跨节点 SSO 恢复两端访问。

首轮测试编译误用超过十组参数的 Map.of，保留 scim-multi-process-first.log；改为 ObjectNode 报告后场景通过，日志 scim-multi-process-run.log。随后补打包文件的私有只读快照、清理全部子进程后删除快照、重启前后窗口逐项比较及测试端口去重。最终 **1 个多进程场景通过，0 失败、0 错误、0 跳过**，测试 13.16 秒、Maven 17.620 秒，日志 scim-multi-process-final.log。最终本机从发起停用请求，到完成两个授权拒绝检查并观察连接关闭为 **89 ms**；关闭码为 **1005**。这是一份 fixture 观测，不是生产关闭码契约、分位数、吞吐或撤权 SLO，任务也未进入真实模型执行。

测试使用冻结 JAR SHA-256 **f69c2b3e7618473d24c9fea5b7b8c5dc5226063168539681d22a86e8e6c7657e**，与上一共享预算构建相同。本轮只改测试、CI 和说明，生产代码 / 资源 / 依赖未改；375 个应用 / 资源条目继续与 target/classes 一致。私有 target/scim-process-logs/cluster-* 保留子进程日志与去身份化 result.json，测试 JAR 快照已清理。子进程及测试库已清理，测试 MySQL 正常关闭，13306 / 13379 无监听。

Verify 工作流在 verify / package 后新增显式的 AGENT_SCIM_TEST_JAR 场景步骤；YAML 和步骤结构本机检查通过，未声称远端 CI 已运行。未重跑全量后端 / 浏览器或万连接；没有证明生产 IdP、TLS、Redis 故障、执行中模型取消或同步风暴容量，复现与边界见[双进程说明](scim-provisioning.md#双进程验证与复现)。

## 2026-10-22 SCIM 跨副本变更预算与失败不退额

V31 在现有租户策略行增加 scim_mutation_window / scim_mutation_attempts，不创建请求、密钥或地址级记录。ScimMutationLimits 使用数据库时间、租户行锁和一致配置的 mutation-requests-per-minute（默认 60）共同限制全部副本的账号写入尝试；密钥轮换不重置计数。窗口到期后重新建立，数据库时间回退不补额，非法负计数拒绝。进程内总请求和并发准入保持原边界；此处只新增共享写入尝试预算，不宣称所有读取或入口请求都成为集群严格限速。

HTTP POST 新建、PUT、PATCH、DELETE 在读体与前置检查后，通过独立已提交事务扣额，再进入账号事务；业务非法、版本冲突、审计失败及账号事务回滚不退额。禁止从已有事务内调用准入，避免计数与业务回滚被合并。额度满返回 SCIM 429，预算数据库不可用则拒绝变更；GET 与发现路径不消耗共享写预算。新增固定 accepted / limited / unavailable 准入计数，不带身份或异常标签，accepted 不代表账号修改已成功。

首轮编译遗漏入口分支的闭合括号，保留 scim-shared-budget-first.log；修正后 H2 22 项有一个旧指标绝对值断言失败：新增共享预算 429 已计入同一固定 limited 类别。改为验证本次增量，保留 scim-shared-budget-h2.log。未减弱请求状态、额度或并发断言。

最终 ScimMutationLimitsTest 10、ScimHttpTest 10、ScimUsersTest 24、ScimAccessTest 7、ScimProtocolTest 5、ScimRequestsTest 3、OidcLifecycleEpochTest 12、OidcLoginTest 25、UserLoginsTest 44、UserLoginHttpTest 10、AccountInvitationsTest 14、TenantAdministrationTest 20、OrganizationMigrationTest 2、DatabaseRecoveryTest 10，共 **196 项，0 失败、0 错误、0 跳过**，package 成功，2 分 40 秒，日志 scim-shared-budget-final.log。H2 / 真实 MySQL 中两个独立准入对象的 12 个并发请求仅允许预算指定的 5 个，第二租户独立；覆盖轮换密钥、业务回滚、嵌套事务拒绝、数据库时间回退 / 过期、负计数、跨租户认证、V30 升级新增默认值且保持旧配额 / 登录。加密 MySQL 恢复额外验证非零计数与时间窗口完整保留，恢复隔离和旧登录撤销保持有效。这是同进程多连接服务实例验证，不是多 JVM 压测。

追加实际 HTTP 数据库预算读取故障注入：返回 503、无私有异常正文、不创建账号、不计成功准入；恢复后可重新创建。完整 HTTP **11 项全部通过**，16.018 秒，日志 scim-shared-budget-unavailable.log。后一次仅改测试；生产类与冻结包一致。冻结包的完整 OIDC / 用户登录 Chromium 两个 spec **35 / 35 通过**，2.3 分钟，日志 scim-shared-budget-browser.log。

只读 JAR /tmp/stream-agent-toolchain/scim-shared-budget-final.jar SHA-256 **f69c2b3e7618473d24c9fea5b7b8c5dc5226063168539681d22a86e8e6c7657e**。375 个应用 / 资源条目与 target/classes 一致，183 个依赖与上一 SCIM HTTP 构建一致；浏览器使用相同摘要。测试 MySQL 已正常关闭，13306 / 13379 无监听。未重跑全量后端 / 浏览器、万连接、生产目录或多 JVM 同步负载；旧版本 Gateway 混用不能保证新预算，升级步骤与配置边界见[账号同步](scim-provisioning.md)。

## 2026-10-22 SCIM Users HTTP、原子 PATCH 与有界准入

新增默认关闭的 /api/scim/v2/{tenant} HTTP 入口：Users POST / GET、单资源 GET / PUT / PATCH / DELETE、ServiceProviderConfig、ResourceTypes 与 Schemas。只接受独立租户同步凭据，不使用浏览器 Cookie / Origin 或管理员证明。请求体认证后再有界聚合，最大 32 KiB、完整读取期限 5 秒；严格拒绝重复 JSON 字段、大小写冲突字段和未支持的授权属性。响应使用 application/scim+json、标准 Error schema / 字符串 status、固定 detail、no-store，无登录 Cookie 或内部异常正文。

支持显式不可变 OIDC subject 私有扩展、单值 User 属性与原子最多 32 项 PATCH。先校验全部操作，再执行一次事务；条件写使用单个本服务弱 ETag，过期 412，未带条件或 * 时在租户锁内读取当前版本操作。分页默认 / 上限 100、最大 offset 10000；四个字段的单项 eq 过滤仅用绑定参数，支持属性投影，其他表达式拒绝。列表在 SQL 内过滤人工接管、管理员、密码 / 邀请或版本漂移记录，避免单项漂移阻塞全租户同步，并用联表查询避免逐项权限检查的查询放大。

对照 RFC 7643 后纠正上一阶段的 externalId 唯一性假设：V30 保留原 V29 迁移，移除旧唯一约束并建立普通查询索引，现允许同客户端重复 externalId；独立资源 ID 和显式账号 / subject 所有权不变。H2 / 真实 MySQL 的升级用例逐项比较既有映射，重复关联值仍可查询。103 个实际通过服务创建的账号验证总数、100 条分页上限、尾页、大小写与注入样例；不是 103 次真实企业目录 / SSO 负载。

ScimRequests 每进程无队列并发默认 8、租户每分钟 60、全局每分钟 1200，均可配置；全局包含非法凭据，租户桶只为已认证配置租户创建。名额覆盖实际 JDBC，取消不能提前释放运行中的名额。503 / 429 返回标准 SCIM 错误和 Retry-After。固定分类响应计数与 active / limit Gauge 无身份标签。限额按副本相加、固定窗口边界可突发，不宣称集群严格限流或生产同步风暴容量。

首轮 HTTP / 服务 / 授权 H2 共 23 项通过，日志 scim-http-first.log。新增准入测试曾误用 DatabaseTasks 为 AutoCloseable，测试编译失败保留 scim-http-admission.log；改为 finally 显式 close，14 项通过，日志 scim-http-admission-fixed.log。原生整组 ScimHttpTest 8、ScimUsersTest 24、ScimAccessTest 7、ScimProtocolTest 5、ScimRequestsTest 3、OidcLifecycleEpochTest 12、OidcLoginTest 25、UserLoginsTest 44、UserLoginHttpTest 10、AccountInvitationsTest 14、TenantAdministrationTest 20、OrganizationMigrationTest 2、DatabaseRecoveryTest 10，共 **184 项，0 失败、0 错误、0 跳过**，package 成功，2 分 32 秒，日志 scim-http-native.log。包括真实 MySQL 的查询、迁移、事务与加密隔离恢复；真实 HTTP 的跨租户拒绝、签名 SSO 后 PATCH 撤权、删除重建、错误、Cookie 独立、满额 503、窗口 429 和指标。

最后补空结果页互斥投影参数、必需的扩展声明检查及配置边界断言后，最终 SCIM 五类专项 **47 项全部通过**，33.310 秒，package 成功，日志 scim-http-final.log。再对真实 HTTP 增补无 Content-Length 分块超限 413 和未终止上传停滞 408，完整 HTTP **8 项通过**，16.138 秒，日志 scim-http-body-wire.log；后一次仅改测试，生产类与冻结包保持一致。

冻结包的完整 OIDC / 用户登录 Chromium 两个 spec **35 / 35 通过**，2.3 分钟，日志 scim-http-browser.log。它验证默认关闭的新入口不影响原登录、聊天、退出、邀请和委派界面；SCIM 本身由上述实际 HTTP 服务测试覆盖，没有浏览器专用 SCIM 管理页面。

只读 JAR /tmp/stream-agent-toolchain/scim-http-final.jar SHA-256 **1efb3925a277773f63f94d7308307c416919b737a1276bb6d9d50d994a18c1d8**。373 个应用 / 资源条目与 target/classes 一致，183 个依赖与上一生命周期构建一致；浏览器使用相同摘要。测试 MySQL 已关闭，13306 / 13379 无监听。未重跑全量后端 / 浏览器、万连接、生产目录或多副本同步负载。当前只支持[文档声明的 User 配置](scim-provisioning.md)，Groups、完整过滤语法、目标 IdP 映射与生产停用时效仍待推进。

## 2026-10-22 同步账号所有权与内部生命周期事务

V29 新增独立资源 UUID 与账号、provider、subject 摘要、externalId 唯一摘要、资源 / 账号 / 成员版本及删除墓碑。ScimUsers 只创建新的无密码账号，显式绑定不可变 subject，固定角色来自运维配置；不接管同用户名、外部 ID 或 subject 的手工账号。组织、角色和管理员保护在租户事务内复核。人工修改绑定、密码或成员版本、邀请、管理员记录或受保护角色时拒绝覆盖。

修改与删除要求匹配资源版本；停用复用账号登录撤销、任务 fencing 和 V28 旧流程隔离。删除保留禁用账号与历史、解除绑定、退役登录名并保留墓碑；同目录用户重建取得新账号，不能访问旧 Session。全部写入和审计同事务。当前只有内部服务，没有 SCIM HTTP 入口、分页查询或 PATCH；不作为外部可用同步服务交付。

H2 首轮服务与授权 14 项通过，日志 scim-users-first.log。首次原生组合 152 项有两项并发测试错误：测试只捕获用户名冲突，而生产先按预期拒绝 externalId 重复；修正为接受这两种明确的唯一性拒绝，并继续严格断言两个并发请求仅一个成功。保留 scim-users-native.log。另补删除最后审计失败后的账号、绑定、命名空间、登录、版本和审计全回滚检查。

最终 ScimUsersTest 20、ScimAccessTest 7、OidcLifecycleEpochTest 12、OidcLoginTest 25、UserLoginsTest 44、AccountInvitationsTest 14、TenantAdministrationTest 20、OrganizationMigrationTest 2、DatabaseRecoveryTest 10，共 **154 项，0 失败、0 错误、0 跳过**，package 成功，2 分 16 秒，日志 scim-users-final.log。包含 H2 / 真实 MySQL 下的并发创建与条件更新、手工账号不被接管、无孤立记录、停用撤销现有及在途 SSO、删除重建历史隔离、五种人工介入、创建 / 修改 / 删除审计回滚和 V28 升级保留全部既有身份。新增真实加密 MySQL 恢复用例保留活跃映射与删除墓碑，撤销全部旧登录且恢复库继续隔离。

完整 OIDC / 用户登录 Chromium 两个 spec **35 / 35 通过**，2.3 分钟，日志 scim-users-browser.log。它验证新组件和 V29 下原登录、聊天、退出、邀请、会话和委派功能，不包含 SCIM HTTP 请求。

只读 JAR /tmp/stream-agent-toolchain/scim-users-final.jar SHA-256 **09f31354ddcf49168be8abfd6a4fef96aa52df1e58a89ff78614e899a5eaaa3f**。365 个应用 / 资源条目与 target/classes 一致，183 个依赖不变；相对上一构建新增 V29、ScimUsers 及私有记录，UserLogins 仅将既有登录名和标签校验改为包内复用。浏览器使用相同冻结摘要。测试 MySQL 已正常关闭，13306 / 13379 无监听。未重跑全量后端 / 浏览器或万连接，未联调生产企业目录；后续接口与准入仍见[实施边界](scim-provisioning.md)。

## 2026-10-22 SCIM 租户凭据与固定角色授权基础

新增默认关闭的 ScimSettings 与独立 ScimAccess，注册配置绑定。最多 1000 租户、每租户两把摘要密钥；重复租户 / 跨租户共享摘要拒绝，固定角色来自运维配置。仅接受单一合法 Bearer Header，访问全部摘要并使用 MessageDigest.isEqual 比较，授权必须匹配路径租户，不产生用户登录。启用要求应用登录和 OIDC 同时开启。配置、授权和异常输出不携带凭据摘要或原值。

首轮 32 项中 Spring 绑定测试报 No value bound；添加明确 ConstructorBinding 后重新 package。保留 scim-access-first.log。最终 ScimAccessTest 7、OperationalSettingsBindingTest 19、AgentRuntimeConfigurationTest 6，共 **32 项，0 失败、0 错误、0 跳过**，6.423 秒，日志 scim-access-final.log。测试覆盖跨租户拒绝、轮换双密钥、重复 / 缺失 / 超长 / 合并 Header、未知凭据、默认关闭、身份系统依赖、配置边界、不可变角色、脱敏和真实 Spring Binder。

新冻结 JAR 的完整 OIDC Chromium spec **9 / 9 通过**，30.6 秒，日志 scim-access-browser.log，验证新增组件默认关闭时应用启动及原登录 / 退出 / 聊天链路。这里没有 SCIM HTTP 请求，也没有账号增停用同步成功的证据。

只读 JAR /tmp/stream-agent-toolchain/scim-access-final.jar SHA-256 **bafe8c1efc50d3d508a074147e21f5cb16fda1794cea88b4fcc51b2932977a64**。359 个应用 / 资源条目与 target/classes 一致，183 个依赖与上一身份版本构建一致；浏览器使用相同摘要。本轮未启动 MySQL / Redis，未重跑完整后端、全部浏览器或万连接负载。

SCIM Users HTTP、资源所有权、账号增停用事务、查询 / PATCH、请求准入和生产身份源互通仍待实现，见[实施边界](scim-provisioning.md)。本轮只完成后续账号同步需要的认证授权组件，不能配置为可用的 SCIM 服务。

## 2026-10-22 身份变更与在途 OIDC 流程隔离

V28 为流程记录创建时的租户登录序号，为账号及组织保存身份版本。账号 / 成员 / 组织启停、绑定变更和密码变更同事务推进版本、撤销登录并审计。最终发放在租户锁内比较版本；停用再启用、绑定改走再改回原 subject，均不能让旧流程继续成功。其他账号 / 租户的变更不取消本账号流程。组织版本仅写单条策略记录，不遍历改写账号版本；已有登录和任务撤销仍保留，因此不声称整个组织停用操作为常数成本。

oidc-lifecycle-epoch-before.log 保留修复前旧流程在账号停用后重新启用仍能成功的失败。初次真实数据库组合 148 项有两项旧迁移断言失败：新增默认字段被全表 map 比较当成原配额变化；现显式验证新增字段默认零，再逐项比较原数据，保留 oidc-lifecycle-epoch-native.log。后续 162 项通过，日志 oidc-lifecycle-epoch-final.log；组织版本优化后再次完整运行本轮专项组合。

最终 OidcLifecycleEpochTest 12、OidcLoginTest 25、OidcBackchannelTest 18、OidcLogoutCapacityTest 10、OidcLogoutMetricsTest 4、UserLoginsTest 44、UserLoginHttpTest 9、OrganizationAccessTest 17、OrganizationMigrationTest 2、DatabaseRecoveryTest 9、AccountInvitationsTest 14，共 **164 项，0 失败、0 错误、0 跳过**，package 成功，3 分 6 秒，日志 oidc-identity-floor-final.log。H2 / 真实 MySQL 覆盖五类身份变更、无关身份隔离、审计失败回滚、组织不改写账号版本、V27 升级保留旧登录和零版本流程，以及未知租户不产生永久策略记录。

完整 OIDC / 用户登录 Chromium 两个 spec **35 / 35 通过**，2.3 分钟，日志 oidc-identity-floor-browser.log。新增真实 HTTP 授权码兑换暂停，在后台停用再启用账号后释放合法 Token，旧流程拒绝，新 SSO 可聊天；密码、邀请、组织恢复、会话管理与委派界面继续通过。

只读 JAR /tmp/stream-agent-toolchain/oidc-identity-floor-final.jar SHA-256 **07965ba8c574539e92ee01570bcbba7b4db4b265d36c0f6a1432f291659638a9**。354 个应用 / 资源条目与 target/classes 一致，183 个依赖与上一容量构建一致；浏览器使用相同冻结摘要。未重跑全量后端 / 浏览器、万连接或生产 IdP；本轮恢复测试不代表生产切换演练。SCIM 生命周期同步尚未实现，继续作为后续工作。

## 2026-10-22 后台退出容量边界与批量 fencing

新增 OidcLogoutCapacityTest，以受控 SQL 构造已有登录 / 组织 / 角色 / 绑定数据，验证 10000 个事件满额拒绝且不撤销登录，过期后每次只清理 1000 条；4097 个匹配登录及 513 个匹配租户整体拒绝、无事件或审计部分提交；4096 登录和 512 租户的精确边界可全部处理。这些是合成持久状态，不是 4096 个实际 SSO 兑换或 WebSocket 负载；大登录样例也用于历史超额数据的处理验证。

修复前 H2 的 4096 登录样例触发 8192 次业务会话查询，oidc-logout-batch-before.log 保留工作预算断言失败。现状态更新和 AuthorizationFencing 每批最多 250 个登录 ID，原生 H2 / MySQL 相同样例均为 34 次相关查询，逐登录审计仍保留。该计数不包含全部 SQL、审计 INSERT、扫描行数或延迟 / 吞吐，不据此推导生产性能提升。

首个批量版本 64 项回归通过；审查后补不活跃历史范围用例，oidc-logout-batch-scope-before.log 复现 OR 匹配条件未整体分组，令已断开且只有完成历史的会话也推进 epoch。现括号限定整个登录匹配集合，再应用活跃连接 / 任务条件。活跃会话继续 fencing、任务取消，已断开的完成历史 epoch 保持原值。另在第 251 条审计注入失败，证明跨批次全部登录、Run / 连接、审计和事件均回滚；同一通知重试后完整提交。

最终 OidcLogoutCapacityTest 10、OidcBackchannelTest 18、OidcLoginTest 25、OidcLogoutMetricsTest 4、UserLoginHttpTest 9，共 **66 项，0 失败、0 错误、0 跳过**，1 分 38 秒，package 成功；日志 oidc-logout-capacity-verified.log。完整 OIDC Chromium spec **8 / 8 通过**，28.3 秒，日志 oidc-logout-capacity-browser.log，继续验证实际 HTTP 退出、密码登录保留、新 SSO 不受重复通知影响及 Prometheus 分类计数。

只读 JAR /tmp/stream-agent-toolchain/oidc-logout-capacity-final.jar SHA-256 **dfdbb61ad92d6671ed52c21551d27c66dca120f402726ec17794dfc5c528d2ed**。352 个应用 / 资源条目与 target/classes 一致，183 个依赖不变；相对上一构建只有 UserLogins.class 改变。未重跑全量后端 / 浏览器、恢复 CLI 或万连接，历史结果保持原构建归属。测试 MySQL 已正常关闭，13306 / 13379 无监听。生产 IdP 通知风暴、目标数据量 / 网络、锁等待及长期稳定性仍需验收。

## 2026-10-22 后台退出结果指标与内部故障分类

补齐 HTTP 入口固定分类计数 agent.oidc.backchannel.logout：accepted / duplicate / invalid / disabled / busy / unavailable。处理成功与重复 jti 分开计数，均为请求数；没有匹配登录的新事件仍为 accepted。无 Token / jti / tenant / subject / sid / 异常标签。准入拒绝不进入验签，坏表单不调用服务；协议仍返回成功 200、关闭 404、失败 400，不暴露内部故障。

审计故障先复现内部被错误归为 invalid_logout_token：oidc-logout-metrics-before.log 保留 1 项失败。现把密码学 / 声明验证与撤销事务的异常处理分开；撤销 / 审计内部故障返回服务不可用类别供入口记录 unavailable，同时保留事务回滚及可重试状态，对外不改变协议响应。H2 首轮 26 项通过，日志 oidc-logout-metrics-first.log。

最终真实 H2 / MySQL 的 OidcBackchannelTest 18、OidcLoginTest 25、OidcLogoutMetricsTest 4、UserLoginHttpTest 9，共 **56 项，0 失败、0 错误、0 跳过**，1 分 1 秒，package 成功；日志 oidc-logout-metrics-final.log。保留 SID / subject、并发、迟到登录、过期、迁移、密码独立与审计回滚等验证。新指标测试覆盖六个类别、HTTP 额度耗尽、坏 / 重复参数不调用验签、固定标签和无成功误计。

完整 OIDC Chromium spec **8 / 8 通过**，27.7 秒，日志 oidc-logout-metrics-browser.log。真实签名 HTTP 通知后读取实际 Prometheus 端点，accepted=1、duplicate=1、invalid=2，Token 不出现在指标中；继续验证 SSO 撤销、密码登录保留和新登录不受重复通知影响。promtool 3.2.1 检查全部 **12 条规则、18 组时序回归**通过，覆盖按实例 busy / unavailable、延迟触发、恢复清除及其他类别不告警；未接入通知接收方。

只读 JAR /tmp/stream-agent-toolchain/oidc-logout-metrics-final.jar SHA-256 **c2260236a9e372b6ca3ee6598f5b70a8b88c7df2780a3b726510116a919ada47**。352 个应用 / 资源条目与 target/classes 一致，183 个依赖不变；差异为 OidcLogin 及私有脱敏 Logout 记录、UserLogins、UserLoginController 及其编译记录，前端 / 配置 / schema 不变。浏览器使用相同冻结摘要。未重跑全量后端 / 浏览器、恢复 CLI 或万连接，前轮证据保持原构建归属。测试 MySQL 已正常关闭，13306 / 13379 无监听。

## 2026-10-22 OIDC 身份源后台退出与登录竞态隔离

新增可选 /api/login/oidc/backchannel-logout，默认关闭；配置启用且已开启 OIDC 时接受标准 form POST 的单个 logout_token。独立 JWT 类型验证器共享当前固定 RS256 公钥来源，验证 issuer / aud / iat / exp / jti、退出事件、sub 或 sid、禁止 nonce。无浏览器 Cookie / Origin / CSRF 要求，授权来自签名与声明。成功 / 幂等重复返回 200，非法或失败 400，关闭 404，不设置 Cookie、不回显 Token / 远端正文。

V27 增加 sid 摘要、事件摘要和全局锁。后台退出与最终 SSO 登录按全局锁 → 租户锁互斥；事件、对应 OIDC 登录撤销、连接 / Run fencing 和审计同事务提交，密码登录保留。sub-only 覆盖当前 provider 下跨租户的 subject，sid-only 限定会话，两者同时提供时取交集。重复 jti 不撤销后来建立的登录；15 分钟事件墓碑阻止更旧 ID Token 在退出后迟到发放。最终登录在拿锁后重新核对流程期限与 ID Token exp。每次最多 4096 登录 / 512 租户、全库 10000 事件，超限不部分处理。

H2 首轮 OidcBackchannelTest / OidcLoginTest 共 18 项通过。首次原生组合 101 项中，2 项旧分页升级 fixture 错误：V24 测试调用新版本会话写入器，缺少 sid_hash。现仅将 fixture 改为按 V24 布局种入旧登录，不修改生产 SQL 或减弱 schema 校验；保留 oidc-backchannel-native.log。修正后 103 项通过；之后再加入 ID Token 锁等待过期守卫及负向断言。

最终 OidcBackchannelTest 18、OidcLoginTest 25、UserLoginHttpTest 9、UserLoginsTest 44、DatabaseRecoveryTest 9，共 **105 项，0 失败、0 错误、0 跳过**，1 分 56 秒，package 成功，日志 oidc-backchannel-final-verified.log。真实 H2 / MySQL 验证 SID 与 subject 匹配、跨租户同 subject、错误签名 / issuer / audience / events / nonce / 时间 / jti 及 ID Token 交叉使用拒绝、默认禁用、双节点并发幂等、任务 / 连接取消、密码登录保留、审计失败原子回滚、V26 迁移保留旧登录、迟到旧 ID Token 拒绝、流程及 ID Token 过期。加密恢复验证新增事件完整保留、互斥行存在，恢复库与全部旧登录仍隔离。

完整 OIDC / 用户登录两个 Chromium spec **34 / 34 通过**，2.2 分钟，日志 oidc-backchannel-browser.log。新增实际 form HTTP 请求无 Cookie / Origin、非法和重复参数拒绝、签名通知撤销 SSO、密码登录仍有效、重复通知不影响新登录，以及正常聊天。两套 Compose YAML 解析、基础 / S3 两套 K8s kustomize 渲染、JS 语法与差异空白检查通过；未部署集群或运行远端 CI。

只读 JAR /tmp/stream-agent-toolchain/oidc-backchannel-final.jar SHA-256 **a36cdff3581f86d95ca017c2d21c873e66d89a7029de0097a84586b663136021**。351 个应用 / 资源条目与 target/classes 一致，183 个依赖不变；相对上一构建仅新增 V27、修改 OidcLogin / UserLoginController / UserLogins 与 application.properties，前端不变。浏览器使用同一冻结摘要。测试 MySQL 已正常关闭，13306 / 13379 无监听。

没有声称本轮全量后端 / 浏览器或万连接重跑、生产 IdP 接入、退出风暴吞吐、SCIM / 账号停用同步或 RP 主动全局退出完成。新锁会串行化短暂 SSO 发放 / 退出事务，真实身份负载仍需目标环境验证。协议、启用顺序、边界见[后台退出](oidc-backchannel-logout.md)。

## 2026-10-22 OIDC JWKS 来源故障分类与拒绝验证

补齐前一阶段的 JWKS 分支：真实本机 JWKS 服务返回 503 时，原实现把公钥来源获取失败转换为 401。oidc-jwks-outage-before.log 保留 1 项失败。现仅将 Nimbus KeySourceException 转为固定 oidc_unavailable；仍执行原 RS256、issuer / audience、nonce 与其他声明验证，没有接受未验证 token 的降级。

新增真实 token / JWKS 服务及数据库验证：JWKS 首次获取失败返回 503，不撤销已有密码登录；原 state 重放被拒绝且不再次交换授权码；服务恢复后的新流程成功。另在 H2 / 真实 MySQL 上明确验证坏签名及未发布的 kid 返回 401，登录会话数为零。OidcLoginTest 25、UserLoginHttpTest 9，共 **34 项，0 失败、0 错误、0 跳过**，35.445 秒；package 成功，日志 oidc-jwks-outage-final.log。

实际 Chromium 的整个 OIDC spec **7 / 7 通过**，25.3 秒，日志 oidc-jwks-outage-browser.log。新用例先让 JWKS 返回 503，检查暂不可用提示、私有错误正文不显示和 URL 标记移除，再恢复服务、重新发起 SSO 并完成聊天；已有 token 故障、容量、绑定撤销和账号切换约束继续通过。

只读 JAR /tmp/stream-agent-toolchain/oidc-jwks-outage-final.jar SHA-256 **32c9990e2989c43449440202dd1876f40c3a87e956cddfe553e0d94239246d67**。350 个应用 / 资源条目与 target/classes 字节一致，183 个依赖不变；相对上一构建仅 OidcLogin.class 变化，前端完全不变。未重跑全量后端 / 浏览器或容量，历史结果保持原构建归属。测试 MySQL 正常关闭，13306 / 13379 无监听。缓存公钥仍按原策略使用，不把本轮结果当作生产密钥吊销 / 轮换或身份生命周期验收。

## 2026-10-22 OIDC 临时服务故障与身份拒绝分离

先复现两个错误分类：token 端点 503 被 OidcLogin 转为 401，数据库 HTTP 准入耗尽的 callback 跳转 login_error=oidc。oidc-unavailable-before.log 保留 2 项失败。现 token 429 / 5xx、兑换网络 I/O / 超时及兑换后的数据库连接 / 事务创建失败返回固定 oidc_unavailable；保留登录容量拒绝和身份验证失败原语义。回调临时 / 内部服务错误跳转固定 unavailable，前端提示稍后重新发起企业登录、移除 URL 标记。回调仍只清除 flow Cookie，不触碰已有应用 Cookie；不自动重放已消费流程。JWKS 验证阶段的错误分类保持原行为，未宣称完成所有 IdP 故障区分。

新增真实 token 服务故障测试，验证 503 分类、已有密码登录仍有效、重放被拒绝且不再次兑换、新流程在恢复后成功。真实 HTTP 验证准入满额的 callback 使用暂不可用跳转、只设置 flow Cookie、不增加数据库不可用计数，额度释放后原 bearer 有效。最终 OidcLoginTest 21、UserLoginHttpTest 9、UserLoginsTest 44，共 **74 项，0 失败、0 错误、0 跳过**，1 分 13 秒，含 H2 / 真实 MySQL；package 成功，日志 oidc-unavailable-final.log。

npm run build:web 的 TypeScript 检查、Vite 构建及依赖声明收集成功。实际 Chromium 跑 OIDC 与用户登录两个完整 spec，**32 / 32 通过**，2.1 分钟，日志 oidc-unavailable-browser.log；新增 token 503 提示、错误正文不显示及重新发起 SSO 后实际聊天完成，既有容量拒绝、账号隔离、改密 / 退出及委派回归保留。

只读 JAR /tmp/stream-agent-toolchain/oidc-unavailable-final.jar SHA-256 **03b0993f48719cb68d9cc61d9155e3eee62daddb94c8ca0c49aefe99a67fef23**。350 个应用 / 资源条目与 target/classes 一致，183 个依赖不变；差异为 OidcLogin、UserLoginController、生成后的 index 与两个前端 JS 资源。浏览器日志核对同一摘要。未重跑全量后端 / 浏览器或万连接，前一构建的完整回归保持原归属。测试 MySQL 已正常关闭，13306 / 13379 无监听。未接入生产 IdP，身份源生命周期同步仍未完成。

## 2026-10-22 当前企业化构建的完整后端与浏览器组合回归

本轮未修改应用源码。验证冻结 JAR /tmp/stream-agent-toolchain/http-admission-json-final.jar，SHA-256 **583194821085d22653cd0db9878ad97daa6afee2e5e507ab5cab31f72467d99c**，348 个应用 / 资源条目仍与当前 target/classes 字节一致；针对性 verify 后生成的 JAR 与该冻结包全部应用条目和 183 个依赖字节一致。浏览器 globalSetup 日志也核对这一摘要，测试不会读取正在覆盖的 target JAR。

完整 Maven verify 启用真实 MySQL 8.4.11 / Redis 7.4.2、原生 age / MySQL 客户端与两种打包音频维护 CLI，发现 **612 项，0 断言失败、1 错误、4 Docker 专项条件跳过**，8 分 25 秒，原始命令退出 1。唯一错误为 RedisRecoveryTest 无法启动默认 redis-server：命令漏传 REDIS_TEST_BIN，系统 PATH 不含工具链二进制。它不是成功的全量 verify，原日志 enterprise-current-full-verify.log 和 88 个测试类的完整首次报告 enterprise-current-full-reports 已保留。

补充明确 REDIS_TEST_BIN 后，单独运行 RedisRecoveryTest verify：**1 项通过，0 失败 / 错误 / 跳过**，7.673 秒，退出 0，日志 enterprise-current-redis-recovery-retry.log。未修改产品或测试代码。两个运行合起来覆盖原 612 项中的 608 个实际执行用例，其余 4 项仍跳过；不把这一组合表述为一次 612 项零错误的全量命令。

完整 Chromium **121 / 121 通过**，5.1 分钟，退出 0，日志 enterprise-current-browser.log，覆盖管理后台、登录 / 刷新 / 改密 / 撤销、租户与账号隔离、委派知识维护、断线恢复、持久发件箱和音频重放等现有场景。未借此宣称新增源功能、目标生产身份源、真实模型、TLS、多主机或长期容量验收。

隔离测试 MySQL / Redis 已正常关闭，13306 / 13379 无监听。本轮后端 / 浏览器结果归属本节固定构建；此前万连接 131d6d 构建保持其原有归属，未重跑容量或部署生产。后续仍需恢复启用与安全历史重绑、身份源生命周期、保留 / 最终销毁及目标环境运维 / 容量验证。

## 2026-10-22 数据库 HTTP 准入过载的稳定错误与恢复

真实 HTTP 回归先复现准入额度耗尽仅返回通用 Service Unavailable 错误，缺少稳定 database_busy 及重试约定；http-admission-json-before.log 保留 1 项断言失败。DatabaseTasks 现使用专用 Rejected 异常，DatabaseUnavailableHandler 将其映射为 503、固定 JSON database_busy、Retry-After: 1、Cache-Control: no-store。保持数据库连接获取失败的 database_unavailable 和指标独立；准入拒绝不增加数据库不可用响应计数，也不改变既有登录。其他异常和已提交响应保持原错误链行为。

新增实际启用本地登录、HTTP 准入上限 2 的集成场景，阻塞两份工作后调用受保护 identity，验证固定错误与响应头；释放工作后同一个 bearer 继续成功。DatabaseTasksAdmissionTest 5、DatabaseUnavailableHandlerTest 3、ReadinessFailureTest 2、UserLoginHttpTest 9，共 **19 项，0 失败、0 错误、0 跳过**，17.484 秒，package 成功；日志 http-admission-json-final.log。覆盖订阅取消不提前归还、工作失败与执行器关闭释放、完成回调再入、真实池耗尽和 readiness 恢复。使用 H2 与实际 HTTP / WS，未启动原生 MySQL / Redis。

只读 JAR /tmp/stream-agent-toolchain/http-admission-json-final.jar SHA-256 **583194821085d22653cd0db9878ad97daa6afee2e5e507ab5cab31f72467d99c**。348 个应用 / 资源条目与 target/classes 一致，183 个依赖不变；相对上一构建新增 DatabaseTasks$Rejected，修改 DatabaseTasks 与 DatabaseUnavailableHandler。未重跑全量后端、浏览器或万连接；已有容量结果仍归属各自构建。Retry-After 只是建议，不保证恢复，也不允许无幂等保护地自动重放写请求。说明见[HTTP 数据库准入](observability.md)。

## 2026-10-22 数据库连接预算离线检查器

新增 scripts/check-database-budget.mjs 与 deploy/database/budget.example.json。输入强制声明每个同库工作负载的最大副本、连接池上限、滚动 surge 和仍持有连接的终止副本，以及数据库分配额度和运维预留。逐部署计算峰值并累计；百分比 surge 向上取整。只读离线工具，不读取或修改数据库 / 集群，不从当前副本数推断 HPA 最大值，也不将操作者声明当作已证明的运行约束。

Node 内置测试 **5 / 5 通过**，包括稳态 / 更新 / 终止连接累计、稳态可容纳但更新超限、等额边界、扩容及整数 surge、缺项 / 未知字段 / 重名 / 非法范围拒绝，以及实际 CLI 退出 0 / 1 / 2 和非法文件内容不回显。示例输出 steady=72、rollout=108、terminating=72、required=212、headroom=44；maxConnections=256 仅为示例分配值，未宣称服务器真实配置。

本机 YAML 解析核对示例三角色各 2 副本、poolMax=12 与仓库 K8s 模板一致；node --check、CI YAML 解析和 git diff --check 通过。CI 已增加计算器与示例检查，未执行远端 CI。没有启动服务或重跑 Maven / 浏览器 / 容量，应用源码与最近冻结 JAR 不变。

终止副本可能超出 replicas + surge；必须约束重复更新和异常长停机，不能把一个未经约束的 terminatingReplicas 声明当作安全证明。真实数据库 / 代理 / 用户连接额度、HPA 上限、其他客户端占用和目标环境压力仍需核对。操作说明见[连接预算](database-budget.md)。

## 2026-10-22 工具许可释放故障指标与按实例告警

ToolConcurrency.Permit 在释放事务后记录 agent.tool.release 的 released / absent；事务异常记录 error 并继续抛出原异常、保留可重试状态。重复成功 close 不重复计数；旧 token 或过期许可不存在时为正常 absent，不混作数据库故障。外层事务约束仍在操作前拒绝。固定标签不包含租户、用户、工具或调用 ID。

在既有真实 H2 / MySQL 故障恢复用例中验证释放失败 error、修复后 released；过期旧 token close 的 absent 只计一次且不删除替代许可。ToolConcurrencyTest 30、ToolExecutionIntegrationTest 5、ToolLedgerStoreTest 4，共 **39 项，0 失败、0 错误、0 跳过**，28.815 秒，Maven package 成功；日志 tool-release-metrics-final.log。

新增 AgentToolPermitReleaseFailures，按 job / instance 的 error 五分钟速率持续两分钟告警。promtool 3.2.1 检查全部 11 条规则、通过全部 16 组时序回归；新增用例验证延迟触发、健康释放 / absent 不告警及恢复清除。未接入真实 Alertmanager 接收方，不代表通知已送达。

新只读 JAR /tmp/stream-agent-toolchain/tool-release-metrics-final.jar SHA-256 **406af71871908819c81af3613263f30d04325db4bd38b85aa0f2fcce5028f4d5**。347 个应用 / 资源条目与 target/classes 一致，183 个依赖不变；相对上一构建仅 ToolConcurrency$Permit.class 改变。未重跑全量后端、浏览器、Redis 或万连接；历史验收保持原构建归属。测试 MySQL 已正常关闭，13306 / 13379 无监听。说明见[工具释放指标](observability.md#工具并发名额释放)。

## 2026-10-22 Redis Stream 序号比较精度修复

真实 Redis 回归先复现 Lua tonumber 比较的精度问题：连续序号 9007199254740991、9007199254740992、9007199254740993 写入后，最后一条被误判为重复，缓存末尾停在 9007199254740992。redis-sequence-before.log 保留 1 项断言失败。数据库仍是权威输出，问题可造成缓存缺口和重复回源，不宣称已发生数据库数据丢失。

RedisOutputCache PUT Lua 改为正十进制 ID 的长度和字典序比较，避免浮点转换；重复或旧序号仍不修改正文。RedisReplayTest 新增 9 / 99 进位、2^53 前后及 Long.MAX_VALUE 附近连续 ID 验证，每组检查末尾、连续正文和重复 / 旧事件不覆盖。继续执行实际 Redis 共享读取、缺项 / 损坏 / 过期 / 不可用回源及重建验证。

最终 RedisReplayTest 1、OutputReplayIntegrationTest 3、OutputMaintenanceTest 7、OutputFallbackIntegrationTest 1、OutputCacheScopeTest 1、OutputResilienceTest 8，共 **21 项，0 失败、0 错误、0 跳过**，15.741 秒；package 成功，日志 redis-sequence-final.log。使用原生 Redis 7.4.2、H2 及实际 WS / gRPC，未启动 MySQL。测试 Redis 已正常关闭，13306 / 13379 无监听。

新只读 JAR /tmp/stream-agent-toolchain/redis-sequence-final.jar SHA-256 **edf33a3b453ad6c3a0af6b567f53e05bfa5c9a65f8d5d3f1cb37bfa0becf0e7a**。347 个应用 / 资源条目与 target/classes 字节一致，183 个依赖不变；相对上一构建仅 RedisOutputCache.class 改变。未重跑全量后端、浏览器或万连接；上节万连接结果仍归属 131d6d 构建，不作为本构建的容量证明。说明见[Redis Streams](output-replay.md#4-redis-streams)。

## 2026-10-22 当前构建六进程万连接、冷热租户与 Redis 故障复测

重新验证冻结 JAR /tmp/stream-agent-toolchain/login-hash-metrics-final.jar，SHA-256 **131d6dfd77ac56074e7ef989288116414fa9facecbcdf5f8077d0aaa17e6abe1**。使用 scripts/load-native-distributed.py，10000 连接、200 受管租户、冷热分布、空闲 30 秒、健康 / Redis 停机 / 恢复三个阶段各保持至少 30 秒，每阶段 64 任务，总 192；100 次跨入口重连。六进程实际启动、真实 MySQL / Redis、fixture JWT、fake 模型。控制器终态退出 0、result status=passed；意外断连及协议错误为 0。

数据库时间戳证明各阶段热点运行峰值为 2，且每阶段 48 个普通任务均在热点有已接受、尚未开始任务时完成。普通任务 P95 为 2044.53 / 1893.55 / 1810.00ms；全程心跳 P95 25.67ms、重连 P95 49.69ms。采样无错误，所有连接池 timeout 计数为零；Worker 连接池等待采样峰值为 8，不宣称无竞争。空闲 Com_select 约 1660.23/s；顺序试验不用于宣称较历史构建性能提升。

任务结束时连接名额、非零连接租约、输出提示均归零；cleanup.json 三项均 true（自己启动的进程退出、测试库删除、临时客户端凭据移除）。另行启动的 MySQL 已正常关闭，13306 / 13379 无监听。证据目录 /var/folders/bs/9kz1snb51fs5ynhp0by5wptw0000gn/T/native-capacity-_0r0rmws，控制日志 current-hot-cold-capacity.log；摘要与阶段结果保存在 capacity-results.json 的 current_hot_cold_fault_recovery_20261022。

本轮为验证与证据更新，未改应用源码，未重跑全量单测或浏览器。没有 TLS、生产模型 / IdP、跨主机、持续到达、撤权风暴或长期 soak，不代表生产万连接验收或严格公平调度已完成。详见[当前构建复测](capacity.md#2026-10-22-当前构建万连接与冷热租户复测)。

## 2026-10-22 密码哈希容量与拒绝告警

CredentialHasher 接入进程内 MeterRegistry，新增 active / capacity gauge、按 encode / verify 固定操作分类的拒绝计数和已获准操作耗时。保持 PBKDF2 格式、600000 次迭代、未知账号 dummy 校验及无队列并发准入；哈希异常仍释放名额。未记录账号、租户、IP、凭据或哈希标签，不把密码错误计为并发拒绝。单参数手工构造保持兼容，Spring 采用带注册表构造。

新增确定性测试：阻塞一个获准哈希，验证另一个 encode / verify 立即 503 且不进入编码器；解除阻塞后占用归零。编码器异常后可再次获准，耗时记录包含失败尝试。真实 PBKDF2 round trip、错误密码、未知账号 / 损坏格式继续拒绝。真实 HTTP 测试验证 Spring 的指标注册、已知与未知账号登录均增加 verify 耗时计数。初次测试编译因 SimpleMeterRegistry 不实现 AutoCloseable 失败，随后使用测试专用可关闭子类；原日志 login-hash-metrics-tests.log 保留。

最终 CredentialHasherTest 3、OperationalSettingsBindingTest 19、UserLoginHttpTest 8、UserLoginsTest 23，共 **53 项，0 失败、0 错误、0 跳过**，23.545 秒；package 成功，日志 login-hash-metrics-final.log。身份及 HTTP 回归使用 H2；本轮未启动原生 MySQL，不宣称新增 MySQL 验收。前一轮 29 项结果保留于 login-hash-metrics-after.log。

新增 AgentLoginHashCapacityRejected，按 job / instance 汇总五分钟拒绝速率、持续两分钟触发；promtool 3.2.1 check rules 通过全部 10 条规则，test rules 通过全部 15 组时间序列，包含延迟触发、健康实例不告警及故障恢复清除。尚未配置实际 Alertmanager 接收方，不代表告警已送达。指标没有直方图桶，不能从中推导 P95。

新只读 JAR /tmp/stream-agent-toolchain/login-hash-metrics-final.jar SHA-256 **131d6dfd77ac56074e7ef989288116414fa9facecbcdf5f8077d0aaa17e6abe1**，347 个应用 / 资源条目与当前 target/classes 一致，183 个依赖不变；相对上一构建仅 CredentialHasher.class 改变。未重跑全量后端、浏览器、万连接或离线维护工具。说明见[密码哈希容量](observability.md#密码哈希容量)。

## 2026-10-22 工具共享并发许可释放失败后的安全重试

审查发现 Permit.close 在数据库释放事务前把本地状态置为 closed；事务失败后，同一许可再次 close 不会归还名额，直到租约到期才回收。先补故障回归：删除容量互斥行使释放失败，恢复该行后再次 close；修复前仍有一条许可，tool-release-before.log 保留 1 项失败。现串行化同一许可的 close，只有释放事务成功返回后才标记 closed；失败可使用相同 token 重试，旧 token 不能删除替代许可。没有自动重试外部工具调用；调用方不能再持有该许可或数据库持续不可用时，仍依赖租约到期回收。

新增释放失败恢复及 16 线程同时 close 的回归。最终 H2 / 真实 MySQL 的 ToolConcurrencyTest 30 项，ToolExecutionIntegrationTest 5 项，ToolLedgerStoreTest 4 项，共 **39 项，0 失败、0 错误、0 跳过**，28.905 秒；Maven package 成功，日志 tool-release-final.log。覆盖双节点总量 / 租户 / 工具上限、过期及旧 token、取消、锁等待、只读退避和写调用失败语义。前一轮 37 项通过记录保留在 tool-release-after.log。

新只读 JAR /tmp/stream-agent-toolchain/tool-release-final.jar SHA-256 **36b0185bcfe20f6f4efc1104774fedf577057944ff3e83bff476f6e3314b0fcd**。347 个应用 / 资源条目与 target/classes 一致，183 个依赖不变；相对上一离线清理构建仅 ToolConcurrency 与 Permit 两个类字节变化。未重跑全量后端、浏览器、离线维护 CLI 或容量测试，不将旧结果归属到本构建。测试 MySQL 已正常关闭，13306 / 13379 无监听。

这不增加严格公平排队、不保证远端操作在许可到期后停止，也不代表目标环境工具并发容量验收。说明见[工具共享并发](tools-mcp-sandbox.md#跨-worker-并发准入)。

## 2026-10-22 离线回收预检的任务期限边界修复

新增真实 SDK / MySQL 回归，用 latch 确认最后一个 S3 GET 已进入，再使该在途读取跨越任务期限。修复前命令未报错且发布 planned 报告；audio-gc-deadline-before.log 保留 1 项断言失败。现 AudioGc 在生成计划后、发布前复核任务期限，超时拒绝成功报告，源对象不删除。单次 I/O 仍受 SDK 期限约束，任务期限不抢占在途 I/O。

修复后两个维护类初步回归 23 项、0 失败、2 项打包 CLI 按环境跳过。随后重新 package 并冻结新 JAR，启用两种打包 CLI 及原生恢复工具进行组合回归：AudioGcTest 14、AudioTransferTest 9、DatabaseRecoveryTest 9、S3AudioStorageTest 20、S3AudioReplayIntegrationTest 1，共 **53 项，0 失败、0 错误、0 跳过**，46.432 秒；日志 audio-gc-deadline-final-tests.log。

新只读 JAR /tmp/stream-agent-toolchain/audio-gc-deadline-final.jar SHA-256 **b36a17de81df6f3c483cf23337319ce5233b06b71769aee75b26979d3d5a6877**。347 个应用 / 资源条目与 target/classes 字节一致；183 个依赖与上一冻结构建一致，唯一应用字节差异为 AudioGc.class。运行时 / 前端未改动，未重跑全量后端、浏览器或万连接；未执行生产部署、清理或真实云验收。恢复文档中“没有 Blob GC”的旧状态同步为已支持离线回收，仍不宣称在线回收或全量销毁。

## 2026-10-22 音频孤儿对象离线回收与隔离副本

新增 AudioGc、S3ObjectMaintenance 与 scripts/audio-gc.sh。plan 核对完整数据库引用及存储清单；apply 验证可信 SHA-256、一小时有效期及当前清单完全一致。要求全部写者停止、存储命名空间独占当前完整数据库。仍被引用及未满最小年龄的对象保留；全部候选先复制、校验并落盘到新私有隔离目录（含父目录落盘），再逐个记录 prepared / retired 日志并移出活动存储。local 复核文件身份与内容；S3 使用 ETag 条件删除，不降级到无条件删除，不永久删除历史版本。失败保留副本和日志，不签发整批成功报告。

真实 MySQL 8.4.11、本地文件系统与 AWS SDK 对本机 HTTP fixture 验证：引用保护、年龄保护、local / S3 回收、版本桶删除标记、分页、计划引用 / 文件 / 时间 / 目录变化拒绝、摘要及过期拒绝、缺失 / 符号链接拒绝、远端拒绝和 ETag 竞争、部分删除失败保留全部副本，以及冻结 JAR 的真实 CLI 成功与错误退出。初次失败来自测试 fixture 缺少音频类型及使用未按 16 位采样对齐的 3 字节 PCM；修复 fixture 为有效 4 字节 PCM，未修改生产音频校验。此前失败日志 audio-gc-tests.log / audio-gc-tests-after.log 保留。

最终 AudioGcTest 13、AudioTransferTest 9、DatabaseRecoveryTest 9、S3AudioStorageTest 20、S3AudioReplayIntegrationTest 1，共 **52 项，0 失败、0 错误、0 跳过**，43.692 秒；日志 /tmp/stream-agent-toolchain/audio-gc-final-tests.log。包含两种打包维护 CLI，以及 S3 引用导出 → age 加密备份 → 隔离恢复的回归。shell 语法 / 帮助、CI YAML 解析与 git diff --check 通过；CI 新步骤未在远端执行。

只读冻结 JAR /tmp/stream-agent-toolchain/audio-gc-final.jar SHA-256 **a04ac0e626a109e5f4823f69b2fa5fbcc77f6e17c16a3e72450854088ba02514**。347 个应用 / 资源条目与当前 target/classes 字节一致；183 个依赖与上一迁移工具构建一致。应用变化仅新增 GC / S3 维护类及其记录、开放 AudioTransfer 内部复用辅助类型 / 方法；运行时和前端未改动。本轮未重跑全量后端、浏览器或万连接，历史结果保持各自构建归属。

本轮使用的 MySQL 已正常关闭，13306 / 13379 均无监听。

这不是在线 GC、PITR 保留协调、隔离副本 purge 或合规销毁。仅有旧数据库而依赖活动音频的备份不受当前引用保护，须先建立独立音频保留。真实云 IAM / TLS、断电故障注入、目标环境容量及自动联合恢复仍待验收；未执行生产清理或部署。操作前提与失败处理见[离线回收](audio-gc.md)。

## 2026-10-22 音频离线迁移、引用导出与加密恢复衔接

新增离线 AudioTransfer 与 scripts/audio-transfer.sh：plan-upload 验证本地文件和数据库引用，不联系 S3；upload 条件上传所有哈希命名源对象，读回校验并复核源目录；export 在全新私有目录导出数据库可靠事件引用的去重对象。全程要求所有写入 / GC 停止，持有项目表读锁；事件连续性、身份、高水位、重复引用一致性、文件哈希和工作量上限均检查。工具不修改数据库、源文件、部署配置或恢复闸门，不删除 S3 对象。报告为新建 0600 JSON，回执含 SHA-256；过期或失败不签发成功回执，失败导出目录保留为未完成尝试。

增加私有 S3 配置模板和命令行帮助。默认最多 100000 个去重对象、总量 64 GiB、每次 1800 秒；扫描与对象间检查任务期限，JDBC 网络 I/O 为 30 秒、S3 请求沿用 SDK 期限，不抢占在途 I/O。RecoveryConnection 新增迁移专用网络期限，原恢复入口默认值保持不变；MysqlSnapshot.events 新增逐行期限检查回调，原备份默认验证逻辑保持不变。

真实 MySQL 与签名 HTTP fixture 验证预检无 S3 请求、两份相同音频引用去重、未引用本地对象上传、上传重试、按引用导出、损坏 / 缺失 / 符号链接 / 未知文件、大小上限、私有配置、目标不覆盖、远端拒绝或损坏不产生成功报告、读锁阻止数据库写入、事件身份和冲突引用拒绝、在途请求跨越任务期限后不认证成功。打包 CLI 实际上传 / 导出，stdout 为机器回执，失败退出 2 且 stderr 不透出远端正文或凭据。

新增完整组合验证：S3 引用导出 → age 加密 MySQL / 音频备份 → 隔离恢复，恢复音频字节一致，恢复库 quarantined=1，源对象和已完成任务保留。该组合要求两条命令之间继续停写，不是在线联合快照、PITR、桶历史 / 孤儿对象备份或自动生产切换。

最终 AudioTransferTest 9、DatabaseRecoveryTest 9、S3AudioStorageTest 20、S3AudioReplayIntegrationTest 1，共 **39 项，0 失败、0 错误、0 跳过**，32.437 秒，日志 audio-transfer-final-regression.log。首版 6 项及加入 CLI 后 37 项分别保留在 audio-transfer-tests.log、audio-transfer-final-tests.log。Maven package、shell 语法和帮助、CI YAML 解析、差异空白检查通过；新增打包 CLI 的 CI 步骤尚未在远端执行。

最终只读 JAR /tmp/stream-agent-toolchain/audio-transfer-final.jar SHA-256 **2306a76ff55c0a2be0d527f927ec78412fade2fdfb2dbd3299e15e965609155a**，339 个应用 / 资源条目、183 个依赖与最终包一致。相对上一 S3 构建，应用差异仅为新增 AudioTransfer 及两个内部记录、MysqlSnapshot 检查回调接口与外层辅助类、RecoveryConnection；所有运行时类、前端资源和依赖不变。

本轮测试 MySQL 已正常关闭，13306 / 13379 无监听。未重跑全量后端、浏览器或万连接，上一构建 579 / 121 保持原运行归属。未连接生产 S3 或部署生产。更大规模迁移、真实云 IAM / TLS、在线迁移、对象 GC、自动联合恢复及恢复启用仍未完成，操作说明见[音频存储](audio-storage.md)。

## 2026-10-22 私有 S3 音频后端与慢读取授权隔离

新增可选 S3AudioStorage，使用 AWS SDK 2.57.2 与默认凭据链，保留 local 默认和既有哈希引用格式。条件写入、SHA-256 checksum、上传后读回、下载长度 / 哈希校验、请求期限和每进程并发准入已接入；错误不透出远端正文。两套 Compose 透传配置，deploy/kubernetes-s3 覆盖清单移除音频 PVC 和挂载。S3 指标只有固定操作 / 结果标签；详细限制见[音频存储](audio-storage.md)。

审查发现下载超过 Runtime 授权检查点期限后会反复重读。新增确定性用例先复现，s3-slow-hydration-before.log 两项中一项失败。现把已下载片段放入原有有界响应队列，等待新的授权检查点后交付，读取期间撤权则关闭并丢弃队列。延迟队列阻止 session.ready 或其他 send 自动刷新，初始恢复与定时维护两种入口均有用例；原有排队音频撤权用例继续保留。另以短 ACK 窗口复现空闲后的慢下载被旧计时器误关，s3-slow-ack-before.log 四项中两项失败，现新待发片段开始时重置空窗口计时。修复后相关六个类共 46 项通过，日志 s3-audio-fenced-tests.log。

真实 SDK / 本机 HTTP fixture 验证独立客户端复用不可变对象、签名与 checksum、篡改 / 缺失 / 403 / 409 / 500、超大响应头、字节预算、慢速响应期限及并发额度释放。实际应用端到端验证 Worker 保存对象、数据库仅保存引用、Runtime 经 WebSocket 两次重放，以及上传拒绝导致任务失败且不生成悬空音频事件。初次端到端失败为测试重复等待已在 session.ready 前消费的完成事件，保留 s3-audio-integration.log；修复测试后通过。初次编译误将 SimpleMeterRegistry 当作 AutoCloseable，已用显式关闭包装修正，原日志 s3-audio-tests.log 保留。

最终完整 Maven verify **579 项，0 失败、0 错误、4 项 Docker 专项跳过**，8 分 13 秒，日志 s3-audio-fenced-verify.log；完整 Chromium **121 / 121 通过**，5.2 分钟，日志 s3-audio-fenced-browser.log。前一未包含慢读取修复的 S3 构建已有 575 项后端和 15 项相关浏览器通过，保留在 s3-audio-verify.log / s3-audio-browser.log，不混作最终构建证据。

最终只读 JAR /tmp/stream-agent-toolchain/s3-audio-fenced.jar SHA-256 **e04a5446d86bd3fb8e4b5a9d5b1c86d5385618b2625eed94f1976a9bd4dbd3bc**，其 **335 个应用 / 资源条目及 183 个依赖库**与最终 verify 构建逐字节一致。SDK Apache 客户端重复的 commons-logging 已排除，使用 Spring 日志桥接。两套 Compose YAML 解析及存储环境字段断言通过；kubectl 1.34.1 已校验官方 SHA-256，本地与 S3 两套 Kustomize 渲染通过，S3 结果确认无音频 PVC 或挂载，相关 CI 渲染步骤已补齐但尚未执行远端 CI。差异空白检查通过。

本轮测试 MySQL / Redis 已正常关闭，13306 / 13379 无监听。使用真实 SDK 和本机协议 fixture，没有连接生产 AWS / 其他 S3 服务，没有重新运行万连接或部署生产。对象自动迁移、GC、S3 与数据库联合恢复、真实云 IAM / TLS / 容量，以及整体企业化验收仍未完成。

## 2026-10-22 一次性本地账号邀请与完整回归

平台后台与具有 accounts 能力的租户管理员可创建待接受账号、重新生成和撤销邀请。委派遵守角色 / Agent 上限及受保护管理员边界；链接由管理员手动交付，没有邮件投递。24 小时一次性密钥仅存摘要，页面删除 URL 片段后在内存中使用。接受时用户自行设置密码，不签发登录或改变已有 Cookie。V26 增加账号邀请字段及索引；隔离恢复清除邀请摘要。详细接口和边界见[账号邀请](account-invitations.md)。

H2 / MySQL 覆盖并发单次消费、重发 / 过期 / 撤销、账号及组织成员角色版本、签发人和目标委派变化、审计失败回滚、密码计算期间撤销重发竞态、每租户 1000 条待接受邀请额度。HTTP 验证 Origin、无自动 Cookie、已有账号不切换及页面安全响应头。真实 MySQL / age 恢复验证源邀请保留、恢复库邀请清除。

完整 Maven verify：**554 项，0 失败、0 错误、4 项 Docker 专项跳过**，8 分 10 秒，日志 invitations-verify.log。包括 AccountInvitationsTest 14、UserLoginHttpTest 7、DatabaseRecoveryTest 8。TypeScript / Vite 构建通过，差异空白检查通过。

完整 Chromium 首轮 **120 / 121 通过**（5.2 分钟），唯一失败为旧用例仍断言邀请功能加入前的无密码提示文案，日志 invitations-browser-all.log。更新断言并增加 credentials-only 页面不出现重新生成邀请的检查后，账号文件 **26 / 26 通过**（1.8 分钟），日志 invitations-browser-accounts-final.log；没有将首轮记为全绿重跑。平台发邀与委派撤销重发闭环均通过。此前烟测还发现同页片段导航不重新检查邀请，现已修复为取消旧请求、清理旧密码与重新检查；原失败保留在 invitations-browser-smoke.log，修复后两项烟测通过，日志 invitations-browser-smoke-fixed.log。

固定只读 JAR /tmp/stream-agent-toolchain/invitations-fixed.jar SHA-256 **8c3ec49f58008daeced2ec99152c790cba73140728e9fba89d42ff7ca15090ee**；最终 verify 构建的 **332 个应用 / 资源条目和 145 个依赖库**与该 JAR 逐字节一致。

本轮未重跑万连接容量，旧构建的负载证据保持原归属，未部署生产。邀请邮件投递、自助找回密码、生产身份源生命周期同步、目标环境长期容量及恢复启用等仍待推进。

## 2026-10-22 每账号有效应用登录数量上限

新增 agent.login.max-active-sessions / AGENT_LOGIN_MAX_ACTIVE_SESSIONS，默认每租户内账号 32 个有效应用登录，允许 1–1024。密码与 OIDC 共用租户事务中的额度检查；达到上限拒绝创建新登录，已有登录保持有效。撤销或到期释放额度，其他账号独立；降低配置不主动挤出旧登录。查询排除已撤销、过期、旧密码版本及已失效的 OIDC provider / subject 绑定，避免旧凭据记录占用可用登录名额。该上限不是历史记录行数或 WebSocket 并发数。

H2 / MySQL 验证两个节点竞争最后一个登录名额只成功一个、原登录保留、Bob 独立登录、撤销 / 到期后可再次登录，以及旧密码版本 / 退役身份源记录不占用额度。真实 OIDC fixture 验证与密码入口共享容量、拒绝后既有令牌可用、撤销旧 SSO 后新授权可登录。新增配置边界与旧构造方式兼容验证。最终 UserLoginsTest 44、OidcLoginTest 19、UserLoginHttpTest 6，共 **69 项，0 失败、0 错误、0 跳过**，耗时 1 分 9 秒。

首轮 OIDC 用例发现额度错误被统一包装成认证 401，保留 account-session-capacity-tests.log 中的失败。现仅对已验证并绑定账号产生的 login_session_limit 透出固定配额码，回调转为固定 session_limit 标记，前端显示容量提示；其他 OIDC 错误继续使用通用提示。未将身份源错误正文透出。

浏览器新增密码登录超限、撤销登录后新设备重试、SSO 回调超限而原设备继续聊天的场景；两种身份、登录生命周期和委派的完整两文件 Chromium **29 / 29 通过**（1.9 分钟）。TypeScript / Vite、Maven package、两套 Compose 与 Kubernetes YAML 解析、差异空白检查通过，环境示例和部署配置已接入新参数。

固定 JAR /tmp/stream-agent-toolchain/account-session-capacity.jar SHA-256 3cbc996c9979cec20df6c96a85fc0b8f2cd1c26c94557d05926b33d1a5532a70，318 个应用 / 资源条目与当前 target/classes 一致。最终日志 account-session-capacity-tests-final.log、account-session-capacity-frontend.log、account-session-capacity-package.log、account-session-capacity-browser.log。测试 MySQL 已关闭，13306 / 13379 无监听。本轮未运行全量、容量或恢复测试，尚未部署生产，整体目标继续推进。

## 2026-10-21 已通过初验的刷新请求与组织停用竞态

新增 H2 / MySQL 确定性竞态用例：刷新请求通过实际 Cookie 初验后暂停，在另一执行路径完成成员或整个组织的停用并重新启用，再继续刷新。确保请求跨越完整生命周期变化，不能仅因请求时组织处于 disabled 而被拒绝。两种停用范围、两个数据库均验证刷新返回 401，凭据表仍只有原记录，没有签发新访问凭据；原身份失效，重新密码登录可用。

UserLoginsTest **41 项，0 失败、0 错误、0 跳过**，耗时 44.388 秒。原生产代码已有事务内 live 检查，本轮仅新增测试及文档，无需修改生产实现。固定 login-lifecycle-legacy.jar 的 **318 个应用 / 资源条目**仍与当前 target/classes 全部一致，SHA-256 仍为 9068c2014971ca99735311474ab10e87d20cc6b37a4f6f1e1d3738bb52807297。

日志 login-refresh-lifecycle-race.log；测试 MySQL 正常关闭，差异空白检查通过。本轮未重新运行浏览器、全量或容量，前轮同构建的浏览器记录保持原运行归属。成员邀请、找回密码及生产身份源生命周期等目标仍待推进。

## 2026-10-21 组织生命周期不再恢复旧应用登录

核对邀请所依赖的成员授权时发现：原实现停用成员会取消任务及隔离连接，但未撤销密码 / OIDC 应用登录；重新启用成员后，原访问凭据可恢复有效。先在 H2 / MySQL 用例中复现，两个数据库均因“预期旧身份被拒绝、实际仍有效”失败，证据 login-lifecycle-before.log。

OrganizationAccess 在既有组织 / 成员 enabled 状态发生变化时，事务性撤销对应租户 / 用户的应用登录，审计增加 revoked_logins。停用时取消相关任务并 fencing；重新启用也撤销旧版本已停用数据中可能残留的未撤销登录，避免只修复升级后的停用操作。成员校验暂存模式下，只要撤销了应用登录，也隔离其相关连接与任务。重新登录可继续使用原账号历史，不恢复旧登录或旧任务。外部 JWT 的上游生命周期与全局 SSO 退出不在本次修复范围。

H2 / MySQL 验证正常停用再启用、旧版本遗留已停用状态、成员 / 整组织范围、其他用户及其他租户隔离、旧 Cookie / 令牌拒绝、使用原密码重新登录成功、关联任务取消、暂存模式及审计失败回滚。真实 OIDC fixture 验证旧应用登录拒绝、重新走 PKCE 授权后可登录。最终 UserLoginsTest 39、OidcLoginTest 17、OrganizationAccessTest 17、TenantAdministrationTest 20、DelegatedAccountsTest 18、UserLoginHttpTest 6，共 **117 项，0 失败、0 错误、0 跳过**，耗时 1 分 34 秒。

管理页补充停用后需重新登录的说明。新增浏览器成员 / 组织生命周期场景：停用并启用后旧令牌 401，刷新要求重新登录，重新登录后恢复旧对话并完成新聊天。最终固定构建的 admin / user-login / oidc-login Chromium **43 / 43 通过**，耗时 2.1 分钟。TypeScript / Vite、Maven package 与差异空白检查通过。

固定 JAR /tmp/stream-agent-toolchain/login-lifecycle-legacy.jar SHA-256 9068c2014971ca99735311474ab10e87d20cc6b37a4f6f1e1d3738bb52807297，318 个应用 / 资源条目与当前 target/classes 逐字节一致。最终日志 login-lifecycle-legacy-final.log、login-lifecycle-frontend.log、login-lifecycle-legacy-package.log、login-lifecycle-legacy-browser.log。首轮修复及浏览器的中间构建记录另保留，不混作最终构建证据。

测试 MySQL 正常关闭，13306 / 13379 无监听。未重跑全量、万连接或恢复测试，未部署生产。成员邀请本身尚未交付；本轮先修复其所依赖的生命周期安全缺口。身份源同步、邀请与找回密码等目标继续推进。

## 2026-10-21 登录状态清理失败隔离与运维指标

清理四类登录状态仍按每表每轮最多 1000 条执行，改为各类 SQL 失败后继续其余类别。日志仅含固定表类别及异常类型；数据库时间查询不可用时记录四类本轮失败，保留原成功时间。新增 Worker 角色的 LoginCleanupMetrics：启用状态、固定四类删除数 / 失败数 / 最近成功时间 / 最近成功批是否满批，不执行额外全表积压 COUNT。

新增 H2 / MySQL 回归覆盖 1005 条过期凭据分两轮回收、有效访问凭据保留、表不可用后其他表继续清理、恢复后成功指标更新、数据库时间失败观测、非 Worker 不清理。双 Worker 同时清理 2005 条过期凭据，删除计数与剩余数据对账，后续批次完全消化且原有效凭据仍可验证。修正测试注册表的 AutoCloseable 包装后，LoginCleanupTest 6 项、UserLoginsTest 31 项、UserLoginHttpTest 6 项，共 **43 项，零失败、零错误、零跳过**。

增加逐 Worker / 表的失败和陈旧告警，覆盖禁用清理、健康副本不掩盖故障副本、恢复清除。promtool 3.2.1 检查 **9 条规则、14 组时间序列全部通过**。Grafana 新增四个面板，JSON、面板 ID 唯一及四条 PromQL 语法检查通过，未启动真实 Grafana / Alertmanager。

固定 JAR /tmp/stream-agent-toolchain/login-cleanup.jar SHA-256 79104d8f34c48d4ec0daa10ccf3f4241dc57c73fc5af9386802a31848e9ecd19，318 个应用 / 资源条目与当前 target/classes 一致。原生六进程 native-capacity-bvub9q9w 百连接烟测通过：2 租户、三个 Redis 健康 / 停机 / 恢复阶段、24 任务、100 重连，意外断连和协议错误均 0，连接名额 / 非零租约 / 输出提示归零。清理进程、临时库与凭据均通过。该 fixture 使用外部 JWT 且内置登录禁用，仅验证新 Worker 条件组件及 Gateway / Runtime 角色启动、原链路兼容，内置登录逻辑另由数据库和 HTTP 用例覆盖。

日志 login-cleanup-tests.log（测试资源包装编译失败）、login-cleanup-tests-after.log、login-cleanup-package.log、login-cleanup-native.log。公开烟测聚合追加至 capacity-results.json 的 login_cleanup_role_smoke_20261021。测试 MySQL 正常关闭，未重跑全量 / 浏览器 / 万连接；百连接烟测不是生产容量结论，整体目标继续推进。

## 2026-10-21 不同登录并发批量撤销的事务复核

新增确定性 H2 / MySQL 竞态用例：同一账号两个不同登录同时批量撤销其他登录，用同步屏障确保两方都已通过初次 Cookie 校验，再争抢租户事务锁。结果必须为一方撤销 1 条成功、另一方 401；赢家的凭据 / 连接 / 活动任务保留，输家的连接失效、任务取消，Bob 的凭据独立保留，审计仅一条。这与前轮“同一个登录重复提交”的幂等竞态不同。

先执行 UserLoginsTest **31 项全部通过**（34.112 秒）。随后仅为故障注入临时将 revokeOtherSessions 的锁内 live(session.id(),false) 改为使用锁外捕获的 session，单独运行新增用例：H2 / MySQL 均出现两个请求返回成功，预期 [-1,1]、实际 [1,1]，**2 项均按预期失败、0 错误**，证明用例能检测移除事务内复核的回归。源文件在 finally 中按原始字节恢复，没有保留故障注入修改。

恢复后重新执行 UserLoginsTest **31 项，0 失败、0 错误、0 跳过**，耗时 33.622 秒。再次核对固定 revoke-others.jar 的 **315 个应用 / 资源条目全部与 target/classes 一致**，SHA-256 仍为 bb0a79854f956a12d72ab2874f2e0d546d52c11b6a664b0cc2a9f04485407fbe。本轮最终仅新增测试和文档，生产实现原有锁内复核保持不变；前轮同一构建的浏览器 25 项记录无需改记为新运行。

日志 revoke-competing-logins.log、revoke-competing-mutation.log（预期失败）、revoke-competing-restored.log。测试 MySQL 正常关闭，差异空白检查通过。未重跑全量、浏览器或容量，未部署生产；整体目标继续推进。

## 2026-10-21 批量撤销其他应用登录

账号安全新增“撤销其他所有登录”，用户确认后调用 POST /api/login/sessions/revoke-others。服务端要求当前 Cookie、CSRF、Origin 和 accountKey，按当前用户及租户撤销其他未撤销登录，保留当前登录及其他用户；当前 Cookie 不清除。数据库批量更新、相关旧连接 fencing、活动任务取消与单条审计共用租户事务。重复请求返回 0，不重复审计；UI 成功后返回登录列表首页。该操作不阻止后来重新登录，也不退出企业身份源自身会话。

新增 H2 / MySQL 用例：两个节点同时操作只有一方撤销 2 条、另一方返回 0，仅一条成功审计；对应两个登录的任务取消、连接归属失效，当前登录与 Bob 的任务 / 连接 / 凭据均保留。错误 CSRF 和其他账号 accountKey 被拒绝；审计表故障时其他登录凭据、活动任务与连接归属均回滚保留。UserLoginsTest **29 项**、OidcLoginTest **15 项**通过（含真实 MySQL 8.4.11 与 H2）。另增 HTTP 用例验证 Origin / CSRF / 账号校验、响应不清除 Cookie、重复请求及其他用户隔离，UserLoginHttpTest **6 项全部通过**；这三类定向集合共 50 个不同用例，HTTP 分别执行时不重复累计。

新增三浏览器登录场景：取消确认保留全部 3 条登录，确认后撤销另外 2 条，旧令牌 401，当前登录仍可完成聊天。user-login / oidc-login Chromium **25 / 25 通过**（1.7 分钟），包含原改密竞态、凭据上限、自动续期和委派回归。TypeScript / Vite 构建、Maven package 与差异空白检查通过。

固定只读 JAR /tmp/stream-agent-toolchain/revoke-others.jar SHA-256 bb0a79854f956a12d72ab2874f2e0d546d52c11b6a664b0cc2a9f04485407fbe，与当前账号服务 / 控制器类及前端资源逐字节一致。日志 revoke-others-frontend.log、revoke-others-backend.log、revoke-others-http.log、revoke-others-package.log、revoke-others-browser.log。测试 MySQL 正常关闭，13306 / 13379 无监听。本轮未重新执行全量、万连接或恢复测试；此前 509 / 114 的完整回归仅属于 79cfa4 构建，不自动覆盖此次新增功能。成员邀请、自助找回密码及生产身份源生命周期仍待推进，整体目标保持进行中。

## 2026-10-21 当前账号能力整套回归与 Cookie 切换竞态

新增真实浏览器竞态：Alice 账号安全页读取会话检查响应后暂停交付，另一标签页登录 Bob 并替换同源 Cookie，再交付原检查结果并提交改密。请求因 Cookie / CSRF 不匹配返回 403；Alice 与 Bob 原令牌仍有效，两页均能完成新聊天。该用例覆盖检查与提交之间的 Cookie 变化，不以仅在打开表单前切换账号代替竞态。

完整 Chromium **114 / 114 通过**，耗时 4.6 分钟。首次完整后端执行 509 项，其中 1 项失败：DistributedDeploymentTest 的 H2 Worker 子进程绑定预选 HTTP 端口 52735 时端口已被占用，尚未进入该节点的业务断言。保留 enterprise-auth-verify.log 中的原失败，不改记通过。

修正共享分布式测试夹具：所有 HTTP 节点使用 server.port=0，启动后从 Netty 启动日志读取已绑定端口，再通过该实际端口验证 readiness；调用方使用返回端口。AuthenticatedDeploymentTest、DistributedDeploymentTest 和 WorkerDrainTest 共用此逻辑。Runtime 重启仍保留原 gRPC 端口以验证 Gateway 重连，HTTP 端口独立分配。不修改应用生产实现，也不通过重试隐藏启动失败。

随后重新执行完整 Maven verify：真实 MySQL 8.4.11、Redis 7.4.2、H2 与 age 恢复工具，**509 项，0 失败、0 错误，4 项 Docker 环境专项跳过**，耗时 7 分 8 秒。包括修正夹具后的 H2 / MySQL 分布式故障恢复，以及认证、资源配额、工具并发、V25 迁移、缓存回源、撤权及加密隔离恢复。

浏览器使用固定只读 JAR /tmp/stream-agent-toolchain/token-capacity.jar，SHA-256 79cfa41cad6ae0a3e953512b32fb66e734853b0cb54b0223b1b2d6b790d8dc8c；与最终 verify 产物 **315 个应用 / 资源条目、145 个依赖库逐字节一致**。初次 Maven 与浏览器并行只用于功能验证，不能据其计时推导容量。浏览器结束后仅修改测试夹具，应用字节未变，因此无需替换其已通过的构建归属。

日志 enterprise-auth-verify.log、enterprise-auth-verify-after.log、enterprise-auth-browser.log。测试 MySQL / Redis 正常关闭，差异空白检查通过。未重新运行万连接，也未部署生产；旧 d8446e 的容量结果仍只属于旧构建。成员邀请、自助找回密码、生产身份源生命周期和目标环境长期容量仍待推进，整体目标保持进行中。

## 2026-10-21 有效访问凭据上限与有界过期回收

新增 agent.login.max-active-tokens / AGENT_LOGIN_MAX_ACTIVE_TOKENS，默认每应用登录 64 个有效访问凭据，允许 2–1024。签发在现有租户数据库事务内先有界删除本登录过期凭据、再有界检查有效数量，达到上限返回 429 login_token_limit。已有有效凭据不被替换或撤销，各登录额度独立；调低配置后等待有效数量自然降至上限以下。所有 Gateway 须配置一致。旧过期积压每次最多回收配置数量，因此不宣称凭据表总行数硬上限。

H2 / MySQL 并发用例以容量 4 验证两个节点争抢最后一个名额只有一个成功、原凭据继续可用、另一登录可独立签发；注入 13 条过期记录后每次最多删除 4 条，分批消化后恢复到 4 条有效记录，上限继续生效。配置边界及旧构造方式通过。UserLoginsTest 25 项、OidcLoginTest 15 项、原 HTTP 4 项共 **44 项通过**（47.587 秒）；随后补充 Spring 配置为 4 的真实 HTTP 容量回归，UserLoginHttpTest **5 项全部通过**（13.007 秒），确认第 5 次签发 429 / no-store、原身份仍 200。两批中的 4 项 HTTP 用例重叠，不累计为 49 项；当前定向集合共 45 个不同用例。

新增浏览器多标签页场景：本登录已持有 4 个有效凭据时，新标签页显示容量提示，原页面仍可完成聊天。账号及 OIDC 两文件 Chromium **23 / 23 通过**（1.6 分钟），含自动续期、改密、撤销其他登录及委派回归。TypeScript / Vite、Maven package、两套 Compose / Kubernetes YAML 解析与差异空白检查通过。

固定 JAR /tmp/stream-agent-toolchain/token-capacity.jar SHA-256 79cfa41cad6ae0a3e953512b32fb66e734853b0cb54b0223b1b2d6b790d8dc8c，与当前账号服务 / 配置类和前端资源逐字节一致。日志 token-capacity-frontend.log、token-capacity-backend.log、token-capacity-http.log、token-capacity-package.log、token-capacity-browser.log。测试 MySQL 正常关闭，13306 / 13379 无监听。未重跑全量、容量或恢复测试；旧构建证据不自动覆盖本次修改。总表数据规模、真实身份源、成员邀请及找回密码仍需继续推进。

## 2026-10-21 登录会话索引与凭据字段投影

V25 新增 account_login_order(tenant_id,user_id,revoked,session_id)，匹配本人登录列表过滤和 UUID 游标排序。登录校验联表查询直接投影 hasPassword，GET /api/login/session 不再为该字段额外读取账号；账号资料查询仅返回密码是否存在，不读取密码哈希。原密码验证 / 修改专用读取流程保持不变。

新增 H2 / MySQL 迁移和历史规模用例：从 V24 创建有效登录及本人 10005 条补充记录，加入另一账号的 3000 条交错记录，再升级到 V25；只执行一次迁移、再次执行为 0、原登录继续有效。本人共 10006 条记录跨 201 页读取，无重复 / 遗漏。MySQL 深页 EXPLAIN 使用 account_login_order、range、无 filesort；rows=55 是优化器估计，不是实际扫描量或延迟 SLA。首轮全属同一账号的数据下 MySQL 选择 PRIMARY，补充混合账号分布后才验证专用索引；不要求所有分布固定选择同一索引。空 / 非空密码布尔映射均通过。

UserLoginsTest / UserLoginHttpTest / OidcLoginTest 在 H2 / 真实 MySQL 8.4.11 共 **41 项，零失败、零错误、零跳过**。DatabaseRecoveryTest 使用真实 MySQL 与 age 加密工具 **8 项全部通过**（16.889 秒），验证新迁移下既有加密备份与隔离恢复流程。固定构建的 user-login / oidc-login Chromium 回归 **22 / 22 通过**（1.6 分钟）。Maven package 及差异空白检查通过。

固定只读 JAR /tmp/stream-agent-toolchain/login-query.jar SHA-256 694e83f784a0f758a353ec33a57a2b0abc7d5175f5883559f5c8ae49c4f52657，服务类、LoginSession 及 V25 迁移与当前文件逐字节一致。日志 login-query-mysql.log（首轮索引选择假设失败）、login-query-mysql-after.log、login-query-package.log、login-query-recovery.log、login-query-browser.log。浏览器使用固定快照，与恢复测试并行仅用于功能验证。MySQL 已正常关闭；本轮未重跑全量和容量测试，也未部署生产。大规模迁移耗时、过期会话集中分布与生产身份源仍需目标环境验证，整体目标继续推进。

## 2026-10-21 本人登录会话分页与定向撤销

账号安全新增应用登录会话列表，显示登录方式、创建 / 到期时间及当前登录标记，按 UUID 游标每页最多 50 项。GET /api/login/sessions 要求当前 Cookie 和 accountKey；POST /api/login/sessions/{id}/revoke 要求 Origin、Cookie、CSRF 和 accountKey，仅可撤销同租户同用户的其他登录。当前登录要求使用既有 logout。重复撤销不重复审计；撤销、对应任务取消、连接 fencing 和审计共用租户事务，既有 logout 复用同一撤销逻辑。

新增 H2 / MySQL 服务用例覆盖：本人 / 他人隔离、错误 CSRF / accountKey、禁止撤销当前登录、跨实例撤销、重复请求幂等、对应运行取消与旧连接失效、其他登录及其他用户仍有效；53 条会话跨两页无重复 / 遗漏，非法游标与空账号标识被拒绝，审计失败回滚登录撤销。首次定向测试暴露的是新增测试夹具错误（非法 client_stream 和审计列名），修正后 H2 14 项通过；真实 MySQL 8.4.11 与 H2 共 **24 项，零失败、零错误、零跳过**，耗时 29.095 秒。

新增真实双浏览器登录撤销用例，确认另一登录令牌变为 401、列表移除该会话、当前登录继续完成聊天。user-login / oidc-login 两文件完整 Chromium **22 / 22 通过**（1.5 分钟），覆盖改密、续期、跨账号隔离、OIDC 与管理委派。TypeScript / Vite 构建、Maven package、差异空白检查通过。

固定只读 JAR /tmp/stream-agent-toolchain/device-sessions.jar SHA-256 068974dc58fa6da11311d2bf36d84354ee592cd32cf59c9d67461ddd7afffda3，与当前两个账号服务类及前端资源逐字节一致。日志 device-sessions-frontend.log、device-sessions-backend-final.log、device-sessions-mysql.log、device-sessions-package.log、device-sessions-browser.log。测试 MySQL 正常关闭，13306 / 13379 无监听。未重跑全量或万连接，旧构建容量证据不自动归属于本次修改。设备名称 / IP / 最近活动识别、身份源全局 SSO 退出、成员邀请及找回密码仍未实现，整体目标继续推进。

## 2026-10-21 已登录用户主动改密入口

聊天侧栏新增“账号安全”，复用现有当前密码 / Cookie / CSRF 改密接口。打开及提交前核对 Cookie accountKey，避免另一标签页切换账户后误改他人账号；校验新密码及确认值，提交时清空三个密码输入。成功后重新载入，通过新 Cookie 恢复当前账户历史。GET /api/login/session 新增 hasPassword 布尔状态，未设置本地密码时显示身份源管理提示，不展示本地改密表单。

新增两项真实浏览器用例：主动改密后旧令牌 401、旧密码登录失败、新密码可登录、既有对话及新聊天正常；错误当前密码后输入清空，另一账户 Cookie 无法进入改密表单。定向 Chromium 2 / 2 通过（12.5 秒）；随后完整 user-login / oidc-login 两文件 **21 / 21 通过**（1.4 分钟），包括首次改密、自动续期、跨账号隔离、企业 OIDC 和委派管理。H2 UserLoginHttpTest / UserLoginsTest **12 项，零失败、零错误、零跳过**（16.844 秒）。本轮没有启用原生 MySQL，未重跑全量后端或容量测试。

TypeScript / Vite 构建、Maven package 和差异空白检查通过。浏览器固定 JAR /tmp/stream-agent-toolchain/account-security.jar SHA-256 b726b362fe994eff9ee6fed7b0aaab1d8b8bb14f1a227946bbd763cd5c373b27；日志 account-security-frontend.log、account-security-package.log、account-security-backend.log、account-security-browser.log、account-security-auth-regression.log。旧 d8446e 构建的全量 / 万连接结果仍只属于旧构建，不自动归入此次修改。未部署生产；自助找回密码、成员邀请、设备会话管理及生产 IdP 生命周期同步仍待补齐。

## 2026-10-21 热点租户积压与普通租户进展验证

新增可复用 hot-cold 负载场景及数据库时间线断言。六进程真实 MySQL / Redis、固定 JAR d8446e3242699ac19e9d1c6dbcef2042c186c769c26c9259fbebe39d7a142cfb，先完成 1000 连接 / 20 租户 / 96 任务，再完成 10000 连接 / 200 租户 / 192 任务。两个场景均覆盖健康、Redis 停机和恢复、100 次跨入口重连，协议错误和意外断连均为 0，正常退出，临时进程 / 数据库 / 凭据清理通过。

万连接每阶段一个热点租户 16 个任务（运行上限 2）与 48 个普通租户各一个任务同时提交，客户端使用两个独立 16 并发池。数据库时间线确认三阶段热点运行峰值均为 2，普通 48 个任务均在热点仍有已接收但未开始的任务时完成。普通组 P95 分别为 2217.04 / 1892.30 / 1904.50ms，热点组分别为 14337.61 / 14074.08 / 13981.19ms；热点排队延迟不能与普通组混合后作为普通租户体验结论。

万连接在线保持 30 秒，三个故障阶段各至少 30 秒。最终两个 Runtime 名额归零，初次租约检查剩 3951 条，继续等待 375ms 后非零租约清空，输出提示归零。收尾耗时从后置检查开始，不是端到端关闭延迟。原始记录 native-capacity-c1cvkeqq / native-capacity-lfg4p4_m；聚合保存在 capacity-results.json 的 hot_cold_tenant_fault_recovery_20261021。

本次仅修改负载脚本、CI 和文档，应用 JAR 不变；沿用同一构建已有 499 后端 / 109 浏览器证据，不宣称重新运行全量。Node 语法、Python AST、CI YAML 及内嵌 Python 检查通过，三组不合法负载规模在读取配置前被拒绝。CI 已声明千连接热点场景，本轮未运行远端 CI。该证据覆盖有限批次的租户并发隔离与进展，不证明持续到达下的严格公平、等待时间上界、真实模型或生产 SLA；整体目标仍在推进。

## 2026-10-21 异常清理版本万连接复测（当前工作区）

固定 JAR `d8446e3242699ac19e9d1c6dbcef2042c186c769c26c9259fbebe39d7a142cfb` 完成 native-capacity-pq0jrgem：六进程、10000 条认证连接、200 租户、180 秒保持，健康 / Redis 停机 / 恢复三个阶段各 64 个 fake 任务，共 192 个，另有 100 次跨入口重连。意外断连、协议错误、采样错误均为 0，负载正常退出。

心跳 P95 18.57ms、fake 任务 P95 1998.77ms、重连 P95 60.64ms，空闲 SELECT 1636.31/s。收尾两个 Runtime 名额均为 0；初次检查有 2549 条非零租约，继续等待 143ms 后清空。最终归还成功 5049 / 5051 次，共 10100 次，归还活动 / 队列均为 0，无 error / deferred 系列；输出待投影提示为 0。名额检查 10ms、输出检查 17ms 均为后置检查耗时，不是端到端关闭延迟。

聚合记录追加至 capacity-results.json 的 transport_cleanup_fault_recovery_20261021；历史记录保持原构建归属。同一固定 JAR 已通过 499 项后端回归（4 项 Docker 专项跳过）及 109 项 Chromium 用例。当前证据仅覆盖本机、loopback、fake 模型和短时故障，尚未覆盖生产 TLS / 代理、多机、真实身份源 / 模型及长期热点公平性。


## 2026-10-21 Runtime / Gateway 异常清理全量回归（当前工作区）

对 Runtime 初始化 / 完成异常名额守恒、取消先执行后抛错、重复关闭，以及 Gateway gRPC 已开流后的 receive / send 装配失败取消修复完成统一回归。真实 MySQL 8.4.11、Redis 7.4.2 与 H2 的 Maven verify：**499 项，0 失败、0 错误，4 项 Docker 环境专项跳过**，耗时 7 分 10 秒。完整 Chromium **109 / 109 通过**，耗时 4.4 分钟。

固定只读 JAR `/tmp/stream-agent-toolchain/transport-cleanup.jar` SHA-256 `d8446e3242699ac19e9d1c6dbcef2042c186c769c26c9259fbebe39d7a142cfb`，与本次 verify 产物 **312 个应用 / 资源条目、145 个依赖库逐字节一致**。源码验证期间未改变，Maven 与浏览器并行仅为功能验证。日志 transport-cleanup-package.log、transport-cleanup-verify.log、transport-cleanup-browser.log。

测试进程正常结束，本轮 MySQL / Redis 正常关闭，13306 / 13379 无监听，差异空白检查通过。没有生产部署。当前固定 JAR 尚未重新运行万连接；旧 30cd / d66 的容量记录仍仅归属各自构建。生产 TLS / 多机、真实 IdP / 模型、持续热点与完整灾备仍待推进，整体目标保持进行中。


## 2026-10-21 Gateway WebSocket 装配失败后的 RPC 清理（当前工作区）

检查发现 Gateway 在 gRPC 开流后若 session.receive / send 装配同步抛错，会从 catch 返回 Mono.error，未进入桥接流的 finally 取消。新增 GatewaySetupFailureTest 先复现已启动 ClientCall 没有 cancel 调用，证据 gateway-setup-before.log。

Gateway 记录 beforeStart 的 ClientCallStreamObserver，同步装配失败时尝试 cancel 后返回原异常；取消自身抛 RuntimeException 不覆盖原失败。已有外层连接 finally 继续归还容量。用例覆盖 receive / send 失败以及取消自身失败四种组合，核对原异常保留、首次 RPC 取消被调用、第二个 RPC 能开流并正常结束取消。

GatewaySetupFailure、TransportIntegration、CurrentUserOwnershipHttp、AgentSession 定向回归 **13 项，0 失败、0 错误、0 跳过**，耗时 21.243 秒，日志 gateway-setup-after.log；真实网络正常流程与可控装配异常分别覆盖。差异空白检查通过。本轮未启用原生 MySQL、未重新打包或执行全量 / 万连接；旧固定 JAR 的结果不自动覆盖本次 Gateway 修改，整体目标继续推进。


## 2026-10-21 流初始化 / 完成异常名额泄漏修复（当前工作区）

检查发现取得名额后 disableAutoRequest / request / 取消处理器注册抛错未清理，onCompleted 抛错也可能跳过 close。新增故障注入先复现 configure 路径名额为 0、下一条连接无法接纳，证据 stream-init-before.log。

connect 现在对配置 / 状态构造失败归还名额，对已创建状态后的注册失败执行 close；先安装取消处理器，再仅在未关闭时 request。onCompleted 使用 finally 关闭。最终用例覆盖 configure、handler、cancel-then-fail、request、complete，随后可接纳替代连接；重复 onError / onCompleted 后名额仍恰为 1，未执行无关数据库调用。

RuntimeScheduling、RuntimeCheckpoint、ConnectionReleases、CurrentUserOwnershipHttp、TransportIntegration 定向回归 **22 项，0 失败、0 错误、0 跳过**，耗时 23.776 秒，日志 stream-init-after.log；包含真实网络正常流程和可控 gRPC 回调故障。差异空白检查通过。本轮未启用原生 MySQL、未重新打包、执行全量 / 万连接，因此前一固定 JAR 的验收不自动覆盖本次初始化清理修改。整体目标继续推进。


## 2026-10-21 新生命周期万连接与名额 / 租约双收尾通过（当前工作区）

本轮增强原生 fixture，在负载退出后先要求两个 Runtime 名额 gauge 存在并归零，再等待数据库非零连接租约清空，保存起始 / 最终名额和后置 drain 时间。新固定 JAR 30cd65f00e143131d667a6aa62c66ee97bee308287452ea774d33d5a15ca734a 完整通过 10000 认证连接、200 租户跨入口、180 秒保持、Redis 三阶段共 192 fake 任务、100 重连；意外断连 / 协议错误 / 采样错误 0，正常退出。

最终两个 Runtime 名额 [0,0]。负载退出时还有 5512 条非零连接租约，检查等待 405ms 后清空，最终归还 success 5049 / 5051、合计 10100，active / pending 为 0，无 error / deferred 系列。名额检查 9ms、输出空队列检查 17ms 均不作为端到端恢复时延。心跳 P95 21.19ms、任务 2077.80ms、重连 51.75ms、空闲 SELECT 1692.70/s，池等待采样峰值 2、超时 0；不作与旧顺序观测的因果性能对比。

证据 native-capacity-ita1ji_j，日志 slot-capacity-10k.log、slot-capacity-summary.log，公开聚合保留历史并追加 slot_lifecycle_fault_recovery_20261021。runner SHA d76b43bc4fe71a27532c7ed67fe65bc3c82090ab0c782c1f15ec57902eb05b47，Node SHA 432105d684cb99ba77a9a2f463850ca2362e437539714fe8da2f4c8f4b533c0a。cleanup 三项 true，本轮 MySQL 正常关闭、临时配置删除，Python AST / JSON / 差异空白检查通过。该同版 JAR 已有 497 / 109 全量回归；未部署生产、未验收真实身份 / 模型 / TLS / 多机和长期热点压力，整体目标继续推进。


## 2026-10-21 在途断连名额与权限竞态全量回归（当前工作区）

新生命周期将连接名额保留至每连接执行器 terminated，包含新增占用 gauge；同期成员角色同版本竞争、停用 / 密码重置竞争、OIDC 交换在途解绑 / 停用测试一起纳入完整套件。真实 MySQL 8.4.11、Redis 7.4.2 与 H2 Maven verify：**497 项，0 失败、0 错误，4 项 Docker 环境专项跳过**，耗时 7 分 12 秒。

完整 Chromium **109 / 109 通过**，耗时 4.5 分钟。冻结 JAR `/tmp/stream-agent-toolchain/slot-lifecycle.jar` SHA-256 `30cd65f00e143131d667a6aa62c66ee97bee308287452ea774d33d5a15ca734a`；与本次 verify 的 **312 个应用 / 资源条目、145 个依赖库逐字节一致**。浏览器和后端并行只用于功能验证，不作为性能数据。Promtool 3.2.1 的 7 条规则语法和 12 组时序测试再次通过。

日志 slot-lifecycle-package.log、slot-lifecycle-verify.log、slot-lifecycle-browser.log。测试进程正常结束，本轮 MySQL / Redis 正常关闭，端口无监听，差异空白检查通过。没有生产发布。旧 d66 的万连接结果不能证明本次名额生命周期变更；新固定 JAR 的万连接 / 名额清零验证仍待执行。生产 TLS / 多机、真实 IdP / 模型、长期热点与完整灾备仍未验收，整体目标继续推进。


## 2026-10-21 断连在途 attach 的容量名额保留（当前工作区）

检查发现 Runtime 原在物理 close 时立即归还连接 semaphore，但每连接串行执行器中的 JDBC 仍可能执行。新增阻塞 attach / 取消用例，旧实现稳定接纳第二条连接，按容量约束预期失败，证据 retiring-slot-before.log。

连接名额现由每连接 ThreadPoolExecutor 的 terminated 钩子归还，覆盖在途任务与串行收尾，不提前中断 JDBC；活动集合仍在物理 close 时移除。避免只在排队清理 callback 的 finally 归还而遗漏 callback 拒绝边界。新增 agent.runtime.connection.slots.inuse gauge，并扩展两种负载采样前缀，区分活动连接与收尾占用。

最终 RuntimeScheduling、ConnectionReleases、RuntimeCheckpoint、CurrentUserOwnershipHttp 定向回归 **16 项，0 失败、0 错误、0 跳过**，耗时 15.108 秒，日志 retiring-slot-after.log。新用例验证阻塞 attach 取消后第二连接拒绝，原 attach 完成及执行器终止后名额恢复，归还仍被调用。Node 语法、Python AST、差异空白检查通过。本轮未启用 MySQL、未重新打包或运行全量 / 万连接；旧 d66 构建的全量与容量记录不用于证明本次生命周期修改。整体目标继续推进。


## 2026-10-21 OIDC 交换在途解绑 / 停用的发放边界（当前工作区）

新增 OidcLoginTest.unbindingOrDisablingDuringAnIdTokenExchangeCannotCreateANewLogin。可控 HTTP IdP 通过闩锁在合法 code / PKCE 校验后暂停 /token 响应，另一管理操作提交解绑或停用，再放行签名 ID Token。完成流程被拒绝、应用登录行数未增加，原 SSO 登录失效；重试已消费流程也拒绝，IdP 交换计数不再增加。两个动作在 H2 / MySQL 各自独立夹具执行。

首次编译缺少 DurableStore 类型限定，修正为完整类型引用。最终 OIDC 专项 **15 项，0 失败、0 错误、0 跳过**，耗时 16.749 秒，日志 oidc-inflight-revocation.log；包括原 PKCE / state / 签名声明、显式绑定、并发兑换和迁移用例。差异空白检查通过，MySQL 正常关闭。本轮只增测试 / 文档，未改生产代码；未将本地 IdP 作为企业生产 IdP 验收，整体目标保持进行中。


## 2026-10-21 账号停用与密码重置同版本并发（当前工作区）

新增 UserLoginsTest.concurrentDisableAndPasswordResetCannotOverwriteEachOtherOrRevokeAnotherAccount：两个登录服务对象同时按同一账号 revision 提交停用和强制改密重置，只一个成功。持久 enabled 与赢家语义一致，账号 revision 加一，password_revision 仅在重置成功时增加；旧本地登录、连接及运行任务失效，连接 epoch 只加一，相关成功审计只新增一条，Bob 账号仍能验证。

首次测试编译误用公开 Account DTO 中不存在的 passwordRevision 访问器，改为数据库字段核对，未扩大公开响应。最终 H2 与真实 MySQL 8.4.11 UserLogins 专项 **16 项，0 失败、0 错误、0 跳过**，耗时 17.323 秒，日志 account-concurrency-test.log。差异空白检查通过，MySQL 正常关闭。只新增测试 / 文档，没有改生产实现；同 JVM 服务竞争不代替多机并发或所有锁交错覆盖，整体目标继续进行。


## 2026-10-21 成员角色同版本竞争与单次撤权 fencing（当前工作区）

已有角色并发修改回归，本轮补充 `OrganizationAccessTest.concurrentMemberChangesHaveOneWinnerAndFenceTheOldWriterOnce`：两个管理服务对象同时按相同 revision 将同一活动 writer 分别改为 reader / denied。只一个成功，持久成员与赢家完全一致、角色不合并，revision 仅加 1；旧连接和运行任务失效，连接 epoch 仅加 1，成功成员审计仅新增一条。

H2 与真实 MySQL 8.4.11 的 OrganizationAccess 专项 **17 项，0 失败、0 错误、0 跳过**，耗时 13.363 秒，日志 member-conflict-test.log；包含既有组织隔离、权限交集、角色变更、跨租户并发和审计失败回滚。差异空白检查通过，测试 MySQL 正常关闭。只新增测试 / 文档，未改生产授权实现；未将同 JVM 服务竞争作为跨主机或持续撤权负载结论，整体目标继续推进。


## 2026-10-21 连接归还到期兜底与单实例积压告警（当前工作区）

新增 AgentConnectionReleaseFallback 与 AgentConnectionReleaseBacklog。前者按实例识别归还 error / deferred 的五分钟速率持续两分钟，后者按实例识别 pending 持续非零两分钟。保护正常成功归还不误报、短关闭突发不误报、健康副本不掩盖故障副本；文档区分滚动速率、持续非空和单任务等待时长，保留目标消失 / 通知投递边界。

Promtool 3.2.1 **7 条规则语法检查通过、12 组时序测试通过**；新增四组覆盖错误 / 延迟分实例触发与恢复、成功 / 其他操作不触发、单实例队列积压与清空、短突发不触发。规则及测试 YAML 解析、差异空白检查通过。本轮只修改监控规则 / 测试与文档，没有改应用或重新执行全量 / 万连接，也未验证真实 Alertmanager 投递。整体企业化目标继续推进。


## 2026-10-21 连接归还隔离候选全量验证完成（当前工作区）

在有界 ConnectionReleases、Runtime 关闭路径隔离及共享知识容量恢复回归之后，真实 MySQL 8.4.11、Redis 7.4.2 与 H2 的 Maven 全量 verify：**490 项，0 失败、0 错误，4 项 Docker 环境专项跳过**，耗时 7 分 10 秒。覆盖原生 Redis 恢复、数据库恢复 / V24 迁移、认证 / 分布式部署、租约与 epoch fencing、归还队列、租户配额和共享知识事务边界。

完整 Chromium **109 / 109 通过**，耗时 4.4 分钟。固定只读 JAR `/tmp/stream-agent-toolchain/bounded-release.jar` SHA-256 `d66ef1b9d3b5607075b599095a0850810a2f31233ae33dd381eaba88f3146249`，与本轮 verify 产物 **311 个应用 / 资源条目、145 个依赖库逐字节一致**。该 JAR 已另有 native-capacity-br3wtnok 的完整万连接 / Redis 故障 / 租约归零与正常退出证据；本轮 Maven / 浏览器并行不用于性能结论。

Promtool 3.2.1 的 5 条规则语法与 8 组时序评估再次通过。日志 release-final-verify.log、release-final-browser.log。测试进程正常结束，本轮 MySQL / Redis 正常关闭，端口无监听，差异空白检查通过。保留此前负载退出失败轮次及其修复证据，不改写为成功。

当前候选已具备对应全量功能和万连接短时证据；生产 TLS / 代理 / 多机、真实 IdP / 模型、热点与撤权持续压力、真实告警投递和完整灾备等仍未验收，整体目标保持进行中。


## 2026-10-21 归还隔离候选万连接与完整收尾通过（当前工作区）

固定候选 d66ef1b9d3b5607075b599095a0850810a2f31233ae33dd381eaba88f3146249 使用已修复退出 / 租约清空检查的原生 fixture，完整通过：10000 认证连接、200 受管租户跨入口、180 秒保持、三阶段共 192 fake 任务、100 重连，意外断连 / 协议错误 / 采样错误均 0。负载与 fixture 正常退出，不依赖手动终止。最终两个 Runtime 归还 success 各 5050、合计 10100，最终无归还 error / deferred 系列，活动 / 队列 0，非零连接租约 0，输出提示队列为空。

心跳 P95 19.87ms、任务 2081.16ms、重连 82.61ms，空闲 SELECT 1650.47/s，池超时 0、等待采样峰值 15。保留排队信号，不作无瓶颈或相对旧轮的因果改善结论。后置租约归零检查 13ms 不作为端到端归还延迟。

证据 native-capacity-br3wtnok，日志 release-final-10k.log、release-final-summary.log；公开聚合新增 bounded_release_fault_recovery_20261021 并保留失败轮次。cleanup 三项 true，本轮 MySQL 正常关闭、私有临时配置删除，JSON / 差异空白检查通过。候选全量后端 / 浏览器和生产身份 / 模型 / TLS / 多机 / 长期压力仍待验证，整体目标继续进行。


## 2026-10-21 归还隔离候选万连接收尾失败与负载退出修复（当前工作区）

固定候选 JAR d66ef1b9d3b5607075b599095a0850810a2f31233ae33dd381eaba88f3146249 的万连接轮次 native-capacity-dbtc7cp6 完成 192 任务、100 重连且断连 / 协议错误 0，但负载写出报告后 Node 保留单个通向 Gateway 的 TCP 句柄，CPU 为零且继续驻留。确认进程活跃而非观察超时；数据库查询输出提示和非零连接租约均为 0。保留原始数据后终止该自有 Node，fixture 非零退出，cleanup 的 processesExited / databaseDropped / credentialsRemoved 均 true。该轮明确计为收尾失败，不能作为候选完整万连接通过或峰值改善证据。

修复 standalone Node CLI：所有协议检查、有限时断连、报告落盘和 stdout 写回调完成后显式退出。原生 fixture 新增等待数据库非零连接租约清空、记录归还 drain 和最终指标，再停应用。防止只看输出投影队列而忽略连接租约收尾。

新 fixture 千连接 native-capacity-w6nb7k5h **通过**：96 任务 / 100 重连、断连 / 协议错误 0，Runtime success 各 550，合计 1100，最终归还 active / pending 为 0，connectionLeasesAtLoadEnd=0；后置归还检查 11ms，不当作首次断连到归还的时延。另故意 NODE_OPTIONS 预加载保活 interval，百连接 native-capacity-y2p4xvlr **通过**并正常退出，非零租约 0、检查 10ms。两轮 cleanup 全部 true。日志 bounded-release-10k.log、bounded-release-terminal-smoke.log、load-terminal-interval.log；公开聚合包含失败状态，保留原数据。

本轮修改负载工具，没有改 Java。Node 语法、Python AST、JSON 及差异空白检查通过。修复后的完整万连接、候选全量后端 / 浏览器验收仍待执行；整体目标保持进行中。


## 2026-10-21 万连接诊断复现与连接关闭归还隔离（当前工作区）

使用已验收 V24 JAR、扩展采样器复现万连接三阶段：200 租户、192 任务、100 跨入口重连、断连 / 协议错误 0；心跳 P95 19.70ms，任务 1985.54ms，重连 85.50ms，空闲 SELECT 1657.32/s，采样错误 / 池超时 0，结束投影队列为空。151 次采样有 3 个实例等待事件，峰值 147 的时间落在 close 阶段；同次 HTTP 准入 / 输出回源在途 0。公开聚合新增 v24_pool_diagnostics_20261021，保留旧构建证据，原始目录 native-capacity-6c7jxyku。

代码确认旧 detach 在每连接串行执行器独立执行。新增有界 ConnectionReleases，将关闭后的 JDBC 归还隔离为每 Runtime 两个工作者、最多 min(maxConnections,8192) 个排队 Binding；提交发生在连接在途工作之后，旧 epoch fencing 不变。饱和 / 数据库错误 / 停机依赖原租约到期兜底。新增 active / pending 与固定 outcome 指标，并转发诊断采样。

定向回归 ConnectionReleases、RuntimeScheduling、ConnectionCheckpoint、TenantResources、CurrentUserOwnershipHttp 共 **33 项通过**，耗时 37.697 秒，日志 bounded-release-test.log。新增用例阻塞两个工作者、填满三格队列，验证第六个归还拒绝且不在调用线程执行 JDBC；数据库失败不阻止后续工作、关闭后拒绝。H2 / MySQL 的旧 binding、租约与归属测试继续通过。

候选只读 JAR bounded-release.jar SHA `d66ef1b9d3b5607075b599095a0850810a2f31233ae33dd381eaba88f3146249` 打包通过；原生千连接冒烟完成 96 任务、100 重连、三阶段，断连 / 协议错误 / 采样错误 0，cleanup 三项 true。证据 native-capacity-dkviolv5，日志 bounded-release-package.log、bounded-release-smoke.log。两秒采样只见 release active / pending 零值，不能据此声称关闭峰值下降；候选尚未完成新万连接或全量 / 浏览器验收。

两次 fixture 自有进程 / 数据库 / 凭据清理通过，本轮 MySQL 正常关闭，临时输入配置删除。Python AST / Node 语法、差异空白检查通过。没有生产发布，整体目标继续推进。


## 2026-10-21 万连接池等待证据边界与诊断采样补齐（当前工作区）

复查 V24 负载的 151 次采样，6 次出现池等待；旧原生采样没有保留 active / idle / max、维护并发和 HTTP 准入，无法把峰值 29 归因到具体 SQL 或锁。新增原生 Hikari 全指标、Runtime 维护、HTTP 准入、数据库故障响应、回源在途及 CPU / 线程采样，Node 阶段快照同步扩展。保存只读 Python runner 快照并记录 runnerSha256，避免只有 Node / JAR 哈希而无法核对采样实现。

仓库原生 fixture 小负载验证：200 连接、三阶段共 96 任务，意外断连 / 协议错误 0，9 次采样无错误；六个角色均存在适用指标，维护 gauge 仅对两个 Runtime 要求。runner 快照权限 0400、哈希与元数据一致。runner SHA `43585e0927411ef8787932d715f19d5d28288c8e3e29b840dcbc0988055c221f`，Node harness SHA `212a59b1f772c76182408bde563df1385cafede2e97a2ce71d53ccf8ba245ec2`，JAR 仍为 `27fbb54b1a10d2f09147a2836cc47b9ae2c3a050ef2034fd08d21080f9a5ba5a`。

证据目录 `native-capacity-oqc2u_kb`，日志 `pool-diagnostics-smoke.log`。cleanup 三项全部 true，本轮 MySQL 正常关闭，私有临时输入配置已删除。Python AST、Node 语法及差异空白检查通过。本轮未改 Java / SQL、未重跑万连接，也未定位出具体排队根因；需要用新采样再次复现后继续分析。


## 2026-10-21 V24 当前构建六进程万连接与 Redis 故障复测（当前工作区）

使用上一条全量验收对应只读 JAR `27fbb54b1a10d2f09147a2836cc47b9ae2c3a050ef2034fd08d21080f9a5ba5a`，负载脚本 SHA `af8e4dcb36c9bea654ab833ba4def1bfc9538f6c4cb54e58ee31d1d856bfb270`。原生 MySQL 8.4.11、Redis 7.4.2、两个 Gateway / Runtime / Worker，同机 loopback、认证 / 受管组织、fake 模型。10,000 连接、200 租户全部跨入口，180 秒在线保持，三个各至少 30 秒阶段各 64 任务，共 192，客户端并发 16，100 次跨入口重连，意外断连 / 协议错误为 0。

心跳 P95 21.95ms、fake 任务 P95 1970.31ms、重连 P95 96.51ms；空闲窗口 SELECT 1653.74/s，池超时 0、采样错误 0。池等待峰值 **29** 位于正常活动阶段，空闲阶段峰值 10；如实保留排队信号，不以零超时声称无瓶颈。Redis 停机缓存成功 0、回源 1042，恢复阶段缓存成功 9960、投影尝试 5568，结束提示队列为空。后置 11ms 仅为空队列检查时间。

证据 `/tmp/stream-agent-toolchain/native-capacity-f33ld3uu`，日志 `v24-capacity.log`、`v24-capacity-summary.log`；公开聚合追加到 capacity-results.json，保留此前构建结果。cleanup 的 processesExited / databaseDropped / credentialsRemoved 均 true，本轮 MySQL 已正常关闭。未与 Maven / 浏览器并发；顺序观测不是受控 A/B，不据此归因性能差异。没有生产身份 / 模型 / TLS、多机、热点租户 / 撤权压力或长期 soak 验收。整体企业化目标继续推进。


## 2026-10-21 共享知识满额后的删除、冲突与重试（当前工作区）

在跨库竞争剩余额度的回归中补充容量恢复：满额后找到本轮成功新增文档，使用过期 revision 删除被拒绝，分块仍保持 1024；按当前 revision 删除后降为 1023；先前因配额失败的另一个知识库重新导入成功，回到 1024。原满额幂等返回、失败无残留审计和其他租户独立额度检查继续通过。

H2 与真实 MySQL 8.4.11 SharedKnowledge 专项 **24 项，0 失败、0 错误、0 跳过**，耗时 17.049 秒，日志 `shared-knowledge-release.log`。差异空白检查通过，MySQL 正常关闭。本轮只扩展现有测试和文档，未修改生产实现，不累加为新的全量测试数量，也不代表跨主机或容量压测验收。整体目标保持进行中。


## 2026-10-21 跨知识库共享容量竞争与租户独立额度（当前工作区）

检查确认共享知识召回 / 管理读取已有数量限制，内容查询前解析可读库范围。新增 `SharedKnowledgeTest.concurrentLibraryImportsShareTenantCapacityWithoutBlockingAnotherTenant`：合成预置同租户 1023 个分块，在两个知识库和两个服务对象上同时导入一个分块。仅一个成功，另一个得到配额拒绝；最终分块 1024、文档仅新增一个、成功审计仅新增一条，拒绝操作无残留。满额后使用当前 revision 重复导入原文档仍幂等返回，另一个租户正常导入。

真实 MySQL 8.4.11 与 H2 的 SharedKnowledge 专项 **24 项，0 失败、0 错误、0 跳过**，耗时 17.083 秒，日志 `shared-knowledge-capacity.log`。原 ACL、撤权 fencing、身份快照和依赖事务测试一起运行。差异空白检查通过，测试 MySQL 正常关闭。

本轮只新增回归与文档，生产实现未修改。并发为同 JVM 独立服务实例、共享数据库夹具；合成分块用于配额边界，不代表完整大文档解析或跨主机容量验收。整体企业化目标保持进行中。


## 2026-10-21 V24 审计索引、游标与委派页面全量回归（当前工作区）

在 V24 租户审计时间索引、旧 V23 历史迁移回归、全局 / 委派游标 API 与页面、深游标执行计划及故障 / 撤权页面行为之后，真实 MySQL 8.4.11、Redis 7.4.2 与 H2 的 Maven 全量 verify：**486 项，0 失败、0 错误，4 项 Docker 环境专项跳过**，耗时 7 分 11 秒。包含 V24 迁移 / 恢复、深审计遍历、身份 / 多租户权限、数据库准入、共享租约与真实 Redis 故障恢复等；未将跳过项目算作通过。

完整 Chromium **109 / 109 通过**，耗时 4.3 分钟。使用只读 `/tmp/stream-agent-toolchain/delegated-audit.jar`，SHA-256 `27fbb54b1a10d2f09147a2836cc47b9ae2c3a050ef2034fd08d21080f9a5ba5a`。结束后核对该固定 JAR 与本轮 verify 产物：**310 个应用 / 资源条目、145 个依赖库逐字节一致**。源码在验证期间未改变；浏览器与后端并行仅用于功能回归，不作为性能对照。

日志 `audit-v24-full-verify.log`、`audit-v24-full-browser.log`。Maven / 浏览器进程正常结束，本轮 MySQL / Redis 正常关闭，13306 / 13379 无监听；差异空白检查通过。本轮仅补验证记录，没有生产部署。生产大表 DDL、目标身份源 / 模型、持续热点与撤权压力、告警投递、对象存储生命周期和完整灾备仍待推进，整体目标继续进行。


## 2026-10-21 真实委派审计翻页、503 恢复与撤权清屏（当前工作区）

租户审计页面增加“刷新审计记录”，从最新页重新读取，使暂时故障时无需关闭对话框即可恢复。新增真实 Java 后端 Chromium 用例，通过全局管理 API 更新独立测试角色 55 次形成足够审计历史，再用内置账号登录委派管理端读取首 50 条和下一页，核对 auditId 无交集及末页结束。

随后仅在浏览器网络路由注入审计 503，确认页面显示可重试提示、旧列表移除且刷新按钮恢复可用；取消路由后实际后端刷新恢复 50 条。通过全局 API 撤销委派，再次刷新得到拒绝，整个审计功能和正文移除。撤权清屏发生在后续请求，不声称无请求实时撤回已交付数据。

前端 TypeScript / Vite 与跳过测试的 Maven package 通过；新冻结产物 `/tmp/stream-agent-toolchain/delegated-audit.jar` SHA-256 `27fbb54b1a10d2f09147a2836cc47b9ae2c3a050ef2034fd08d21080f9a5ba5a`，310 个应用 / 资源条目与当前 target/classes 一致。新增用例先独立通过，随后完整 admin.spec.js + user-login.spec.js **31 / 31 通过**，耗时 1.5 分钟；日志 `delegated-audit-build.log`、`delegated-audit-package.log`、`delegated-audit-browser.log`、`delegated-audit-browser-full.log`。浏览器及其测试 JVM 正常退出；JS 语法与差异空白检查通过。

本轮未修改 Java 或 SQL，未执行全量后端、完整浏览器、生产部署或容量压测。V24 / 游标组合仍需完整回归；企业化目标保持进行中。


## 2026-10-21 深审计游标实际执行计划与多租户范围访问（当前工作区）

扩展 AdminDirectory 回归，在 10005 条单租户历史中对接近末尾的游标边界执行 MySQL EXPLAIN ANALYZE。计划选择 `admin_audit_time` 索引范围逆向扫描，没有 Sort；Limit / Filter / 索引节点实际均为 20 行、1 次循环，没有扫描全部前序记录。测试要求存在实际行数观测且各节点处理量不超过本次 101 上限。所有动作均允许的合成分布下成立，不作为低选择性委派过滤的扫描上界。

另在 100 个租户、3000 条交错记录场景，为 tenant + 时间 / ID 游标 SELECT 检查 EXPLAIN，确认选用 `admin_audit_tenant_time`、range 访问且无 filesort；不强制优化器在单租户分布也使用此索引。最终 H2 / 真实 MySQL 8.4.11 的 AdminDirectory 专项 **18 项，0 失败、0 错误、0 跳过**，耗时 12.908 秒，日志 `audit-cursor-plan-test.log` 包含实际计划。

本轮只增测试及查询边界文档，没有修改生产查询、迁移或前端。差异空白检查通过，测试 MySQL 正常关闭。没有生产容量、冷缓存、并发写入或大表延迟承诺，完整游标版本全量回归仍待补齐。


## 2026-10-21 全局与委派审计游标分页（当前工作区）

原审计 OFFSET 最大 10000，长期历史无法继续翻页。新增显式 cursor 模式，按 created_at / audit_id 倒序锚定，单页仍至多 100，绑定 tenant 筛选及 delegated 模式并校验长度 / 结构；与非零 offset 混用拒绝。旧 OFFSET API 保留。全局后台与租户管理审计页面改用游标栈，支持下一页 / 返回，刷新与租户筛选重置首页。游标不作为授权凭据，权限和委派动作白名单逐次复核。

H2 / 真实 MySQL 8.4.11 分别遍历 **10005 条、101 页**，确认无重复遗漏；同时间戳按 ID 稳定排序，翻页期间插入较新记录不移动后续边界，跨租户 / 委派模式复用及畸形游标拒绝。HTTP 验证空游标首请求、后续游标及混合 offset / 无效游标 400；委派服务验证动作过滤和无审计能力拒绝。最终联合 AdminDirectory、AdminConsoleHttp、TenantAdministrationHttp、TenantAdministration 共 **45 项，0 失败、0 错误、0 跳过**，耗时 28.939 秒，日志 `audit-cursor-test.log`。

前端 TypeScript / Vite 构建通过；构建管理 UI 的 Chromium fixture **16 / 16 通过**，耗时 22 秒，新增游标前进 / 返回 / 刷新 / 租户筛选重置验证，日志 `audit-cursor-build.log`、`audit-cursor-browser.log`。差异空白检查通过，测试 MySQL 正常关闭。未重新打包或执行完整后端 / 浏览器、委派页面深分页网络演练或生产容量压测。游标不是事务快照，历史删除或回填仍会影响结果；整体企业化目标继续推进。


## 2026-10-21 V23 历史审计升级至 V24 与权限过滤保持（当前工作区）

新增 `AdminDirectoryTest.upgradingV23AuditHistoryAddsIndexWithoutChangingRecordsOrDelegatedVisibility`。仅重建 Fixture 所有的随机隔离库至 Flyway V23，写入含 actor / details 的历史记录、相同时间戳的不同审计 ID，以及仅大小写不同的租户。升级限定到 V24，验证恰执行一个迁移、Flyway validate 成功、版本为 24、再次执行迁移为零，SELECT 全字段结果与升级前一致。

通过 JDBC 元数据核对新增索引的列顺序为 tenant_id / created_at / audit_id；管理员分页按审计 ID 打破时间戳平局，委派读取仅返回允许动作，并拒绝混入大小写不同租户的记录。H2 与真实 MySQL 8.4.11 的完整 AdminDirectory 专项 **14 项，0 失败、0 错误、0 跳过**，耗时 9.372 秒，日志 `tenant-audit-upgrade-test.log`。差异空白检查通过，MySQL 正常关闭。

本轮只新增测试与文档，不修改 V24 或生产查询。没有以旧版打包产物启动完整应用、执行滚动升级或生产大表 DDL；这些边界与生产容量 / 完整灾备仍待后续验证。


## 2026-10-21 租户审计时间索引与 MySQL 分页执行计划（当前工作区）

检查管理列表已有页大小 / OFFSET 限制，但审计表只有全局时间索引，按租户筛选缺少匹配索引。新增 V24 `admin_audit_tenant_time(tenant_id,created_at,audit_id)`，保留全局时间索引及原授权过滤；没有修改已发布迁移。

新增 `AdminDirectoryTest.tenantAuditPaginationUsesTenantTimeIndexAmongOtherTenants`，在 H2 与真实 MySQL 8.4.11 各写入 100 个租户、3000 条交错审计记录，验证全局管理员租户过滤与委派动作过滤下的倒序分页和 hasMore。MySQL ANALYZE 后，实际 SELECT 的 EXPLAIN 选中 `admin_audit_tenant_time` 且 Extra 无 filesort；没有使用 FORCE INDEX。该结果不作为生产延迟、扫描上限或 DDL 零停机保证。

联合 AdminDirectory、DatabaseRecovery、RecoveryGate、TenantAdministration 共 **45 项，0 失败、0 错误、0 跳过**，耗时 26.774 秒，日志 `tenant-audit-index-test.log`。覆盖当前 V24 新库迁移与恢复校验路径；未单独运行历史 V23 打包产物升级探针。差异空白检查通过；测试 MySQL 已正常关闭。后台文档补充大表索引创建的磁盘、时间与元数据锁评估要求。本轮未重新打包或执行全量后端 / 浏览器，上一条 478 / 107 结果仍属于 V23 构建。


## 2026-10-21 数据库准入、身份故障分类与客户端恢复全量回归（当前工作区）

在数据库连接不可用 503 / 指标、可配置 HTTP 数据库准入及完成前释放额度、内置身份数据库异常分类、客户端刷新 / 续期 5xx 退避与登录页面故障提示之后，完成真实 MySQL 8.4.11、Redis 7.4.2 和 H2 的 Maven 全量 `verify`：**478 项，0 失败、0 错误，4 项 Docker 环境专项跳过**，耗时 7 分钟。包含原生 Redis 故障恢复、数据库隔离恢复、认证多实例、任务 fencing 与租户配额回归。

完整 Chromium **107 / 107 通过**，耗时 4.4 分钟，使用只读 `/tmp/stream-agent-toolchain/login-unavailable.jar`，SHA-256 `ab76904d5500c1e1bcc2c71b1e1b2a9d4d03a7cb907b552712ad8e3422ce4d06`。浏览器与 Maven 独立运行；结束后核对固定 JAR 和本次 verify 产物的 **309 个应用 / 资源条目、145 个依赖库逐字节一致**，没有将旧构建浏览器结果当作新代码证据。

Promtool 3.2.1 再次确认 5 条规则语法、8 组时序测试通过；7 份 CI / 部署 / 观测 YAML 解析、三个相关 JS 语法检查通过。日志 `database-resilience-full-verify.log`、`database-resilience-full-browser.log`。Maven / 浏览器进程正常结束，本轮 MySQL / Redis 正常关闭，端口 13306 / 13379 已核对无监听。源码在全量验证期间未改变；本轮仅补验收记录。

两套回归并行用于功能验证，不作为性能对照。本轮没有生产部署、万连接新构建复测、生产 IdP / 模型、长期热点与撤权压力、真实告警投递或完整灾备启用验收。整体企业化目标保持进行中。


## 2026-10-21 登录服务故障提示与新打包产物浏览器回归（当前工作区）

`UserAccountLogin` 请求处理将 HTTP 5xx 归为暂时服务不可用，包括非 JSON 代理错误页面，避免通用提示让用户误以为密码错误。提交失败保留租户 / 账号、清空已提交密码并恢复提交按钮。新增 502 HTML 与 503 database_unavailable 两项真实页面回归，并在撤销故障路由后重新输入密码完成实际后端登录。

`npm run build:web`（含 TypeScript 检查）与 Maven 跳过测试的 package 通过；打包前清除 target/classes/static，避免旧 hash 静态文件残留。冻结 JAR `/tmp/stream-agent-toolchain/login-unavailable.jar` SHA-256 `ab76904d5500c1e1bcc2c71b1e1b2a9d4d03a7cb907b552712ad8e3422ce4d06`。应用 / 资源逐项与 target/classes 核对一致，打包 durable-client.js 与当前修复源码一致。

固定产物运行 `user-login.spec.js` 与 `client-lifecycle.spec.js`：**24 / 24 通过**，耗时 1.2 分钟，包含新的页面错误提示、客户端刷新 / 续期 503 重试、密码修改、退出、账号隔离、委派账号与知识权限。日志 `login-unavailable-build.log`、`login-unavailable-package.log`、`login-unavailable-browser.log`。JS 语法与差异空白检查通过；浏览器测试进程正常退出。未执行本轮全量后端或完整浏览器 / 万连接验收，冻结产物包含近期 Java 改动，完整回归仍待补齐。


## 2026-10-21 客户端身份刷新遇到 503 时保留登录与待发命令（当前工作区）

检查发现 DurableClient.connect 的显式 refreshIdentity / renewIdentity 标志会先进入刷新分支，即使会话检查返回 503；显式刷新可能直接弹出认证，续期可能继续发出额外身份请求。新增 fixture 测试先复现显式刷新没有自动重连，证据 `client-503-before.log`。

客户端现于处理刷新标志前识别会话检查 5xx，使用既有有界退避重新连接，保留已验证身份与 pending 命令。两组新测试分别覆盖 refreshIdentity、renewIdentity，验证首次 503、下一次 200 时自动开流、认证提示调用次数零、身份 token 与原 command_id / client_seq / text 均保留。现有超时、停止、切换会话及过期响应隔离用例一起运行，完整 `client-lifecycle.spec.js` **10 / 10 通过**，耗时 9.7 秒，证据 `client-503-after.log`；两个 JS 语法及差异空白检查通过。

本 fixture 从工作区直接提供 durable-client.js；未重新打包 JAR、执行真实 Java 登录页面或完整浏览器回归。生产代理、持续数据库故障、真实令牌过期与长时间重试仍需进一步验收。


## 2026-10-21 内置身份验证保留数据库故障分类（当前工作区）

检查发现 `SessionSecurity.verify` 的宽泛 catch 会将本地令牌身份读取时的数据库故障转换成 unauthorized，导致 HTTP 误报 401。新增单元回归先稳定失败，证据 `identity-database-before.log`。现让 DataAccessException / TransactionException 保留分类向外传播，连接获取 / 事务连接创建失败由既有处理器返回 503；凭据无效仍拒绝，不在存储故障时授权。

新增真实 HTTP / Hikari 回归：创建内置账号并取得有效令牌，实际借走该应用全部池连接，GET `/api/identity` 返回 503、固定 `database_unavailable` 与 Retry-After；finally 归还连接后相同令牌返回 200。单元测试同时验证原连接故障异常保留且无效登录仍转换为授权拒绝。

最终联合 SessionSecurity、UserLoginHttp、CurrentUserOwnershipHttp、ReadinessFailure 与 DatabaseUnavailableHandler 共 **16 项，0 失败、0 错误、0 跳过**，耗时 23.558 秒，日志 `identity-database-after.log`；差异空白检查通过。测试使用 H2 上真实 Hikari 池，未覆盖 MySQL 网络黑洞、OIDC 回调故障重试或完整浏览器 / 后端回归。用户登录文档已补充 503 与身份失效的区别。


## 2026-10-21 数据库任务完成通知前归还准入额度（当前工作区）

新增确定性完成回调测试：并发上限为 1，先用闩锁确保订阅建立，再允许第一个 Callable 完成；成功 flatMap 或失败 onErrorResume 立即提交第二次数据库操作。旧实现先 complete future、随后 finally 归还许可，同步回调稳定收到多余 503，修改前专项失败，证据 `database-completion-before.log`。

`DatabaseTasks` 现于 Callable 退出的 finally 归还许可，再发布成功 / 失败结果；底层 Error 也完成 future 并继续抛出，避免订阅永久等待。HTTP 取消期间真实在途工作仍占额度，执行器拒绝仍归还许可。新测试同时验证成功、失败链式提交均成功且拒绝计数为零，已有取消占用及饱和恢复测试继续覆盖。

联合准入、就绪故障、数据库错误处理、API 缓存、当前用户归属与登录测试共 **19 项，0 失败、0 错误、0 跳过**，耗时 22.076 秒，日志 `database-completion-after.log`；差异空白检查通过。未重新执行完整后端 / 浏览器或容量压测，不将局部回归作为生产吞吐结论。


## 2026-10-21 可配置 HTTP 数据库准入与饱和观测（当前工作区）

`DatabaseTasks` 原固定 64 个许可现可通过 `agent.database.http-concurrency` / `AGENT_DB_HTTP_CONCURRENCY` 配置，默认保持 64，范围 1–1024。新增无标签活动数、配置上限和拒绝计数，覆盖满额及执行器关闭的准入拒绝。参数已转发两套 Compose、Kubernetes ConfigMap 与环境模板，观测文档说明与 JDBC 池、Runtime / Worker 后台 SQL、集群副本预算及租户公平性的区别。

新增回归验证：真实阻塞任务的 HTTP 订阅取消后不被中断，也不提前释放额度，新任务立即 503；放行后恢复接收；工作失败与执行器关闭释放许可并计数；非法上限拒绝；Spring 属性覆盖 3 确实注入生产构造器。联合准入、就绪故障、数据库错误处理、API 缓存、归属与登录测试 **17 项通过**（当时准入类 3 项），耗时 21.690 秒；随后加入属性绑定测试，最终准入类 **4 项全部通过**，耗时 3.269 秒。日志 `database-admission-test.log`、`database-admission-binding.log`。不将两次测试合计冒称一次全量结果。

三份部署 YAML 解析、差异空白检查通过。本轮未做完整后端 / 浏览器或容量复测，未将配置值作为生产推荐规格；生产副本预算、热点租户准入公平与长时间负载仍需继续验证。


## 2026-10-21 多副本监控任务名与陈旧快照漏报修复（当前工作区）

新增四组多副本规则测试后复现两处漏报：Kubernetes 示例任务名 `stream-agent-pods` 不匹配只筛选 `stream-agent` 的抓取失败告警；`time()-max(agent_tasks_aggregate_timestamp)` 会被健康副本掩盖，无法报告另一个副本的汇总刷新停止。失败证据 `alert-replicas-before.log`。抓取规则改为精确匹配两种任务名的正则，陈旧规则改为逐实例时间戳判断并保留标签。

另两组测试验证共享积压仍按 max：两个副本各报告 6000 不误触发，10001 在原五分钟 for 后触发。与之前四组数据库故障规则测试合并，promtool 3.2.1 **5 条规则语法检查通过、八组时间序列全部通过**，证据 `alert-replicas-after.log`。核对源码 `TaskMetrics` 时间戳是每实例 collectedAt，适合逐实例判断；共享业务数量仍避免副本求和。差异空白和 YAML 解析通过。未执行真实服务发现、目标消失、Alertmanager 投递或生产部署；相关边界已补充观测文档。


## 2026-10-21 Prometheus 告警时间序列评估与 Kubernetes 规则加载（当前工作区）

新增 `deploy/observability/alerts.test.yml` 四组数据库告警评估：持续增量在两分钟 for 前不触发、之后触发且恢复清除；零增量不触发；计数器重置仍识别后续故障；单次故障可在五分钟滚动窗口内满足 for 并随后清除。CI 在已有配置检查后增加同版 `prom/prometheus:v3.2.1` 的 `promtool test rules`。发现 Kubernetes Pod 发现示例缺少规则加载，补上 `/etc/prometheus/alerts.yml` 并说明必须只读挂载规则文件。

从 Prometheus 官方 v3.2.1 发布包取得 macOS arm64 promtool，执行前与同发布的 sha256sums 校验一致。本机 `check rules` **5 条规则语法通过**，`test rules` **四组时间序列全部通过**；版本 revision `804c49d58f3f3784c77c9c8ec17c9062092cae27`。CI / 规则 YAML 解析与差异空白检查通过。本轮不修改应用 Java；未启动生产 Prometheus / Kubernetes、未验证 Alertmanager 投递，也没有声称远端 CI 已运行。


## 2026-10-21 数据库不可用响应计数与错误分类保护（当前工作区）

`DatabaseUnavailableHandler` 增加无标签 `agent.database.unavailable.responses` 计数，Hikari 池耗尽的真实 HTTP 用例验证一条业务 503 精确增加一次，健康探针失败不增加该计数。新增三项处理器回归，验证固定响应体不含驱动详情、指标无高基数字段、DuplicateKeyException 保留原异常且不计数，以及已提交响应不被改写或重复计数。新增 `AgentDatabaseUnavailableResponses` Prometheus 规则，按五分钟速率窗口与两分钟 for 条件告警，语义已写入观测文档。

首次编译发现当前 SimpleMeterRegistry 不实现 AutoCloseable，测试夹具改为实现该接口的子类以正常释放资源。最终联合数据库处理器、就绪故障、API 缓存、当前用户归属与用户登录测试 **14 项，0 失败、0 错误、0 跳过**，耗时 21.044 秒；日志 `database-unavailable-metrics.log`。告警 YAML 解析、差异空白检查通过；没有 promtool 可执行文件，未声称规则评估或告警投递通过。本轮未执行全量后端 / 浏览器或生产部署。


## 2026-10-21 真实 Hikari 池耗尽与数据库 503 响应（当前工作区）

扩展 `ReadinessFailureTest`：将 Hikari 池设为 2、连接等待 300ms，实际借走全部连接并保留到故障断言结束。修改前 readiness 返回 503，但 POST `/api/sessions` 由事务连接创建失败返回通用 500，专项按预期失败；证据 `pool-exhaustion-before.log`。

新增 `DatabaseUnavailableHandler`，在默认错误处理器前将连接获取 / 事务连接创建失败映射为 HTTP 503、`Retry-After: 1`、`no-store` 与固定错误体，避免输出驱动连接细节。使用 WebExceptionHandler 覆盖控制器外认证过滤器传播的同类故障；其他异常和已提交响应不处理。池耗尽用例验证 readiness 与业务请求 503、liveness 200；两次请求在 4 秒回归容差内结束。finally / try-with-resources 释放连接后，原进程恢复 readiness 200 并成功创建 Session。

最终联合 `ReadinessFailureTest`、`ApiResponseHeadersTest`、`CurrentUserOwnershipHttpTest`、`UserLoginHttpTest` 共 **11 项，0 失败、0 错误、0 跳过**，耗时 20.939 秒，日志 `pool-exhaustion-after.log`；差异空白检查通过。本轮未运行全量后端 / 浏览器、MySQL 网络故障或生产摘流，之前的冻结构建结果不作为新处理器全量验收。生产默认等待仍为 3000ms，测试参数不作为生产推荐值。


## 2026-10-21 数据库故障就绪摘流与原进程恢复（当前工作区）

核对 readiness 已配置 `readinessState,db,grpc`，liveness 仅包含 `livenessState`，Redis 健康项禁用。新增 `ReadinessFailureTest`：使用真实应用 HTTP 端点和测试专用可切换 DataSource，先等待 gRPC / 数据库就绪，再让连接获取抛出 SQLException，验证 readiness HTTP 503 / DOWN、liveness HTTP 200 / UP，公开响应没有 components / details；恢复连接后原应用无需重启即可再次 readiness 200。连接故障开关在 finally 中复位，应用与 Hikari 池正常关闭。

Maven 专项 **1 项通过，0 失败、0 错误、0 跳过**，耗时 8.521 秒；日志 `readiness-failure-test.log`。本轮只新增测试及修正观测文档，没有修改生产探针配置；没有模拟真实 MySQL 网络断开、连接池耗尽、黑洞超时或 Kubernetes 实际摘流。上一条完整 466 项与 Chromium 103 项记录仍对应其冻结构建，不将本专项累加成新全量结果。


## 2026-10-21 调度 / 配额边界与 API 缓存保护全量回归（当前工作区）

在热点积压跨候选页、双节点竞争、运行额度下调与旧候选复核，以及独立于认证开关的 API 缓存保护变更后，使用真实 MySQL 8.4.11、Redis 7.4.2 和 H2 完成 Maven 全量 `verify`：**466 项，0 失败、0 错误，4 项 Docker 环境专项跳过**，耗时 6 分 34 秒。原生 Redis 停机恢复、数据库恢复、认证多实例及分布式部署用例包含在本次结果内；没有将跳过项目记为通过。

随后冻结只读 JAR `/tmp/stream-agent-toolchain/enterprise-api-final.jar`，SHA-256 为 `96ab7593fd297fabcaa68117123d28f6478d5171bae59590e379b7d8b8ae8e23`；308 个应用 / 资源条目与本轮构建逐字节一致。完整 Chromium **103 / 103 通过**，耗时 4.3 分钟，覆盖密码 / OIDC 测试身份源、账号分区、委派管理、共享知识、断线恢复与音频流程。12 个静态资源与上一版已验收 JAR 一致。

日志为本机 `enterprise-api-final-verify.log`、`enterprise-api-final-browser.log`。Maven、浏览器测试进程均正常结束，本轮启动的 MySQL / Redis 已正常关闭，13306 / 13379 无监听。没有生产部署，没有重跑万连接或测量新构建的生产容量；历史万连接数据仍仅属于原构建。生产 TLS / 代理、真实 IdP / 模型、持续热点与撤权压力、音频生命周期和完整灾备仍需继续推进，整体目标保持进行中。


## 2026-10-21 独立于认证开关的 API 缓存保护（当前工作区）

检查发现登录控制器已有 `no-store`，但 Session API 的缓存保护位于 `CurrentUserFilter` 的认证开关之后，匿名开发模式会跳过，创建响应仍包含恢复凭据。本轮新增 Gateway `ApiResponseHeaders`，按框架解码后的首路径段识别 API，在响应提交前设置 `Cache-Control: no-store`、`Pragma: no-cache`、`X-Content-Type-Options: nosniff`；覆盖成功及路由 / 绑定错误，不改变权限、Cookie 或静态资源策略。

新增真实 HTTP `ApiResponseHeadersTest` 验证关闭认证时 Session 创建响应仍有恢复凭据且禁止缓存，404、畸形 JSON 400 及编码路径 404 保留保护。首轮编码路径用例被 WebTestClient 字符串 URI 再次编码为 `%2561`，调整为显式 URI 后测试真正的 `%61` 路径。最终联合 `UserLoginHttpTest`、`CurrentUserOwnershipHttpTest`、`AdminConsoleHttpTest` 共 **10 项，0 失败、0 错误、0 跳过**，耗时 20.705 秒；日志 `api-headers-test.log`。差异空白检查通过。此次未重新打包、运行完整浏览器或容量测试，旧构建的全量记录不代表本轮变更已通过同等范围验证；生产代理保留缓存头仍需部署验收。


## 2026-10-21 运行额度下调与旧候选领取复核（当前工作区）

新增 `TenantResourcesTest.loweredExecutionLimitPreservesOwnersAndBlocksStaleCandidatesUntilOccupancyFalls`：同一租户先有三个运行任务和三个排队任务，临时提高额度取得实际候选 ID，再将运行额度降低为 1。两个 Store 节点确认已有执行仍有效且可续租；占用从 3 降至 2、再降至 1 的各阶段，候选为空且直接领取旧候选失败。已有任务全部结束后，两个节点并发领取三个不同排队任务，仅一个成功，续租仍正常且后续候选再次为空。

最终版本在 H2 和真实 MySQL 8.4.11 运行 `TenantResourcesTest`，共 **16 项，0 失败、0 错误、0 跳过**，耗时 15.964 秒；日志 `tenant-resize-test.log`。同步明确[租户治理](security-tenancy.md)中额度下调、有效租约与候选列表的关系。生产算法未修改；本专项不覆盖管理员变更与领取同时争锁的全部交错，也不替代网络压力或生产容量验收。测试 MySQL 已正常关闭。


## 2026-10-21 热点租户积压与双节点候选页竞争（当前工作区）

新增 `TenantResourcesTest.hotBacklogYieldsToQuietTenantsAcrossPagesAndCompetingNodeSnapshots`：热点租户先排入 48 个任务，并显式设为更早创建；40 个安静租户各排入一个任务。两个 Store 节点读取相同候选页，通过同时放行的领取线程竞争同一批任务，等待全部领取结束后再完成任务。检查每个候选任务只被成功领取一次，首轮候选页为 32 条，两轮内所有安静租户均被领取和完成，且每轮完成后热点租户仍有超过 32 个排队任务；安静租户清空后热点任务重新成为唯一候选。

真实 MySQL 8.4.11 与 H2 的 `TenantResourcesTest` 专项共 **14 项，0 失败、0 错误、0 跳过**，Maven 耗时 16.433 秒，日志 `tenant-hotspot-test.log`。本轮没有修改生产调度算法；现有按租户选择最早任务、按派发时间轮转及领取 fencing 在此有限场景通过。该测试没有启动网络 Gateway / Runtime / Worker，没有测量负载延迟、加权公平、持续新租户到达或大规模窗口查询成本，不作为生产等待时间上界或完整热点压力验收。此前完整后端 / 浏览器结果仍以对应被测构建记录为准。


## 2026-10-21 六进程万连接 Redis 故障复测与传输激活探测（当前工作区）

扩展 `load-connections.mjs`：多入口分别验证认证 / fake 模型，按租户及连接批次轮转，避免取模相关性将一个租户固定到一个入口；跨入口重连。增加显式阶段暂停 / 放行、最小保持期、逐实例指标、阶段任务与心跳统计。心跳改为全程有界均匀蓄水池采样，最多 100,000 个全局 / 10,000 个阶段样本，并报告观测总数；修正仅保留最初样本而漏掉后续故障阶段的问题。阶段控制只接受私有、当前用户拥有、内容匹配的文件，不执行外部命令。

新增 `load-native-distributed.py` 和私有配置模板：创建自己的随机测试库和 Redis，启动两个 Gateway / Runtime / Worker，强制 fake、认证、受管组织，冻结 JAR / 负载脚本并记录 SHA。仅允许 loopback MySQL；凭据不入命令行。记录资源清单、清理结果，检查子进程存活，支持正常 / 异常 / SIGTERM 清理及有界运行期限。仓库原生 fixture 的百连接、三阶段共 48 任务通过；独立 SIGTERM 验证退出码 143、测试库消失、进程退出和临时凭据删除。九项 CLI 边界检查在启动前拒绝不安全输入。

修复前先完成千连接冒烟，再完成两轮万连接；其中首轮发现租户分配相关性，修正后 200 个租户均跨两个入口。第二轮在 Redis 进程重启后的 30 秒阶段仍没有投影写入、结束时剩 64 条提示，随后约 5.8 秒才清空。未将 Redis PING 恢复当作缓存恢复。

基于该证据新增 `RedisRecoverySettings` / Boot ClientResources 定制，将 Lettuce 看门狗延迟限制在默认 100–1000ms。ConnectionActivatedEvent 推进缓存访问代次并允许单次新探测，不直接关闭熔断；旧 socket / 在途探测回调不能覆盖新状态，在途上限不变。应用关闭时释放订阅，缓存关闭时不订阅。激活事件单独计数，不混入命令成功数。

`OutputResilienceTest` 共 8 项，新增激活仅放行探测与旧在途失败隔离。`RedisTransportRecoveryTest` 2 项验证真实 EventBus 订阅 / 关闭 / 禁用及重连界限。真实 Redis 重启专项在十秒熔断冷却下验证激活能提前恢复；配置绑定专项共 19 项。最终真实 MySQL 8.4.11、Redis 7.4.2、H2 Maven 全量 `verify`：**460 项，0 失败、0 错误，4 项 Docker 环境专项跳过**，耗时 6 分 35 秒。完整 Chromium **103 / 103 通过**，耗时 4.5 分钟。

最终只读 JAR SHA-256 为 `18eb7bfbe8631e41e4ee7bffb25784273217f9bd15b944364f882cab8d03cba5`，307 个应用 / 资源条目与 Maven 产物一致，12 个静态资源与上一版一致。最终负载脚本快照 SHA 为 `af8e4dcb36c9bea654ab833ba4def1bfc9538f6c4cb54e58ee31d1d856bfb270`。

使用仓库原生 fixture 对上述构建复测：**10,000 条认证连接，200 个受管租户全部跨两个入口，两个 Runtime 各 5,000 条；在线保持 180 秒，三个至少 30 秒阶段，各 64 个任务，共 192 个，100 次跨入口重连；意外断连 / 协议错误均为 0**。客户端任务并发 16，只有 64 个租户参与每阶段任务，不是万路推理或严格租户公平压测。

最终心跳采样 P95 19.11ms（100,000 样本 / 284,939 次观测），任务完成 P95 2010.64ms，跨入口重连 P95 47.84ms。池超时计数 0，采样等待峰值 2，采样无错误；空闲窗口 MySQL SELECT 约 1748.54/s，包含所有六进程后台工作。Redis 重启后约 1.738 秒的采样点首次观察到投影增长，恢复阶段 5,568 次写入尝试、9,999 次缓存命令成功，阶段结束时队列为空。后置 9ms 是空队列检查耗时，不是恢复延迟。

原始证据：修复前 `current-capacity-lplg5stg`，最终 `native-capacity-jdep67ow`，新构建冒烟 `native-capacity-o8mfi_1p`，终止清理 `native-capacity-onoto8d_`。最终三个仓库 fixture 清理记录全部为 true；临时服务端口和测试 JVM 已核对退出，测试库与临时客户端凭据已清理。最终本机日志为 `redis-transport-verify.log`、`redis-transport-browser.log`、`redis-transport-capacity-final.log`。

CI / 部署 YAML、JSON、脚本语法和差异空白检查通过；CI 已声明百连接原生检查，没有声称远端 CI 已执行。两轮为同机顺序观测，系统状态 / JIT 可能不同，不作受控 A/B 吞吐收益结论；没有 TLS、生产代理、跨主机、真实模型 / 语音 / IdP、热点租户争抢、撤权压力或长期 soak 验收。整体目标保持进行中。复现、逐阶段数据与限制见[容量验证](capacity.md)和 [capacity-results.json](load-results/capacity-results.json)。

## 2026-10-21 V23 活跃输出合并队列、历史修复份额与登记竞态（当前工作区）

V23 增加缓存目标登记、注册互斥行和 `(scope, session)` 活跃提示。事件写入在原 Session 事务内以一条写语句向已登记目标合并最高序号，拒绝无事务 append。多次输出合并到同一行，不采用自增通知水位；事件失败时提示回滚。目标登记固定上限 8，互斥注册防止突破上限，废弃目标需走停止写者 / Worker 的维护退役流程。

Worker 在活跃轮使用到期索引与短租约领取一个 Session，Redis I/O 不占协调事务；完成后锁定提示，重新读取数据库时间及当前目标，处理期间新增输出不会被旧完成操作删除。失败共享指数退避，正常未追平让出至少 100ms，旧 token / 过期 lease 拒绝提交。默认每十个合格轮预留一轮原分片历史修复，其他轮空闲时不扫描所有历史；N=1 为仅修复诊断模式。新目标登记前、TTL / 清空和旧版本写入仍需要历史修复，读取继续校验并回源。

`ActiveProjectionTest` 在 H2 / MySQL 共 **16 项**通过，覆盖合并 / 回滚、无事务拒绝、旧事务视图下新目标登记、提交顺序相反的两个 Session、双节点接管 / 退避、注册上限、历史 Session 不阻塞新输出、持续活跃下保留修复份额，以及完成等待行锁期间过期。真实 MySQL 8.4.11 的默认隔离级别核对为 REPEATABLE-READ。配置绑定专项共 16 项，增加修复份额覆盖值与非法值拒绝。

旧版迁移用例原先用当前 Store 模拟旧写入；V23 后会访问旧版不存在的提示表。测试夹具现仅在旧版准备阶段保留 pre-V23 append 语句，迁移后切回当前实现；生产没有缺表跳过或旧版条件分支。另有实际只读 V22 JAR → V23 JAR 升级探针作独立证据。

真实 MySQL 8.4.11、Redis 7.4.2 与 H2 最终 Maven 全量 `verify`：**453 项，0 失败、0 错误，4 项 Docker 环境专项跳过**，耗时 6 分 31 秒。原生恢复专项包含 3 行活跃提示、1 个登记目标和在途投影租约；恢复校验后目标提示 / 登记清空，源库仍保留原值。完整 Chromium **103 / 103 通过**，耗时 4.3 分钟。

被测只读 JAR SHA-256 为 `f154df5cd662ab4a3ec31d32462523dbba4c58e46ee6b4ffbb36f42391522dfc`；304 个应用 / 资源条目与 Maven 产物逐字节一致，12 个静态资源与上一版已验收前端一致。

独立打包探针使用上一版 V22 JAR 创建 MySQL 中文知识，再启动上述 V23 JAR；原恢复凭据和知识保留，新缓存目标已登记。停止写者后完成同版加密备份 / 隔离恢复，**41 张表**完成内容指纹验证，目标旧活跃提示 / 登记 / 维护游标清空，隔离闸门保留。证据为本机 `recovery-cli-e2e-58f71d89f0e34e0ab0bdff0d98dfefdb/result.json`；源 / 目标测试库均已清理。

另在独立最小父表与 V23 活跃队列结构上生成 100,000 个合成主键、100,000 行提示（90,000 行到期）。实际领取 SQL 的 JSON 执行计划使用 `output_active_due` 范围访问，并选出预期首条记录。证据为本机 `active-output-plan-96b152bh/result.json`；临时库已删除。该检查没有运行完整业务数据或并发吞吐，不作为生产容量、扫描行数上限或租户公平性的证明。

新增修复份额配置已转发裸 Java、两套 Compose 和 Kubernetes ConfigMap。部署 / CI YAML 解析、差异空白检查通过；最终日志为 `active-output-verify.log`、`active-output-browser.log`、`active-output-cli-e2e.log`、`active-output-plan.log`。临时原生服务和测试 JVM 已关闭，没有生产部署。

目标规模提示写入 / 重建竞争、严格租户公平排队、自动目标退役、跨节点 Runtime 推送、长期万连接 / 故障压力与生产身份 / 灾备仍未完成，整体目标保持进行中。机制、参数与维护流程见[活跃与历史双通道投影](output-replay.md#11-活跃会话投影与历史修复双通道)。

## 2026-10-21 缓存投影重建预算与熔断期间扫描暂停（当前工作区）

新增每 Worker `ProjectionRate`：默认 2000 次写入尝试 / 秒、256 突发，每批预留不超过事件批量上限，全部会话共享。空 / 未领取批次、工作预算耗尽等情况退回未用额度，预留并发关闭只能退还一次；实际调用 `cache.put` 前计费，失败、超时与幂等空写仍收费。额度耗尽时不领取数据库分片或查询 Session 页，不推进到未触及的会话；部分补齐继续依靠 Redis 尾序号和可靠日志恢复。保留清理不占该额度。

新增共享内部 `TokenBudget`，原输出回源准入与投影预算各持有独立实例；前者保留原并发 / 速率语义。Redis 冷却、单探测在途或并发已满时，投影在分片领取前暂停；冷却结束重新允许探测，不能单凭 open 状态永久跳过。没有数据库迁移或事件协议变更。

`ProjectionRateTest` 4 项覆盖未用额度并发归还一次、写入收费、整批额度耗尽不扫描或跳过未触及会话、空 / 失败领取退额、冷却暂停，以及实际写入失败后不立即重试。`RedisRecoveryTest` 使用 10 次 / 秒、突发 1 的预算，在真实 Redis 停机前和重启后通过实际投影补齐数据，写入尝试计数与预期相符，完整缓存读取不查询数据库。配置绑定专项共 14 项，增加部分覆盖值与两类非法值拒绝；原回源 / 熔断专项 6 项继续通过。

真实 MySQL 8.4.11、Redis 7.4.2 与 H2 最终 Maven 全量 `verify`：**435 项，0 失败、0 错误，4 项 Docker 环境专项跳过**，耗时 6 分 21 秒。完整 Chromium **103 / 103 通过**，耗时 4.3 分钟。被测只读 JAR SHA-256 为 `6168d256f24a36ee461f3f4174387f43b03877f3b2d3690846aace662765bed6`；300 个应用 / 资源条目与 Maven 产物逐字节一致，12 个静态资源与上一版已验收前端一致。

独立打包探针先在 Redis 不可达时启动上述 JAR，经 HTTP 创建 Session；仅由 Worker 输出维护触发熔断。启动独立 Redis 后，在没有 WebSocket、Runtime 缓存读取或 Redis 健康检查探测的情况下，Worker 自行关闭熔断，实际 Prometheus 状态与成功计数通过。证据为本机 `projection-worker-probe-IXB0wc/result.json`，探针应用和独立 Redis 均已退出。

新增两项配置已转发裸 Java、两套 Compose 与 Kubernetes ConfigMap；部署 / CI YAML 解析和差异空白检查通过。`agent_output_projection_budget_total` 区分写入 attempted 与调度 limited，单位不同，文档明确不能相加当作事件吞吐。最终本机日志为 `projection-rate-verify.log`、`projection-rate-browser.log`、`projection-rate-worker-probe.log`。临时 MySQL / Redis 和测试 JVM 已关闭，没有生产部署。

预算按 Worker 进程相加，控制本地预留和调用尝试，不保证远端逐秒精确 QPS，也不取消已发送命令。实际吞吐仍受每批上限、扫描周期、调度与 I/O 约束。该阶段未实现活跃会话索引 / 变更通知或租户公平排队，未重新进行目标规模重建 / 长期万连接验收；整体企业目标仍未完成。配置与限制见[投影重建限速](output-replay.md#10-缓存投影与重建限速)。

## 2026-10-21 Redis 输出熔断、恢复探测与数据库回源准入（当前工作区）

新增进程级 `CacheAccess`：限制尚未返回的 Redis 输出调用，连续异常触发冷却，单命令探测恢复，失败探测指数延长等待。状态带代次，迟到成功不能关闭新熔断，迟到失败不能重新打开已恢复的熔断。缓存内容损坏 / 缺项不作为服务异常；并发满额直接跳过缓存。已经发出的 I/O 仍受客户端超时管理，在途指标不证明 Redis 远端已取消命令。

新增 `OutputReadAdmission`：数据库输出读取同时受并发上限与令牌桶限制，默认每进程 8 个在途读取、500 次读取 / 秒、64 突发。三参数读取的高水位查询也包含在额度内，完整缓存批次与已追平连接绕过输出回源准入。额度不足产生内部延后信号，Runtime 保留连接、交付游标与 ACK 状态，按基础延迟附加不足 25% 抖动重试；后续维护仍复核身份 / 连接 / 检查点，等待期间撤权不能继续交付。没有数据库迁移，保护状态不作为持久事实。

`OutputResilienceTest` 6 项覆盖单探测、旧代次成功 / 失败隔离、冷却恢复、在途与速率边界、失败释放、部分缓存高水位受控，以及完整缓存 / 已追平绕过额度。`RuntimeCheckpointTest` 共 7 项，其中新增两种延后场景：恢复额度后从原序号连续交付，或等待期间撤权关闭连接。`RedisRecoveryTest` 启停独立真实 Redis，校验网络故障下数据库结果、熔断跳过与重启恢复；不停止共享 Redis。`OutputFallbackIntegrationTest` 将准入降至 2 次 / 秒、突发 1，在真实 HTTP / WS / gRPC / H2 中验证两个连接不关闭且收到全部事件。配置绑定专项共 11 项，包含新增部分覆盖值与三类非法值拒绝。

真实 MySQL 8.4.11、Redis 7.4.2 与 H2 最终 Maven 全量 `verify`：**428 项，0 失败、0 错误，4 项 Docker 环境专项跳过**，耗时 6 分 19 秒。完整 Chromium **103 / 103 通过**，耗时 4.2 分钟。被测只读 JAR SHA-256 为 `ed637607838d557c43ca186f8e951cd92cc0651ff09506a36be567566e380349`；296 个应用 / 资源条目与 Maven 产物逐字节一致，12 个静态资源与上一版已验收前端一致。

独立打包探针以 Redis 不可达、低回源速率配置启动上述 Boot JAR，真实 WebSocket 连续收到 **24 条持久事件**且连接保持有效；实际 `/actuator/prometheus` 导出的熔断、缓存跳过、回源 admitted / deferred 指标通过检查。证据为本机 `output-resilience-probe-bmC7Pl/result.json`；探针应用已正常退出。

新增八项配置已转发裸 Java、两套 Compose 和 Kubernetes ConfigMap；部署 / CI YAML、Grafana JSON、唯一面板 ID 与差异空白检查通过。Grafana 增加逐实例熔断状态及输出准入 / 延后速率两个面板，未声称本机 Grafana 渲染或外部告警已验证。CI 已声明安装独立故障 fixture 所需的 `redis-server`，本机通过 `REDIS_TEST_BIN` 指定二进制，没有声称远端 CI 已运行。

最终本机日志为 `output-resilience-verify.log`、`output-resilience-browser.log`、`output-resilience-packaged.log`；临时 MySQL / Redis、独立 Redis fixture 和测试应用均已关闭。没有生产部署。

这些额度按进程相加，不是集群总数据库 QPS 限制，也不覆盖元数据检查、业务 HTTP、Worker 写入或严格租户公平排队。已有万连接短时数据仍对应原构建；目标规模的故障 / 恢复与长期压力、缓存重建速率、活跃会话调度及生产身份 / 灾备仍待推进，整体目标保持未完成。机制、参数与指标见[输出回源保护](output-replay.md#9-redis-故障与输出回源准入)。

## 2026-10-21 多 Worker 输出分片租约与持久维护游标（当前工作区）

V22 增加输出维护表，将 Session 主键空间拆为 16 个不重叠范围。投影按 Redis 目标 / 有效前缀摘要隔离，清理使用独立范围；所有 Worker 通过短事务 `FOR UPDATE SKIP LOCKED` 领取一批分片工作，持久化游标后立即释放，崩溃后按租约接管。完成事务获得行锁后重新读取数据库时间，旧 token 或过期租约不能提交游标。Redis I/O 不持有协调事务；有界会话 / 事件批次、单调时间预算、共享失败退避和空分片退避共同限制维护工作。预算不能中断已经发起的 I/O；越过租约后只能幂等重试，读取仍可回源数据库。

`OutputLeaseTest` 在 H2 / MySQL 共 8 项通过，覆盖双节点并发领取互斥、暂时领不到工作后的补领、持久游标、过期接管、旧 token 拒绝、等待完成行锁期间过期、共享退避、事务边界与主键分片无遗漏覆盖。`OutputMaintenanceTest` 共 9 项，覆盖跨轮事件补齐、Redis 写入不占事务、失败会话让行、预算不跳过未处理会话、独立清理及角色限制。`OutputCacheScopeTest` 验证目标 / 前缀隔离与凭据轮换；配置绑定专项共 7 项，新增部分覆盖值保留默认值及非法预算拒绝。`RedisReplayTest` 的真实 Redis 清空、缺项、损坏、TTL 与网络降级通过。

真实 MySQL 8.4.11、Redis 7.4.2 与 H2 最终 Maven 全量 `verify`：**414 项，0 失败、0 错误，4 项 Docker 环境专项跳过**，耗时 6 分 11 秒。恢复原生专项包含真实维护租约：备份指纹包含该表，隔离恢复校验后清空，源库仍保留原 16 行。未来迁移闸门测试使用 V999，并按当前实际迁移版本断言，继续验证隔离库在未来 DDL 前拒绝启动。

完整 Chromium **103 / 103 通过**，耗时 4.3 分钟。被测只读 JAR SHA-256 为 `2fcce41d28ab8a1eafd5479d3146f316388679f5fa7e8e4dd80f9cdc6113a9ac`；289 个应用 / 资源条目与 Maven 产物逐字节一致，12 个静态资源与上一版已验收前端一致。

独立打包探针使用上一版 V21 JAR 初始化 MySQL 和中文知识，启用真实 Redis，再用上述 V22 JAR 升级。原恢复凭据与知识保留，16 行维护协调状态已建立；停止写者后，经 shell / PropertiesLauncher 完成加密备份与隔离恢复，**38 张表**通过内容指纹验证，目标维护表为空，隔离状态保留。源 / 目标临时数据库已清理，证据为本机 `recovery-cli-e2e-7ede1d2c44cf42f987e31bda3fbb2583/result.json`。

部署 YAML 解析与差异空白检查通过；新增五项维护配置已转发到两套 Compose 与 Kubernetes ConfigMap。最终本机日志为 `output-shards-verify.log`、`output-shards-browser.log`、`output-shards-cli-e2e.log`。临时 MySQL / Redis 在验证后关闭；没有生产部署。

分片协调不构成生产容量证明。历史规模仍影响完整扫描，活跃会话索引 / 变更通知、Redis 故障集中回源与恢复限速、目标环境长期万连接及数据库故障压力仍需推进；企业目标保持未完成。机制和配置见[输出重放](output-replay.md)。

## 2026-10-21 加密快照、隔离恢复与恢复缓存分支（当前工作区）

新增独立 `scripts/database-recovery.sh` / `DatabaseRecovery` CLI：使用私有数据库凭据文件、MySQL 原生客户端和 age X25519 加密，SQL 直接流入密文。只处理同版项目表与本地 / 共享卷音频；完整表清单从同版迁移模型推导，表缺失 / 扩展、非 InnoDB 或不支持对象拒绝。源表持 READ 锁直到 SQL、音频、事件引用和内容指纹完成，输出独占发布，不覆盖现有文件。所有用户数据、登录和权限事实在加密包中保存。

恢复须提供可信渠道取得的密文 SHA-256，先复制到私有工作区并校验固定副本，再完成 age 全流认证、ZIP 路径 / 条目 / 大小 / 哈希验证。只创建 `agent_restore_` 前缀的新库及新音频目录；SQL 导入后核对全部表的主键顺序内容指纹、外键、事件序号 / Protobuf 身份和音频引用。原生客户端禁止 login-path 覆盖，导入禁用本地文件载入。恢复不启动 Spring 或任何模型 / 工具服务。

V21 新增运行隔离状态。恢复在导入前建立闸门，在途 / 排队 Run 转 `RECOVERY_REQUIRED`、在途工具转 `UNKNOWN`，旧连接 / Session 凭据和应用登录隔离，短期 token、OIDC flow、工具许可清除；完成历史及原包保留。应用在迁移前和迁移后均检查闸门，隔离库不能先执行未来迁移；保留前缀的空恢复库也拒绝被当作普通新部署。每次恢复有独立 `recoveryId`，Redis 输出 key 使用该分支，重复恢复同一备份不会命中旧分支缓存。

真实 MySQL 8.4.11、Redis 7.4.2 与 H2 最终 Maven 全量 `verify`：**402 项，0 失败、0 错误，4 项 Docker 环境专项跳过**，耗时 6 分 33 秒。新增专项 **13 项均执行通过**：`DatabaseRecoveryTest` 8 项原生 MySQL / age 测试，`RecoveryGateTest` 5 项 H2 / MySQL 和保留命名空间检查。包括真实 Unicode / BLOB / 登录 / 任务 / 租户恢复、旧能力隔离、密文损坏 / 截断 / 错密钥拒绝、ZIP 越界、缺失音频、文件权限、源锁定下并发写者等待、超时释放锁、缺失 / 扩展表拒绝、应用 Worker 拒启及未来迁移被拦截。

独立打包 CLI 端到端探针先通过真实 HTTP 创建中文知识数据，确认源应用停止后执行加密导出、新库导入与隔离验证；单 JSON stdout 收据可解析，**37 张项目数据 / 历史表**完成内容指纹核对（运行闸门另建），中文知识保留，状态为 `verified_quarantined`。本机证据为 `recovery-cli-e2e-daa7a25cd45a4960b231c137fb2db43f/result.json`，源 / 目标临时数据库已清理。此小样本不作为生产 RPO / RTO 或容量结果。

另用上一版 V20 只读 JAR 初始化源库并通过 HTTP 创建知识，再启动同一最终 V21 JAR。迁移到 V21 后，原恢复凭据与 client stream 仍可读取原知识；正常升级没有被恢复闸门误阻断。随后停止源应用，完整执行同一备份 / 隔离恢复命令并通过。额外证据为 `recovery-cli-e2e-656be9310b0e44f6a629a6154f3a73ef/result.json`，日志为 `recovery-cli-upgrade-e2e.log`；使用的最终 JAR SHA 与上述构建相同，临时源 / 目标库均清理。

最终只读构建的完整 Chromium **103 / 103 通过**，耗时 4.4 分钟，覆盖正常应用启动、账号 / SSO、租户管理、共享知识、输出 / 音频与强杀恢复。JAR SHA-256 为 `34072f359c2630a59fd848fa11628abe007ad93f9a2a46e9b357e4eeeefd183f`；285 个应用 / 资源条目与最终 Maven 构建逐字节一致，12 个静态资源与现有产物 / 协议源文件一致。最终日志为本机 `recovery-verify-final.log`、`recovery-browser-final.log` 和 `recovery-cli-e2e.log`。

脚本语法、更新后的 CI YAML 解析通过；CI 已声明 age / MySQL 客户端及原生测试环境，但没有声称远端 CI 或生产部署已执行。本轮临时 MySQL / Redis 已关闭，监听端口和 Agent 测试 JVM 均确认退出。测试开发中使用不支持的 Flyway 日志配置导致的六个空 fixture 库，已根据准确创建时间窗口、专用命名和零表状态核对后清理；最终实现仅在 CLI main 调整日志，不改变服务日志。

当前没有解除隔离 / 生产激活命令。旧用户历史安全重新绑定、新凭据签发、备份后权限 / IdP / 密码变化核对、外部副作用与 Outbox / 费用核对、PITR、云 HA 和目标规模恢复演练仍未完成。数据库级默认参数和服务器配置也需运维审核；历史保留不等于已恢复面向用户的业务服务。完整流程、信任边界和局限见[数据库恢复](database-recovery.md)，整体目标继续保持未完成。

## 2026-10-21 共享知识管理委派、授权查询复用及文档元数据契约（当前工作区）

新增独立 `knowledge` 委派能力，没有新增数据库迁移，旧 JSON 委派不自动获得。管理范围由显式 Agent 集合约束，列表只返回范围内库，修改同时检查旧 / 新库；不能缩小超范围库来接管或扩展到范围外。文档元数据 / 增删使用同一边界。接口租户始终来自已验证 Bearer，原角色 / 账号管理能力不隐式扩展。

此能力明确授权维护范围内的内容与读者 ACL，不制造普通聊天 / 工具 scope，也不授权角色维护。专用读者角色目录只有 ID / 名称 / 启用状态，Agent 目录只有委派内的 ID / 名称，不返回业务权限或完整配置。全局后台增加独立开关，聊天页增加知识库页签并复用资源编辑器；请求不带管理 Cookie，DELETE 沿用账号 epoch / 同源 / 禁止重定向检查。账号退出或 401 / 403 卸载已加载管理内容。

所有控制操作复用新事务授权与租户锁；获得锁后重新核对当前身份、委派、库范围和版本。资源、消费者任务 / 连接 fencing、资源审计和第二条 `delegated_change` 审计共同提交或回滚。测试包含等待期间委派撤销和库扩大到范围外，以及第二条审计失败后内容 / 版本 / 任务 / 连接全部回滚。

共享库读权限检查现在在单次检查内只解析一次当前组织、成员和启用角色，不随库数逐库重复，也不跨请求缓存。最大 16 库的专项检查同时验证角色变更后的下一次检查拒绝旧授权。

真实浏览器发现 H2 的原始 JDBC 文档 Map 使用大写列名，导致共享文档标题 / 删除入口无法正确显示；原页面模拟数据未暴露此问题。已用显式行映射统一首次添加、重复添加与文档列表的公共字段，并在 H2 / MySQL 验证三者相同。修复后重建候选，重新完成全部后端和浏览器回归，未采用前端大小写兼容回退。

真实 MySQL 8.4.11、Redis 7.4.2 与 H2 最终 Maven 全量 `verify`：**389 项，0 失败、0 错误，4 项 Docker 环境专项跳过**，耗时 6 分 21 秒。`DelegatedKnowledgeTest` 的 5 类场景在 H2 / MySQL 共 10 项；`SharedKnowledgeTest` 共 22 项，包含新增的最大库数解析复用和元数据契约；`TenantAdministrationHttpTest` 共 6 项，其中新增实际文档 CRUD、搜索消费者、WS 关闭、旧历史拒绝和能力撤销。

前端类型检查 / 生产构建通过。最终只读 JAR 的完整 Chromium **103 / 103 通过**，耗时 4.4 分钟；新增密码管理委派的范围过滤 / 文档增删 / 冲突草稿 / 撤权卸载，并扩展真实 RS256 / PKCE 身份源用例，验证同一共享库可由 SSO 与密码登录维护。额外真实后端浏览器视觉用例 **1 / 1 通过**，目视检查桌面 / 手机顶部及文档滚动区域、无横向溢出；此前失败的文档增删用例已在最终全量中通过。

浏览器只读构建 SHA-256 为 `9a26f471a4be20b36d87fe3133d74ff30bb5a542a3432520f8828b8368784a91`。269 个应用 / 资源条目与最终 Maven 构建逐字节一致，12 个静态资源与当前前端产物 / 协议源文件一致。最终本机日志为 `delegated-knowledge-verify-final.log`、`delegated-knowledge-browser-final.log`，额外视觉日志为 `delegated-knowledge-visual.log`。本轮临时 MySQL / Redis 已关闭，监听端口和 Agent 测试 JVM 均确认退出。没有生产部署。

共享库和委派的目标规模验收、业务资源 ACL、数据库 / 缓存故障压力、恢复演练、企业身份源生命周期及对象清理仍待继续推进，整体目标未完成。能力语义与 API 见[租户管理员](tenant-administration.md#共享知识库维护)及[共享知识](shared-knowledge.md)。

## 2026-10-21 租户共享知识库与会话历史撤权（当前工作区）

V20 增加租户共享库、文档 / 分块与 Session 持久依赖。用户 / 角色读者、当前业务 scope、原 Run 权限上限及显式 Agent 范围共同约束检索；私有与可读共享候选统一 BM25 排序，不可读文档不参与统计。自动上下文、知识工具和 Session 搜索共用入口。全局后台组织页面支持策略与文档维护、版本冲突保留草稿及显式重载；当前未向租户管理员委派共享库维护。

检索、选择与依赖登记采用同一租户 → Session 锁事务，变更在同一事务增加库版本、审计、取消消费者任务并 fencing 有效旧连接。历史依赖不可读时拒绝旧 Session 的服务器读取 / 恢复 / 命令，用户可新建会话；恢复权限不会复活旧任务。文档内容变更也会取消消费者活动任务。已交付内容和已获准在途外部处理不能收回，连接与取消存在异步观测延迟；范围及配额见[共享知识库](shared-knowledge.md)。

真实 MySQL 8.4.11、Redis 7.4.2 与 H2 的最终 Maven 全量 `verify`：**374 项，0 失败、0 错误，4 项 Docker 环境专项跳过**，耗时 5 分 57 秒。`SharedKnowledgeTest` 的 9 类场景在 H2 / MySQL 共 18 项通过，包括授权候选、跨租户 / 大小写隔离、角色 / Agent / scope、原 Run 上限、上下文 / 工具检索、跨租户外键、审计失败回滚、并发检索与撤权，以及 V19 升级保留私有知识、身份和执行。`OrganizationHttpTest` 共 3 项，其中新增真实共享库认证 / CSRF、文档版本、按用户搜索、WS 关闭与历史访问拒绝。

全量检查首先发现旧 `RunStepsAuthorizationTest` 的手工容器未注册 ContextController 新增必需的租户治理组件，造成 6 个装配错误；已补真实治理组件及 Store 连接，不放宽生产校验。修正专项 H2 / MySQL 6 项通过后，再次执行上述完整 374 项回归并成功。失败构造遗留的三个独立空测试库已核对来源及空数据后清理。

前端类型检查 / 生产构建通过，完整 Chromium **101 / 101 通过**，耗时 4.3 分钟。新增共享策略 / 读者与 Agent 选择、文档增删、冲突草稿保留、显式重载和手机横向溢出验证；桌面 / 手机截图已目视检查，无页面脚本错误。第一次浏览器启动遗漏本机 Java 21 环境，真实服务尚未启动；已终止该次运行并明确设置 JAVA_HOME，重新执行完整 101 项并全部通过。

只读浏览器构建 SHA-256 为 `a952e7e4d01c4e8d90461355c20016c32ff3b1597d0e89449fb754cdd0731134`。268 个应用类 / 资源条目与最终 Maven 构建逐字节一致，12 个静态资源与协议源文件及当前前端产物一致。最终日志保存在本机工具链目录的 `shared-knowledge-verify-final.log` 和 `shared-knowledge-browser-final.log`。本轮临时 MySQL / Redis 已关闭，监听端口及 Agent 测试 JVM 均确认退出。没有发布或部署到生产环境。

共享库管理委派、目标规模的权限检查 / 检索容量、业务资源 ACL、企业身份生命周期、数据库 / 对象恢复与高可用压力仍待继续验证或实现，整体企业落地目标保持未完成。

## 2026-10-21 普通账号维护、已有密码重置委派及配置绑定修复（当前工作区）

在 V19 委派基础上增加独立的 `accounts` 和 `credentials` 能力，无新增数据库迁移，旧委派不自动获得新能力。范围内普通账号可创建、维护资料、停用及重新启用；已有密码重置须另行授权。管理员及其关联角色、超范围账号均受保护，不能为 SSO-only / 无密码账号新增密码，也不能改变企业 subject 绑定。创建和重置强制下次密码登录改密，客户端不能关闭要求。

全局及委派账号接口共用不可由 HTTP 构造的预处理凭据：先做身份 / 目标校验和共享额度申请，在租户事务锁外计算密码哈希，再进入新事务复核当前身份、能力、目标保护、角色范围和版本。哈希期间管理员撤权、目标晋升管理员或角色变为受保护对象，均不能提交。资料 / 密码 / 登录撤销 / 任务与工具 fencing / 审计保持事务一致；尝试额度独立提交，后续操作失败仍计入。

创建 / 重置共用数据库 60 秒窗口，默认每管理员 30、每租户 120，所有 Gateway 需配置一致。个人和租户额度同时申请，任一满额即回滚此次申请，避免个人已满额的请求继续消耗租户额度。记录使用摘要键，不保存原始凭据。全局后台和聊天页已接入两种新能力；浏览器发送前清空密码，409 保留资料草稿，重置不会悄悄提交未保存的资料。

全量回归的非默认值断言发现带无参构造的三个不可变配置类会忽略覆盖值：租户凭据限流、Runtime 维护及工具共享并发。已在规范构造上显式标注 `@ConstructorBinding`，`OperationalSettingsBindingTest` 覆盖默认值、10 个非默认字段及三类非法值启动失败；实际 HTTP 启动另断言凭据额度覆盖为 5 / 8。此前采用默认维护参数的容量报告不因此改写。

真实 MySQL 8.4.11、Redis 7.4.2 与 H2 联合 Maven 全量 `verify`：**355 项，0 失败、0 错误，4 项 Docker 环境专项跳过**。`DelegatedAccountsTest` 在 H2 / MySQL 共 18 项，覆盖能力独立、强制改密、账号停用 / 重置撤销旧登录与任务 / 工具、受保护 / 超范围 / 无密码 / 外租户目标拒绝、四种哈希期间授权变化、跨服务共享限流及审计失败回滚。双登录专项使用真实本机 RS256 / PKCE 身份源：重置撤销旧密码与 OIDC 会话、保持绑定，重新授权 SSO 可继续登录，而密码入口仍要求改密。HTTP 专项共 5 项，包含创建 / 改密 / 重置关闭真实 WS 与旧身份拒绝。

最终只读 JAR 的完整 Chromium **100 / 100 通过**，包括新增的全局新开关默认关闭、普通账号创建、首次改密、重置与资料草稿隔离、密码清空、版本冲突、仅密码重置能力、管理员 / 无密码账号拒绝和手机宽度用例。原有管理、双身份、账号隔离、音频、丢 ACK、刷新及强杀恢复保留。独立真实后端浏览器探针另核对桌面 / 手机截图、无横向溢出、无页面错误，以及在打开账号面板时退出会卸载内容。

被测 JAR SHA-256：`0cd486df0bf5bc8d3a570417d82d1e0727fe963f4ff2c0aa84e92f746699290a`。258 个应用类 / 资源条目与全量 Maven 构建逐字节一致，12 个静态资源与当前前端产物 / 协议源文件匹配。17 个部署 YAML 解析及两种新额度参数转发检查通过。临时原生 MySQL / Redis 及本轮浏览器服务验证后关闭；未部署目标容器或集群。

成员邀请、自助找回密码、生产 IdP / 生命周期同步、共享资源 ACL、生产容量与恢复演练仍未完成；本轮不作为完整企业身份平台或生产可用性的验收。配置与边界见[租户管理员委派](tenant-administration.md)。

## 2026-10-21 租户成员与角色管理委派（当前工作区）

V19 新增显式租户管理员委派，按精确租户 / 用户隔离并引用现有组织成员；迁移不授予任何管理员。全局后台配置独立的成员 / 角色 / 审计能力、业务权限上限和显式 Agent 集合。受委派成员使用当前密码、OIDC 或外部 JWT 身份进入聊天页的“租户管理”，不使用全局管理 Cookie 或聊天恢复凭据。

委派变更及受委派操作共用租户行锁，进入新事务后重新核对当前登录、成员、组织、阻断及委派，避免锁等待期间撤权后使用旧授权；不继承调用方已有的事务快照。角色原策略 / 新策略和成员原角色 / 新角色都必须符合委派边界。所有已记录管理员（包括撤销委派者）及关联角色受保护，阻止直接或通过共享角色修改管理员自身授权。业务变更、任务 / 连接 fencing 和审计在同一事务内提交。

真实 MySQL 8.4.11、Redis 7.4.2 与 H2 的 Maven 全量 `verify`：**330 项，0 失败、0 错误，4 项 Docker 环境专项跳过**。其中 `TenantAdministrationTest` 的 10 类场景在 H2 / MySQL 共 20 项通过，覆盖租户和大小写隔离、独立能力、旧 / 新授权边界、管理员保护、等待撤权、版本竞争、审计失败回滚成员 / 任务 / 工具状态，以及 V18 升级保留。`TenantAdministrationHttpTest` 的 3 项覆盖全局 CSRF / Cookie 与用户 Bearer 的证明域分离、密码退出撤销、恢复凭据拒绝和委派撤权关闭真实 WS / 取消任务。

完整 Chromium **97 / 97 通过**。新增 3 项验证全局委派表单、受限角色及普通成员维护、冲突草稿保留、撤权清空管理内容、普通用户拒绝及手机宽度；OIDC 专项另验证同一账号的 SSO 与密码入口均能使用委派。浏览器使用只读构建，SHA-256 为 `b88a445e0bc9a9a24fafe399fb9e2b4c393f5a3aaa6862aba3fb2d1e25d046f2`，253 个应用类 / 资源条目与全量 Maven 构建逐字节一致。

实际视觉检查发现手机关闭按钮被挤成竖排，已修正按钮收缩并将标题栏置顶。重新类型检查 / 构建后，密码 / OIDC 与委派 / 冲突 / 手机专项 **4 / 4 通过**；独立真实后端浏览器探针核对桌面及手机截图、无页面错误、无横向溢出，并确认在面板打开时退出账户会卸载管理内容。最终 JAR SHA-256 为 `7ba35c396a9c526f030dc169e5a464eebd15ba64684987aadcf43cfcbdfbf163`；241 个非静态应用条目与全量验收构建逐字节一致，变化仅为静态资源。12 个静态资源与当前前端产物 / 协议源文件匹配。

17 个 Compose / Kubernetes YAML 解析通过，Ingress 已包含委派 API。临时原生 MySQL / Redis 和本轮浏览器服务在验证后关闭；没有目标容器 / 集群部署。

账号凭据 / 生命周期委派、成员邀请、租户配额管理委派、共享资源 ACL 和目标规模下的委派验收仍未实现或完成；不能把当前受限组织委派称为完整租户控制台。配置、API、管理员保护和撤权边界见[租户管理员委派](tenant-administration.md)。

## 2026-10-21 跨 Worker 工具并发准入（当前工作区）

V18 添加共享容量锁及工具许可表。集群全部工具、单租户全部工具和单工具名跨租户分别限额，默认 32 / 4 / 8；所有 Worker 必须使用一致配置。每次实际尝试在外部 I/O 前完成短事务准入，再次检查执行 fence、权限与截止时间；调用返回后释放，退避不占许可。取消时不提前释放可能仍在执行的调用，崩溃许可按原工具预算截止加余量回收，旧 permit token 不能删除替代许可。

满额以 `tool_capacity_exceeded` 有界失败；只读调用使用原有重试预算，写调用不自动重试，未调用即拒绝不会标记不确定副作用。数据库准入失败直接拒绝工具执行。已有外层事务时禁止准入，避免在业务事务中等待外部工具。Prometheus 增加数据库未过期许可数及固定维度的准入结果计数。

真实 MySQL 8.4.11、Redis 7.4.2 与 H2 的全量 Maven `verify`：**307 项，0 失败、0 错误，4 项 Docker 环境专项跳过**。最后将台账 attempts 调整为仅统计获准调用、排除容量拒绝，并补充不确定写释放及外层事务拒绝断言后，相关 **55 项定向 `verify` 全部通过**，覆盖工具、MCP、HTTP 中断、权限、上下文 / Agent 配置、Worker 取消与持久观测。

`ToolConcurrencyTest` 在 H2 / MySQL 各验证 13 项：双节点共享总量、跨工具租户额度、跨租户工具额度及大小写隔离；24 个调用在两个节点上各轮转 3 次，实测释放 / 重新准入始终满足三种上限。其余覆盖过期与旧 token、取消保留、数据库锁等待计入预算、只读容量拒绝 / I/O 重试的释放与 attempts、不调用被拒绝的写、写结果 UNKNOWN 后释放、数据库故障拒绝、外层事务拒绝，以及 V17 升级后既有 Run / 工具台账保留。

真实 MySQL 竞争测试首次暴露准入扫描与直接删除许可的间隙锁死锁，已让准入和释放统一先取得容量锁后修复，未通过重试掩盖。`BoundedHttpCancellationTest` 验证线程中断会取消未完成交换并保留中断状态。

最终被测 JAR SHA-256 为 `40f246abc0ada6b62066960a252c4689061afb4dbb0afdfd00bdf064e6d5722b`。工具共享许可是应用侧有期限准入，不保证远端写在断连后停止；自定义 invoker 必须遵守期限，严格副作用控制仍需远端限流 / 幂等与核对。目标工具吞吐、动态额度管理及公平排队未验收，不使用先前 fake 模型万连接试验替代。

上述最终 JAR 的完整 Chromium 回归 **94 / 94 通过**，覆盖管理、账号 / OIDC / 外部 JWT、租户隔离、音频、丢 ACK、刷新和强杀恢复。浏览器服务均已退出，临时原生 MySQL / Redis 已关闭。17 个 Compose / Kubernetes YAML 解析通过，工具开关、预算、MCP 配置路径及共享并发等 15 项参数转发已核对；配置文件挂载及密钥仍需由部署方提供。JAR 中 12 个静态资源与协议源文件 / 前端产物逐字节匹配。未进行容器或目标集群部署。

## 2026-10-21 批量连接维护与万连接短时验证（当前工作区）

Runtime 改为有界批量检查及续租，完成批次后立即补充下一批；空闲连接复用高水位，纯心跳在有效检查范围内快速回复。续租与连接准入按相同顺序锁定租户及 Session，过期租约不能复活。实测还修复跨租户新增成员的 InnoDB 间隙锁死锁，以及批量循环中逐连接读取数据库时间的遗漏。

真实 MySQL 8.4.11、Redis 7.4.2 与 H2 的 Maven 全量 `verify`：**280 项，0 失败、0 错误，4 项 Docker 环境专项跳过**。最后每批一次数据库时钟的优化另经 26 项定向回归通过，包含 H2 / MySQL 撤权矩阵、租约并发、真实 Redis 命中 / 缺项 / 故障回源、调度补充及慢存储不发送过期检查结果。32 个租户并行创建成员与替换角色的回归也已通过。

完整 Chromium **94 / 94 通过**，使用只读 JAR 快照；测试全局初始化记录 SHA-256，避免测试过程中重新打包改写运行中的 Java 类资源。最后数据库时钟优化后的认证、OIDC、账号隔离、音频及恢复专项 **24 / 24 通过**，使用与最终万连接试验相同的构建（SHA-256 见容量结果）。

最终构建在本机单 all-role JVM、独立 MySQL / Redis、认证与受管组织、fake 模型环境中完成 **10,000 连接 / 200 租户 / 60 秒在线保持 / 64 个任务 / 100 次重连**，意外断连及协议错误均为 0。64 是任务总数，客户端并行度为 16。空闲阶段 SELECT 采样约 1,964/s，心跳 P95 19.11ms；复现参数、原始计数与试验边界见[连接容量验证](capacity.md)及[结果](load-results/capacity-results.json)。

以上是本机短时工程验证；生产多副本、TLS / Ingress、长时间稳定性、重连风暴、故障恢复、真实模型 / 语音吞吐和具体企业 IdP 仍需验收。

17 个 Compose / Kubernetes YAML 文件解析通过，维护参数转发已核对；最终 JAR 的 12 个静态资源与协议源文件及前端构建逐字节一致，无旧哈希资源残留。负载脚本的组织预置失败探针验证停止调度新工作、等待已发请求结束再退出，未继续创建连接。所有本轮测试服务退出，临时原生 MySQL / Redis 验证后关闭。

## 2026-10-21 企业 OIDC 与双身份登录（当前工作区）

V17 新增按租户 / 身份源 / 客户端隔离的 subject 绑定和一次性授权流程，既有密码登录会话保留。OIDC 使用授权码、S256 PKCE、浏览器 Cookie 绑定的 state、nonce、可信端点及 RS256 签名验证；完成后使用既有应用登录会话与短期凭据。配置、客户端认证方式及生命周期边界见[企业 OIDC](oidc-login.md)。

真实 MySQL 8.4.11、Redis 7.4.2 与 H2 的 Maven 全量 `verify` 成功：**258 项，0 失败、0 错误，4 项 Docker 沙箱测试按环境跳过**。补充双 Gateway 并发消费、审计回滚和 V16 密码会话迁移保留后，OIDC / 密码服务与实际 HTTP 登录 28 项定向复验通过。随后补充公共客户端、伪造签名、未签名令牌和身份源关闭边界，H2 / MySQL OIDC 专项 13 项全部通过。

`OidcLoginTest` 覆盖跨节点状态消费及 PKCE、错误浏览器证明 / 过期 / 重放、错误 issuer / audience / azp / nonce / exp / iat / at_hash / c_hash、未签名与伪造签名拒绝、可信 JWKS kid 轮换、响应大小与重定向拒绝、同邮箱不自动关联、未知租户及账号停用、显式绑定版本冲突、解绑后旧凭据不复活、审计失败回滚、公共客户端仍需 PKCE，以及 V16 登录 / Cookie / Token 升级保留。

独立 HTTP 身份源 fixture 提供真实 RS256 ID Token 和 PKCE 验证，浏览器通过实际 Java 后端完成管理绑定、企业跳转、回调及聊天。专项验证密码 / SSO 共用历史、未绑定 subject 与拒绝授权安全失败、解绑撤销、无浏览器证明的回调不兑换，以及恢复 Alice 时不能通过 Bob 的企业身份静默换号。绑定保存不会丢弃未提交的账号名称草稿。

最终 JAR 的完整 Chromium 回归 **94 / 94 通过**，包括新增 4 项 OIDC 用例与原有内置登录、外部 JWT、账号隔离、音频、丢 ACK、刷新 / 强杀恢复及管理页面。测试服务均正常退出，临时原生 MySQL / Redis 已关闭。

Compose、Kubernetes 配置及三角色 Secret 注入经过 YAML 解析和转发核对；客户端密钥不写入 ConfigMap。JAR 中全部 12 个静态资源与当前前端产物 / 协议源文件逐字节匹配，无旧哈希资源残留。没有容器或目标集群部署，也未接入具体企业 IdP。身份源 MFA、SCIM / 停用事件同步、全局 SSO 退出、租户管理员委派、共享资源 ACL 和万连接容量仍分别验收，不以 fixture 替代。

## 2026-10-21 内置账号与可撤销登录（当前工作区）

V16 新增账号、登录会话、访问凭据和共享限流表，聊天 Session 保存登录来源。内置登录与外部 JWT 共用组织授权和用户上限；仅内置登录时无需配置外部签名密钥。账号管理、首次改密、Cookie 恢复、同账号续期及退出重试已接入页面，部署配置见[用户登录](user-login.md)。

真实 MySQL 8.4.11、Redis 7.4.2 与 H2 联合 Maven 全量 `verify` 成功：247 项，0 失败、0 错误、4 项 Docker 沙箱专项按环境跳过。随后增加刷新凭据限流、过期清理索引后，H2 / MySQL 的账号服务、HTTP/WS 登录与 V14 升级兼容共 17 项定向复验通过。前端类型检查、Vite 构建和 JAR 打包通过。

新增验证范围：

- `UserLoginsTest`：跨节点共享登录与限流、凭据摘要、角色交集、内置用户来源防冒用、强制改密、重置 / 停用撤销、审计失败回滚、清理过期登录但保留聊天，以及刷新限流不影响另一登录会话。
- `UserLoginHttpTest`：无外部 JWT 配置的实际启动、Origin / CSRF、首次改密前不签发业务凭据、旧密码 / Cookie 失效、刷新、管理版本冲突，以及退出关闭真实 WS 并取消任务；A 账号退出不清除 B 账号 Cookie。
- Chromium 登录专项 4 项通过：首次改密、Cookie 刷新恢复、凭据不落浏览器存储、退出断网重试、多账号 Cookie 切换防串号、30 秒短期凭据自动续期后继续聊天。管理账号专项覆盖密码清空、冲突草稿、停用和重置；新增导航的手机横向溢出已修复并复验。

完整 Chromium 回归 **90 / 90 通过**，保留聊天、控制器、音频、账号隔离、刷新 / 强杀恢复与管理页面用例。续期专项同时验证服务端聊天身份刷新请求，避免仅更新页面凭据而让任务仍依赖旧到期时间。

最后复核补齐 Run 的提交登录来源，防止同一用户用另一次登录刷新 Session 后，退出原登录漏取消在途任务。H2 / MySQL 的 Store、租户资源、旧版本迁移、身份及登录 HTTP 共 47 项复验通过；新用例验证刷新身份仍保留任务原来源。

随后将退出查询限定到目标租户 / 用户，并增加另一登录的任务与连接继续存活的断言，最终 H2 / MySQL 登录服务及 HTTP 17 项通过。最终 JAR 的浏览器认证、账号隔离与内置登录 17 项再次全部通过。打包前移除生成目录的旧哈希资源，JAR 中全部 12 个静态文件与当前源文件 / 前端产物逐字节一致，无旧页面资源残留。临时原生 MySQL / Redis 均已关闭，测试浏览器服务正常退出。

Compose / Kubernetes YAML 解析及登录参数转发检查通过，Ingress 补齐身份、登录及 React 静态资源路径。未部署容器或目标集群。尚未实现完整企业 OIDC 浏览器登录、自助找回密码、MFA、租户管理员委派、共享资源 ACL 或万连接容量验收；本轮不代表双身份体系全部完成。

## 2026-10-21 组织成员与角色（当前工作区）

V15 新增按租户隔离的组织、角色、成员与分配关系。组织可先暂存后启用成员校验；可配置 `AGENT_ORGANIZATION_REQUIRE_MANAGED=true` 拒绝未知或未受管租户。权限始终与已验证 JWT、逐用户上限、原 Run 提交者快照取交集，不根据 JWT 角色名称自动授予权限。管理页面提供组织、角色、成员、版本冲突与重加载，普通用户 JWT 不能替代管理 Cookie。

真实 MySQL 8.4.11、Redis 7.4.2 与 H2 联合 Maven `verify` 成功：234 项，0 失败、0 错误、4 项 Docker 沙箱专项按环境跳过。前端类型检查与 Vite 构建通过。最终补充同角色成员不能读取他人会话的 HTTP 断言、UI 保存状态与切换保护后，组织 HTTP / WS 的 2 项回归及重新打包通过。

新增验证范围：

- `OrganizationAccessTest`：H2 / MySQL 的迁移兼容模式、角色并集与权限交集、Agent 范围、大小写与跨租户隔离、成员停用、组织停用、跨实例撤权、旧输出 fencing、工具 UNKNOWN、完成步骤审计保留、并发版本冲突及审计失败回滚；另验证匿名部署不能通过服务层修改组织。
- `OrganizationHttpTest`：真实管理 Cookie / Origin / CSRF、版本冲突、外租户角色分配拒绝、强制组织模式、真实 WS 任务取消、旧宽权限 JWT 重连仍受角色限制、同角色成员不能读取他人 Session。
- `OrganizationMigrationTest`：H2 / MySQL 从 V14 升级至 V15 后保留既有身份、恢复凭据、配额、连接租约和活动任务；迁移不自动创建成员或授予角色。
- Chromium 管理专项 13 项通过，包括组织分步配置、成员预置、角色与 Agent 授权保存、冲突草稿、未保存编辑不误报成功、匿名禁止修改和安全文本渲染。

最新 JAR 的完整 Chromium 回归 85 项全部通过，覆盖聊天、Agent 切换、账号隔离、JWT 过期、刷新 / 强杀恢复、音频补发和管理页面。Compose 与 Kubernetes 的新组织模式参数通过 YAML 解析与转发检查；未进行容器或目标集群部署。临时原生 MySQL / Redis 在验证后关闭。

该轮尚无真实 IdP 浏览器登录、内置账号密码、租户管理员委派或万连接容量验收。测试中的管理员与 JWT 身份均为 fixture，不能作为这些能力完成的证据。内置登录的后续结果见本页最新记录。

## 2026-10-21 租户资源隔离与公平领取（当前工作区）

新增 V14 共享连接租约、独立执行并发上限、按租户轮转的任务候选及管理后台资源表单。连接准入、续租、领取和配置变更由租户行锁协调；正常关闭异步释放租约，崩溃依靠过期回收，旧 epoch 不能释放新连接。

本机启动隔离的 MySQL 8.4.11 与 Redis 7.4.2 后，`MYSQL_TEST_URL` / `REDIS_TEST_PORT` 开启的 Maven 全量 `verify` 成功：213 项，0 失败、0 错误、4 项 Docker 沙箱测试按环境跳过。包含 H2 与真实 MySQL 的 Store、身份大小写、用户策略、并发配额和多 JVM 恢复验证；MySQL 使用原生进程，不是容器。前端已运行 `npm ci`、类型检查与 Vite 构建，JAR 包含构建后的 UI。

最终补充的资源回滚与调低限额行为，连同真实 WS 续租 / 重连接管和管理 Cookie / Origin / CSRF，共 14 项针对性回归通过。另有 `TenantResourceMigrationTest` 在 H2 与 MySQL 上从 V13 的已有会话、排队任务和 token 策略升级至 V14，2 项通过，验证数据和恢复凭据保留、既有租户默认限额与零连接租约初始化。上述新增断言在全量回归后单独验证，不将它们重复累加为新的全量次数。

`TenantResourcesTest` 使用两个独立 Store / Governance 实例竞争同一数据库，验证连接与执行名额不超卖、过期租约不得复活、旧连接释放不影响接管者、满额租户在候选分页前被过滤、派发后其他租户前移、审计失败回滚及调低上限不取消已有占用。`TenantResourceHttpTest` 使用真实 WS/gRPC，覆盖空闲续租、配额拒绝、同 Session 重连、旧连接退出及名额释放，并验证部署配置确实绑定到治理服务。

管理 UI 的 Chromium 专项 10 项通过，含新增资源输入校验、保存和匿名部署禁止修改。随后使用最新 JAR 执行完整 Chromium 回归，82 项全部通过，包含刷新、丢 ACK、服务强杀、账号隔离、JWT 过期、音频恢复及管理配置。Compose 与 Kubernetes 仅完成 YAML 及参数转发静态检查；没有执行容器或目标集群部署。这些验证不证明万连接容量、租户延迟公平性、生产数据库恢复或完整双身份体系已完成。

## 2026-10-21 企业容量基础改造（当前工作区）

目标为单区域万级在线连接，以及企业 SSO 与内置账号密码双身份体系。本轮完成数据库连接池参数、输出后台分页、缓存完整批次读取优化、虚拟线程连接执行器、共享定时器、空闲输出轮询退避和 V13 活动任务索引；双身份体系与万连接容量尚未验收。

本机 Java 21 / Maven 3.9.9 全量 `verify` 成功：143 项，0 失败、0 错误、4 项 Docker 沙箱专项按环境跳过。使用 H2、真实 Redis 7.4.2、嵌入式 Kafka、真实 WebSocket/gRPC 与独立 JVM 恢复用例；未配置 `MYSQL_TEST_URL`，因此不能作为真实 MySQL 验证结果。跳过前端构建，本轮没有运行 Chromium 或容器部署。

最终共享线程命名及代码生成器参数改动后，连接治理、Runtime 调度、输出维护和 Redis 的 15 项针对性回归全部通过，命令为 `mvn -Dfrontend.skip=true -Dgrpc.codegen.version=1.78.0 -Dtest=RuntimeSchedulingTest,ConnectionGovernanceTest,OutputMaintenanceTest,RedisReplayTest test`。

新增 `OutputMaintenanceTest` 验证后台工作量边界、跨轮补齐、故障会话让行、独立清理进度、角色与保留期开关，以及完整缓存批次不查询数据库；`RedisReplayTest` 补充完整批次与批内缺口的真实 Redis 回源验证。`RuntimeSchedulingTest` 使用 300 个模拟 RPC 连接验证消息在虚拟线程处理、共享平台定时线程不超过两个、停机拒绝新连接，并验证活动任务查询随持久状态变化。此测试不产生 300 条真实网络连接，也不证明万连接容量。

macOS ARM64 无 Rosetta，本机以 1.78.0 原生 gRPC 生成器替代 1.71.0 的 x86_64 文件，运行时依赖保持 1.71.0；覆盖方式见 [本机构建说明](development.md#apple-silicon-本机构建)。两套 Compose 仅通过 YAML 解析及新增参数转发检查；没有容器运行时，未执行 `docker compose config` 或部署。

剩余企业落地项与范围见 [实施计划](enterprise-roadmap.md)。以下保留先前版本记录，不能将它们当作当前工作区已重新运行的 CI 结果。

最新账号隔离见 [多用户会话与浏览器账号隔离验收](#多用户会话与浏览器账号隔离验收)，后台功能见 [多 Agent 管理后台验收](#多-agent-管理后台验收)。审阅修复结果见 [完整审阅逐项修复验收](#完整审阅逐项修复验收)；容器启动与中间件结果见 [Docker 单机快速启动验证](#docker-单机快速启动验证)。下文保留各阶段的验收记录。

验证日期：2026-10-20。代码版本：`c89861b10ad3aa48e7fde4449d600b43eff7baaa`。

[GitHub Actions 完整记录](https://github.com/Aias00/stream-agent/actions/runs/39493199154) 结果为 success。

| 项目 | 实际结果 |
|---|---|
| 后端 Maven verify | 66 项执行，0 失败，0 错误，0 跳过 |
| Chromium | 3 项通过：刷新 / 丢 ACK / 强杀 / 离线发件箱、文字与音频恢复、半开连接检测 |
| 数据库契约 | H2 与真实 MySQL 8.4 的事务、去重、fencing、指标、RAG / Memory、工具台账 |
| 输出与消息 | Redis 缺口 / 过期 / 故障回源，硬重启、已完成任务逐片恢复、ACK 窗口 |
| 分布式进程 | 五个独立 JVM、真实 gRPC mTLS / 内部鉴权、双 Gateway / 双 Worker、强杀恢复 |
| 优雅停机 | 正常终止 Worker 后，正在执行的真实 HTTP SSE 模型流完成再释放网络资源 |
| 工具与 MCP | HTTP 兼容规划、参数 / 预算 / 不确定副作用处理、MCP 握手 / JSON / SSE / 元数据及故障场景 |
| 真实 Sandbox | 非 root、只读根、无宿主挂载 / 网络 / 凭证、时间 / 输出预算、模型执行及 Worker SIGKILL 后独立监督 |
| 容器部署 | 构建实际镜像，启动 Gateway / Runtime / Worker 各 2 个副本、共享 MySQL / Redis，通过 Nginx 完成纯文字任务 |
| 实际观测数据 | Collector → Tempo 含同一任务的 Gateway / Runtime / Worker spans；Prometheus 逐实例采集 6 个副本并查询持久任务指标；Grafana 仪表盘成功加载 |
| 配置检查 | Prometheus 配置及告警规则、Compose 配置、Kubernetes kustomize 构建、前端 / 冒烟脚本语法 |

CI 的 Docker / 观测栈均为临时测试资源，验证后清理，不是部署到用户生产基础设施。Kubernetes 只做清单构建，未实际应用到目标集群。

本机无 Docker / Podman，容器隔离与观测栈运行证据来自 CI；本地 Maven 会按环境跳过 Docker 专项，不能用本地跳过结果冒充隔离验证。

## 当前交付边界

- 每个 Run 由一个 Agent 执行；多个 Agent 可分别配置并在新会话中选择，工具规划循环有界，未实现自动多 Agent 编排。
- RAG 当前为中英文 BM25 词法召回；未接入 embedding / 向量服务，不宣称语义召回质量。
- Memory 是 Session 隔离的显式长期事实与有界对话历史；未实现平台账号 / 用户 OAuth / 自动 LLM 记忆提取。
- 工具、写工具、MCP、Sandbox 默认不获得执行权限；按运维允许列表、凭证与预算开启。Sandbox 是容器隔离，不是虚拟机或托管执行平台。
- 已提交输出可恢复；崩溃前未提交的供应商 token、外部副作用和跨 Run exactly-once 不在保证范围。工具 UNKNOWN 必须核对，不能自动重复写。
- 真实供应商凭据未配置，接口与载荷使用真实 HTTP fixture 验证；没有验证供应商质量、费用或特定新模型的可用性。
- 尚未接入 S3 / Blob GC、目标生产 IdP、目标云数据库备份 / 灾备、真实 K8s 集群或容量压测。对应接口和模板不能当作已经完成生产部署。

使用入口见 [README](../README.md)，实施内容见 [实施计划](enterprise-roadmap.md)。

## 执行细节控制补充验证

2026-10-20 新增 [执行控制说明](execution-controls.md)：召回筛选 / 文档级 Precision@K、Recall@K、MRR，只读瞬态工具重试及 attempts，compatible 模型请求输出上限、持久预留与实际 usage 分离。V6 是追加迁移，未改动已发布的 V1–V5。

本地完整 Maven verify 为 57 项、0 失败、0 错误、4 项 Docker 专项按环境跳过；浏览器 3 项通过。最终补充的输入拒绝、相对分数 / 文档去重及协议错误不重试检查后，执行控制、工具规划 / 重试、MCP、台账的 14 项针对性回归全部通过。Python 评测脚本的参数解析、去重 / 空结果指标也已检查。该版本 `8ffcfb6` 的 [GitHub Actions](https://github.com/Aias00/stream-agent/actions/runs/39501988774) 已成功：73 项后端执行、0 失败、0 跳过，3 项浏览器通过，包含真实 MySQL、Docker 沙箱、多实例容器与观测冒烟。

## 身份与租户控制补充验证

新增 [身份与租户隔离](security-tenancy.md)：HS256 JWT 入口、持久租户 / 用户身份与过期时间、资源权限、模型工具目录裁剪、执行前二次授权、输出 schema 校验、用户 profile 白名单、会话撤销与浏览器凭据入口。追加 V7 迁移，已有迁移保持不变。

本地完整 Maven verify：62 项、0 失败、0 错误、4 项 Docker 专项按环境跳过；Chromium 4 项全部通过，新增认证登录 / 刷新恢复 / JWT 不持久化测试。跨租户 HTTP / WebSocket、非法输出和绕过目录的直接执行拒绝均有集成测试。Compose / Kubernetes 更新认证和执行控制变量的传递；代码版本 `0d3982db679d4a1b16560ad75ab287746dca5248` 的 [GitHub Actions](https://github.com/Aias00/stream-agent/actions/runs/39511039733) 已全部成功：77 项后端执行、0 失败、0 错误、0 跳过，4 项 Chromium 通过，真实 MySQL / Docker 沙箱、多进程 mTLS、六副本 Compose 与 Prometheus / Tempo / Grafana 冒烟均通过。多租户授权测试使用单进程真实 HTTP / WebSocket；多实例部署冒烟保持匿名演示配置，不能据此宣称已验收生产 IdP 或外部 MCP 的租户授权。

## 第二阶段优先级补充

新增 V8 租户治理：生产身份可使用 HTTPS JWKS / RS256（仍兼容本地 HS256），可配置 tenant / scope claim；Session 支持同一用户刷新身份。租户级活动任务上限、UTC 日 / 月 token 预留、管理员配额更新、用户 / 租户撤权和审计已落地。撤权会 fencing 连接、取消活动任务并将未知工具副作用保留为 UNKNOWN。

`JwksIdentityTest`、`TenantGovernanceTest`、`TenantAuthorizationIntegrationTest` 及原有控制测试通过；新增测试覆盖 key rotation、issuer / audience / algorithm、跨 Session 并发预留、任务 admission、重复命令、身份刷新和撤权。真实多副本认证部署仍需使用目标 IdP 的 JWKS 和租户 claim 做一次环境验收，CI 使用本地签名 fixture 验证协议和隔离逻辑。


## 认证多实例与治理边界回归

新增 `AuthenticatedDeploymentTest`，在五个独立 JVM 中显式启用认证，覆盖跨 Gateway 刷新 / 恢复、租户并发 admission、JWT / 资源权限拒绝和管理阻断后的 Worker fencing。原有分布式恢复测试显式选择认证配置；`WorkerDrainTest` 保留匿名 Fixture 配置，避免共享测试启动器强制认证使匿名任务未执行。

追加 V9 Java 迁移，将 MySQL 租户及用户标识列改为区分大小写的排序规则；H2 保持原行为。`IdentityCollationTest` 检查大小写不同的租户和用户在配额 / 阻断上各自隔离。另补权限缩减时取消活动任务、模型请求与租户预留同事务、匿名模式隐藏治理接口以及浏览器身份检查重试和待发消息保留的测试。

CI 六副本 Compose / 观测冒烟改为开启认证，模型仍为 fake；生产 IdP、真实供应商账单和外部 MCP 资源授权仍需目标环境验收。

本轮本地完整验证：Maven verify 71 项、0 失败、0 错误、4 项 Docker 专项按环境跳过；Chromium 6 项全部通过。真实 MySQL、Docker 和认证六副本验证以本轮提交对应的 GitHub Actions 为准。

## 步骤并发与失败诊断回归

`DurableStore.step` 改为同一 fencing 事务内的原子 upsert，避免 MySQL 缺失主键 UPDATE 后 INSERT 的间隙锁竞争。新增 `DurableStepStoreTest`：12 个独立 Session / Run 同步首次写入四类步骤，检查时间字段、重复更新、旧 epoch 与过期 lease 拦截。`FailureDiagnosticsTest` 验证数据库异常链、循环 / 超长链和日志 / span 脱敏；不读取异常 message，不记录完整堆栈或 SQL 参数。

本地完整 Maven verify：77 项、0 失败、0 错误、4 项 Docker 专项按环境跳过；针对性步骤 / 存储 / 诊断测试 11 项通过。新的不可变 jar 已在本机保留原有数据启动，纯文字 WebSocket → gRPC → Worker → 持久输出冒烟通过。

代码版本 `94bf5d81aa3124d21e98e93ddeb8b45c76b06ad0` 的 [GitHub Actions](https://github.com/Aias00/stream-agent/actions/runs/39525769529) 已成功：

| 项目 | 实际结果 |
|---|---|
| 完整后端 Maven verify | 101 项、0 失败、0 错误、0 跳过，包含真实 MySQL 8.4 / Docker Sandbox |
| 认证五 JVM | H2 / MySQL 两个用例全部通过，覆盖双 Gateway、Runtime、双 Worker 的配额 / 身份刷新 / 撤权 |
| 步骤状态回归 | H2 / MySQL 共 6 项通过，包含独立 Session 并发首写、时间语义及 fencing |
| Chromium | 6 项通过，包含重连、刷新恢复、身份重新认证与离线发件箱 |
| 认证六副本 Compose | 实际镜像、共享 MySQL / Redis，经入口完成纯文字任务并查询租户用量 |
| 观测数据 | 应用启动前 Collector / Tempo 就绪；同任务三层 spans、Prometheus 六实例和持久任务指标、Grafana 仪表盘均通过 |

CI 使用本地签名与 JWKS fixture、fake 模型或真实 HTTP fixture；目标生产 IdP、真实供应商、生产容量及灾备尚需环境验收。这次成功不扩大原有恢复和外部副作用保证范围。

## 完整审阅逐项修复验收

针对 `952e600` 审阅确认的 7 项 P2 已逐项修复，行为、边界与测试映射见 [审阅修复记录](review-fixes.md)。本轮不修改已发布迁移；拒绝命令证明使用现有 command_id、connection_epoch、expected_client_seq 和 state 字段。

本地完整 Maven verify：96 项、0 失败、0 错误、4 项 Docker 专项按环境跳过；授权交错 / NACK / 取消 / 预算的 33 项针对性回归通过。浏览器按范围验证：认证恢复 8 项通过，HTTP 生命周期 5 项及原有音频 / 强杀 / 重连 3 项通过。新增拒绝命令用例修正为等待实际 NACK 及持久拒绝记录后再断言，避免隐藏按钮初始可用状态导致测试提前读取数据。

代码版本 `e0e94442a7e1bb95848a20276411e52eb3e57689` 的 [GitHub Actions](https://github.com/Aias00/stream-agent/actions/runs/39530385796) 已成功：

| 项目 | 实际结果 |
|---|---|
| 完整后端 Maven verify | 131 项、0 失败、0 错误、0 跳过，含真实 MySQL / Docker |
| 授权事务回归 | H2 / MySQL 共 18 项通过，含撤权前后交错与只读所有者撤销契约 |
| 早期模型取消 | 真实 HTTP 规划 / ASR 两项通过：取消上游、释放唯一 Worker 槽、后继任务完成、无旧任务迟到输出 |
| 字符预算 | 实际模型载荷的身份 / 问题及规划 / 最终提示检查通过，4000 / 4001 边界有效 |
| Chromium | 完整 16 项通过，覆盖 HTTP 悬挂、拒绝命令修正 / 丢弃、权限刷新、旧 epoch 消息隔离及既有恢复流程 |
| 真实 Nginx | 最大中文文档和 JSON 转义正文上传通过；应用字符超限及 HTTP 请求体超限分别拒绝 |
| 认证六副本 / 观测 | 文字任务、租户用量、三层 Tempo spans、Prometheus 六实例和 Grafana 均通过 |

本地演示使用新不可变 jar 保留原有数据库启动，健康为 UP，大文档 / 超限与纯文字冒烟通过；本地直连应用不作为 Nginx 运行证据。实际 Nginx 证据来自上述 CI。目标生产身份源、供应商及容量 / 灾备的环境边界保持不变。

## Tailscale IP HTTP 入口兼容验证

本轮本地 `npm run test:browser`：21 项全部通过。原有 16 项认证、HTTP 生命周期、音频、丢 ACK、强杀重启与心跳恢复回归继续通过；新增 4 项真实非安全 HTTP 页面回归和 1 项迟到登录回归。

HTTP 用例使用非 localhost 的测试域名映射到 loopback，明确验证 `isSecureContext=false`、Web Locks / `crypto.randomUUID()` 不可用，覆盖文字任务、刷新恢复、断线补发、双标签页互斥与正常关闭接管。冻结旧页面并模拟租约到期后，新页面成功接管，恢复的旧页面无法增加任务或修改发件箱序号。登录回归先复现旧页面迟到创建 Session，再验证写入权失效后不发送该 HTTP 请求。

正常刷新通过同步的 owner / epoch 停止证明辅助租约交接，IndexedDB 事务继续决定写入权。文字 HTTP 入口禁用录音，原有 HTTPS 入口保留。IP 入口、Origin 隔离及配置见 [连接治理](connection-governance.md#ip-入口与浏览器兼容)。此处记录本地浏览器结果，不替代后续 CI 或用户 MacBook 的网络验收。

新 jar 已保留原数据库部署到 Mac mini，readiness 为 UP。通过 Tailscale TCP 80 转发直接访问 `http://100.81.82.84/`，实际 Chromium 在非安全上下文中返回 200、建立 WebSocket、完成文字任务并确认发件箱清空，刷新恢复同一条任务；第二标签页写入被拒绝。此冒烟使用正常 IP URL，无域名解析映射或浏览器安全上下文豁免，当前模型仍为 fake。

## Docker 单机快速启动验证

首版根目录 `compose.yml` 使用一个 `all` 角色容器、模拟模型和命名卷 H2，当时无需 Redis、MySQL 或 Kafka；后续默认中间件栈见下节。Dockerfile 补齐容器 HTTP 监听与管理健康端口，保留已有 `runtime`、`packaged` 和 `sandbox-worker` 构建目标；Maven 依赖使用 BuildKit 缓存。

代码 `929da7167dc6f4d20443e37fb3e50b883046dce2` 的 [Docker 单机 CI](https://github.com/Aias00/stream-agent/actions/runs/39548829282/job/119053096093) 在 Linux amd64 Runner 通过：从源码构建镜像；应用非 root、健康、命名卷可写；真实 WebSocket / gRPC 文字任务完成；原容器重启后同 Session 的快照与完整事件重放一致；普通 `down` 后重建为新容器，仍复用原卷并恢复快照、完整重放及下一条 client_seq 任务。

首轮容器重启测试暴露验收脚本复用失效 HTTP 连接的问题，修复测试客户端的连接生命周期后，上述断言保持原样全部通过。当前本机没有 Docker 引擎，真实容器结果来自 CI；本地完成 YAML 解析、脚本语法与差异检查。ARM64 构建使用对应架构的基础镜像和 protobuf / gRPC 编译器，尚未在本轮 CI 执行 ARM64 容器验收。

### 默认 MySQL / Redis / Kafka 容器栈

代码 `d9b5e930165d81bf8b13a1e7bd7832958a808f90` 的 [完整 CI](https://github.com/Aias00/stream-agent/actions/runs/39551344613) 已成功；[Docker 中间件验收](https://github.com/Aias00/stream-agent/actions/runs/39551344613/job/119065563199) 在 Linux amd64 Runner 实际通过：

| 项目 | 实际结果 |
|---|---|
| 启动 | 从源码构建应用，MySQL 8.4、Redis 7.4、Kafka 3.9.1 与应用均健康；topic 初始化成功；应用非 root、音频卷可写 |
| 文字链路 | 真实 WebSocket → gRPC → Worker 完成任务，模型为 fake |
| MySQL | SQL 查询确认 Session、已完成 Run、完整可靠输出及已投递 Outbox 实际存在 |
| Redis | Stream 包含完整输出序列，AOF 启用；清缓存后停机，客户端从 MySQL 完整回放，Redis 恢复后重建缓存 |
| Kafka | Broker ACK 后 Outbox 标记完成；实际 consumer 读取并逐条核对业务事件 |
| 应用重启 | 同一 Session 快照、完整事件顺序与期望 client_seq 保持一致 |
| 全栈重建 | 普通 down/up 后四个服务均为新容器并复用各自数据命名卷；MySQL 快照、Redis AOF 标记、Kafka 已投递消息保留；同会话接受下一条 client_seq 并完成任务 |
| 既有回归 | 131 项后端，0 失败 / 错误 / 跳过；21 项浏览器；认证分布式文字、Tempo、Prometheus、Grafana 冒烟全部通过 |

首次 Docker 构建遇到 Maven Central 依赖下载失败；仅重跑该任务后源码构建和上述完整验收成功，未跳过断言。本地仍未安装 Docker 引擎；本地验证了原生 Compose 解析、默认 / `.env.example` / 自定义 topic / 旧 H2 回退四组配置及脚本语法。官方镜像提供 amd64 / arm64，当前运行证据仍来自 amd64 CI。

旧 H2 卷保留，切换 MySQL 不自动搬迁历史；回退配置和备份说明见 [Docker 本地部署](docker-local.md)。

## assistant-ui 页面接入验证

前端改为 React / TypeScript / Vite 与真实 assistant-ui External Store Runtime，任务与消息仍由原 DurableClient 管理。新增浏览器控制器，抽出认证、音频及任务操作；新增会话隔离的步骤只读 API 和真实任务详情面板。Maven 默认自动安装隔离的 Node / npm 并构建静态页面，Docker 在 Node 构建阶段生成页面，最终仍只运行 Java。

本轮本地验证：默认 `mvn clean package -DskipTests` 完成前端与 Java 的干净构建；新步骤接口 3 项 H2 / 真实 WebTestClient 测试通过，覆盖持久步骤和时间、跨会话隔离、凭据及权限。最终 Chromium / 控制器验收 `npm run test:browser` 为 36 项全部通过，新增覆盖 Markdown / XSS、小屏长代码、失败后显式新任务、真实供应商 usage fixture、未上报用量及详情 403 局部降级；原认证、HTTP IP、音频、ACK 丢失、强杀重启和心跳恢复继续通过。

控制器测试另覆盖 StrictMode、音频授权失败后继续文字、入队失败后仍可停止原任务、停止与异步录音资源清理、详情取消及凭据隔离。JAR 已核对包含新版 index / JS / CSS、原协议与音频模块、完整第三方许可；桌面与 390px 页面经实际 Chromium 截图检查。此处记录本地结果，实际容器与 MySQL 结果以本轮 CI 为准。

新不可变 JAR 已保留原 H2 数据和 Redis 配置更新到现有 Mac mini 入口。更新前没有活动任务，优雅停机后备份数据库；新服务 readiness 为 UP，原有 7 条已完成任务仍在。实际 Chromium 通过 `http://100.81.82.84/` 完成文字任务、读取真实执行步骤与模拟模式用量说明，刷新后同一个 Run 保持唯一；390px 页面无横向溢出。该实测使用真实 IP HTTP 非安全上下文，未更换 Origin 或清空浏览器历史，模型仍为 fake。

代码 `65b4779b19aa3bb64511c938771b355f9853ca5c` 的 [完整 CI](https://github.com/Aias00/stream-agent/actions/runs/39563154442) 已成功：137 项后端测试，0 失败 / 错误 / 跳过；36 项浏览器验收；步骤接口 H2 / MySQL 共 6 项验证；认证分布式文字与观测冒烟均通过。[Docker 前端与中间件验收](https://github.com/Aias00/stream-agent/actions/runs/39563154442/job/119098948117) 从源码实际完成 Node 前端构建、Java 打包、页面 / JS / CSS / 外部控制器 / 第三方许可访问，再验证 MySQL、Redis、Kafka、应用重启和全栈重建后同会话继续执行。

最后补齐了 Vite 开发模式的控制器源码别名，并在实际 Chromium 中验证热更新入口的 API / WebSocket 代理、文字完成和刷新恢复。该修正仅用于 `serve`，修正前后生产 HTML / JS / CSS / 许可文件逐一校验 SHA-256 完全相同，已部署和 CI 验证的正式页面产物保持一致。页面截图见 [README](../README.md)。

## 前端多会话管理验收

新增新建对话、历史列表、切换及本地重命名入口；刷新恢复最后选中的会话。各会话独立保存恢复凭据、序号、游标、发件箱与音频缓存。沿用 IndexedDB v2，在持有写入权的事务中迁移旧单会话和数字音频键；不清理原历史。assistant-ui Runtime 按会话重新挂载，详情请求与音频回调有会话隔离保护。会话目录仅保存在当前浏览器同一 Origin，跨设备同步及删除管理未实现。

本地前端类型检查、生产构建与 Java 打包通过，逐项核对 JAR 中页面产物及协议模块与最终源文件一致。完整 Chromium / Controller 回归 55 项通过；最终补齐旧会话认证取消入口后，对认证、控制器、多会话和页面的 45 项受影响用例再次通过。新多会话验收 12 项覆盖旧数据及 PCM 字节迁移、独立序号、草稿隔离、刷新恢复、后台任务完成回放、丢失 ACK 去重、真正离线发件箱、新建失败、认证取消及跨用户保护、标题安全、小屏登录可操作性、IP HTTP 双标签页互斥；新控制器验收另覆盖迟到音频回调的序号碰撞、录音权限及会话切换后的详情取消。实际容器与后端结果以下续 CI 为准。

同一不可变 JAR 已保留原 H2 数据和 Redis 配置更新到 Mac mini。更新前无活动任务，优雅停机并备份数据库后启动，readiness 为 UP，原有 15 条已完成任务全部保留。实际 Chromium 通过 `http://100.81.82.84/` 在非安全 HTTP 上下文中新建两组会话，验证原会话生成中切走后继续完成、切回补齐输出、两组历史隔离、本地重命名、刷新恢复选中会话及唯一 Run；页面无 JavaScript 异常。桌面与 390px 导航经截图检查，无横向溢出；模型仍为 fake。

首轮 CI 的后端 137 项全部通过，0 失败 / 错误 / 跳过；[Docker 验收](https://github.com/Aias00/stream-agent/actions/runs/39574485317/job/119136485440) 实际完成源码前端构建、页面与许可访问、MySQL / Redis / Kafka 写入、缓存故障回源、应用重启和全栈重建。浏览器 57 / 58 项通过；冻结旧页面用例仍尝试填写已经禁用的输入框，导致时序相关超时。该问题已本地稳定复现，测试改为等待旧页停止并检查控件禁用，再用原 owner / epoch 和仍未过期的本地缓存直接尝试事务写入，要求 WriterOwnershipError / abort，保留发件箱、序号及历史完整性断言；不放宽超时或跳过用例。

最终代码 `7ee508e6ea729fabff0b69a390694f43d54efeb0` 的 [完整 CI](https://github.com/Aias00/stream-agent/actions/runs/39577865829) 已成功：后端 137 项，0 失败 / 错误 / 跳过；浏览器与控制器 58 项全部通过，包括上述冻结旧页面回归。认证多实例文字链路、Tempo trace、Prometheus 持久指标和 Grafana 面板冒烟均通过；[Docker 源码构建与中间件重建验收](https://github.com/Aias00/stream-agent/actions/runs/39577865829/job/119147785977) 也再次通过。测试修正未改变产品源码，已部署 JAR 对应的前端及协议模块保持一致。

## 会话界面样式优化

会话与任务导航分区，新增会话图标、最近更新日期、选中标记和更清晰的文字层级；统一新建按钮、欢迎卡片、输入框和留白。手机抽屉支持关闭按钮、Tab 焦点约束和 Esc 回焦，隐藏导航及被遮挡内容不接收焦点；工具点击区为 44px。空对话关闭自动滚动，短屏首次展示欢迎标题，内容仍可滚动访问。

本地类型检查、前端生产构建及 Java 打包通过，核对 JAR 内静态资源一致；既有页面、多会话、HTTP IP、认证共 29 项回归全部通过。实际 Chromium 检查 1440px、390px 与 320px 宽度及 320×568 短屏，无横向溢出；创建、切换、重命名、任务概览、手机 Tab / Esc 与桌面切换正常。服务更新前备份数据库并保留原 H2 / Redis 配置，原有 23 条任务保留；实际 IP 页面再次验证文字完成、历史切回、刷新恢复与手机焦点操作。截图见 README。

## 多 Agent 管理后台验收

2026-10-21 增加独立 `/admin/` 入口和 `/api/admin/console` API。实现和启用步骤见[管理后台文档](admin-console.md)。

本地 Java 21 执行 `mvn -B -Dfrontend.skip=true verify`：130 项，0 失败、0 错误，4 项 Docker Sandbox 测试因本机无容器运行时跳过。H2 事务、多个 Agent 运行隔离、用户权限和 Agent 范围收紧、会话创建与任务准入、后台 Cookie / CSRF / Origin / 会话过期 / 密钥轮换、真实 HTTP 管理接口均已执行。真实 MySQL 与 Docker 的结果另以本次 CI 为准。

核心覆盖包括：

- 新建会话固定 Agent；未显式选择时优先选允许且启用的 default，否则选择可用 Agent；显式无权 ID 不静默替换。
- 两个 Agent 实际发送不同系统提示词、输出 token 预算和工具目录；一个执行中的配置更新不会改变该次执行的快照。
- Agent 暂停保留已接受任务、重复命令 ACK 与取消能力，新的输入 NACK 保留原命令和序号，可启用后重试。
- 原始 JWT 与用户策略上限取交集，旧 JWT、新会话和身份刷新不能绕过权限 / Agent 撤销；降低范围取消并 fence 实际受影响的任务。
- 管理登录与用户 JWT 分离；Cookie 持久化恢复、退出撤销、来源校验、写操作 CSRF、默认关闭、HTTP / HTTPS 配置及登录限流。
- 目录分页、部署自定义默认配额、历史审计与身份白名单，不输出聊天恢复凭据、部署密钥或完整用户信息。

每个 Run 仍由一个 Agent 执行；本次多个 Agent 是可分别管理与选择的配置，不包含自动跨 Agent 编排。运行配置在执行开始固定，进程崩溃后的未完成生成仍沿既有 `RECOVERY_REQUIRED` 和显式重试流程恢复，不宣称恢复供应商侧已中断的生成流。

现有 Tailscale IP 入口完成实际升级验收：`http://100.81.82.84/admin/` 登录、刷新 Cookie、匿名部署用户控制禁用、退出，以及聊天发送文字和刷新恢复全部通过；管理页面不打开聊天 IndexedDB 或获取其写入权。升级前无活动任务，优雅停止后备份 H2 文件，再执行 V10 / V11 迁移；原有 24 条完成任务保留，新增一条文字冒烟任务完成。当前演示继续使用 fake 模型与匿名聊天，未擅自替换已有身份配置。

最终本地 Chromium 全量回归：**74 / 74 通过**。其中 9 项管理 UI 测试覆盖登录清空密钥、Cookie 刷新、冲突保留草稿、重复 Agent ID、权限 / 配额 / 审计与手机布局；5 项真实 Java 浏览器测试覆盖后台与模型、Agent 绑定、暂停后原命令重试、非默认 Agent 准入与 JWT 权限上限；其余测试保留原有协议可靠性，并新增挂起 Agent 目录在停止时取消、旧会话目录晚回包隔离的故障注入。打包前端和外置协议模块已逐文件与 JAR 内资源比对一致。

发布前合入主分支既有真实模型历史隔离、时钟结果和规划截止时间修复，重新执行完整 Maven verify（130 项，0 失败、0 错误；本机 4 项 Sandbox 跳过）。保留 `model_mode` 过滤与多个 Agent 的独立预算；时钟上下文边界测试固定一次实际数据库取时，避免 ISO 时间小数位格式影响边界测试的确定性。

[本次 GitHub Actions 完整验收](https://github.com/Aias00/stream-agent/actions/runs/39590811239) 结果为 **success**，验证代码提交为 `989b5932d3529c26251726a95b8b7decd5692a30`。云端 H2 / MySQL、Docker Sandbox、浏览器回归、单机 Compose 的 MySQL / Redis / Kafka 持久化与故障恢复、多 Gateway / Runtime / Worker 实例及实际观测链路均通过。合并后的本地浏览器全量也再次通过 74 / 74。运行中的 IP 服务已更新为同一代码，保留升级前的全部 25 条完成任务，后台登录、刷新、退出与聊天连接实测通过。

## 多用户会话与浏览器账号隔离验收

2026-10-21 补齐当前登录 JWT 与 Session 所有者的双重校验、浏览器账号存储分区、退出 / 切换和旧全局存储逐会话迁移，设计与协议见[多用户隔离](user-isolation.md)。新增 V12 为任务保存提交时 JWT 权限上限，避免旧会话高权限或排队后的 Session 扩权改变任务权限。

本地 Java 21 完整 `mvn -B -Dfrontend.skip=true verify`：136 项，0 失败、0 错误，本机缺少容器运行时的 4 项 Sandbox 测试按环境跳过。新增 6 项测试覆盖 HTTP 所有会话资源的当前所有者、资源权限、编码路径和重复凭据、过期身份的安全归属查询、WebSocket 缺少 / 错误证明不回放且不抢占连接、连接 JWT 到期、RAG / Memory / 工具权限上限、排队后扩权及执行作用域清理。最后补齐 HEAD 与 GET 的权限一致性及 Session 创建响应 `no-store` 后，4 项 HTTP 用例再次全部通过。

前端类型检查、生产构建和 Java 打包通过；JAR 中 12 个页面产物、协议模块和许可文件与最终源码 / 构建目录逐文件一致。认证恢复先使用页面内已验证的同一所有者 JWT 更新过期 Session，避免重新登录后再次要求输入凭证；真正拒绝身份刷新时仍保留人工同一所有者认证和原发件箱。

本地 81 项浏览器 / 控制器用例完成验证：完整运行中 80 项通过；新增跨账号 WebSocket 恢复攻击用例最初误将协议返回的 `command.nack` 当作无响应，修正为明确验证 `unauthorized`、`server_seq=0` 且无 ready / 正文后，定向复验通过。5 项新账号隔离用例验证登录前零聊天数据库读取、刷新门禁、A / B 切换后消息和恢复凭据隔离、HTTP 与 WebSocket 冒用拒绝、不同账号标签页独立写入、JWT 到期清理及原账号恢复，以及混合旧库的归属校验、5xx 重试、待发命令与音频原子迁移。原有音频、丢 ACK、硬重启、心跳与 IP HTTP 恢复继续通过。


## Issue #1：Worker JDBC 诊断代码（验收待执行）

2026-10-23 基于 `5661218` 补充 Worker 分阶段耗时、执行边界外异常观测、只读诊断采集，以及持续在线和并发阶梯压测、离线报告汇总代码。使用与限制见 [Worker JDBC 诊断说明](worker-jdbc-diagnostics.md)。未扩大连接池，也未改变租约、身份校验或检查点语义。

按用户要求，本机未启动服务、未运行测试或压测。Java 21 执行 `mvn -B -Dfrontend.skip=true -Dgrpc.codegen.version=1.78.0 -DskipTests test-compile` 编译通过；Node 语法检查、三个 Python 文件的 AST 解析、配置 JSON 解析和 `git diff --check` 通过。新增 Java / Python 回归用例尚未执行；以上结果仅证明编译与语法检查通过。

历史 JDBC 偶发超时的根因仍未确定；五万连接持续一小时、并发阶梯吞吐、P95 / P99、真实执行并发和故障时诊断证据均待验收环境运行，Issue 不据此判为解决。


## 后端包层级重构（运行验收待执行）

2026-10-23 在已推送的 `aacdaf4` 上整理 Gateway / Runtime / Worker、共享业务和基础设施包，配置装配集中到 bootstrap，保留根 Application 和单 JAR 部署方式。模型接口、共享配置、HTTP 客户端和工具账本移到共享边界；恢复脚本和测试源码引用同步更新。业务指标 HTTP 接口及 HTTP 数据库辅助组件限定为 Gateway，Actuator 角色策略不变。结构及约束见[后端目录与角色边界](backend-packages.md)。

本机只进行静态与编译检查，不运行测试、服务或压测。源码边界检查和 Java 21 `mvn -B -Dfrontend.skip=true -Dgrpc.codegen.version=1.78.0 -DskipTests clean test-compile` 已通过，编译前清理旧产物，同时覆盖生产及测试源码。恢复脚本的 Bash 语法检查和 `git diff --check` 也已通过；运行时角色装配、安全与协议回归仍由后续 CI / 验收环境确认，不能以编译结果替代。


## 后端六项稳定性问题修复（测试待执行）

2026-10-23 在包层级重构上继续修改：Worker 续租与停机清理、执行初始化异常的 fenced 失败持久化、gRPC 启动失败资源回收、带租约和共享快照的指标采集、分批且跳过锁的独立过期任务恢复、模型客户端的 Worker 角色隔离。新增 V32 共享指标快照迁移；部署行为和配置边界见[后端目录说明](backend-packages.md#稳定性与后台任务修复)。

新增或更新回归用例覆盖单任务续租异常、停机资源释放、失败状态持久化不可用、本地槽释放、初始化失败、gRPC 端口占用与无效 TLS / 绑定、模型角色隔离、恢复批次与锁跳过、共享快照复用、租约接管与旧持有者发布拒绝、聚合失败保留旧快照。H2 / MySQL 用例按现有 CI 环境选择后端，当前机器未执行这些测试或启动任何服务。

静态包边界检查及 Java 21 `mvn -B -Dfrontend.skip=true -Dgrpc.codegen.version=1.78.0 -DskipTests clean test-compile` 通过，仅证明生产及测试源码编译通过。V32 的数据库兼容性、角色装配、并发和协议回归仍待 CI / 验收环境运行。历史 JDBC 超时根因与五万连接一小时容量验收仍不判为解决。

## 后端五项并发与恢复边界修复（测试待执行）

2026-10-23 在 `dbece23` 上修复独立有界续租、过期任务游标轮转、模型用量成对发布、损坏指标快照的租约修复，以及结算版本去重。新增续租并发配置，未新增迁移、扩大连接池或延长任务租约。

新增及更新回归用例定义覆盖慢续租不阻塞其他 Run、同一 Run 不重复排队、整批首部锁定后的任务恢复、坏 JSON / null 快照修复和未知字段兼容、用量回调与落库并发、已落库用量去重、迟到回调冻结、写入失败后重试。

按用户要求，本机不执行测试、服务或压测。仅执行 Java 21 `mvn -B -Dfrontend.skip=true -Dgrpc.codegen.version=1.78.0 -DskipTests clean test-compile`、包边界及 diff 静态检查。运行与数据库兼容性仍待 CI / 验收环境；历史 JDBC 超时根因和五万连接一小时验收仍未判为解决。

## 停机协调、慢恢复查询与用量补偿（测试待执行）

2026-10-23 在 `35bcd88` 上移除 Worker 轮询跨 JDBC 的生命周期锁，增加单轮准入与迟到 claim 的停止检查；恢复处理预算从候选查询结束后开始，并保证非空批次至少尝试一个候选。用量关闭失败保留独立观测，并增加单实例 1024 条、每条额外 3 次尝试的内存补偿队列，队列不保证跨进程恢复。

新增回归定义覆盖领取 SQL 阻塞时停止仍能完成、停止后的迟到 claim 不运行模型、候选查询慢于处理预算仍可恢复任务，以及用量写入失败后可补偿、指标区分、重试次数和队列容量边界。当前机器未执行这些用例，也未启动服务或压测；仅做生产 / 测试源码的干净编译、包边界和 diff 静态检查。原 JDBC 根因和容量验收结论不变。

## 2026-11-13：前端接手与 PR 采集修复发布（UTC 11-14）

接续独立 Semi 工作区的 `243f31f`，前端与会话探测改动为 `2333015`，采集修复为 `0dbda85`，已推送 main。沿用 Semi Layout/Nav，周期任务使用 Semi 控件、统计卡片与执行记录表格，执行监控的近期任务改用表格；保留已有权限、revision、未知结果策略、对账与应用隔离。新增 `/api/admin/console/session/status`，正常未登录返回 200 和 `authenticated:false`，受保护 `/session` 与管理操作仍要求原身份及 CSRF。

GitHub 最新窗口仅需五条，却请求 100 条大页。线上只读复现大页 HTTP 200 的 JSON 在正文中途截断，小页请求能正常返回。改为按窗口请求 per_page，读取检查 Content-Length，不接受损坏 JSON；只对 GET 做一次有界重试，写请求不自动重发。旧工作流失败的 PR #8326 已采集新证据、通过正常队列复核并进入 DONE，旧失败记录保留。

验证：管理会话 Java 测试 7 项、前端浏览器 68 项、业务 Python 481 项通过。生产制品与旧版对比仅 ConsoleController 及其嵌套类型字节码发生变化，数据库迁移和 application 配置逐字节相同。数据库备份验证后暂停并排空调度，最终已部署新 JAR 与业务容器，恢复全部 10 项调度。900.57 秒稳定观察完成，57 次调度均 COMPLETED，没有新增真实 UNKNOWN、blocked/unreconciled/quarantined 或平台 ERROR；公网管理登录页、对话登录页实际渲染且控制台与 pageerror 均为空，43 监控六个目标 UP、告警为空。

发布中发现并处理了制品目录受 umask 影响不可供服务账号读取、运维扫描反复登录触发 429、监测把普通 STARTED 工具误算作 UNKNOWN，以及浏览器验证脚本误拦截 GET 的问题。首次启动失败已正常回滚；后续增加实际服务账号可读性检查、复用并最终撤销一次管理会话、按真实 UNKNOWN 状态计数，最终采用被动浏览器验证核对真实登录表单和接口响应。没有放宽平台权限或登录限流。

历史未确认操作由 11 条减少至 7 条，两条归档命令按原幂等键补齐真实回执。剩余旧资源快照和工作流意图没有接受记录，未重放；一条上下文释放仍受 RECOVERY_REQUIRED 执行绑定保护，未强制释放。两条 GitHub SUBMITTING 审阅按正文、SHA、作者及唯一标记均未找到可核对回执，继续保留待对账，未重复提交。它们与新的调度执行状态分别记录。

Pi 接入的既有方案位于 [执行引擎协议与 Pi 接入方案](execution-engines-pi.md)，目前仍是设计草案，未声明为已实现。后续按该文 P0–P3 在独立工作区推进，真实租户接入之前完成模型代理和密钥隔离。
