# Docker 本地部署

单机快速启动只需要 Docker Desktop，或已启动的 Docker Engine 和 Docker Compose v2（需支持 `up --wait`）。Java 21 和 Maven 在多阶段镜像构建中运行，浏览器代码由应用直接提供；宿主机无需安装 Java、Maven 或 Node.js。镜像支持 Linux amd64 / arm64，Apple Silicon 不需要指定 `platform: linux/amd64`。

## 启动

```bash
git clone https://github.com/Aias00/stream-agent.git
cd stream-agent
docker compose up -d --build --wait
```

访问 <http://127.0.0.1:8080/>。默认模型为 `fake`，无需 API Key，也无需单独启动 Redis、Kafka 或 MySQL。根目录的 `compose.yml` 启动一个 `all` 角色容器，包含 Gateway、Runtime、Worker 和内部 gRPC。H2 数据库和音频位于容器 `/app/data`，使用 Docker 命名卷持久化。

容器内 HTTP 监听 `0.0.0.0:8080`，宿主机默认只发布 `127.0.0.1:8080`。管理端口 8081 和内部 gRPC 9090 不发布到宿主机。健康检查访问容器本地 8081 的 readiness，`--wait` 会等待应用就绪。

```bash
# 检查状态与日志
docker compose ps
docker compose logs -f app

# 更新本地源码后重新构建、启动；命名卷保持不变
git pull
docker compose up -d --build --wait

# 停止并移除容器，保留数据库和音频卷
docker compose down
```

端口被占用时：

```bash
AGENT_HTTP_PORT=18080 docker compose up -d --build --wait
```

此时访问 `http://127.0.0.1:18080/`。可以在 `.env` 中保存 `AGENT_HTTP_PORT=18080`，使后续命令使用同一端口。浏览器按 Origin 保存会话凭据和待发消息；改变访问地址或端口后不会自动迁移原 Origin 的本地历史，保留原浏览器数据可以继续恢复原会话。

## 使用真实文字模型

首次配置时，将 `.env.example` 复制为 `.env`；已有 `.env` 时直接编辑。至少填写：

```dotenv
AGENT_MODELS_MODE=compatible
AGENT_MODELS_BASE_URL=https://your-provider.example/v1
AGENT_MODELS_API_KEY=replace-with-your-key
AGENT_MODELS_CHAT_MODEL=your-model-name
AGENT_MODELS_TTS_ENABLED=false
```

再执行：

```bash
docker compose up -d --build --wait
```

Compose 从 `.env` 读取这些变量并在容器创建时传入，修改环境变量后 `restart` 不会更新容器配置，应重新运行 `up`。`.env` 和密钥文件不进入镜像构建上下文。

Base URL 使用供应商要求的 API 前缀，不包含 `/chat/completions`。纯文字不需要配置 ASR 或 TTS。macOS / Windows Docker Desktop 访问宿主机上的兼容模型服务时，用 `http://host.docker.internal:<模型端口>/v1`，容器内的 `127.0.0.1` 指向容器自身。

根 Compose 显式传入模型模式、Base URL、API Key、聊天 / ASR / TTS 模型、音色和 TTS 开关。Redis、Kafka、工具和沙箱保持关闭，使用文件 H2；它不会自动注入 `.env` 里的全部高级选项。需要多实例、MySQL、Redis 或外部工具时，使用 [分布式部署](distributed-deployment.md) 中的配置。

## 只使用 Docker CLI

也可以不使用 Compose，直接构建和运行：

```bash
docker build -t stream-agent:local .
docker run -d --name stream-agent --restart unless-stopped \
  -p 127.0.0.1:8080:8080 \
  --mount type=volume,source=stream-agent-data,target=/app/data \
  stream-agent:local
```

同样访问 `http://127.0.0.1:8080/`，默认使用模拟模型，Docker 自动创建命名卷。容器自身已配置 HTTP 监听和 8081 readiness 健康检查。直接 `docker run` 不会自动读取 `.env`；使用真实模型时在镜像名称前加 `--env-file .env`，并确认其中的网络地址是从容器内可访问的地址。

## 数据持久化与备份

容器以 UID/GID 10001 运行，Docker 新建命名卷时继承镜像 `/app/data` 的目录权限。默认使用命名卷，无需手动创建宿主机目录或执行 `chmod`。该 H2 配置用于单实例，不要扩容 `app` 副本。

普通 `down`、`restart`、镜像重建均保留命名卷；`docker compose down -v` 会删除该项目的数据库和音频，应仅在需要清空本地数据时使用。

离线备份数据库和音频，先停止应用以确保 H2 文件一致：

```bash
docker compose stop app
docker compose cp app:/app/data ../stream-agent-backup
docker compose start app
```

将备份放到仓库目录以外。使用固定的 Compose 项目名和工作目录，以继续复用同一命名卷；换目录或使用不同的 `-p` 项目名会创建独立的卷。

## 验证

CI 从源码构建 `runtime` 镜像，并通过 `scripts/smoke-docker-local.mjs` 验证单容器健康、非 root 用户及数据卷写入、真实 WebSocket 文字完成，以及容器重启 / 移除重建后使用同一 Session 恢复任务与继续提交。该脚本需要 Node.js 22，仅用于验收，不是用户启动依赖。

既有 `packaged` 和 `sandbox-worker` 构建目标保留，供分布式 CI 复用已验证 jar 和专用沙箱 Worker 使用。

代码 `929da7167dc6f4d20443e37fb3e50b883046dce2` 的 [Docker 单机 CI](https://github.com/Aias00/stream-agent/actions/runs/39548829282/job/119053096093) 已通过上述完整验收。该实测来自 Linux amd64 Runner；当前本机环境未安装 Docker，没有将静态配置检查算作本机容器运行证据。
