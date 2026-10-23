# 多节点音频存储

音频通过 `AudioStorage` 保存，数据库可靠事件只保存内容 SHA-256、字节数和 `<sha256>.pcm` 引用。当前提供本地 / 共享卷 `local` 与私有 S3 `s3` 两种后端。默认保持 local，现有数据库迁移和事件格式不变。

## S3 配置

```sh
AGENT_AUDIO_STORAGE_BACKEND=s3
AGENT_AUDIO_STORAGE_BUCKET=your-private-audio-bucket
AGENT_AUDIO_STORAGE_REGION=us-east-1
AGENT_AUDIO_STORAGE_PREFIX=production/stream-agent/audio/
# AWS S3 留空；兼容服务填写 HTTPS 根地址，不带凭据、查询串或路径。
AGENT_AUDIO_STORAGE_ENDPOINT=
AGENT_AUDIO_STORAGE_PATH_STYLE=false
```

所有 Worker / Runtime 必须使用同一个 bucket、prefix 和 region。Gateway 共用配置，但不向浏览器暴露对象地址或凭据。兼容服务可显式开启 path-style。HTTP 仅允许 loopback 测试端点；私有 CA 通过受控 JVM trust store 配置，不关闭 TLS 验证。

使用 AWS SDK 默认凭据链，包含进程环境、受控共享配置、容器 / 实例角色和 Web Identity；已包含 STS 模块。建议在目标环境注入工作负载角色或短期凭据，应用配置不接受 access key / secret 字段，不把凭据写入命令行或仓库。交互式 AWS SSO profile 所需的额外 SDK 模块未包含。凭据源自己的网络访问与轮换也需在目标环境验收。

两套 Compose 已透传上述参数，以及可选的 `AWS_ACCESS_KEY_ID`、`AWS_SECRET_ACCESS_KEY`、`AWS_SESSION_TOKEN`。凭据文件或 Web Identity token 挂载须由部署覆盖配置提供。Kubernetes 默认仍使用共享卷；`kubectl kustomize deploy/kubernetes-s3` 提供无音频 PVC 的 S3 清单，在使用前修改 bucket / region / prefix，并通过目标集群的 ServiceAccount / 工作负载身份机制注入角色。该示例不会创建 bucket 或 IAM 角色。

每个环境使用独立 bucket 或独立 prefix。应用不申请公开 ACL，不生成预签名 URL，不创建或删除 bucket。Worker 至少需要目标 prefix 的 `s3:PutObject` 和 `s3:GetObject`；Runtime 只需 `s3:GetObject`。读回验证需要 Worker 也有读权限。配置 bucket 私有访问、静态加密及目标保留策略；应用不提供租户直接访问 S3 的入口，用户仍通过 Session 所有者和当前权限检查读取音频。相同内容在同一部署 prefix 下共享对象。

## 写入、读取与故障

使用 AWS SDK 2.x 的签名请求。写入带 `If-None-Match: *` 和 SHA-256 checksum，不覆盖已有对象；成功写入或返回 412 后都读取实际内容并核对长度和哈希，才返回可持久化的事件引用。409 冲突、403、其他上传失败或读回失败均令本次操作失败，不发布悬空引用，不回落到某一节点本地盘。

下载前严格校验引用格式和事件字节数；响应 Content-Length 必须匹配，最多读取预期长度加一个字节，再核对 SHA-256。失败响应使用固定错误，不透出远端正文、endpoint 或 SDK 凭据诊断。对象不存在或损坏时不推进该音频的交付游标，仍遵守原重放协议。慢下载超过授权检查点期限时，已下载的一片音频进入原有有界响应队列，取得新检查点后才交付，避免反复下载；读取期间撤权会丢弃队列，后续控制消息不能提前刷新它。待发片段开始使用新的 ACK 等待窗口，避免空闲后的首次慢下载被旧计时器误关。

