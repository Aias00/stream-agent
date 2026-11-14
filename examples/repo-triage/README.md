# PR / Issue 收集与处理场景

这是独立业务适配器示例：GitHub 快照、处理进度和去重记录保存在本地 SQLite，中台只接收标准 WorkItem/Input/Task 命令。不在执行内核新增 GitHub 实体。业务服务使用 Python 3 标准库；可选 `gh` 用于读取已有 GitHub 凭证及原生 REST 传输。安装 `gh` 时自动采用原生客户端，否则回退到标准库 HTTP。两者使用同一凭证和协议。

已覆盖：收集 Issue、PR、讨论、评审、行内评论、文件补丁片段和检查状态；持久去重；模型分类、优先级、证据、建议和回复草稿；人工澄清与续办；人工验收后结束工作项。当前本机已启用 PR Review 自动回写，v5 将完整分批审阅后明确通过的结论自动提交为绑定 commit 的 `APPROVE`，已验证的阻断问题提交 `REQUEST_CHANGES`，证据不足提交 `COMMENT`；不修改代码、打标签、关闭或合并。回写由业务适配器执行，中台模型不持有 GitHub 写凭证。

## 审阅业务页面

当前部署入口：**https://agent.aias.eu.org/reviews/**。它是独立的 Python 业务服务（本机18082），通过 Cloudflare 的路径路由发布，中台18080和 Langfuse3100保持各自职责；没有向中台执行内核增加 GitHub 业务实体。

页面包括仓库 / 状态 / 标题筛选、PR / Issue 列表、历史分析记录、已校验结论与证据、建议、commit、Task ID、单次和累计 token、Review 状态及链接。实时执行过程由业务后端订阅标准 Task SSE 后转发，支持游标重连；未校验预览与最终结果分开显示。列表每15秒刷新，隐藏标签页暂停轮询。查看页面不创建任务，也不自动调用模型或发布 Review。

这是一个与现有适配器固定应用、租户和服务用户绑定的**单运营工作空间**，尚不宣称多用户 RBAC。独立业务访问密钥在本机私有 `~/Library/Application Support/stream-agent/repo-triage/web-login.json` 中（0600），不是 `AGENT_ADMIN_KEY`，也不是应用 API Key；浏览器不会收到中台或 GitHub 凭证。登录建立1小时 HttpOnly / Secure / SameSite Cookie，修改操作校验精确 Origin 与 CSRF；退出会撤销服务器会话。对外部署必须使用 HTTPS，同一 origin 下的管理会话和业务会话相互独立。

页面支持显式刷新所选分析的实际用量，并展示自动提交的 GitHub Review 的实际类型、状态及链接。发布沿用持久回执、commit 核验和不确定结果不重发的规则；旧事件不能覆盖最新建议。本机调度器和页面均已配置 `--publish-reviews`，页面不再显示发布确认按钮；未配置该开关的独立部署仍可保留手动模式。失败、等待补充或未校验的结果不可发布；GitHub 写权限不足或适配器锁占用会显示错误，不绕过权限或创建重复任务。页面会显示阻塞后续输入的未回答问题，可填写事实或决策后点击“提交回答并续办”。回答绑定原问题和稳定命令键，响应未知时保留草稿，绝不自动代答；重新分析及人工验收也可使用已有 CLI。

独立部署：

```bash
# 先完成适配器登记、收集与处理，生成并绑定 inbox.sqlite。
# 生成独立业务访问密钥；不要将输出或文件提交到 Git。
python3 - <<'PYKEY'
import json, os, secrets
from pathlib import Path
p = Path('data/repo-triage/web-login.json')
p.parent.mkdir(parents=True, exist_ok=True)
fd = os.open(p, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
with os.fdopen(fd, 'w') as out:
    json.dump({'access_key': secrets.token_urlsafe(32)}, out)
PYKEY

python3 examples/repo-triage/web.py \
  --db data/repo-triage/inbox.sqlite \
  --env-file data/repo-triage/adapter-env.json \
  --auth-file data/repo-triage/web-login.json \
  --origin https://agent.aias.eu.org --port 18082 --publish-reviews \
  --metrics-host 127.0.0.1 --metrics-port 18083
```

本机 LaunchAgent 为 `org.streamagent.repo-triage-web`；Linux 模板为 [repo-triage-web.service](deploy/repo-triage-web.service)。私有凭证、Cookie、任意异常正文和模型正文不写请求日志。保留 `web-login.sessions.sqlite` 才能跨进程重启保留登录会话；更换访问密钥并重启业务服务后，凭证指纹变化会自动撤销旧业务会话。

列表和详情通过 SQLite 只读快照读取，不占用调度器的 fcntl 排他锁；用量缓存写入和 Review 发布复用既有非阻塞锁。业务服务最多32个处理线程，其中最多8个上游 SSE 订阅，每轮流有时间预算；资源限制不等同于生产容量验收。它只读取该适配器收集范围，不代表完整仓库历史。

可选业务指标监听器默认关闭；显式设置 `--metrics-host` 后，在独立端口（`--metrics-port` 默认 18083）仅提供 `GET /metrics` 的 Prometheus 文本。18082 审阅端口不提供指标。指标端口不使用登录 Cookie，只应通过回环或私有网络抓取；容器模板用 `--metrics-host 0.0.0.0 --metrics-port 18083`，宿主只映射 `127.0.0.1:18083:18083`。

每次抓取只读同一个 `inbox.sqlite`，不调用中台、不推进门控；SQLite 锁等待上限 100ms，查询有 250ms 执行预算。读取失败时保留上次完整快照与成功时间，并设置 `repo_triage_metrics_stale=1`；首次成功前各值与时间为 0、stale 为 1。指标全部为 gauge，仅 `repo_triage_events` 使用固定 `state` 标签：PENDING、DISPATCHING、RUNNING、RECOVERING、RECOVERY_BLOCKED、WAITING、FAILED、DONE，以及汇总其他状态的 `other`，没有仓库或编号标签。

指标包括 `repo_triage_dispatch_paused`、`repo_triage_reservations_null`、`repo_triage_reservations_null_oldest_seconds`、`repo_triage_inflight`、`repo_triage_events{state}`、`repo_triage_report_dependency_blocked`、`repo_triage_quarantined`、`repo_triage_quarantined_oldest_seconds`、`repo_triage_shadowed_events`、`repo_triage_oldest_pending_seconds`、`repo_triage_intake_paused`、`repo_triage_metrics_scrape_timestamp_seconds` 和 `repo_triage_metrics_stale`。inflight 仅统计非空 reservation 对应、在本地活动事件或 RUNNING 审阅节点中仍存活的去重 Task；包含 RECOVERY_BLOCKED 事件的运行中兄弟节点。它是本地投影，不远程轮询 Task。quarantined 仅统计 PENDING、DISPATCHING、RUNNING、RECOVERING、RECOVERY_BLOCKED 五种活动状态中 `event_processing.retry_at IS NULL` 的事件；dependency blocked 也仅统计这些状态中的 `REPORT_DEPENDENCY_BLOCKED`。DONE、SUPERSEDED、FAILED、ANSWERED、MERGED 等历史事件不计入，SQLite 中的诊断和隔离证据仍保留。`repo_triage_quarantined_oldest_seconds` 是这些活动隔离事件中最早的 **enqueued_at** 距今秒数，无匹配事件为 0；这是入队年龄，不是进入隔离后的时长。`repo_triage_shadowed_events` 复用执行器的同项选择顺序（非空 input_id 优先，再按 id）：统计因该项被选中的事件处于永久隔离而无法被选中的其他候选事件，排除阻塞事件本身及不可选的终态、WAITING、RECOVERY_BLOCKED；有限退避不算隔离。显式 OPERATOR 请求继续保持选择优先级，它阻塞的新 GitHub 快照会计入 shadowed_events。

`repo_triage_oldest_pending_seconds` 和 `RepoTriageBacklogStalled` 只使用可继续处理的 **PENDING** 事件入队年龄：排除 `event_diagnostics.code=WAITING_INPUT` 的人工等待，以及 `event_processing.retry_at IS NULL` 的永久阻塞 / 隔离；有明确重试时间的 PENDING 事件仍计入年龄，包括到期前的退避。DISPATCHING、RUNNING、RECOVERING、RECOVERY_BLOCKED、WAITING、DONE、FAILED、ANSWERED、SUPERSEDED、MERGED 及其他状态均不计入该年龄；没有符合条件的事件时为 0。`repo_triage_events{state}` 仍统计原始状态数，收件箱 intake 背压的积压计数则沿用下文的五种状态，两者用途不同。

执行器正常打开 Store 时迁移 `enqueued_at`，新事件记录入队时间；历史事件缺少原始时间，年龄从首次迁移时刻开始，可能低估已有积压。仅启动新版 web 而执行器未迁移旧表时，指标报告 stale；抓取不会写入或迁移数据库。门控和 reservation 表尚未初始化时按未暂停 / 零 reservation 处理。

原生宿主 Prometheus 示例见 [prometheus-host.yml](../../deploy/observability/prometheus-host.yml)，作业 `repo-triage` 抓取 `127.0.0.1:18083`；容器 Prometheus 的回环地址属于其自身，应先安排可达的私有网络。规则见 [alerts.yml](../../deploy/observability/alerts.yml)：门控暂停且无活动任务持续 15 分钟触发 critical；空 reservation 年龄超过 30 分钟持续 10 分钟、报告依赖阻塞持续 10 分钟、未暂停时 PENDING 年龄超过 2 小时持续 30 分钟、指标不可达或 stale 持续 10 分钟分别触发 warning。`RepoTriageQuarantineGrowing` 使用 `increase(repo_triage_quarantined[1h]) > 0` 持续 5 分钟；`RepoTriageQuarantineStale` 使用活动隔离最老入队年龄 > 3600 秒且活动隔离数 > 0 持续 10 分钟，两者均为 warning。终态历史不会使这些隔离指标持续非零。

测试：`python3 -m unittest discover -s examples/repo-triage -p 'test_*.py'` 与 `node --test examples/repo-triage/test_web_browser.mjs`（浏览器测试需要根工程 Node 开发依赖）。测试使用本地模拟中台，不发布真实 GitHub 内容。

## 一键接入与验证

先部署支持 V63 的中台并开启工作项入口。在私有环境中设置 `AGENT_API_URL`、`AGENT_ADMIN_KEY`，即可自动完成专用 Agent、能力、应用、租户策略和应用 Key 的登记：

```bash
python3 examples/repo-triage/bootstrap.py --smoke
```

`--smoke` 会通过当前配置的模型分析两个合成样例（Issue、PR），不是仅检查连通性；不读取或写入真实 GitHub 内容。省略该参数只完成登记。脚本通过管理 Cookie + CSRF API 操作，不写中台数据库；管理员凭证只在登记进程中使用，不写给业务适配器。

生成的 `data/repo-triage/bootstrap-state.json` 和 `adapter-env.json` 均为 0600，包含后端应用凭证，不能提交或交给浏览器。重复运行会核对配置并复用已保存 Key；已有配置不一致时拒绝覆盖。签发响应丢失时会保留 ISSUING 状态并停止，防止重跑不断产生不可找回的凭证，需在管理端核对后恢复。

随后直接使用生成的私有配置运行，无需手工复制应用 Key：

```bash
python3 examples/repo-triage/scheduler.py \
  --env-file data/repo-triage/adapter-env.json --repo Aias00/stream-agent

python3 examples/repo-triage/triage.py \
  --env-file data/repo-triage/adapter-env.json status

# 订阅已创建 Task 的实时文本、PROCESSING 过程和最终事件，不重新生成任务
python3 examples/repo-triage/watch.py --task TASK_UUID
```

部署管理端配置了不同的公开 Origin 时，登记进程需设置 `AGENT_ADMIN_ORIGIN` 为该精确 Origin。`--directory`、`--tenant`、`--subject` 可指定独立目录和业务身份；改变身份或 origin 时不复用旧登记状态。以下手工配置步骤用于审查或接入已有应用。

## 配置

先统一部署支持 V63 的中台，并开启 `AGENT_API_ENABLED=true`、`AGENT_API_WORK_ITEMS_ENABLED=true`。在管理后台依次登记：

1. `agent.json`：专用无工具 Agent `repo-triage`。
2. `capability.json`：发布 `repo.triage@1`，固定输入/结果 Schema。
3. `client.json`：独立应用 `repo-triage-development`，只授予此能力及需要的 work/task scope。
4. 在应用下启用业务租户策略，建议要求身份头；`business-tenants.json` 给出初始策略示例（已有策略需使用当前 revision）。为仓库治理服务配置独立租户，例如 `engineering`，服务用户 `repo-triage-bot`。每个仓库的权限在业务适配器入口控制，不能让终端用户任意传仓库代替授权。
5. 签发应用 Key，保存到私有环境；按预计处理量配置应用、租户和用户 RPM（示例应用 120 RPM；每个完整分诊约十余次 API 请求，用户默认 30 RPM 可能先成为瓶颈）。收到 429/503 后按 Retry-After 退避，再运行同一命令，不换数据库或幂等键。

