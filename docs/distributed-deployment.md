# 分布式部署与故障恢复

## 角色与共享状态

AGENT_ROLE 可选 all（默认本机一体化）、gateway、runtime、worker：

| 角色 | 职责 | 不承担的职责 |
|---|---|---|
| gateway | HTTP / WebSocket 接入、协议转换、gRPC 客户端 | 不执行任务，不启动 Runtime RPC 服务 |
| runtime | gRPC 会话连接、命令接受、可靠日志重放、ACK / epoch 校验 | 不调用模型，不启动任务 Worker |
| worker | 数据库领取任务、阶段执行、租约续期、Redis 投影、可选 Kafka Outbox | 不提供浏览器 WS 接口，不启动 RPC 服务 |

所有角色共享 MySQL，Redis 是可重建的输出缓存。分离角色拒绝使用独占文件 H2；测试专用的 H2 TCP 网络数据库也允许使用，但不作为生产部署建议。数据库迁移由 Flyway 的数据库锁协调，多个实例不能使用不同版本的迁移文件。

音频默认采用共享持久文件目录，也可显式启用[私有 S3 后端](audio-storage.md)。Compose 默认使用同一主机命名卷，K8s 基础清单使用 ReadWriteMany PVC；`deploy/kubernetes-s3` 提供无音频 PVC 的覆盖清单。纯文字不依赖音频正文；多节点音频必须使用同一共享卷或同一 S3 命名空间。已提供带引用校验的离线迁移 / 导出、与停写加密备份衔接的流程，以及[离线引用清理与隔离副本](audio-gc.md)；隔离副本最终销毁、在线迁移和自动联合恢复仍待补齐。

Gateway 通过 AGENT_GRPC_TARGET（例如 dns:///agent-runtime:9090）发现 Runtime，使用 round_robin。K8s 的 Runtime Service 为 headless，DNS 返回多个就绪地址；已有 RPC 保持所在 Runtime，新 RPC 选择可用地址。连接失败由浏览器按退避重连，不要求粘性 Session。数据库 connection_epoch 保证新连接接管后旧连接不能接受命令 / ACK；业务命令的 ID / client_seq 仍用于重复检测。

Worker 的 AGENT_WORKER_ID 默认随机生成，用于持久 owner_id；若指定，活跃实例应使用不同 ID。领取与输出提交都受事务锁和 execution_epoch fencing 保护。每个 Worker 默认 16 个活动任务，可通过 AGENT_WORKER_MAX_ACTIVE 调整；扩容后总推理并发约为实例数乘以上限，需同时评估模型配额和数据库连接池。

## 内部 RPC 与就绪

非 loopback RPC 绑定强制配置 AGENT_GRPC_SERVICE_KEY，客户端通过内部 Metadata 提交，服务端在进入 SessionRuntime 之前恒定时间比较；缺少或错误密钥返回 UNAUTHENTICATED，不占会话许可。密钥不进入业务 payload、日志和 /api/config。各节点必须同步轮换；当前为单个共享密钥，没有双密钥无损轮换协议。

跨主机建议启用 mTLS：

- AGENT_GRPC_TLS_ENABLED=true。
- AGENT_GRPC_CERTIFICATE / AGENT_GRPC_PRIVATE_KEY：Runtime 服务端证书和密钥，Gateway 客户端证书和密钥。
- AGENT_GRPC_TRUST_CERTIFICATE：签发对端证书的 CA。服务端强制客户端证书，客户端验证服务端主机名；Runtime 证书 SAN 必须覆盖目标服务 DNS 名。

Compose 是同机、隔离网络演示，使用内部服务密钥及明文 RPC；没有将 gRPC、MySQL、Redis 或管理端口发布到宿主。K8s 示例启用 mTLS，并以 NetworkPolicy 限制 Runtime 只接收 Gateway 的 RPC。该策略要求 CNI 支持，命名空间名需按环境调整。生产仍需入口身份认证 / OIDC、网络出口策略与密钥管理，Session resume_token 不能替代平台账号体系。

