# Docker 本地部署

本机需要 Docker Desktop，或已启动的 Docker Engine + Docker Compose v2（支持 `up --wait`）。Node 在独立构建阶段生成 React / assistant-ui 页面，Maven 将页面打进 Java JAR，最终容器只运行 JRE 并提供页面；宿主机无需安装 Java、Maven、Node.js 或中间件。镜像支持 Linux amd64 / arm64，Apple Silicon 无需强制使用 amd64。四个常驻容器的内存限额合计约 2.75 GiB，建议为 Docker 分配至少 4 GiB，首次构建还需要额外空间与内存。

## 一条命令启动

```bash
git clone https://github.com/Aias00/stream-agent.git
cd stream-agent
docker compose up -d --build --wait --wait-timeout 300
```

访问 <http://127.0.0.1:8080/>。模型默认 `fake`，无需 API Key；中间件均为实际服务，应用已启用对应连接。

| 服务 | 镜像 / 角色 | 用途 | 持久卷 |
|---|---|---|---|
| `app` | 源码构建，`all` 角色 | Gateway、Runtime、Worker、内部 gRPC | `agent-data:/app/data`，音频与旧 H2 文件 |
| `mysql` | `mysql:8.4` | Session、任务、可靠输出、Outbox、RAG / Memory | `mysql-data:/var/lib/mysql` |
| `redis` | `redis:7.4` | Redis Streams 输出重放缓存，启用 AOF | `redis-data:/data` |
| `kafka` | `apache/kafka:3.9.1` | 单节点 KRaft，接收 Outbox 业务事件 | `kafka-data:/var/lib/kafka/data` |
| `kafka-init` | 同 Kafka 镜像，一次性任务 | 幂等创建 `agent.session.events.v1` topic，成功后退出 | 无 |

应用等待 MySQL / Redis 健康、Kafka 健康并创建 topic 后启动。`--wait` 再等待应用 readiness；`kafka-init` 的正常状态为 `Exited (0)`。Kafka 的内部地址为 `kafka:9092`，topic 为 1 分区、1 副本，日志保留 24 小时。Redis AOF 每秒刷盘；Redis 缓存和 Kafka 日志均不能代替 MySQL 中的可靠输出。Redis 缺失或停机时回源 MySQL；Kafka 投递失败保留 Outbox，收到 Broker ACK 后才标记完成。

仅发布应用 `127.0.0.1:8080`。MySQL 3306、Redis 6379、Kafka 9092 / 9093、内部 gRPC 9090 和管理 8081 不发布到宿主机。容器内通过服务名通信；应用以 UID/GID 10001 运行，命名卷自动继承所需目录权限。当前是一台机器、一个应用实例的开发配置，多实例配置见 [分布式部署](distributed-deployment.md)。

```bash
# 包含已退出的 kafka-init
docker compose ps -a
docker compose logs -f app mysql redis kafka

# 更新源码后构建并启动；保留原命名卷
git pull
docker compose up -d --build --wait --wait-timeout 300

# 停止并移除容器，保留所有数据卷
docker compose down
```

端口冲突时使用 `AGENT_HTTP_PORT=18080 docker compose up -d --build --wait --wait-timeout 300`，随后打开 `http://127.0.0.1:18080/`。可将 `AGENT_HTTP_PORT=18080` 保存到 `.env`。浏览器按 Origin 保存会话凭据和待发消息，切换地址或端口会使用独立的本地会话，原数据仍保留。

## 配置模型和中间件

首次可复制 `.env.example` 为 `.env`；已有 `.env` 时直接编辑。真实文字模型至少需要：

```dotenv
AGENT_MODELS_MODE=compatible
AGENT_MODELS_BASE_URL=https://your-provider.example/v1
AGENT_MODELS_API_KEY=replace-with-your-key
AGENT_MODELS_CHAT_MODEL=your-model-name
AGENT_MODELS_TTS_ENABLED=false
```

再运行相同的 `docker compose up -d --build --wait --wait-timeout 300`。环境变量在创建容器时传入，仅执行 `restart` 不会应用修改。`.env` 和密钥文件已排除出镜像构建上下文。

Base URL 使用供应商要求的 API 前缀，不包含 `/chat/completions`。纯文字无需 ASR / TTS。macOS / Windows Docker Desktop 访问宿主模型服务时，用 `http://host.docker.internal:<端口>/v1`；容器的 `127.0.0.1` 指向容器自身。

Compose 显式传入模型配置、数据库覆盖值、Redis 密码 / 前缀、Kafka topic、管理后台、JWT / JWKS、租户配额以及工具开关 / 允许列表 / 调用和重试上限；不会自动传入 `.env` 的全部高级选项。工具默认关闭，可按部署允许列表启用；Sandbox 在该默认栈保持关闭。`.env.example` 中 Redis / Kafka 的 `false` 和 localhost 地址用于裸 Java 启动；根 Compose 固定启用容器网络中的 Redis / Kafka，不受这两个裸 Java 开关影响。