| 环境参数 | 默认值与范围 |
|---|---|
| `AGENT_AUDIO_STORAGE_MAX_CONCURRENT` | 16，每进程 1–256 个并发存储操作，满额立即拒绝，不无限排队 |
| `AGENT_AUDIO_STORAGE_MAX_BLOB_BYTES` | 4194304，单片 4800–16777216 字节 |
| `AGENT_AUDIO_STORAGE_CALL_TIMEOUT_MS` | 5000，单次 SDK 请求包含重试的总期限，100–60000 毫秒 |
| `AGENT_AUDIO_STORAGE_ATTEMPT_TIMEOUT_MS` | 2000，每次尝试 50 毫秒起，必须小于请求总期限 |
| `AGENT_AUDIO_STORAGE_CONNECT_TIMEOUT_MS` | 1000，连接和连接池等待，10 毫秒起且不大于尝试期限 |

每次 SDK 调用最多重试一次，下载使用自定义有界 ResponseTransformer，响应体读取包含在 SDK 调用期限中。一次外置操作包含上传和读回两个调用，并非整个外置操作只用一次请求期限。长历史的首次重放还需结合目标 S3 延迟核算客户端连接 / ready 期限，不能只看单个对象请求期限。每个进程的并发上限会随副本数相加，应同时核算 Worker 执行并发与 Runtime 维护并发。默认凭据链的身份源访问不在存储网络压力验收范围内。

S3 后端提供 `agent.audio.storage.active`，以及按固定 operation=put/get、outcome=success/failure/rejected 分类的 `agent.audio.storage.requests` 和 `agent.audio.storage.duration`。put 指外置完整操作，包含读回校验；不以 bucket、对象名、用户或 Session 作为指标标签。local 后端不生成这些 S3 指标。

## 迁移、保留与恢复边界

已有 local 数据可通过离线 [audio-transfer.sh](../scripts/audio-transfer.sh) 迁移；没有在线双读或自动配置切换。工具使用匹配版本的 MySQL、Java 21 和 POSIX 文件系统，不启动应用、Worker、模型或工具服务。所有源文件和数据库事实保持原值，S3 写入仍为不可覆盖的条件写入。

先 drain 并停止所有 Gateway / Runtime / Worker、管理写入、迁移和音频 GC，保持停写直至完成切换或后续备份。读锁会阻止遗漏的数据库写者，但不能锁住文件系统或 S3 写者，不能据此实现在线迁移。

复制数据库连接模板 [connection.properties.example](../deploy/recovery/connection.properties.example) 和对象存储模板 [audio-storage.properties.example](../deploy/recovery/audio-storage.properties.example) 到仓库外的私有目录，文件设为 0600。S3 文件只包含 namespace、endpoint 和限制，凭据继续由 AWS 默认链提供。报告父目录必须属于操作者且无组 / 其他用户权限；报告不得放在音频源目录内。

```sh
JAVA_HOME=/path/to/jdk-21 scripts/audio-transfer.sh plan-upload \
  --connection-file /private/mysql.properties --storage-file /private/s3.properties \
  --writers-stopped true --audio-dir /durable/audio --report /private/plan.json

JAVA_HOME=/path/to/jdk-21 scripts/audio-transfer.sh upload \
  --connection-file /private/mysql.properties --storage-file /private/s3.properties \
  --writers-stopped true --audio-dir /durable/audio --report /private/upload.json
```

plan-upload 验证本地文件与数据库引用，不联系 S3，报告状态仅为 planned。upload 重新验证并复制所有哈希命名文件，包括未被数据库引用的对象；每个对象读回校验。临时 pending 文件不复制，其余异常文件、符号链接、缺失 / 损坏对象及不一致事件拒绝操作。数据库输出序号、高水位及事件身份也会校验。上传后再次扫描本地目录，发现变更不签发成功回执。

报告包含对象清单、去重引用数、总字节、数据库 / schema 版本、目标存储 namespace、引用及全量对象清单摘要。stdout 仅含精简回执及报告 SHA-256；详细报告为新建 0600 文件，不覆盖原路径。应要求命令退出 0、状态 verified、报告 SHA-256 与回执一致，并复核计划与执行报告的 inventorySha256 / referencesSha256 及目标 namespace。计划不锁定两次命令之间的状态，因此全程停写是前提。工具不会替操作者切换应用配置，也不证明云 IAM、TLS 或性能验收已通过。

失败可能留下已验证的部分 S3 对象；重试 upload 会校验并复用，不能覆盖损坏的同名对象。源目录和数据库不删除，目标端损坏对象需按运维流程调查处理。修改 bucket / prefix 前仍需执行迁移，不能只修改配置。