环境变量：

| 变量 | 含义 |
|---|---|
| AGENT_API_URL | 中台 HTTPS origin，开发可使用回环 HTTP |
| AGENT_API_KEY | 本应用后端凭证；不输出到日志 |
| AGENT_BUSINESS_TENANT | 业务租户，与数据库绑定 |
| AGENT_BUSINESS_SUBJECT | 业务服务用户，与数据库绑定 |
| GITHUB_TOKEN / GH_TOKEN | 只读仓库凭证；未配置则使用 `gh auth token --hostname github.com` |

GitHub 细粒度权限需要 Metadata、Issues、Pull requests 读取，Checks 读取用于 CI 状态。Checks 返回 403 会记录“不可用”，不会当作 CI 通过；其他采集错误中止本轮，已入库数据保留。不读取任意 API origin 或 GitHub 返回的外部 URL，不执行仓库代码。GitHub Enterprise 尚未适配。

## 运行

命令在工程根目录执行。所有命令使用同一绝对数据库路径；默认 `data/repo-triage/inbox.sqlite` 已被 Git 忽略。数据库及锁文件权限为 0600，单进程排他锁防止重复业务协调；不得删库规避冲突或额度。

```bash
# 没有 GitHub 凭证时也可先导入两条离线场景（一个 Issue，一个 PR）
python3 examples/repo-triage/triage.py import examples/repo-triage/sample-snapshots.json

# 或只读采集指定真实仓库；默认 open，需要包括关闭/合并变化时用 --state all
python3 examples/repo-triage/triage.py collect --repo Aias00/stream-agent --state all

# 将输入关联中台工作项，派发或收取已有任务结果；不会一直占用进程等待
python3 examples/repo-triage/triage.py process

# 查看工作项、任务、人工待办及结构化建议；输出可能包含私有仓库内容
python3 examples/repo-triage/triage.py status

# 有 WAITING 时，填写业务问题的答案（示例编号来自离线 fixture）
python3 examples/repo-triage/triage.py answer --repo example/project --number 12 \
  --key clarify-12-1 --text '版本 2；网络切换后可稳定复现'
python3 examples/repo-triage/triage.py process

# DONE 表示一份分析建议完成，人工接受后才能结束对应工作项
python3 examples/repo-triage/triage.py accept --repo example/project --number 12 \
  --key accept-12-1 --text '已确认分诊结果，转交维护者修复'
```

`process` 每次为每个条目处理最多一个输入，返回 RUNNING 后隔几秒重跑即可查询原任务。新增 `scheduler.py` 可定时串行运行采集和处理，也可由外部定时器触发；不自动安装系统服务或 Webhook。遇到待办时阻止新的 GitHub 输入派发；人工答案优先处理，再处理此前积压的仓库更新。人工答案不自动授予工具权限。

输入变化后只追加新输入，不重复创建已有工作项；已 ENDED 的工作在原期限内显式 RESUME。相同快照重复采集不产生新任务；A→B→A 的真实变化会产生新的事件。PR head 在采集期间变化会拒绝该快照，要求重新采集。

## 定时调度

持续运行（默认每 3600 秒采集、每 30 秒处理/查询一次）：

```bash
python3 examples/repo-triage/scheduler.py \
  --db /absolute/private/path/inbox.sqlite \
  --repo Aias00/stream-agent \
  --collect-interval 3600 --review-interval 3600 --process-interval 30
```

大仓库可显式限定最近更新窗口，避免首次接入就耗尽本地条目和模型预算。例如保留原仓库范围，只为 Shenyu 配置最近 5 条：

```bash
python3 examples/repo-triage/scheduler.py \
  --env-file data/repo-triage/adapter-env.json \
  --repo Aias00/stream-agent --repo apache/shenyu \
  --repo-latest-items apache/shenyu=5
```

`collect --latest-items 5` 限定一次采集窗口；调度器 `--latest-items 5` 为所有仓库提供默认窗口，`--repo-latest-items OWNER/REPO=COUNT` 可分别覆盖。数量为 1–100。窗口是按 GitHub 更新时间排序的 Issue/PR 混合列表；快照会标注范围，CLI 返回 `collection_complete=false`，不把窗口当全量历史或无损变更流。窗口外条目可能漏过快速变化，但已入库任务仍继续推进；新条目累积后仍受 128 条本地容量和中台配额约束，不自动扩容或删除历史。窗口范围说明不单独触发同一条目的重复分析；评论、正文等实际证据变化仍产生新输入。该模式适合有界演示，完整治理需增量游标与归档能力。

`--repo` 可重复指定多个仓库，默认 `--state all`，因此也能感知关闭/合并后的变化。采集与处理是独立任务，某个仓库采集失败仍会推进已有队列。每轮串行执行，按本轮结束时间计算下一次，不补跑离线期间的每个时间点。单个子任务默认最多 120 秒，可用 `--job-timeout` 修改；超时终止子进程，未知命令结果依靠原持久幂等状态恢复。

退避使用指数增长、少量抖动，并至少等待服务端 `Retry-After`。中台 429/503 会结束本批处理，不继续遍历其他条目请求同一个限流作用域。配置和授权失败也会退避并写元数据日志，需要维护者处理；不会自动换凭证、改权限或重建业务意图。日志仅记录任务、结果、状态计数及下次时间，不记录模型草稿或 API Key。

调度状态保存在 `inbox.sqlite.schedule.sqlite`，单实例锁为 `inbox.sqlite.scheduler.lock`。采集/处理子进程才短时持有原收件箱锁，人工 `answer`、`accept` 可在轮次之间运行；若碰到正在执行的一轮，等待后重试同一命令。备份时应同时保存收件箱与调度数据库。进程重启保留退避和执行时间；不要删除状态文件绕过调度。

系统定时器可调用单轮模式，只有已到期的任务会执行：

```bash
python3 examples/repo-triage/scheduler.py \
  --db /absolute/private/path/inbox.sqlite \
  --repo Aias00/stream-agent --once
```

`--once` 每分钟触发时，30 秒处理间隔会受外部一分钟周期约束。第二个调度进程发现同一锁后会直接跳过。SIGINT / SIGTERM 会停止调度并结束正在运行的子进程，不取消已经持久创建的中台任务；下次运行继续查询原任务。

Linux 持续服务模板见 [repo-triage.service](deploy/repo-triage.service)。由部署方创建 `repo-triage` 系统用户，将 `triage.py`、`scheduler.py` 放到 `/opt/repo-triage`，替换仓库占位符；把上述五项环境配置写入 `/etc/repo-triage.env`（root 所有、0600）。服务环境显式提供只读 GITHUB_TOKEN，不依赖交互用户的 gh 登录。然后安装 unit 并执行 `systemctl daemon-reload`、`systemctl enable --now repo-triage`。本工程不会自动安装或启动该系统任务。

## 本机 macOS 常驻运行

本机已安装用户级 LaunchAgent `org.streamagent.repo-triage`，3600 秒采集一次 `Aias00/stream-agent` 和 `apache/shenyu`，30 秒推进一次任务；Shenyu 显式限定最近更新的 5 条，原仓库范围不变。当前用户登录后自动运行，退出登录或关机时不保证持续执行；生产长期运行使用上面的 Linux 服务。

launchd 不能读取本机外置卷，因此当前活动运行目录为 `~/Library/Application Support/stream-agent/repo-triage/`：其中包含 Python 运行副本、0600 `adapter-env.json` 和唯一活动 `inbox.sqlite`。原外置卷收件箱是迁移前备份，不要与新目录同时启动。这里的副本不会随 `git pull` 自动升级；升级前停服务、备份 SQLite 和私有配置，再同步经过验证的 Python 文件，核对 `deployment.json` 的提交与散列后启动。不要输出凭证或将私有运行目录提交 Git。

```bash
# 查看状态
launchctl print gui/$(id -u)/org.streamagent.repo-triage

# 停止（保留中台已派发任务与本地持久状态）
launchctl bootout gui/$(id -u)/org.streamagent.repo-triage

# 恢复
launchctl bootstrap gui/$(id -u) "$HOME/Library/LaunchAgents/org.streamagent.repo-triage.plist"

# 查看元数据日志，不包含模型草稿
tail -n 20 "$HOME/Library/Logs/stream-agent/repo-triage-scheduler.log"

# 查看业务结果（可能包含私有仓库内容，只在可信终端操作）
python3 "$HOME/Library/Application Support/stream-agent/repo-triage/triage.py" \
  --env-file "$HOME/Library/Application Support/stream-agent/repo-triage/adapter-env.json" \
  --db "$HOME/Library/Application Support/stream-agent/repo-triage/inbox.sqlite" status
```

收集范围及应用凭证由部署配置固定；GitHub 仅 GET。待人工澄清或验收的条目不会自动批准、评论或合并。

## 持久性与边界

- SQLite 先保存事件与稳定命令 ID，再提交中台。create、append、dispatch 或 report 响应丢失后可重跑；固定身份及持久命令正文避免重复 Task、报告或回答。明确的 CAS 拒绝才刷新 revision，不把未知结果当作失败重新执行。
- 数据库绑定中台 origin、租户、用户、能力版本，换 API Key 不影响绑定。不能随意更改这些字段继续使用同一库。保护并备份 SQLite；单机文件锁不是多副本调度器。
- 工作项期限 30 天，RESUME 不延长它；到期/停止返回 OPERATOR_REQUIRED，必须显式安排新意图，脚本不会自动创建第二个目标。每作用域 128 个工作项、每工作项 256 输入/32 执行等限制继续由中台执行；本地最多 128 条目、4096 事件，无自动清理。
- 采集每个子集合最多第一页 100 条，保留更小摘要；达到预算明确标记证据不完整。条目列表最多 `--max-pages` 页，达到上限返回非零，不能当作采集完成。这里没有时间游标或完整 GitHub 历史保证。
- 原始有界快照最多 64KB，本地保存；模型使用最多约 2800 UTF-16 单元的投影，同时约束转义后的任务 JSON。正文、补丁、评论可能截断，尤其不能据此作合并放行判断。未来大证据应接标准上下文资源 API。
- 结果需中台 Schema 验证及适配器业务验证。FAILED 不会自动重新调用模型；待人工检查后以新收集事件继续。READY/DONE 仅表示建议可查看，accept 不会关闭 GitHub Issue 或合并 PR。
- 命令退出码：0 为执行/收集完成或正在等待；2 表示本批至少一项需重试/人工处理；1 为配置、网络或命令错误。输出中不包含 Key，但 status 包含业务内容，应按仓库权限保管。

## 验证

```bash
python3 -m unittest discover -s examples/repo-triage -p 'test_*.py' -v
JAVA_HOME=/path/to/jdk21 mvn -B -Dgrpc.codegen.version=1.78.0 -Dfrontend.skip=true \
  -Dtest=RepoTriageHttpTest test
```

Python 回归使用本地 HTTP fixture 验证 GET 采集、PR 区分、检查权限不足、head 变化、分页上限、重定向凭证隔离、跨进程去重及未知结果恢复。Java 回归启动真实中台 HTTP / DB / Worker，通过独立 Python 进程导入 Issue+PR、派发、澄清、再次执行及人工结束；模型是确定性 fixture，无真实模型费用，GitHub 没有任何写操作。

