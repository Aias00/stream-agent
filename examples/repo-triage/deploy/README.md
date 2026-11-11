# 业务执行器部署

周期、启停与回执由中台管理；这里的进程只领取任务和执行业务命令。标准运行方式为 Linux 容器，也可由 Linux systemd 托管。业务不调用 launchctl、不依赖 macOS 登录会话或钥匙串。

## Docker Compose

1. 准备私有 adapter-env.json：包含中台 HTTPS 地址、应用密钥、业务身份、专用 AGENT_SCHEDULE_API_KEY，以及显式的 GH_TOKEN 或 GITHUB_TOKEN。不要把凭据写进镜像或提交仓库。GitHub 操作仍受中台工具授权限制。
2. 复制 scheduler-args.example.json，按已发布版本及仓库调整参数。它只定义业务命令映射，不设置实际运行周期。
3. 准备持久数据目录，文件所有者须与容器的 UID/GID 一致。迁移已有业务时先暂停中台调度、排空活动执行并停止旧进程，再一致备份并迁移 SQLite 和相关文件。不要给同一份队列同时运行两套执行器。
4. 在本目录运行：

    export REPO_TRIAGE_ENV_FILE=/etc/repo-triage/adapter-env.json
    export REPO_TRIAGE_DATA_DIR=/srv/repo-triage
    export REPO_TRIAGE_ARGS_FILE=/etc/repo-triage/scheduler-args.json
    export REPO_TRIAGE_UID=10001
    export REPO_TRIAGE_GID=10001
    docker compose build
    docker compose run --rm --no-deps executor --check
    docker compose up -d
    docker compose logs --tail 50 executor

凭据文件需要可被该 UID 读取。Compose 的本地文件 secret 不保证调整源文件所有者；应在部署阶段正确设置权限。

--check 仅校验配置，不调用中台、GitHub 或启动任务。镜像使用非 root 用户，根文件系统只读，不挂载 Docker socket，数据写入 /data。系统信号直接传给 Python 进程，由它取消子进程并释放租约。任务未知效果仍需对账，不会因为容器重启而自动重复执行。

容器重启由 Docker 的 unless-stopped 策略负责。生产环境还需确保容器运行时随机器启动；这由部署平台管理，不要求任何特定宿主操作系统。

## Linux systemd

将业务 .py、配置契约 .json 和 web/ 资源部署到 /opt/repo-triage，准备 Python 3.10+、Git，以及 repo-triage 系统用户。将仓库 sdk/python/stream_agent 包部署到 /opt/stream-agent-sdk/stream_agent；服务模板通过 PYTHONPATH 加载共享 SDK。使用 repo-triage.service 模板；按实际部署的 Python 路径调整 ExecStart。配置位于 /etc/repo-triage，队列位于 /var/lib/repo-triage。

    sudo systemctl daemon-reload
    sudo systemctl enable --now repo-triage
    sudo systemctl status repo-triage
    journalctl -u repo-triage -f

GitHub 令牌显式放在私有环境配置中，不依赖 gh auth 的宿主凭据。审阅页面可使用相邻的 repo-triage-web.service 模板。

## 审阅页面容器

同一镜像也包含 web.py 和静态资源。页面与执行器必须使用同一个 Linux 文件系统中的数据卷。可覆盖入口为 python3 /app/web.py，指定 --host 0.0.0.0、队列路径、私有环境文件、登录配置和可信页面 Origin；对外仅发布所需端口并保留登录校验。不要让原生宿主进程与虚拟机中的容器跨文件系统共同写同一个 SQLite 文件。

## 运维边界

中台管理任务时间，容器或 systemd 管理进程存活。停止执行器不会删除中台配置或队列；恢复后只领取当前到期任务，不补跑所有遗漏的周期。数据卷、登录状态与源码缓存须单独备份。


### 连接与租约恢复

容器网络的 MTU 和 DNS 可通过 REPO_TRIAGE_NETWORK_MTU、REPO_TRIAGE_DNS_PRIMARY、REPO_TRIAGE_DNS_SECONDARY 配置；仅影响业务网络。默认 MTU 1280、DNS 1.1.1.1 / 8.8.8.8。使用内部域名的部署应选择其内部解析器。网络参数需要在实际部署环境验证，不能用调大租约掩盖连接故障。

调度请求使用独立的 10 秒请求超时；临时连接错误、429、502、503、504 在有效租约内有界重试。服务端返回剩余租约时间，消费者据此建立单调时钟截止时间，不依赖两端墙钟一致。独立检查线程在截止时间到达时取消子进程；权限拒绝不重试。领取重用原 nonce，完成回执重用同一操作身份。实际超出恢复窗口时仍保留 UNKNOWN 状态并对账，不盲目重跑。日志只记录 DNS / TLS / TIMEOUT / CONNECTION 阶段，不记录原始异常正文或凭据。

远程 HTTPS 中台可设置 AGENT_API_KEEP_ALIVE=true，启用按客户端实例、按线程隔离的持久连接，减少重复 TLS 握手。请求仍逐次携带自身的凭据与业务身份，不缓存授权或响应，不跟随重定向；连接断开或错误响应后丢弃该连接。POST 的重试仍由各接口的幂等协议决定，不因连接复用而自动重发业务写入。