Gateway readiness 包含 gRPC Channel READY 和数据库；Runtime readiness 包含 RPC 服务及数据库；Worker 的 grpc contributor 为禁用状态的健康值，数据库仍须就绪。应用自身启动不表示 Gateway 通道已恢复。liveness 仅判断进程，避免数据库故障触发所有节点重启。Redis 故障不会影响 readiness，因为仍可从数据库重放。

HTTP / WSS 在反向代理终止 TLS 时，配置 AGENT_GATEWAY_ALLOWED_ORIGINS 为准确的 HTTPS Origin 列表（逗号分隔）。不信任任意 X-Forwarded-* 头来推断 Origin；未配置时只接受当前 Host 的 HTTP 本机演示 Origin。WebSocket 仍必须持有合法 Session 凭证。

## 关闭与故障语义

Worker 以最高 SmartLifecycle 停止阶段先 drain，再允许 HTTP / Reactor 网络资源销毁；真实 HTTP SSE 停机测试验证该顺序。Worker 关闭时先停止领取，在 AGENT_WORKER_DRAIN_MS（默认 10 秒，最多 90 秒）内等待现有任务，并主动续租，随后协作取消尚未完成的任务。不会中断 JDBC 所在线程。编排器终止宽限时间必须大于 drain 加上 HTTP / RPC 清理时间。实例强杀、超过 drain 的长任务或模型网络中断，仍可能进入 RECOVERY_REQUIRED；这不是模型请求的精确续流。

| 故障 | 已接受任务与输出 |
|---|---|
| Gateway 退出 / 切换 | Worker 继续执行，客户端连接任意 Gateway 补发 |
| Runtime 退出 | RPC / WS 中断，Worker 仍执行；Runtime 恢复后按游标补发 |
| Worker 退出 | 未领取任务由其他 Worker 自动领取；在途任务租约过期后标记 RECOVERY_REQUIRED，显式 retry 创建新 Run |
| Redis 故障 | 数据库回源，投影恢复后重建缓存 |
| 数据库不可用 | readiness 失败，不能确认未落库命令 / 输出；Worker 丢失租约后不能继续提交 |

外部模型、工具或 Kafka 的副作用不由数据库 fencing 自动回滚。Outbox 仍是至少一次投递，多副本 relay 可能重复投递业务事件；消费者需按 event_id 去重及 business_seq 处理乱序 / 缺口。Kafka 不参与实时文字交付，服务端输出顺序由数据库日志和 server_seq 保证。

## Compose 演示

1. 将 deploy/distributed/.env.example 复制为 deploy/distributed/.env，填入独立随机数据库、Redis、RPC 密钥；真实 .env 被 Git 忽略。
2. 在仓库根目录执行：

```bash
docker compose --env-file deploy/distributed/.env -f deploy/distributed/compose.yml up -d --build --scale gateway=2 --scale runtime=2 --scale worker=2 --wait
```

入口为 http://127.0.0.1:18080，默认 fake 模型、纯文字。Nginx 动态解析 Gateway DNS，保持升级头，代理超时为 90 秒，关闭响应缓冲，阻止访问 /actuator 和 /api/admin，并限制创建 Session 的请求速率。请求体默认限制为 64 KiB，知识上传路径单独允许 1 MiB，应用继续检查文档字符数与知识配额。默认未配置生产身份源；按 [身份与租户治理](security-tenancy.md) 配置 JWT / JWKS、issuer 和 audience，可在所有角色启用认证。管理员接口由入口代理阻断，需从受控内网访问 Gateway 管理端点。

镜像以 UID 10001 运行，根文件系统只读、去除 capabilities、禁止提权，临时文件为有界 tmpfs，正文目录使用持久卷；Compose 为应用实例设置 CPU / 内存上限。构建默认从源码生成 jar；CI 的 packaged target 复用已验证 jar。正式发布应使用镜像仓库的不可变版本 / digest，持续更新 JDK 基础镜像。

可通过 `COMPOSE_TEST_ORIGIN=http://127.0.0.1:18080 node scripts/smoke-distributed.mjs` 验证入口 → Gateway → Runtime → Worker → 可靠输出及指标。停止服务保留数据，`down -v` 会删除演示数据卷，只在明确不再需要数据时执行。

## Kubernetes 模板