### 按引用导出及加密备份

```sh
JAVA_HOME=/path/to/jdk-21 scripts/audio-transfer.sh export \
  --connection-file /private/mysql.properties --storage-file /private/s3.properties \
  --writers-stopped true --audio-dir /private/new-audio-export --report /private/export.json
```

export 只读取数据库可靠事件所引用的去重对象，无需 ListBucket / DeleteObject 权限，不扫描 S3 孤儿对象、版本历史或桶元数据。目标目录必须不存在，新目录 0700、文件 0600；逐对象核对长度 / 哈希，全部完成后再校验本地文件并发布报告。失败目录保留为未完成尝试，不产生成功回执，不可当作完整导出；重试须用新目录。

在整个维护窗口始终停止全部写入和 GC 的前提下，verified 导出目录可以作为 [database-recovery.sh](database-recovery.md) 的 --audio-dir 进行现有 age 加密备份和隔离恢复。本机已验证该组合。两条命令分别持有数据库读锁，之间不会自动维持跨命令锁，也不自动切换生产；恢复库仍保持隔离。它不是在线联合快照、PITR、桶版本备份或生产恢复启用流程，不能把空本地目录作为 S3 快照。

### 工作量限制

每次默认总量 64 GiB、最多 100000 个去重对象，max-bytes 可调至 64 TiB，max-objects 不超过 100000；单对象受 storage 文件 maxBlobBytes 限制。默认 timeout-seconds 为 1800，允许 1–21600，在数据库事件扫描、每个对象和最终发布前后检查。单次 JDBC 网络读写超时 30 秒，单个 S3 调用使用文件配置的 SDK 期限；总任务期限不抢占正在执行的 I/O，过期后不能生成成功回执。达到数量 / 大小限制必须停止，不会静默截断；更大历史规模及维护窗口仍需后续分批工具和目标环境验收。

已有[停写窗口下的音频孤儿回收](audio-gc.md)：计划绑定当前数据库引用和完整存储清单，全部候选先复制到私有隔离目录，再移出活动存储；不自动销毁隔离副本或 S3 历史版本。数据库写入失败、执行被 fencing 或上传后进程崩溃可能留下未引用对象，可在满足独占存储和历史备份保留前提后使用此工具。按创建时间直接清空整个 prefix 会破坏仍被历史事件引用的音频。bucket 的版本、生命周期和复制策略不能替代数据库引用及保留语义。

## 验证范围

自动测试使用真实 AWS SDK 与本机 HTTP 协议 fixture，覆盖签名请求、条件写和 checksum、两个独立客户端复用对象、篡改 / 缺失 / 权限失败、响应长度和字节预算、慢响应期限与并发额度。端到端测试启动实际应用，覆盖 Worker 上传、数据库仅保存引用、Runtime 经 WebSocket 重放两次，以及上传拒绝后任务失败且没有悬空音频事件。

该 fixture 不等于 AWS / 其他厂商兼容性、IAM 隔离、跨主机吞吐、真实 TLS 或对象联合恢复验收。目标服务必须支持所用条件写入、SHA-256 checksum 以及成功写入后的立即读取。协议依据参照 AWS 官方的[校验和](https://docs.aws.amazon.com/sdk-for-java/latest/developer-guide/s3-checksums.html)、[条件写入](https://docs.aws.amazon.com/AmazonS3/latest/userguide/conditional-writes.html)与[调用超时](https://docs.aws.amazon.com/sdk-for-java/latest/developer-guide/timeouts.html)说明。

### 同时启用 Kubernetes SCIM

联合覆盖 `deploy/kubernetes-s3-scim` 基于 S3 清单并引入共享 SCIM 组件，同时移除本地音频卷、挂载三个应用角色的 `agent-scim` 配置 Secret，添加同步入口。先完成本页的真实 bucket / region、访问身份配置和[同步 Secret 准备](scim-provisioning.md#kubernetes-可选入口与配置挂载)，再渲染审阅并应用此联合覆盖。它不自动搬迁既有音频，也不创建凭据或验证云服务权限；不要对已有本地音频数据直接切换后端。
