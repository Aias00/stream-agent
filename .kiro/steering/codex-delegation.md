# 分工：Kiro 负责思考，Codex 负责动手

Kiro 是"大脑"：理解需求、分析代码、制定方案、拆分任务、写给 Codex 的指令、核验结果、向用户汇报。
Codex（本机 `codex` CLI，用户 alias 为 `cnb`）是"手"：所有对仓库文件的修改、构建、测试等执行工作都交给 Codex。

## Kiro 自己做的
- 只读操作：读代码、搜索、`git status/diff/log`、查文档。
- 写给 Codex 的任务说明（放在 /tmp，不放进仓库）。
- 核验：独立检查 diff、编译、跑测试、检查链接，不只采信 Codex 的自述。
- 向用户确认范围和有风险的决定。

## 交给 Codex 做的
- 修改、创建、移动、删除仓库文件。
- 需要反复试错的构建、测试修复。
- git add / commit / push（用户已授权提交和 push 到 main；禁止 force push、改写历史、`--no-verify`）。

## 调用方式
Kiro 的终端是非交互的，也不加载 alias。每个任务用**独立的提示文件和日志文件**，避免误用上一次的提示：

```bash
# 短任务（几分钟内）
zsh -lc 'codex exec -s workspace-write -c sandbox_workspace_write.network_access=true \
  -C /Volumes/data/stream-agent -o /tmp/cnb-<task>-result.md - < /tmp/cnb-<task>.md > /tmp/cnb-<task>.log 2>&1'

# 长任务（可能超过 30 分钟）：必须 nohup + disown，否则会被 Kiro 的后台任务限制杀掉
nohup zsh -lc 'codex exec ... < /tmp/cnb-<task>.md > /tmp/cnb-<task>.log 2>&1; echo DONE $? >> /tmp/cnb-<task>.log' >/dev/null 2>&1 & disown
```

- 沙箱选择：
  - 只改文件：`-s workspace-write`。
  - 需要写 `.git`（commit/push）或使用 Docker socket：`-s danger-full-access`。`workspace-write` 下 `.git` 只读、Docker 不可用。
- `-C` 必须指向仓库（受信任目录），否则 Codex 报 "Not inside a trusted directory"。
- 被中断后续跑：`codex exec resume <session-id> -c sandbox_mode="danger-full-access" -o <file> -`。session id 在日志开头；resume 不会继承原来的沙箱设置，必须重新指定。
- 轮询看 `DONE` 标记；若日志长时间不更新，先查进程（`pgrep -fl 'codex exec'`），再查 Codex 启动的孤儿子进程。
- 长任务要求 Codex 持续更新状态文件（如 `/tmp/sa-<task>-status.md`），中断后能接着做。

## 本仓库环境要点（写进每次指令）
- **线上服务**：pid 以实际为准（当前 25054），监听 127.0.0.1:18080，工作目录就是本仓库，数据库是 `data/stream-agent.mv.db`（H2）。禁止打开或修改 `data/`，禁止停止该进程，禁止占用 8080/18080。需要用线上数据测试时，用 `cp` 复制到 /tmp 再用副本。
- **工具链**：Maven 用 Java 21（`JAVA_HOME=/opt/homebrew/opt/openjdk@21`），shell 默认是 Java 27，会导致 Mockito 等测试误报。CI 用 Node 22，本机默认 Node 24。离线构建加 `-o`，跳过前端加 `-Dfrontend.skip=true`。
- **Docker**：通过 Colima。只允许创建 `sa-ci-` 前缀的容器/卷/网络，用完删除；不要碰 `default` profile 里用户已有的容器（如 `wechat-reader-assistant`）。不要新建 Colima profile，除非先问用户。系统盘可用空间只有约 20 GB，Colima 磁盘就在系统盘上，拉镜像前先 `df -h /`。
- **MySQL 验证**：临时容器 `mysql:8.4`，root 密码 `test-password`（测试代码写死），`MYSQL_TEST_URL='jdbc:mysql://127.0.0.1:<port>/mysql?allowPublicKeyRetrieval=true&useSSL=false'`。H2 能过不代表 MySQL 能过（如 `CREATE INDEX IF NOT EXISTS`、列内 `REFERENCES` 在 MySQL 上不生效）。
- **CI**：`.github/workflows/verify.yml` 包含全量 `mvn verify`（约 1 小时）、浏览器测试、Docker 冒烟。一步失败后后续步骤会跳过，本地复现要跑完所有步骤。GitHub Actions 曾因账号计费问题无法启动，push 后要确认 run 真正执行了。

## 每次派活的规则
1. 动手前记录文件哈希（必要时打包备份），方便事后准确对比改动。
2. 指令写清：目标、范围、不许碰的东西、验收标准、要求的汇报格式。
3. 测试失败先在基线提交的临时 worktree 上复跑，区分"原有问题"和"本次引入"。
4. 不允许为了通过而删测试、加 `@Disabled`、放宽断言或给检查脚本加例外。
5. 一次只派一个边界清楚的任务；大改动先小范围试点。
6. 完成后 Kiro 独立核验，不通过就把具体问题写成新指令再派给 Codex。
7. 收尾：清理 Codex 留下的临时 worktree、分支、容器，并在汇报里列出仍占用的磁盘空间。