协议依据：[GitHub Issues](https://docs.github.com/en/rest/issues/issues)、[Pull Requests](https://docs.github.com/en/rest/pulls/pulls)、[Reviews](https://docs.github.com/en/rest/pulls/reviews)。GitHub Issues 列表包含 PR，适配器依照 `pull_request` 字段区分两者。

## 可选源码证据

平台的[版本化资源](../../docs/versioned-resources.md)通过既有context_refs绑定任务。适配器只维护仓库到资源别名的业务映射，例如 `--resource-source apache/shenyu=source-a`；平台配置本地共享Git缓存、精确身份授权及只读读取，不把PR监听放进平台。需显式部署V64、开启资源功能、准备base/head提交并授予应用及Key的context:read/write。首版为PR分别附加base/head版本的少量文件摘录，Issue不猜测代码版本；默认仍为API证据模式。工具浏览需额外发布工具契约及授权，不自动开启。详细配置、API、容量和限制见上述方案。

## 显式追加复核

本机已显式配置 `apache/shenyu=shenyu-source`，现有常驻使用源码快照模式；其他仓库不会因此自动获得源码权限。当前已采集PR的14个版本共用约13MiB缓存，没有按任务检出目录。未来新SHA仍需运维用通用缓存工具准备，缺失版本会保留意图并拒绝派发，不退回HEAD。

`reanalyze --repo OWNER/REPO --number N --key STABLE_KEY --reason TEXT` 以最后一次已采集的GitHub快照创建明确的追加分析意图，随后由process/scheduler在原工作项下执行。重复同一key和原因不产生新输入；相同key改变原因拒绝。该操作记为OPERATOR，不伪造GitHub更新、不改变采集去重基线，不自动重跑失败任务，也不能越过人工待办门禁。适用于明确要求换用源码证据复核等场景。

首次登记源码模式可用 `bootstrap.py --resource-access` 显式申请context:read/write；现有应用漂移或已保存Key缺少范围时仍拒绝自动扩权/重签发，需要受信管理员处理。源码接入之后重复bootstrap也应保留此参数。


## PR Review 回写

分析结果可通过 GitHub Reviews API 提交为正式 Review（`APPROVE` / `REQUEST_CHANGES` / `COMMENT`）。凭证需要目标仓库的 **Pull requests: write** 权限；能读取公开仓库并不代表能提交 Review。API 依据：[创建 Review](https://docs.github.com/en/rest/pulls/reviews#create-a-review-for-a-pull-request)。

v5 使用持久化的分批审阅，不因 PR 总差异超过单次上下文就直接降级。先固定当前 head/base 和分页收集的全部文件差异，优先按整文件分组；超大文件优先按完整 hunk 拆分，必要时继续分片并提供相邻片段上下文。原始 diff 不截断，所有文件 / hunk 的覆盖关系存入 `review_plans` 和 `review_nodes`，提交前重新核对覆盖清单，防止遗漏分片却批准。

每个分批任务使用标准 `/api/v1/tasks` 和 context resource，不在中台内核增加 GitHub 模型。同一 PR 同时最多2个分批执行；Task 与附件都有持久幂等键，响应丢失或适配器重启后续跑。head/base、CI 和完整分片文档完全相同的已验证 PASS 可复用，保留来源事件；失败或不明确的结果不当作通过缓存。执行失败或结果非法会显式重试一次，仍失败则保留任务 ID 并形成 INCONCLUSIVE，不假装已完成审阅。所有分片完成后生成跨文件综合审阅；总结超过预算时递归创建持久化汇总节点，最终 WorkItem 关联的 Task 形成整份 PR 的结论。原始差异、分片和中间汇总都保留，最终摘要不会冒充原始代码证据。

v5 分片按实际 UTF-8 字节及模型 HTTP JSON 再转义后的大小计入10000预算，专用配置仍为16000字符，给冻结的提示词、结果 Schema、身份和上下文封装留出余量；Diff 以纯文本写入附件，避免嵌套 JSON 多余转义。这只是单次调用的窗口，不是整个 PR 的大小限制。`PARTITION` 的 PASS 仅指该分片；最终批准还需全部分片和汇总完成且均通过，最终跨文件审阅 PASS，CI / SHA / GitHub 发布门禁通过。不能用最终模型一句“通过”覆盖未完成、失败或未解决的子审阅。二进制 / API 缺失或截断的真实证据缺口、实际执行失败和具体未解决的正确性问题仍会明确披露，不自动批准。

业务页面显示分批和汇总节点进度，可订阅每个子任务的 SSE；本次审阅和 PR 累计用量包含全部子任务、明确重试以及最终 Task，避免只统计最后的总结调用。工作项停止或过期时会核对未知提交结果并取消子任务。历史 v4 单次审阅保持可追溯，不原地改写。

v4 使用标准 context resource 固定审阅证据，保存完整差异及 CI 快照（附件编码预算7000字符，预留16000字符上下文中的指令和 Schema 空间）。缺失、二进制、截断、超过100文件或超过预算的差异明确标记为不完整，不准批准。输出增加 `review_verdict`、`review_reason`、`reviewed_head` 和 `blocking_findings`；旧版 `RECOMMENDATION` 仅表示形成建议，仍为 COMMENT，不当作 PASS。

APPROVE 必须同时满足：PASS、无阻断发现、完整差异、冻结与实时 CI 均通过、分析 SHA 匹配当前 HEAD、非草稿、非本人 PR、GitHub 确认可合并。没有 CI 或 CI 状态未知时保留 COMMENT；`mergeable_state=blocked` 不直接判失败，因为可能只是等待评审。REQUEST_CHANGES 的每个发现必须能定位到提供的 diff 行。模型没有执行本地测试，Review 会披露此限制。旧 COMMENT 不阻断同 commit 后续明确通过的 APPROVE，但不会自动把历史建议改成通过。

已有部署先等待已受理任务结束、保留原发布版本，通过管理 API 发布新 Agent 快照 / 能力版本并保留已有 grants、增加 repo.triage@5，随后 `use-version --version 5` 并更新 scheduler 参数；bootstrap 遇到 Agent 漂移会拒绝覆盖，不能拿新模板强写旧定义。

先对指定 PR 发布最新已校验建议：

```bash
python3 examples/repo-triage/reviews.py \
  --env-file data/repo-triage/adapter-env.json \
  --db data/repo-triage/inbox.sqlite --repo OWNER/REPOSITORY --number 123
```

定时运行时，在原有 `scheduler.py` 参数后增加 `--publish-reviews`。结果校验通过、业务报告与本地 DONE 状态提交后，处理器立即尝试发布；独立 review 周期任务兜底扫描已有完成结果、补发和核对回执。发布问题不把已完成的分析改成失败。`web.py --publish-reviews` 显示匹配的自动模式，不单独承担调度。未启用时保留兼容的只读 / 手动流程。启用会包含已有完成结果；Issue、未完成、失败、等待人工输入的任务不发布。

有意跳过的无差异审阅保留 `DONE` 和 `REVIEW_NO_DIFF` 诊断；没有 Task / attempt、也没有 recommendation 的这类事件在发布扫描中计为 `SKIPPED`，不产生 `REVIEW_CHECK_REQUIRED`。已执行审阅缺失结果仍需人工检查，不能仅凭缺失结果当作跳过。快照已 closed / merged、已核验关闭的来源以及实时 GitHub 检查发现关闭 / 合并的 PR 均不提交新 Review；核对既有不确定回执的独立流程保留。

发布前确认 PR 仍开放且 head SHA 与分析快照一致。已关闭的 PR 跳过；head 变化则收集新证据并创建带稳定命令键的重新分析意图，待新结果校验通过后提交，不把旧结论发到新版本。单条不符合条件或结果待核对的 PR 不会阻断其他 PR；限流仍按 Retry-After 退避。Review 明确披露证据范围、任务 ID 和 commit；当前是汇总评审，不生成未经验证的行内定位，不宣称已执行测试。检查和提交之间如果发生新 push，Review 仍绑定原 commit，不会错误绑定新版本。

SQLite `github_reviews` 保存发布意图、GitHub 身份和回执。`github_review_deliveries` 保留各类型独立的意图和回执，`github_review_policy` 保存判定原因；同一仓库/PR/commit/类型最多发布一次，讨论更新或采集自己的 Review 不会循环发布。采集器只忽略能同时匹配本地发布回执 ID 和作者 ID 的自身 Review，不依据正文标记过滤他人反馈；只有 updated_at 改变、其余已收集证据未变时不创建新分析，避免自身提交形成反馈任务。提交响应丢失后先分页核对同一作者、正文及 commit 的远程记录；无法确认时停止，绝不直接重发。此时需人工核对远程状态和本地 SUBMITTING 记录，不应删库绕过去重。更换 GitHub 身份或改动已持久化意图会被拒绝。

本地测试：`python3 -m unittest discover -s examples/repo-triage -p 'test_*.py'`。测试使用模拟 GitHub，不向真实仓库发布。


## 当前采集阶段：只记录 token 消耗

当前审阅应用选择 `OBSERVE_ONLY`：不启用输入 token 估算门禁、单 Run 累计成本上限、应用 / 业务租户 / 用户的日月 token 配额，也不新增每 PR 总预算。供应商返回的实际输入、输出和总 token 继续写入持久用量记录，重试和复用任务按 ID 追溯、去重；缺失 usage 仍标记未知，不用预留额度冒充实际消耗。先运行采样，后续再依据真实数据设计预算。

运维配置：`AGENT_MODELS_TOKEN_BUDGET_OBSERVE_ONLY_CLIENTS=repo-triage-development`。这是服务端指定的应用白名单，客户端不能自行绕过；其他应用不受影响。管理用量接口返回 `token_budget_mode=OBSERVE_ONLY`。配置留空恢复原来的预算门禁；保留已有预算数值供未来评估，不通过调大数值来假装取消限制。

上下文窗口、单次输出生成长度、分片大小、并发、排队和超时仍属于执行边界，继续生效；分片不会截断整个 PR 的证据。预估与预留记录仍保留用于分析，它们不代表真实计费 token，观察模式下不会因超过成本配额而拒绝任务。

## PR / Review token 统计

升级中台后，通过业务应用身份拉取用量并缓存：

```bash
python3 examples/repo-triage/triage.py \
  --env-file data/repo-triage/adapter-env.json \
  --db data/repo-triage/inbox.sqlite status --refresh-usage
```

普通 `status` 仅读取缓存，无网络请求；首次未刷新时 `usage` 为 null。`usage.observed_at` 为服务端快照时间，运行中任务及延迟补记的实际用量需再次刷新。API 拒绝或不可达时刷新失败，不会用零覆盖原缓存。

每条事件包含：

- `usage`：该 Task 对应 Run 的调用数、缺失调用数、已知输入/输出/总 token。包括同一 Run 内的多轮、重试及不同执行 epoch 的持久化模型调用；不把预留额度当消耗，也不将其他 Workflow 节点的独立 Task 隐式算入。
- `item_usage`：该 PR/Issue 的所有本地事件关联 Task 的累计用量，包含失败任务，按 task_id 去重。未刷新任务数为 `unavailable_tasks`；这是本地适配器收集范围的累计，不代表 GitHub 仓库全部历史。
- `review`：该事件对应的发布状态、Review ID 和链接；向 GitHub 发布本身不消耗模型 token。单次总结 Task 用量取 `usage`；v5 完整审阅用量取 `review_usage`，包含分批、汇总、明确重试和最终 Task，复用任务在 PR 累计中按 task_id 去重。

任务尚未终止或有模型调用缺失 usage 时，`complete=false`，`input_tokens`、`output_tokens`、`total_tokens` 均为 null；`known_*` 仅表示已返回的实际用量。累计用量只在全部已关联任务快照完整时给出完整总量，否则保留已知合计和缺失计数。用量由上游报告，不是财务账单；Langfuse 导出丢失或采样不影响此处数据库统计。


## 执行阻塞修复与版本策略

推荐新部署通过 `bootstrap.py --version 5` 注册 `agent-v5.json`、`execution-profile.json` 和 `capability-v5.json`。v1 的3000输出 token 容易被推理模型耗尽；v2 将上限设为8000，保留每 Run 24000 token 的总预算，并要求简短摘要、回复及最多3条证据 / 建议。不会放宽模型完成和结果Schema校验，也不会把被截断的输出当成成功。这里的版本号是 `repo.triage` 业务能力版本，仍使用 `/api/v1` Task 协议，不是切换到另一套协议。v3在同一简洁输出策略上绑定专用执行配置：首帧等待60秒、帧间空闲60秒、生成总期限90秒、Task期限120秒，避免免费模型路由偶发停顿被默认15秒等待提前终止。它不影响 Food / Interview 的执行配置。v1 / v2模板用于旧版兼容，已发布版本不会原地覆盖。

已有部署需明确执行：备份业务 SQLite 和 Agent 配置 → 在管理端按 revision 更新专用 Agent → 登记专用执行配置并发布不可变 `repo.triage@3` → 为现有应用增加新版本 grant、保留旧版本 → 等待已接受任务结束后切换适配器。应用 Key 不需要轮换，旧 Task 和结果仍绑定原定义。`bootstrap` 仍拒绝静默覆盖已有漂移配置，不把它当作自动升级器。

```bash
python3 examples/repo-triage/triage.py \
  --env-file data/repo-triage/adapter-env.json \
  --db data/repo-triage/inbox.sqlite use-version --version 5

python3 examples/repo-triage/scheduler.py \
  --env-file data/repo-triage/adapter-env.json --version 5 --publish-reviews \
  --repo apache/shenyu --repo-latest-items apache/shenyu=5 \
  --resource-source apache/shenyu=shenyu-source \
  --source-cache apache/shenyu=/absolute/bare/cache/shenyu.git \
  --coalesce-pending
```

`use-version` 验证目标能力当前可访问、应用身份未变且没有本地未结束的已接受 Task，并把切换记录写入 `binding_history`。此命令不修改历史 Task。切换前仍应确认执行器没有尚未同步到本地状态的活跃任务。

启用 `--source-cache` 需要本机安装 Git。`--source-cache` 是显式授权的**业务适配器能力**：仅为已配置的 repository/resource-source 映射准备 base/head 精确 commit；版本已缓存就复用，否则从规范 `https://github.com/OWNER/REPOSITORY.git` 有界拉取。只接受绝对 bare 缓存目录及不可变 SHA，禁止交互认证、外部 / file 协议和 HTTP 重定向，缓存写入持非阻塞锁，每次准备最多45秒。不执行源码、不建立每任务完整副本、不将网络拉取权限交给模型；中台通用资源 Provider 继续只读已配置本地源。私有 Git 仓库的受控凭证和其他托管服务不在此实现范围内，不能通过 task 输入指定任意远端或本地目录。

普通 process 会自动合并被永久隔离、尚未派发的旧 GITHUB 快照与同项较新的 PENDING GITHUB 快照；即使未设置 `--coalesce-pending` 也如此。显式 OPERATOR 请求不自动替换。`--coalesce-pending` 进一步把尚未进入派发阶段的旧 GITHUB 快照标记为 `SUPERSEDED`，保留原始行、版本和已接受 Input；不会取消已创建 Task，不合并 HUMAN 或 OPERATOR 命令。派发 POST 前会先持久化 `DISPATCHING`；响应丢失或进程重启后，这类输入不会被合并，也禁止切换定义版本，必须沿用原输入核对执行回执。同一快照已有显式重新分析意图时，不再额外执行其原始待分析 GitHub 输入。新快照到来仍可形成新的分析，不能据此宣称全局每 commit 只执行一次。此策略避免阻塞恢复后把旧快照积压逐条转为付费模型任务。

GitHub / 中台 GET 遇到连接中断时最多重试一次；POST 没有新增传输自动重试。GitHub 在可用时采用 `gh api` 原生 HTTP/TLS，明确固定 GitHub 主机，token 仅通过子进程环境传递，Review 正文通过 stdin 传递，不写入 argv 或请求日志；标准库客户端作为未安装 gh 时的兼容路径。原生调用有20秒超时和响应预算，保留限流状态及 Retry-After，不能因超时就盲目重发 Review。采集和处理错误输出结构化诊断码，调度日志保留错误码与退避，不记录模型草稿或任意异常正文。`event_diagnostics` 保存业务事件最后检查状态，页面区分网络 / 源缓存问题和人工等待；不是把进程存活当作业务成功。

失败恢复使用 `reanalyze` 创建带原因的新输入和稳定命令键，保留原失败 Task；应只选择最新失败项进行有界回归，不批量重做所有历史失败。已有人工问题不会自动填答案，也不会因为有新快照就被静默清除，可在页面查看并回答后由原调度器续办。


### macOS 后台源码缓存

本机共享 bare 镜像现位于 `~/Library/Application Support/stream-agent/resource-cache/shenyu.git`，中台注册源和调度器 `--source-cache` 指向同一位置。实际验证发现，终端能读外置盘时，launchd 仍可能在列目录或读取内容时返回 EPERM；`is_dir` / `is_file` 成功不足以证明后台可读。迁移时完整保留 Git 对象和 commit，备份源配置、旧缓存不删除；修改中台本地源位置需要重启以加载配置，持久快照的源身份与原有版本不会改写。

缓存不可读会产生单项 `SOURCE_CACHE_UNAVAILABLE` 诊断，避免整个处理批次只留下不明的命令失败。后台上线验收必须使用实际 launchd 启动链验证内容读取，并观察定时采集、精确版本准备、派发与结果回报，不能仅以手工命令成功代替。


## 审阅证据的在线生命周期

v5 处理周期先执行有界归档回收（每轮最多8个资源）：只有本地分批结果已提交为 DONE，或整个事件明确终态，才允许归档候选。未提交、派发结果未知、正在重试的正文继续保留。业务使用标准 `/context-resources/{id}/content` 导出原文，核对 SHA-256，先以 SQLite FULL 同步提交到 `context_archives`，再请求 `/release`。服务端独立检查活跃引用和租约；拒绝释放时下轮重查，回执丢失时幂等核对，不重复导出，也不丢弃已归档正文。

中台的64份等限制只针对当前在线正文；旧证据归档释放后额度循环使用，不通过调大上限掩盖累加问题。任务结果、用量、版本、哈希及幂等回执保留。业务 SQLite 是本示例的受控历史归档，仍需正常备份与历史保留治理；它不宣称存储无限，原文不因在线释放而静默丢失。大型生产归档可由业务迁移到对象存储，中台协议无需引入 GitHub 实体。

单一作用域出现 CONTEXT_STORAGE_LIMITED 时不再跳过其他 PR，也不触发整条处理流水线长时间指数退避；实际限流及 Retry-After 仍按原规则处理。只暂停不足额度对应的输入，回收腾出容量后继续原任务。


## 有限的历史 hash 与证据保留

当前审阅侧默认 `REPO_TRIAGE_EVIDENCE_RETENTION_DAYS=30`。已归档释放的证据达到30天、同 PR 没有未处理输入 / 人工等待 / 运行任务且 GitHub 写入没有不确定回执时，清理对应的 `context_archives` 原文和 hash、上传 / 分批 / 资源快照操作记录、完整审阅计划和节点原文。共享归档的所有引用方都满足期限后在同一事务清理。保留结论、Task ID、发布链接、模型消耗与最小到期标记；过期证据不能再次提交评审或作为通过缓存。后台页面明确显示“证据已过期”，重新审阅会重新采集当前源码。

中台对应应用启用30天证据历史清理，将资源 hash、引用和上传回执一并到期删除。运行恢复、租约、人工问题、未报业务结果继续保护。用于 GitHub 轮询去重的有界快照和 Git commit 身份属于业务记录，保留用于避免无变化轮询制造新任务，不把它们用作永久的完整审阅证据。


## PR 合并后提前结束证据保留

PR 合并是业务完成信号，不必等待30天。适配器有界轮询已接入 PR 的 GitHub REST 状态（每轮最多4个待检查 PR，未合并状态至少间隔5分钟；确认合并后不重复探测）。仅 `merged=true`、`state=closed` 且有 `merged_at` 的真实返回值启用提前清理；关闭未合并、查询失败及模型输出均不作为合并确认。

确认合并后停止该 PR 的未完 WorkItem，核对未知派发并取消子任务，保留所有已受理 Task ID 用于消耗统计；新输入不再启动审阅。发布状态为 SUBMITTING 的 Review 只查询已有 GitHub 回执，不新增评审；无法确认时继续保留证据。归档释放正文后，业务调用中台 `DELETE /context-resources/{id}/history`，服务端独立检查终态、租约和待办保护。收到成功或确认资源已不存在后，才提前清除本地原文、hash 和操作记录。跨 PR 共享的归档必须所有所有者均满足清理条件，不能由一个已合并 PR 提前删除另一个 PR 的证据。

合并判定保留在 GitHub 业务适配器，中台协议只提供“所有者显式结束证据历史”的通用动作。结论、发布链接和实际用量保留；普通未合并任务仍按原保留期限管理。


## 全作者的新 Issue 定期检查

调度器为每个 `--repo` 自动增加独立 `issues:new:<repo>` 任务，默认每3600秒检查一次，不使用 creator / author / assignee 过滤，因此包括其他贡献者创建的 Issue。它不受 PR / Issue 混合 `--latest-items` 或 `--repo-latest-items` 窗口限制，也不把 PR 算进 Issue 数量。

首次检查默认回溯24小时的新建 Issue（可用 `--new-issue-lookback-hours 1..168` 调整初始范围）。之后使用 SQLite `issue_watch_cursors` 持久记录每仓库的检查起点，按 GitHub `updated since` 分页检查；新建 Issue 入库，已纳管 Issue 的讨论 / 状态更新继续跟踪。查询重叠5分钟，重复结果按实际证据去重；与混合采集通道切换也不重复派发。所有页面和快照成功后才推进到本轮开始时刻，失败或分页到上限时保留原游标，下轮重试，不用当前时间跳过积压。

GitHub REST 轮询并非无损事件流，重叠窗口用于容纳常见的索引延迟；大于窗口的异常迟到仍需后续对账。达到本地容量或中台资源限制会明确报错，不静默跳过。该通道只收集并进入既有独立 WorkItem / Task 流程，不自动向 Issue 发布评论。

手动触发一次同一增量检查：

```bash
python3 examples/repo-triage/triage.py --db data/repo-triage/inbox.sqlite \
  collect-new-issues --repo apache/shenyu --lookback-hours 24
```

### 自动同步实际用量

调度器每 60 秒运行 `sync-usage --limit 32`，分批同步主任务、分片及重试任务的 provider 用量。终态且用量完整的 Task 不再重复拉取；未完成和缺失用量会继续轮转。请求限流立即停止当前批次，随后退避重试，不放宽业务限流。首次历史回填可能需要多个周期。

手动执行：`python3 triage.py --db /path/to/inbox.sqlite --env-file /path/to/adapter-env.json sync-usage --limit 32`。该命令不调用模型、不写 GitHub；失败保留上次有效缓存。完整性不足时，只能展示已知消耗，不能将其当作全量成本。

### 审阅状态与链路定位

工作台将队列状态和结论分别展示：`DONE` 表示执行完成，`PASS / NEEDS_CHANGES / INCONCLUSIVE` 表示审阅判定，不能将执行完成解释成自动批准。可以按三种结论筛选；等待人工补充的 PENDING 记录显示为“待补充”，不会算作正在运行。分片进度与 GitHub 发布状态仍独立显示。

新事件的标准 Task 请求通过 `business_reference.correlation_id` 关联整个审阅事件，通过 `step_id` 区分分片、汇总和 final。在 Langfuse 的 observation metadata 中按 `business_correlation_id` 查找，再按 `business_step_id` 区分步骤；各 Task 是独立 Trace，归入同一隔离的业务 session。复用节点保留原 Task 的链路。旧派发请求不改写，不会为补充埋点重跑模型。

调度日志中 `ALREADY_PUBLISHED` 表示已存在或刚核对成功的回执，`PUBLISHED` 才表示本轮新提交成功。用量同步会将平台 Retry-After 传给调度器，避免在长限流窗口内反复请求。

### 缺失 diff、CI 更新与用量未知

配置了 `--source-cache` 的仓库，如果 GitHub 文件 API 省略或截断文本 patch，适配器会使用该仓库绑定的 bare 镜像，从精确 merge-base 到 head 生成完整 diff。浅镜像先通过 GitHub 的固定 base/head 比较确定 merge-base，再获取对应不可变对象；不会直接拿当前 base-tip 与 head 比较来冒充 PR diff。禁用外部 diff、textconv 和 hooks，路径按字面量处理。GitHub 与恢复 diff 的行数可能因算法不同而变化，原始计数保留为来源信息。恢复前后核对 PR head/base；真实二进制、非 UTF-8 或无法获取的证据仍不伪装成完整。单文件恢复读取上限 8MiB，超出时返回显式恢复错误，保留任务等待处理。

新冻结计划使用 `whole-file-v3`：代码分片只携带不可变代码及必要业务上下文，CI 由汇总与最终发布检查。仅 CI 状态改变、代码和其他上下文不变时，可复用同一 PR 的已验证 PASS 分片，不重复执行模型。最终任务仍使用当前 CI，发布前再次实时检查。旧 v1/v2 分片策略和已接受计划按原定义恢复，不改写历史任务。中间 SYNTHESIS 的完整性只覆盖本组子节点，FINAL 仍使用全局完整性，避免某个缺失文件让所有无关分组都变成不确定。

终态任务若缺少 provider usage，会明确记录 `PROVIDER_USAGE_MISSING`，先等 5 分钟再查，逐步退避到最长 6 小时；仍允许后续补齐，但不伪造零消耗、不把任务说成仍在执行。新任务和正在执行的任务不受这些旧记录阻塞。调度摘要的 `deferred / waiting_usage` 区分尚未到重查时间与本轮观察到的缺失记录。

## 持久 CI 预约复查

v4/v5/v6 适配器可显式开启 `scheduler.py --followup-ci-seconds 3600`；默认 0 关闭，可选 60～86400 秒。开启后新增独立 `followups:ci` 作业，按 process 周期运行，原有采集、Issue 发现、Review 回写和用量同步作业保留。也可手动执行：

```bash
python3 examples/repo-triage/triage.py \
  --db data/repo-triage/inbox.sqlite \
  --env-file data/repo-triage/adapter-env.json \
  followups --delay-seconds 3600
```

首次启用只建立历史基线，不为已有终态记录追补预约。此后仅为最新、完成且确有 CI 尚未结束的开放 PR 事件安排一次持久预约；没有 CI、CI 状态未知、人工待答、失败任务、已关闭或合并的 PR 不会因此自动重试。

预约由中台数据库持久保存，到期只生成带父输入与因果深度的新输入。业务作业刷新 GitHub 快照，只有有效证据变化才把这个输入绑定到新的本地事件，之后由原 process 流程执行、验收和回写。时间戳变化不算新证据；没有变化则显式 IGNORE 输入，不调用模型、不再次预约，周期采集继续兜底。

新事件已被普通采集发现时，取消尚未触发的旧预约，或处置已触发但未采纳的输入。刷新成功后先冻结快照再入库，稳定事件键、命令回执及本地状态覆盖响应丢失与重启；新事件作为采集去重基线，避免普通轮询再次派发同一证据。自动续办沿用平台因果深度、工作项次数和期限上限，不能绕过当前凭证或准入。工作项关闭、预约受阻及失败均保留状态，不通过无限新建目标绕开限制。

`ci_followups` 保存业务预约状态和固定错误码；中台后台可查看真实预约及输入因果链。GitHub 证据刷新属于业务能力，不在中台核心增加 CI 或 PR 实体。关闭调度开关不会抹除已经创建的预约；停用前应取消相关预约，已触发输入按原 disposition 协议整理，或者 STOP 对应工作项。

## v6：完整审阅正文与展示折叠

新部署建议使用 `bootstrap.py --version 6` 和 `scheduler.py --version 6`。v6 保留 v5 的分批审阅、覆盖校验、CI 门禁、提交去重、合并清理与持久 CI 预约；旧版本发布快照保持不变，升级已有应用需显式发布 v6、追加授权并在已接受任务处理完后切换本地绑定。

| 字段 | v5 上限 | v6 上限 |
|---|---:|---:|
| summary | 350 | 2000 |
| review_reason | 250 | 2000 |
| reply_draft | 350 | 8000 |

上述长度均为 Unicode code point；业务校验与能力 Schema 一致，完整结果 JSON 仍受 64 KiB 总大小保护。这些是业务契约与技术容量限制，不是费用预算。question、证据、行动项和阻断发现的现有结构约束保留。

独立 `repo-triage-long-review` 执行配置及 Agent v6 使用 64000 字符上下文；旧冻结计划的源码差异分片按原 10000 容量处理；新 typed-lossless-v4 计划的分片与汇总附件容量均为 48000，避免放宽结果后单个子结果无法参与汇总。不丢弃子结果的 summary、review_reason 或阻断发现，不截断原始审阅正文；汇总节点依然生成新的独立结果，原始节点全文持久保留。实际资源总量、模型上下文和截止时间保护仍有效。

业务页面对超过 600 字符的摘要、理由和正文默认折叠，展开显示全文，使用纯文本渲染。GitHub Review 同时包含摘要、理由、完整 reply_draft、证据及建议。工作项 READY 报告仅保存执行完成说明，完整正文保留在 Task result 与业务记录，避免把业务正文塞进工作项报告的 2000 字符元数据字段。

不会自动重跑历史失败或重新发布已有同 commit / 类型 Review；旧响应未知时仍先核对回执。模型路由、OBSERVE_ONLY 与应用费用策略不变。

自动触发频率统一为每小时：仓库采集、新 Issue 发现、Review 定期核对及合并状态检查为 3600 秒，CI 预约复查延迟为 3600 秒。已接受任务仍每 30 秒推进，完成后可立即提交 Review；用量同步仍每 60 秒执行，均不会因此重跑模型。

## v7：失败分类、错峰重试与推理空间

新部署可使用 `bootstrap.py --version 7`，调度器使用 `--version 7`；已有部署需显式发布、追加 `repo.triage@7` 授权，并在已接受任务结束后切换绑定。专用配置 `repo-triage-reasoning-headroom` 使用 12000 输出 token、180 秒生成时限和 240 秒任务时限，应用的 `maxTaskSeconds` 也需至少 240。默认扫描周期仍为一小时。

v7 保留 v6 的结果合同和证据门禁，要求简洁 JSON，为可能计入输出额度的模型内部推理留出空间。节点失败最多一次重试，持久等待 30～60 秒；认证、请求拒绝和内容过滤不盲重试。截断/合同失败的重试保留原证据并追加简洁结果指令；重试等待中的节点不能提前汇总。历史失败与缺失 usage 保留，不能视为零消耗。见[排查与实现记录](../../docs/review-execution-reliability.md)。

## v8：回答长度先观测

`repo.triage@8` 取消结果 schema 中的字符长度上限，以及提示词对篇幅的要求。适配器不再因 summary、review_reason、reply_draft、question、证据或发现说明过长而拒绝结果；JSON 类型、必填项、判定一致性和证据门禁继续校验，旧版发布快照不变。工具参数、输入、标识符及数组数量校验不属于本次回答字符限制调整。

新完成的分片与最终任务按 task_id 幂等保存 `result_lengths` 元数据：Unicode 字符数和 JSON UTF-8 字节数，不重复保存正文，也不记录模型隐藏推理。只读查询 P50/P95/P99、最小/最大值和样本量：

```sh
python3 examples/repo-triage/result_length_report.py --db /path/to/inbox.sqlite
```

当前仍有技术边界：完整结果 JSON 为 64 KiB；Worker/修复候选原先不一致的 16000 字符门槛提高至 65536 字符；供应商模型容量、每次请求 12000 输出 token（可能包含内部推理）和超时仍有效。这些边界不是基于回答质量制定的业务篇幅限制，不能宣称无限输出；若样本达到协议边界，应单独扩展大结果存储/传递能力，而不是静默裁剪。GitHub 下游也有独立请求容量约束。

2026-11-04 本机已发布并绑定 v8，中台及业务服务已重启，readiness 与全部调度作业正常。补录 1459 个历史任务的存量业务结果长度（包含业务降级结果，按 task_id 去重）：JSON 字节 P95=2242、最大 6445；summary 字符 P95=453、最大 1990。这些是旧合同和旧提示词约束下的样本，不能据此推导无限制输出的分布或直接制定新限额。新增完成结果继续自动观测；没有重新调用历史模型或重发 GitHub 审阅。

## 技术恢复与持续推进

技术失败现在进入 `RECOVERING` 或 `RECOVERY_BLOCKED`，不转成需要业务回答的结论。只重跑失败部分，保留成功分片和冻结请求，所有尝试计入用量。重试采用四档持久退避；达到上限后可在运维修复后用 `recovery.py` 幂等恢复，真实人工待办保持不变。需要中台 V68 及新的 `/recovery`、`/inputs/{input}/retry` 协议。详见[参考落地与边界](../../docs/opensuperagent-adoption.md)。

同一 repo / number 的较新事件已 `DONE` 且持有通过现有 schema 校验的 `RECOMMENDATION`（包括 INCONCLUSIVE）时，`Store.supersede_blocked()` 将更早的 `RECOVERY_BLOCKED` 改为 `SUPERSEDED`。新 DONE 提交后立即执行；普通 process 和 blocked reconcile 也会幂等修复历史行。仅修改事件状态，不调用中台、不重试、不发布、不改报告；保留失败诊断、隔离记录、recovery / review-node / attempt 记录及所有 Task / input 身份。其他仓库或编号、较早的成功、无结果 / 非法结果的 DONE、等待人工输入的结果及尚未完成的后继都不能触发该转换。转换后的历史事件退出 intake 背压积压计数；未被成功后继替代的 RECOVERY_BLOCKED 仍计入。

重试耗尽或不可重试时，ISSUE、单任务和 PR 的最终执行统一收尾：仅对 OPEN、未过期工作项的最新 attempt、仍为 DISPATCHED 的输入提交 `FAILED` 最终报告，保留技术 `BLOCKED` 记录。报告意图使用既有 `.close-failed-attempt` 键持久化，响应丢失重放原键和正文；已有最终报告先核验并同步本地。历史 attempt、STOPPED/到期事项以及没有最终 attempt 的 PR 分片不补报。

新输入被 `WORK_REPORT_REQUIRED` 拒绝时进入 `WAITING_REPORT`，不增加普通派发失败次数；后台尝试收尾旧执行，确认旧输入 PROCESSED 后自动续派。依赖每 30 秒计一次等待，连续 20 次未解决则以 `REPORT_DEPENDENCY_BLOCKED` 隔离，需核验后用 `resume-processing` 恢复。单任务和 ISSUE 也使用既有准入与容量门禁。明确拒绝、放弃或隔离时在同一事务释放未接受的预约；超时、传输失败及其他不明结果保留预约。准入初始化自动清理终态/隔离事件的 NULL 预约，并记录清理数。`process` 输出列表增加 `DISPATCH_STATUS` 记录，调度日志 `counts` 包含 `reservations_null`、`dispatch_paused`、`reservations_null_oldest_age_seconds` 和 `reservations_reconciled`；旧数据库没有预约时间，首次升级从首次观测起计龄。


### 新建 PR 审阅计划与异常隔离

新计划按源码、测试、依赖、许可证、生成文件和文档分类组织完整差异；v6–v8 的新分片使用 48000 附件窗口，旧冻结计划保持原策略。后台显示分片数量与文件分类；无差异事件终结，单事件错误独立退避或隔离，不拖慢其他 PR。详见[证据规划、兼容与上线说明](../../docs/repo-triage-review-planning.md)。

审阅恢复进一步区分技术到期与用户取消，阻塞分片不妨碍同级结果收尾。业务派发默认跨仓库最多 4 个在途任务（`REPO_TRIAGE_MAX_INFLIGHT`，含最终任务），等待名额时保留本地计划，不提前消耗新 Task 的 240 秒期限；中台仍保留租户配额及总截止时间。完整配置、恢复保护及输出 token 上限调查见[到期恢复与派发准入](../../docs/repo-triage-review-planning.md#到期恢复与派发准入)。

### v9：单次模型输出上限翻倍

新部署使用 `bootstrap.py --version 9`、`scheduler.py --version 9`。v9 仅将单次 `max_completion_tokens` 从 12000 提高到 24000，并将 Agent／执行配置的 `maxRunTokens` 配套设为 88000（64000 输入＋24000 输出）；输入容量、结果 Schema、工具权限、分片规则与超时保持原样。部署层 `AGENT_MODELS_MAX_OUTPUT_TOKENS` 也必须至少为 24000，`AGENT_MODELS_MAX_RUN_TOKENS` 至少为 88000，否则有效值仍会被部署配置取小。旧 v8 发布快照保持不变。升级现有队列需暂停派发并排空已受理 Task、确认没有未知提交，再校验新旧契约兼容后切换绑定；冻结的证据、幂等回执和既有 Task 请求不改写。

### 全量消耗与输入优化

使用 `python3 execution_report.py --db /path/to/inbox.sqlite` 只读查看全部已记录 Task 尝试、重试消耗、缺失 usage 和业务交付回执，避免最新 50 条限制。新计划 `typed-lossless-v5` 保留完整差异与持久审计，只从模型输入移除不参与语义审阅的来源哈希等字段；旧计划渲染不变。详见[链路观测与 token 优化](../../docs/agent-observability-token-optimization.md)。

业务工作台已增加「运营分析」，入口仍为 `/reviews/`。登录后按仓库查看全历史缓存用量、后续重试、缺失计量、当前代码版本的发布回执和消耗排名。统计接口为受登录保护的只读 `GET /reviews/api/analytics`，可传 `repository`；不触发模型或 usage 刷新。暂不提供缺乏可靠时间数据的趋势、窗口成功率或金额估算。

### 中台编排灰度接入

`platform_workflow.py` 将 PR 的执行调度迁入中台通用批量接口，保留业务侧的证据切分、head 校验、覆盖台账、最终业务验收和 GitHub 发布。中台不感知 Repository／PR 语义；任务执行、分层汇总、节点重试、取消与恢复由中台负责。最后的 WorkItem 业务汇总和提交审阅仍使用原链路。

启动调度器时可通过进程环境指定：

```dotenv
REPO_TRIAGE_PLATFORM_WORKFLOW_REPOSITORY=apache/shenyu
REPO_TRIAGE_PLATFORM_WORKFLOW_MIN_EVENT_ID=324
```

这是按仓库、新事件 ID 的灰度开关，不是批量重跑命令；部署时将既有事件显式固定为 `legacy`。新事件首次选择后写入 `review_workflow_backend`，后续即使关闭开关也按既定后端恢复。已有 review plan 不自动迁移；超过平台 256 份输入容量的新事件仍使用旧执行器。一次只接纳一个活跃平台批次，每批最多 2 个并发节点；两种后端仍共同受中台应用／租户资源限制。

业务先上传每份分区的不可变上下文，再通过持久 operation 意图提交 `/api/v2/workflows/batches`。响应丢失时使用原键重放父流程，不重新派发叶子。查询父状态后，将节点及全部尝试同步到业务覆盖台账供查询和成本统计；业务端不会对这些节点再执行独立重试。取消也先恢复可能已接受的父流程，再使用 revision 控制取消。

只有全部节点完成、每份结果通过业务校验且 `reviewed_head` 与冻结证据一致，才生成最终证据；任意节点非 PASS，`all_parts_passed` 必须为 false。不能用汇总节点的 PASS 覆盖叶子的不确定结果。现有发布前 head／CI／权限校验继续执行。

灰度回退：从调度器环境移除仓库开关后重启调度器，新事件恢复 legacy；已有平台流程继续查询和收敛，不能删除其后端记录或改成 legacy，否则可能重复执行。保持原一小时调度周期；不为灰度主动创建或重新审阅历史 GitHub 事件。

### PR 编排参数配置

以下参数可由调度器进程环境或私有 `adapter-env.json` 提供，环境文件中的值必须是字符串。配置属于 PR 业务适配器；中台继续对请求进行授权与边界校验，无需修改中台代码或重新发布 Agent 来调整并发／重试等参数。

| 环境变量（统一前缀 `REPO_TRIAGE_WORKFLOW_`） | 默认值 | 范围／含义 |
|---|---|---|
| `MAX_PARALLEL` | `2` | 单批次并发节点，1–4 |
| `FAN_IN` | `2` | 每个汇总节点的直接依赖数，2–8 |
| `DEADLINE_SECONDS` | `86400` | 父流程总期限，1–86400 秒；不延长子任务期限 |
| `MAX_ATTEMPTS` | `3` | 每节点尝试次数，1–5，包含首次 |
| `BACKOFF_SECONDS` | `30` | 指数退避基数，1–300 秒；单次退避最多 300 秒 |
| `MAX_TOKENS` | `1000000000` | 父流程技术预留上限，1–1000000000；节点及重试预留合计需满足此值，不是实际费用统计 |
| `MAX_ACTIVE_BATCHES` | `1` | 同时在途平台 PR 批次数，1–64；还须通过下述并发容量关系校验 |
| `RESERVED_SLOTS` | `1` | 为最终汇总等任务留出的业务提交余量，必须小于 `REPO_TRIAGE_MAX_INFLIGHT`；上限为 1 时默认 0 |
| `MAP_CAPABILITY` / `MAP_VERSION` | 当前业务能力／版本 | 可单独指定分区分析能力 |
| `REDUCE_CAPABILITY` / `REDUCE_VERSION` | 当前业务能力／版本 | 可单独指定汇总能力 |

例如，在 `adapter-env.json` 原有字段中增加：

```json
{
  "REPO_TRIAGE_WORKFLOW_MAX_PARALLEL": "2",
  "REPO_TRIAGE_WORKFLOW_FAN_IN": "2",
  "REPO_TRIAGE_WORKFLOW_DEADLINE_SECONDS": "86400",
  "REPO_TRIAGE_WORKFLOW_MAX_ATTEMPTS": "3",
  "REPO_TRIAGE_WORKFLOW_BACKOFF_SECONDS": "30",
  "REPO_TRIAGE_WORKFLOW_MAX_ACTIVE_BATCHES": "1"
}
```

修改后重启业务调度器即可，中台无需重启。仅在灰度后端为 platform 时使用这些执行配置。Map／Reduce 引用必须是应用已获授的发布能力；批量节点结果读取已支持 v1／v2，按中台返回的 `protocol_version` 构造本地路径；两种能力均须保持 PR 结果字段及 `reviewed_head` 契约。最终 WorkItem 汇总仍使用 v1，不代表整个业务入口已支持 v3。业务验收仍检查全部节点，不因更换汇总能力而放宽。

执行参数在首次提交父流程之前写入 `review_workflow_backend.config_json`，同一事件后续重启、等待后重试或配置变化不改变已冻结参数。旧版本已保存的 create operation 正文优先保留，响应丢失后重放相同请求；已接受流程不重新执行。批次准入上限属于实时运营策略：降低上限不取消现有批次，只阻止新增；已保存提交意图的恢复不被新增准入限制阻断。未提交的等待批次不占名额。

此处没有增加后台图形配置管理或模板发布功能。并发、节点数和最长期限等中台安全上限仍保留，不作为可任意扩大的业务配置。默认值与灰度上线值一致，不会自行增加模型调用量。


### 声明式业务接入清单

`REPO_TRIAGE_INTEGRATION_CONFIG` 可指向接入清单 JSON，默认使用本目录 `integration.json`。也可通过 `bootstrap.py --integration-config /absolute/path/integration.json --version 10` 初始化。清单文件与其引用的 Agent、Capability、Client、Tenant Policy 和 Execution Profile 文件由部署方维护；相对文件路径以清单目录为根，不能越过该目录。

清单顶层包含 `schema_version: 1` 和 `profiles`。每个 profile 的键是精确能力版本；内置 1–9 的配置仅用于兼容既有发布。新增 10、业务命名版本或其他应用时，在清单中新增 profile，并提供实际匹配的能力文件，不需要再修改 Python 中的版本白名单。不会自动猜测未知版本的行为。

例如一个新 profile 的执行策略（`files` 需指向自己准备的发布文件）：

```json
{
  "schema_version": 1,
  "profiles": {
    "10": {
      "evidence": true,
      "partitioned": true,
      "evidence_characters": 48000,
      "retry_delays": [30, 120, 600, 1800],
      "publication": "comment_only",
      "prompts": {
        "partition": "优先检查变更引入的行为回归，结论必须附带证据。",
        "synthesis": "核对跨文件影响，保留所有未解决的阻塞问题。"
      },
      "files": {
        "agent": "agent.json",
        "capability": "capability.json",
        "client": "client.json",
        "tenant_policy": "business-tenants.json",
        "execution_profile": "execution-profile.json"
      }
    }
  }
}
```

- `evidence`、`partitioned`：显式声明附件证据及分区审阅，不能开启分区却关闭证据。
- `evidence_characters`：新证据计划的分区和汇总容量，1000–48000；过小导致无法无损拆分时明确拒绝，不截断源码。
- `retry_delays`：旧任务链路最多 8 次重试，各等待 1–86400 秒；平台编排节点仍由前述 `REPO_TRIAGE_WORKFLOW_*` 冻结配置控制。错误分类与未知写操作保护不能由清单放宽。
- `prompts`：为分区／汇总添加业务指令，最多各 1000 字符。保留内置的证据、head 和不确定性要求，不替换结果 Schema。
- `publication`：`auto` 延续原策略；`comment_only` 强制只发布评论。head、CI、证据覆盖、阻塞问题、自己提交的 PR 等校验继续执行，不能通过配置绕过。

初始化从发布文件读取真实应用 ID、能力 ID、Agent ID、版本及授权引用，输出实际接入信息，不再固定 `repo.triage` 或 `repo-triage-development`。既有应用配置漂移和授权变化仍须显式处理，初始化不会静默覆盖或重新颁发凭证。自定义能力仍需符合本 PR 业务的结果契约；这不是任意业务结果 Schema 的适配器。

业务执行策略首次处理事件时存入 `review_integration_policy`；旧事件若已有输入、任务或证据计划，则先沿用内置兼容策略。后续清单调整只影响新事件。新流程仍会冻结 `review_workflow_backend.config_json`，提交意图及中台发布快照继续保持不可变。旧计划的正文、节点和覆盖校验不会随新版清单重新生成。

节点结果仅依据中台返回的任务身份和 `protocol_version` 构造 v1／v2 路径，不跟随响应中的任意链接。当前最终业务汇总／恢复仍走原生 v1 WorkItem；v3 父执行或通用任意业务 Schema 不在本轮实现范围内。工具实现、模型协议解析器和中台安全上限也继续通过代码治理。

任务协议会记录到本地 `review_task_protocol`，同一 Task 不允许改变协议；未知的历史任务沿用原 v1。并发准入查询、节点结果、用量同步、页面用量刷新和 SSE 代理均使用这份记录，历史重试 Task 也会保留关联。命令行 `watch.py` 可显式指定 `--protocol 2`。原生 WorkItem 的最终 Task 与业务写回仍保持原契约。

本轮验证：源码 257 项测试通过；隔离发布包 257 项中 256 项通过，1 项未发布的提示压缩测试明确跳过。覆盖新版本清单、自定义应用初始化预检、策略冻结、仅评论限制、v2 节点结果／状态／用量路径、非法配置和协议不可变。业务调度器与页面服务已重启，部署文件摘要核对通过，中台 readiness 和业务页面均返回 HTTP 200。发布保留线上 typed-lossless-v4 和原费用统计行为，没有混入工作区尚未发布的提示压缩及会计草稿；未主动采集、重跑或发布历史 PR。本轮未实际启用 v2 模型任务，真实供应商与业务全链路仍需后续接入验证。


### 并发阈值与余量

当前本机保守配置为：Worker 活跃 Run 槽位 16（所有业务共享），PR 应用 `maxRunning=4`、`maxPending=16`，业务 `REPO_TRIAGE_MAX_INFLIGHT=4`，平台编排同时 1 批、每批并行 2 节点，默认保留 1 个业务提交名额。pending 是平台准入配额，不能简单理解为额外可运行 16 个任务；这些数字是配置边界，不是经过持续压测认定的稳定容量。

新父流程受理前校验：

```text
MAX_ACTIVE_BATCHES × MAX_PARALLEL
    <= REPO_TRIAGE_MAX_INFLIGHT − RESERVED_SLOTS
```

例如上限 4、预留 1 时，2 批 × 2 并发会被拒绝；应降低批次／并发，或在确认平台配额和容量后有意调整业务在途上限。修改只是改变新提交准入，不能取消已有任务；未知提交响应的原请求恢复也不会被新阈值阻塞。

这是本适配器配置之间的一致性校验，并不自动发现或提升中台应用、租户、Worker、供应商的可用容量。预留名额也不是独立的物理 Worker 槽位保障；最终实际领取仍以中台当前资源配额为准。旧业务任务和其他业务会竞争实际资源。生产扩容应同时核对应用配额与模型路由限流，不宜仅提高某一个环境变量。

当前保持上述默认值。后续扩容应按阶梯验证排队、TTFT、P95/P99、超时重试及数据库等待，未完成真实负载验证前不宣称支持更高的稳定并发。

### 收集后的内部背压

`backpressure.py` 在业务 SQLite 中持久记录水位、暂停状态和中台容量拒绝后的冷却时间；重启不清除。默认配置如下，均可通过调度器环境或私有 `adapter-env.json` 提供字符串值：

| 配置 | 默认 | 行为 |
|---|---:|---|
| `REPO_TRIAGE_BACKLOG_HIGH` | 64 | 未收敛事件达到此数后拒绝新增入队 |
| `REPO_TRIAGE_BACKLOG_LOW` | 32 | 积压下降至此数后恢复入队 |
| `REPO_TRIAGE_DISPATCH_HIGH` | 4 | 业务在途任务达到高水位后暂停新派发；不能超过 `REPO_TRIAGE_MAX_INFLIGHT` |
| `REPO_TRIAGE_DISPATCH_LOW` | 2 | 已进入派发暂停时，下降至低水位才恢复 |
| `REPO_TRIAGE_RETRY_INFLIGHT` | 1 | 旧链路最多同时在途的重试任务；总上限大于 1 时不能占满全部名额 |
| `REPO_TRIAGE_CAPACITY_COOLDOWN_SECONDS` | 30 | 中台 429／503 后的冷却基数，1–300 秒，连续拒绝指数退避、最大 300 秒；Retry-After 最多采用 3600 秒 |

高水位必须大于对应低水位。收件箱积压包括 PENDING、DISPATCHING、RUNNING、RECOVERING、RECOVERY_BLOCKED，不包括已完成或等待人工输入的事件；历史总行数仍受原 4096 条限制，背压不删除历史。

入队压力与执行压力分开处理：入队高水位不会停止排空现有事件；运行水位或中台容量冷却只阻止新的模型执行提交。已经接受的任务继续查询、回收结果和取消；响应丢失的原幂等请求可以恢复，明确收到容量拒绝的请求则须等冷却到期。单个 429／503 不再中断整个处理循环，其他已接受任务仍有机会被查询。认证失败仍会停止当前轮次，不能当成普通背压无限绕过。

新增入队被拒绝时返回 `INTAKE_BACKPRESSURE`，不写入该事件，也不把它标成已处理。Issue 增量收集只有完整窗口成功后才推进游标，因此达到水位后保留旧游标并重试，已写入部分按原身份去重。原 PR 轮询仍是最近更新窗口的快照收集，不是保证保留每一次 GitHub 变更的事件日志；本轮没有把它升级为无损事件源，不能宣称窗口滚动期间绝不漏掉未收集快照。需要该保证时应使用持久分页追赶或 Webhook 收件箱。

中台批量编排补充 `AGENT_API_WORKFLOW_MAX_PARALLEL_RETRIES`（默认 1，范围 1–4）：限制每个流程同时派发的重试节点，首次执行仍可使用图的其余并发槽位；重试的退避、总尝试数、预算及 UNKNOWN 写保护继续生效。此限制按流程执行，不是全平台重试资源池。

本轮背压不根据页面 SSE 消费速度停止 PR 审阅，也不自动调高 Worker 或应用并发。`/reviews/api/analytics` 的 `backpressure` 字段给出最近记录的积压／在途数量、暂停状态、容量冷却及原因；它是状态快照，并非持续压测结论。

已接受的输入回写不受“新增入队”水位拒绝，以免业务输入已经提交而本地无法登记；原有历史总容量限制仍保留。模型返回的 `MODEL_RATE_LIMITED`／`MODEL_UPSTREAM_UNAVAILABLE` 也会反馈到派发冷却，失败 Task 用持久表去重，重复查询不会无限续期。新派发仍以实际应用／租户配额为最终约束。

本轮部署与验证：中台重试并发隔离的 13 个定向测试类共 114 项通过；业务源码 271 项通过，隔离发布包 271 项中 270 项通过、1 项未发布提示压缩测试明确跳过。包含重启后的水位保持、低水位恢复、Retry-After、重试份额、入队拒绝不推进 Issue 游标、已接受输入登记、已接受回执恢复和大量历史失败不重复延长冷却。已完成离线数据库备份并重启中台；业务调度器和页面服务已更新、重启。线上读取状态时 pending 为 16、inflight 为 0、派发未暂停，两个服务健康检查正常；此值是部署检查时快照，不是稳定吞吐验收。未主动重跑历史 PR、创建合成模型任务或发布新的 GitHub 审阅。

### 复用公共准入组件

PR 侧高低水位、冷却和重试份额算法已移到 `sdk/python/stream_agent/pressure.py`。本目录 `backpressure.py` 只适配 SQLite 状态、业务事件计数和模型失败观察；不再持有算法副本。开发 checkout 可通过 `_sdk.py` 加载仓库 SDK，生产随业务固定打包 `stream_agent` 包，不使用相邻 checkout。

配置 `REPO_TRIAGE_ADMISSION_MODE=platform` 后，新任务／父流程提交前还会通过 SDK `CapacityGate` 读取中台 `/api/v1/capacity`，同时受中台快照与本地保守阈值控制。`local` 是旧服务兼容模式，默认不探测新接口；platform 模式遇到接口不可用或错误不会静默退回放行，而是延后新提交。已有任务查询和未知幂等请求恢复仍可继续。每轮只缓存一次容量并扣除本轮提交余量；快照并非分布式锁，最终由中台提交事务检查。

该模式不接管 GitHub 收集游标、快照合并或 PR 验收规则，也不把多种流式传输的背压合并为同一控制器。业务收件箱容量属于源接入；执行队列容量属于中台；网络流控仍由各传输边界处理。

本轮本机已开启 `REPO_TRIAGE_ADMISSION_MODE=platform`：中台及业务调度器、页面服务已升级重启，真实应用凭证读取公共容量接口成功，未创建模型任务。检查时应用 Task／父执行队列均为 0/16，运行配额为 4，建议可派发余量为 4；这是检查时快照，不是压测结论。SDK 的 PressureGate 仍由本业务 SQLite 持久化，跨业务共用的是实现和协议，不是把不同业务的游标、收件箱和验收状态混到一起。

验证：中台隔离发布 117 项通过；业务源码 273 项通过，发布包 273 项中 272 项通过、1 项未发布提示压缩测试明确跳过；Java SDK 62 项、TypeScript SDK 73 项、Python SDK 4 项通过。新增 Python SDK／适配器回归已加入 CI 配置，本轮未运行远程 CI。模型路由容量与原生会话仍在各自资源边界治理，公共容量快照不宣称覆盖所有供应商、Worker 和租户的瞬时可用量。

### 执行实体与投影归属

平台后端的 `review_nodes`／`review_node_attempts` 是查询与验收用投影，由 `review_execution_projection.py` 按父流程 revision 原子更新；运行和重试状态的权威来源在中台。旧业务后端继续使用原兼容写入路径，后端归属不会因切换开关而改变。

投影写入会拒绝错误父归属、未知输入分区、旧 revision 覆盖、相同 revision 内容冲突，以及同一节点／尝试对应不同 Task 的冲突。结果拉取完成前不更新节点缓存；全量状态和尝试引用在单一事务中提交，失败时保留上一份完整状态。重复 revision 不重复写入。

查询中的 `review_execution` 标明 `state_owner`、`is_projection`、`workflow_id` 和最近观察的 revision／时间；用量报告也标明 `orchestration_owner`，实际 Worker 执行仍归中台所有。缓存不是第二个调度器，观察时间不是心跳。业务事件 DONE、平台执行 COMPLETED、GitHub 审阅 PUBLISHED 是不同状态，分别由业务处理、中台执行和交付回执确认。

完整模型及 WorkItem／Task／Run／Attempt、Conversation／Session 的边界见[架构说明](../../docs/architecture.md#领域模型与状态归属)。本轮不通过删表或改名迁移来压缩实体数量，也不重新执行已有审阅。

本轮实体／投影优化验证：源码 280 项通过；隔离发布包 280 项中 279 项通过、1 项未发布提示压缩测试明确跳过。专项覆盖父归属、旧版本回写、相同版本内容冲突、尝试身份冲突、结果拉取中断的完整缓存保留，以及重复快照幂等。业务调度器与页面已更新重启，部署摘要核对及两个服务健康检查正常；本轮中台无需重启，没有新增中台表或重新提交历史任务。历史平台缓存未记录 revision／观察时间时保留未知值，页面明确提示，不伪造同步时间。

### 父流程终态收敛与名额释放

业务处理每轮先运行 `platform_workflow.reconcile_terminals`，即使普通处理已经达到重试上限，仍会只读查询已接受父流程。确认 FAILED／CANCELLED／EXPIRED 时保存 `terminal_json` 证据、把没有最终 Task 的事件收敛为 FAILED，并清除无意义的处理重试；不重新创建父流程。COMPLETED 只释放父编排名额，仍保留业务汇总、验收和交付工作。未知响应、查询失败或错误父身份不会释放名额；认证错误仍中断当前轮次。

批次计数排除具有确认终态的父执行，不再仅依赖业务事件 DISPATCHING。启用 coalesce 时，已准备证据但尚无父提交意图的旧 GitHub 快照可被新快照取代；结果未知提交、已接受父流程及人工／操作员命令不会这样处理。

新批次还会读取上下文容量：上传前为缺失叶子正文、按二叉树保守上界估计的汇总正文和最终证据留名额。名额不足则等待，不对多个批次逐份上传到一半；已保存的原父提交意图不被预检阻止恢复。此预检针对当前身份的正文条数，是建议而非资源预留，字节上限和应用总额仍由中台提交时校验；超出单批容量的任务需要调整证据策略或配额，不能依靠无限重试。

2026-11-05 阻塞修复部署：事件 325（Shenyu #8314）中台父流程已失败而业务仍停留 DISPATCHING，现已通过终态对账收敛为 FAILED、清除重试耗尽标记并释放批次。随后发现在线证据条数达到 64/64，本机部署配置调整为身份 256 条／16 MiB、应用 512 条／32 MiB，保留有界限制，未删除历史审阅；中台已备份重启。事件 337 是已收集的新快照，由正常调度创建父流程，验证时为 RUNNING、2 个节点 DISPATCHED、91 个 WAITING；事件 325 没有重跑。该运行快照不代表新流程已完成。

源码 286 项通过；隔离发布包 286 项中 285 项通过、1 项未发布提示压缩测试明确跳过。业务调度器／页面已更新重启，未主动重新提交旧失败审阅或触发 GitHub 发布。本轮不将原子任务的 EXECUTION_FAILED 解释为已定位供应商根因，也不宣称消除了历史 REVIEW_CHECK_REQUIRED 发布检查问题。

### GitHub 写操作统一授权

自动提交与页面手动提交均通过 `delivery_tools.Tools` 调用中台任务交付工具协议。`--publish-reviews` 只启用交付检查，不代表工具授权；未配置／未授权时仅保留建议，自动返回 ADVICE_ONLY，不向 GitHub POST。构造 Publisher 时没有传入中台工具适配器也默认拒绝写入。

当前使用 `github_review_submit@1`，Agent 必须显式获授具体仓库及 COMMENT／APPROVE／REQUEST_CHANGES，应用与 Key 必须有 `tools:execute`，且原任务受理时已经冻结该授权。旧任务不会因后来增加权限而获得写权限。所有准备、开始、回执步骤绑定稳定操作身份；未知结果只查询对账，不自动重复提交。现有 head／CI／覆盖／阻塞问题校验仍保留。

详细授权交集、配置和协议见[任务交付工具](../../docs/task-delivery-tools.md)。本轮不改动 GitHub 凭证；分析和已发布历史记录继续可用，但旧版无授权自动写入路径已关闭。

### 近期执行故障修复（2026-11-06）

- 定期审阅回执扫描采用持久轮转游标，`reviews.py --scan-limit` 默认每轮最多 5 个已完成 PR；60 秒后不再启动下一项。游标在远程调用前推进，被杀进程也不会一直阻塞后续 PR；未完成项在下一轮转中再次核对，保留原有 UNKNOWN 回执对账和幂等规则。单项网络调用仍受 HTTP 超时和调度器总超时约束。
- 中台生成总期限到期返回 `MODEL_GENERATION_TIMEOUT`，进入已有有界技术重试；未知或已执行写操作仍禁止自动重放。
- 新建平台工作流的分区提示明确局部范围，汇总提示携带完整文件可用性清单。清单不替代源码证据，也不会把真实 INCONCLUSIVE 改成 PASS。已冻结的历史工作流不会被原地改写。

### PR 状态与本地幂等过滤

业务侧 SQLite 的 `items` 标识仓库/PR，`events` 保存不可变快照及执行状态，`github_pr_lifecycle` 保存合并确认，`github_review_deliveries` 保存按事件、动作及 commit 绑定的提交意图与 GitHub 回执。采集事件有唯一 event_key，出站操作有稳定操作身份；本地进程锁串行化业务写入。

扫描先查询最新事件：已 DONE 且该事件/head 有 PUBLISHED 完整回执时，不再发起 GitHub 请求；`publish_one` 对重复调用也直接返回本地回执。任何同 PR 的 SUBMITTING 意图都会阻止这个快捷路径，继续采用原有远程对账，绝不把超时当成未提交。新事件或新 head 不继承旧事件的完成状态，仍须执行正常校验。该过滤不替代采集与合并状态刷新；也不声称能察觉 GitHub 上人为删除或撤销已确认审阅。

### 批量汇总附件与提交结果

全局文件清单通过不可变上下文资源传递给汇总节点，`reduce.input.text` 只携带短指令，不再拼接文件清单；不修改已发布能力的输入 Schema。中台批量协议的 `reduce.context_refs` 最多 3 个，所有汇总节点均继承，并另附 1 个已校验依赖结果资源；合计仍受原有上下文条数、字符、字节和租户授权约束，叶子不会继承汇总专用附件。

业务侧 `review_workflow_submissions` 在请求前记录 UNKNOWN，收到有效响应后记录 ACCEPTED；只有在幂等查询之后发生的 INPUT_SCHEMA_INVALID（422）校验拒绝才记 REJECTED 并释放名额。超时、网络异常、鉴权错误和结果冲突不被当作安全拒绝。原始操作键与请求体仍保存在 operations 中。旧快照只有确认未受理且已被新事件替代时才允许合并淘汰，未知结果继续沿原键恢复，不能改写原请求。

### 默认执行方式：一个 PR、一个 Agent（v10）

v10 为默认接入版本，使用工具型 Task（协议 v2），由 WorkItem 统一记录输入、执行、取消、结果及恢复。小 PR 附带完整 diff；大 PR 只附索引和固定 base/head 的资源引用，同一个 Agent 通过 `resource_diff` 分页读取完整变更，通过 `resource_read/search/list` 查询关联源码。不创建分区任务或汇总树，不因上下文容量不足自动退回分片。显式选择 v9 并开启平台工作流配置时仍可使用原编排模式。

`resource_diff` 只读取同一任务绑定、同一资源源的两个不可变版本，禁用外部 diff、textconv、hooks、网络和替换对象，分页保持字符边界。原始工具结果保存在台账；模型窗口可机械归档旧工具观察和完整的旧调用/结果对，保留原始指令、最新观察与公开证据摘要，不采集隐藏推理。

大 PR 返回 PASS 时，业务发布器还会检查中台 `/execution` 返回的实际 diff 分页覆盖；读取不完整只能发布 COMMENT，不能 APPROVE。覆盖只证明工具交付过证据，不代表模型正确理解。真实二进制、缺失 diff 或达到工具/时间限制仍必须明确给出不确定性。

任务、生成、工具次数与工具总期限均受发布配置和部署上限控制；v10 使用最长 3600 秒任务、3500 秒生成、256 次工具调用。旧默认值保持不变，只有管理员显式启用后才扩大上限。固定 Git diff 单次源数据最多 4 MiB，超过时明确报错，不静默截断或自动拆任务。

兼容说明：scheduler/bootstrap 默认使用 v10；通用 triage CLI 对自定义能力保留 v1 默认，本示例显式 process --version 10。PR 工具差异从 merge-base 比较到 head，base 分支 tip 另行保留用于发布核对。

### 恢复扫描与只读执行收敛（2026-11-07）

恢复扫描根据 Task 的持久协议记录访问 v1/v2。只有正确协议查到任务后才解除旧 TASK_NOT_FOUND；已完成任务恢复结果处理，不重跑模型。终态失败通过幂等 FAILED 报告结束原 WorkItem 尝试，保留失败与恢复历史，释放后续业务输入；新尝试重新生成报告，不复用旧失败报告。

中台在观察窗口之外保留 diff 的连续读取进度，提示下一未读位置。只读任务连续三轮请求同参数、没有新增证据时停止调用并要求最终回答，证据不足仍须明确不确定性。临时上游错误仅在当前原生 v2 模型轮尚未产生可见文本或完整工具调用时原地重试，默认 2 次，可用 agent.worker.model-turn-retries 配置为 0..3；不重做已经完成的工具，也不盲重试限流、鉴权、请求拒绝或已输出的模型轮。

### 结构化结果收尾

已授权启用结果修复的客户端：唯一、完整且符合发布 Schema 的结果对象可从说明文字或代码围栏中规范化提取，原始输出保持审计留存。多个对象、重复字段或不完整对象不自动选取。纯文本回答可复用当前有界对话上下文做一次无工具收尾，不重新读取仓库、不重放工具；仍受任务期限、取消、模型预算及用量记录约束。收尾须保留不确定性，不代表审阅通过；最终发布仍受业务证据和权限校验。

## 本地台账容量与故障恢复

历史条目与运行中背压分别管理。默认保留至多 10,000 个仓库条目、100,000 条事件；可通过适配器环境文件设置 `REPO_TRIAGE_MAX_ITEMS`（1..1,000,000）和 `REPO_TRIAGE_MAX_EVENTS`（1..10,000,000）。这两个限额不增加模型并发。达到限额返回 `LOCAL_ITEM_STORAGE_LIMITED` / `LOCAL_EVENT_STORAGE_LIMITED`，不再伪装为命令失败；既有事件去重先于存储容量检查，历史与发布回执不自动删除。

Issue 输入明确要求分类、调查建议和必要的复现信息；缺少 PR/diff 本身不是要求补充输入的理由。`WAITING` 表示已报告 `NEEDS_INPUT`、等待业务补充，不等同于模型任务未结束。已有 attention 不自动回答、不自动重做历史 Issue。

源码镜像 Git 命令使用独立进程组，超时后清理并回收该组再释放镜像维护锁。既有 `shallow.lock` 不自动删除：先暂停使用镜像的业务进程，确认没有 Git 进程、无人持有锁，再备份隔离残留文件。恢复只重置未提交任务的源码获取错误，不清除已接受任务、发布回执或人工等待。

源码获取预算可用 `REPO_TRIAGE_SOURCE_FETCH_SECONDS` 配置，默认90秒，范围1..300。调度进程超时应覆盖一次 process 中多个源码准备操作，当前本地部署为600秒。Git 在独立进程组运行；父进程 SIGTERM 时先清理该组。超时或终止后，仅隔离本次 fetch 新产生的 `shallow.lock`，不会自动移除执行前已有的锁。已有锁需确认无进程持有后人工备份隔离。

`SOURCE_CACHE_BUSY` 单独作为资源等待处理，15秒后再检查，不增加失败尝试数，不消耗8次技术失败重试预算。源码验证和业务调度访问同一镜像时会出现短暂竞争，这不应当让业务进入永久受阻。

手动恢复受阻执行时，接受恢复命令、更新后继输入与清除该事件的 `event_processing` 旧延迟记录必须在同一业务事务中完成。否则恢复回执为 ACCEPTED，调度却可能因旧 `INVALID_LOCAL_STATE` 永久延迟而继续跳过。恢复命令重放仍返回原事件，不创建额外后继输入；不会借重放清除后来发生的新故障。


### Review contract v11

`repo.triage@11` keeps the v10 whole-PR review and permissions, and adds three
synthetic output examples in `agent-v11.json`: PASS, NEEDS_CHANGES and INCONCLUSIVE.
`review-result-examples.json` is validated against `capability-v11.json` by the
platform schema tests. Choose `--version 11` explicitly when bootstrapping or
running the scheduler. Existing v10 tasks and grants remain valid; accepted events
retain their frozen integration policy. A default-version switch may retain
RECOVERY_BLOCKED records only when they already pin the previous execution version;
RUNNING/DISPATCHING and unpinned accepted records still block switching.

The deployed gateway currently declares `json_object` for explicit final/repair
requests. This is JSON syntax enforcement, not strict field-schema enforcement.
The generic platform also supports opt-in strict schema for the supported subset;
see `docs/agent-model-selection.md`. Local schema checks, immutable repair facts,
evidence coverage, CI and commit-bound GitHub delivery gates remain mandatory.


### CI-only updates reuse completed reviews

Collection still polls hourly, but an open PR's CI-only changes no longer create
an Agent task when the latest completed recommendation has the exact same head,
base, code/discussion evidence and frozen execution version. The prior Task,
result and frozen attachment stay immutable. A durable `review_ci_refresh` record
stores the latest check snapshot/fingerprint and its publication evaluation;
status/API exposes `ci_refresh` with source event, check time and pending or
evaluated state. Repeated snapshots and CI reversions are handled idempotently.

The review scanner considers pending refreshes even if a COMMENT already exists.
It obtains complete live CI again, reuses code evidence, and applies the usual
head/base, coverage, permission, write-effect reconciliation and deduplication
gates. No Task, context upload or model request is created for this path. A prior
explicit PASS can become eligible for approval after CI passes; INCONCLUSIVE is
never silently promoted. New code/base, discussions, missing/expired evidence,
failed tasks and changed execution contracts retain normal analysis/recovery.
CI wakeup inputs are explicitly ignored after recording reuse rather than executed.


### Problems discovered during review

Failed CI metadata and adapter diagnostics go through `problem_handoff.py`'s
persistent outbox to the generic incident/Router API. CI is not scanned separately.
Repeated sightings of a workflow run/attempt create one incident; the current
attempt must still be failed. Delivery retries do not repeat the PR review.
`problem_handoffs` in status exposes queued/blocked/delivered/recovered handoffs.
Current routing leads to a no-tools diagnosis Agent, not an automatic repairer;
missing logs remain an explicit evidence gap. Source-observed passing CI on the
same head can close the incident, while model completion alone cannot.

### 中台托管周期

使用 `scheduler.py --platform-managed` 时，本地 interval 参数不决定运行时间。管理员在中台工作台「周期任务」设置周期与启停，业务进程通过专用 `AGENT_SCHEDULE_API_KEY`（仅 `schedules:execute` 权限）领取到期任务。调度身份仍绑定应用、业务租户和用户。本地仅保存已登记 job key 到固定业务命令的映射，不接受中台传入任意脚本或 URL。

中台使用数据库时间、持久回执与执行租约。每个任务不重叠，执行期间续租，完成后按完成时间加间隔计算下一次；停机恢复不会补跑所有错过的周期。领取与完成回执支持幂等重试。进程退出、任务超时或失联可能发生外部操作时，不盲目重派，需核对业务台账后恢复周期；管理页保留核对说明。运行明细保存七天，每应用最多 100000 条；到达上限后停止新派发。旧本地模式保留兼容，但启用中台托管后不自动退回旧模式。

### 跨平台执行器

标准部署入口为 [Docker Compose／Linux systemd](deploy/README.md)。run_executor.py 强制使用中台托管调度，并要求显式应用、调度和 GitHub 凭据；不依赖 macOS 或宿主钥匙串。上文 launchd 操作仅描述旧本机部署，不再作为推荐部署方式。迁移时应同时搬迁队列与回执，停用旧服务，避免两套执行器并行。

Resource snapshot dependency retries preserve the original operation key/body, receipts,
frozen capability, plan and source versions. In ResourceSnapshotsController, the
platform maps GitResourceProvider local cache/commit/object read failures to HTTP
422 `RESOURCE_VERSION_OR_CONTENT_UNAVAILABLE`; it reads local objects without fetching.
Only that code at POST `/api/v1/resource-snapshots`, with a syntactically valid
source ID, full immutable SHA and Git paths, becomes `SOURCE_CONTENT_UNAVAILABLE`.
Invalid versions/paths and other 4xx snapshot rejections (including
`INVALID_RESOURCE_SNAPSHOT`, `RESOURCE_SOURCE_NOT_FOUND`, `RESOURCE_SOURCE_REVOKED`,
permission/policy errors and `RESOURCE_SNAPSHOT_TOO_LARGE`) remain permanent;
401 authentication failures retain the shared scheduler failure path. The legacy
422 code also conflates content budgets/encoding failures with missing objects;
these otherwise valid requests receive the same bounded dependency budget.
`RESOURCE_PREPARATION_UNAVAILABLE` (503) and `RESOURCE_SOURCE_UNAVAILABLE` (503)
retain the existing shared outage handling; they are not proof of missing objects.

Dependency failures have a separate append-only `event_source_content_attempts`
ledger (platform code, time and dependency attempt). They preserve, without
incrementing or resetting, the generic `event_processing.attempts` failure count.
Retry delays are 30s, 60s, 120s, etc., capped at one hour; the twelfth failed
dependency attempt quarantines with `SOURCE_CONTENT_UNAVAILABLE`. Success clears
the processing wait but retains the ledger; explicit `resume-processing` starts
a fresh bounded retry episode without deleting that evidence. Retries do not
repair or synchronize platform caches: the requested objects must become readable
in the platform's configured cache. Existing historical quarantines are not
automatically resumed by this change.

Verified closed sources settle outstanding selected events as `SUPERSEDED` before
returning `SOURCE_CLOSED`, including snapshots arriving after archival. Input,
Task, report and snapshot identities remain in history. A fresh GitHub-collected
open snapshot updates the cached lifecycle to open (retaining archived_at), even
if its evidence matches an older superseded open snapshot, so it can resume the
WorkItem. HUMAN/OPERATOR commands do not themselves override verified closure.

To replace a stale pinned OPERATOR request after an explicit operator decision,
stop the executor and pause schedules, then run:

```sh
python3 triage.py --db /data/inbox.sqlite --env-file /config/adapter-env.json supersede-operator-request --event-id 560 --reason 'Review the current head instead of the stale pinned request'
```

Only PENDING, quarantined OPERATOR requests with no execution evidence or dispatch
intent qualify. An existing input must be verified PENDING, with no execution,
through the bound, scoped WorkItem GET API. The command retains the immutable
payload, input, quarantine, plans and receipts, and records the reason and time in
`operator_supersessions`. Repeating the same decision is idempotent; a different
reason is rejected. It does not dispatch work. Collect current evidence afterwards
and use `process --coalesce-pending` to select the fresh GitHub snapshot; use the
existing `reanalyze` command after collection when an explicit new analysis is
needed. Historical superseded OPERATOR commands no longer shadow newer events.

### GitHub 采集响应完整性

配置 `latest_items=N` 时，更新列表直接请求 `per_page=N`，不再先取 100 条后仅处理前 N 条；完整列表模式仍遵守原分页和范围契约。HTTP 200 不代表正文完整：已知 Content-Length 未读全视作传输失败，JSON 解码失败不会作为采集证据。GET 最多重试一次并重建连接；POST 等写请求不因正文损坏或网络异常自动重发。永久损坏仍显式报错，不补括号、不接受部分 JSON，也不把失败解释为“无贡献”。

GitHub 审阅处于 SUBMITTING 时先按完整正文、commit SHA、作者和 review 状态只读查找。查不到不等于从未提交；平台已 STARTED 的操作保持待对账，不直接再次 POST。