[deploy/kubernetes](../deploy/kubernetes/kustomization.yaml) 提供各角色 2 副本、独立 Service、PDB、拓扑分散、探针、资源限额、只读根目录、非 root、mTLS、网络策略与 HTTPS Ingress。

应用前必须替换镜像仓库 / digest、数据库和 Redis 地址、Ingress 域名、TLS Secret，并提供共享 RWX StorageClass；默认 shared-rwx 是平台占位名，不会自动创建存储系统。平台必须事先部署共享 MySQL / Redis 与观测 Collector。

所需 Secret（不在仓库提交真实值）：agent-database 的 password / redis-password，agent-rpc 的 key，agent-rpc-runtime-tls 与 agent-rpc-gateway-tls 的 tls.crt / tls.key / ca.crt，以及 Ingress 的 agent-ingress-tls。可选 agent-model.api-key、agent-admin.key。TLS 证书应由平台 CA 签发，Gateway 与 Runtime 使用各自证书；不使用测试自签证书作为生产身份。

管理后台默认关闭；分布式 Compose 已传入 AGENT_ADMIN_CONSOLE_ENABLED、AGENT_ADMIN_COOKIE_SECURE 和 AGENT_ADMIN_PUBLIC_ORIGIN。所有 Gateway 使用相同私有管理密钥与数据库即可恢复管理 Cookie 会话，管理操作不需要粘性路由。示例 Nginx / Ingress 仍阻断 /api/admin，不能仅改环境变量就认为管理页面已从公共入口可用。若要开放后台，应通过受控 HTTPS 管理入口只路由页面及 /api/admin/console，保持普通运维 API 和 Actuator 的原有限制；Kubernetes 另需在自己的配置中显式注入后台开关与准确 Origin。部署步骤与安全边界见[管理后台](admin-console.md)。

先检查 `kubectl kustomize deploy/kubernetes`，再在配置完 Secret / 基础设施后应用。Ingress 显式路由前端 / 邀请页资源、/ws、/api/config、/api/sessions、/api/identity、/api/login 与 /api/tenant-admin；默认不发布 /api/admin 或 /actuator。SCIM 入口由可选 kubernetes-scim 或 kubernetes-s3-scim 覆盖添加，不依赖 ingress-nginx server-snippet 功能。探针使用内部 8081 端口，Prometheus 按 [逐 Pod 发现示例](../deploy/observability/prometheus-kubernetes.example.yml) 抓取各实例，配套只读 [RBAC 示例](../deploy/kubernetes/monitoring-rbac.example.yml) 按实际 ServiceAccount 调整；不能只抓负载均衡 Service 后将计数器求和；共享数据库快照按 [可观测性](observability.md) 的 max 规则聚合。

模板不包含云厂商数据库高可用、备份恢复、证书自动轮换、平台 OIDC、Alertmanager 通知或自动扩容策略。没有实际应用到用户集群，不能把清单构建检查当作真实 K8s 部署验收。

## 验证

DistributedDeploymentTest 启动五个独立 Java 进程（双 Gateway、双 Worker、Runtime），使用真实 gRPC mTLS / 内部鉴权及共享网络数据库。开发机跑 H2 TCP；CI 再跑 MySQL，配合真实 Redis。验证：排队后强杀 Gateway、跨 Gateway 补发、两个 Worker 唯一领取、强杀领取者后的 fencing / 显式重试、Runtime 退出期间任务完成，以及服务恢复后连续输出重放。

CI 另外构建容器、启动真实 Compose 服务并运行入口文字冒烟；本机没有容器运行时，Docker / K8s 配置不会宣称已经在本机启动。失败时保留子进程与容器日志。现有连接、浏览器、持久指标、Kafka 和供应商 fixture 测试继续回归。


同版项目表和本地 / 共享卷音频已有[离线加密备份与隔离恢复](database-recovery.md)工具。恢复库默认拒绝应用启动，缓存使用每次恢复的独立命名空间；不代替云数据库 HA / PITR、生产恢复审批或流量切换。

## 数据库连接预算

扩副本或滚动发布前，按所有角色最大副本、连接池、surge、仍持有连接的终止副本和维护预留核对数据库总额度；可用[只读预算检查器](database-budget.md)。仓库示例不读取生产参数，也不替代 SQL / 锁竞争压力验证。