管理后台 `/admin/` 默认关闭。使用时在本机生成至少 32 字节的私有 `AGENT_ADMIN_KEY`，设置 `AGENT_ADMIN_CONSOLE_ENABLED=true` 并重建应用。HTTPS 保留 `AGENT_ADMIN_COOKIE_SECURE=true`，准确配置 `AGENT_ADMIN_PUBLIC_ORIGIN`；本机 HTTP 开发需显式设为 false。用户权限与配额变更还要求启用可信 JWT 认证，不存在可直接使用的默认管理员密码。详见[管理后台首次启用](admin-console.md#首次启用)。

| 变量 | Compose 默认值 / 用途 |
|---|---|
| `AGENT_DB_URL` | `jdbc:mysql://mysql:3306/stream_agent?allowPublicKeyRetrieval=true&sslMode=DISABLED` |
| `AGENT_DB_USER` | `stream_agent` |
| `AGENT_DB_PASSWORD` | `stream-agent-local-db`，同时用于初始化 MySQL 应用用户 |
| `MYSQL_ROOT_PASSWORD` | `stream-agent-local-root` |
| `AGENT_REDIS_PASSWORD` | `stream-agent-local-redis`，未设置或为空时使用此默认值 |
| `AGENT_REDIS_PREFIX` | `stream-agent` |
| `AGENT_KAFKA_TOPIC` | `agent.session.events.v1`，应用与初始化任务共用 |

这些默认密码仅用于本地开发。需要自定义时，在首次启动前写入 `.env`。MySQL 的初始化账号 / 密码变量只在空数据卷首次启动时生效，已有卷修改密码还需在数据库中变更用户，不能只改 `.env`。MySQL 默认建库和建用户均为 `stream_agent`；覆盖数据库 URL / 用户时，目标数据库及权限需自行准备。Kafka 使用容器网络中的 PLAINTEXT 单节点配置。

## 旧 H2 数据与回退

此前的根 Compose 把 H2 放在 `agent-data` 中。本次默认切到 MySQL，会创建独立数据库，**不会自动迁移旧 H2 历史**，原 `agent-data` 继续挂载并保留。裸 Java 的 `./data` 也不会自动导入容器。

如果同一浏览器入口仍保存旧 H2 的会话凭据，新 MySQL 中没有该会话，会恢复失败。可以换一个 HTTP 端口或浏览器配置文件试用新数据库，并保留旧 Origin 的凭据；无需清空旧浏览器数据。

要读取原 Compose H2 历史，在 `.env` 设置以下值，并保持原项目名、数据卷及浏览器入口：

```dotenv
AGENT_DB_URL=jdbc:h2:file:/app/data/stream-agent;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_ON_EXIT=FALSE;WRITE_DELAY=0;MAX_COMPACT_TIME=60000
AGENT_DB_USER=sa
AGENT_DB_PASSWORD=
```

执行 `docker compose up -d --build --wait --wait-timeout 300` 重建应用。此时中间件仍启动，Redis / Kafka 仍启用，数据库回到旧 H2 文件。删除这三个数据库覆盖项后再运行 `up`，即可切回原 MySQL 卷。两套数据库各自保留自己的历史；不要同时启动两个应用实例访问同一 H2 文件。

## 数据保留与备份

企业化的同版 MySQL / 本地音频备份与新库隔离恢复见[加密恢复工具](database-recovery.md)。以下手工示例仅适用于受控本地演示，输出含敏感数据，不提供加密、内容校验或恢复审批。

普通 `down`、`restart`、镜像重建保留命名卷；`docker compose down -v` 会删除该项目的数据库、缓存、Kafka 日志和音频，只在有意清空本地数据时使用。卷名包含 Compose 项目前缀；保持同一工作目录 / `-p` 项目名才能复用原卷。

默认 MySQL 模式下，可停止应用后备份数据库和音频。以下输出目录位于仓库外，需此前不存在或为空：

```bash
mkdir -p ../stream-agent-backup
docker compose stop app
docker compose exec -T mysql sh -ec \
  'MYSQL_PWD="$MYSQL_PASSWORD" exec mysqldump --user="$MYSQL_USER" --single-transaction --no-tablespaces --set-gtid-purged=OFF "$MYSQL_DATABASE"' \
  > ../stream-agent-backup/mysql.sql
docker compose cp app:/app/data ../stream-agent-backup/app-data
docker compose start app
```

确认 dump 命令成功后再使用备份。若回退到 H2，只需在停止应用后备份 `/app/data`，保持数据库文件一致。Redis 为可重建缓存；Kafka 历史供外部消费者使用，保留期内的消息通过其命名卷延续。

## 只运行一个应用容器

只使用 Docker CLI 时，可以选择轻量 H2 模式。这条命令只启动应用，Redis / Kafka 不启用；完整中间件栈使用上面的 Compose：

```bash
docker build -t stream-agent:local .
docker run -d --name stream-agent --restart unless-stopped \
  -p 127.0.0.1:8080:8080 \
  --mount type=volume,source=stream-agent-data,target=/app/data \
  stream-agent:local
```

该方式默认模拟模型、文件 H2、单实例。直接 `docker run` 不读取 `.env`；需真实模型时，在镜像名称前加 `--env-file .env`，并确认其中的数据库及模型网络地址从容器内可达。

## 自动化验证

CI 从源码构建 `runtime` 镜像，通过 `scripts/smoke-docker-local.mjs` 验证四个服务健康、应用非 root 与卷可写、真实 WebSocket / gRPC 文字任务、MySQL 实际记录、Redis Streams / AOF、Kafka 实际消费以及缓存停机回源。还会重启应用、移除并重建全栈，检查四个数据卷、完整事件重放和同会话下一条命令。脚本使用独立的随机项目名，结束时只清理其验收项目与卷；Node.js 22 仅为验收依赖。

既有 `packaged` 和 `sandbox-worker` 镜像目标保留。实测结果与平台边界见 [验收记录](validation.md#docker-单机快速启动验证)。

代码 `d9b5e930165d81bf8b13a1e7bd7832958a808f90` 的 [中间件容器 CI](https://github.com/Aias00/stream-agent/actions/runs/39551344613/job/119065563199) 已通过上述验收。实测平台为 Linux amd64；当前本机无 Docker 引擎，ARM64 本轮尚未做实际容器验收。
