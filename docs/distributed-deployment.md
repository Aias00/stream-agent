# 分布式部署与故障恢复

V53 委派任务须统一升级 Gateway / Runtime / Worker 后受理；旧 Worker 不识别委派授权，不能混跑。连接目录在各角色保持一致，目标或凭据来源变化需重新授权；迁移、配置和权限边界见[应用委派与连接管理](application-delegations.md)。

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

Gateway readiness 包含到 Runtime 的带鉴权 gRPC Health/Check 和数据库；Runtime readiness 包含 RPC 服务及数据库；Worker 的 grpc contributor 为禁用状态的健康值，数据库仍须就绪。新增 `sandbox` 和 `toolCapacity` 检查：启用沙箱的 Worker 必须有新鲜、身份匹配的后端探测；启用工具的 Worker 必须匹配持久共享额度。非 Worker / 未启用对应功能的节点返回健康。liveness 仅判断进程，避免数据库故障触发所有节点重启。

gRPC 探针使用标准 `grpc.health.v1.Health/Check`，指定 `streamagent.v1.SessionService`，复用业务通道的 service key 与 mTLS，等待连接就绪但总期限为 500ms。冷启动或 IDLE 通道可以在本次探测中建立连接；鉴权失败、未实现 Health 服务、NOT_SERVING、服务不可达或超时均返回 DOWN。Runtime 启动成功后发布 SERVING，关闭前撤销；探针不创建业务会话。分角色滚动升级时先升级全部 Runtime，再升级 Gateway，否则新 Gateway 对缺少 Health 服务的旧 Runtime 会拒绝就绪。此检查验证 RPC 可用性及内部鉴权，业务读写仍须单独验收；多 Runtime 时一次探测只验证实际选中的后端。

领取前按冻结工具契约、处理器版本及缓存沙箱健康过滤节点能力，本机关闭协议或缺少能力不会被当作应用撤权。候选扫描带分页游标，能够越过不兼容任务；工作流协调不要求本机运行 Docker。真正撤销应用、授权或持久定义仍阻止执行。完全没有兼容 Worker 时任务会等待至期限，不能因队列里存在任务就认定有执行节点。

### 共享工具额度变更

首次启用工具时，Worker 在 `agent_tool_capacity_lock` 内初始化 `agent_tool_capacity_policy`。之后进程配置仅用于一致性检查，不自动改写策略。变更前暂停新工具任务并排空，核查下面两个只读查询；未清理 Sandbox 必须先完成物理核对，不能通过删许可绕过。

本次 V47 / V48 升级须先停止旧版本 Worker 并核对已有沙箱，再迁移数据库、启动新版本。旧二进制不理解持久清理记录和额度策略，不能与新版本混跑后假定这些保护生效。启用新的 processor plan 前也须完成 Gateway / Worker 升级；默认无 plan 的旧定义保持兼容。

```sql
SELECT * FROM agent_tool_capacity_policy WHERE policy_id = 1;
SELECT status, COUNT(*) FROM agent_sandbox_execution WHERE status <> 'CLEANED' GROUP BY status;
SELECT COUNT(*) FROM agent_tool_permit;
```

在受控数据库维护会话开启事务、`SELECT lock_id FROM agent_tool_capacity_lock WHERE lock_id=1 FOR UPDATE`，再次确认许可表为空后，以读取到的 revision 为条件更新策略的五个值（global / tenant / tool / sandbox / expiry_grace_ms）及 `revision=revision+1`、`updated_at`，检查恰好更新一行再提交；有未归还许可则回滚，先查明原因。统一修改对应 Worker 环境变量、重启并确认 `toolCapacity` 健康后恢复接单。旧配置 Worker 会拒绝工具准入；没有无损混合额度滚动更新或自动在线降额。

快照恢复会保留备份中未确认清理的沙箱许可，继续占用额度；必须连接原 daemon 执行核对。备份之后创建的容器可能没有对应恢复记录，恢复隔离状态解除前还须核查专用 daemon 的遗留资源。恢复 Run 的 epoch 不代表远端容器已停止。普通读工具的有期限许可和 Sandbox 的持久清理责任分别处理，详情见[工具与 Sandbox](tools-mcp-sandbox.md)。

### 模型共享容量升级

V55 为真实 chat 增加共享并发及固定分钟 RPM/TPM 预留，默认关闭。先迁移数据库、统一升级 Worker，再启用容量治理；旧 Worker 不理解许可，不能混用后宣称限额全局有效。readiness 增加 `modelCapacity`，持久策略同时约束开关、全部 bucket 限额与 route→bucket 映射。已有真实路由的 Worker 即使开关关闭，也会初始化关闭策略；首次启用或后续调整需排空模型调用，在持久容量锁下按 revision 更新策略后统一配置，不能只改一台环境变量。详见[配置和维护步骤](model-capacity.md#多副本一致性与变更)。

V60 增加 Run 的持久容量等待时间、冻结期限和次数，不新增任务状态或容量配置。升级前暂停任务领取并排空旧 Worker，应用数据库迁移后统一升级；旧 Worker 不检查 `model_not_before`，不能混合消费新版本等待任务。三个新字段对历史任务默认均为 0，不迁移已有任务为等待状态，也不改写共享容量策略。

安全的容量拒绝回到同一 SQL 队列，释放 Worker / 租户运行名额但保留 pending 配额。许可释放通知只提示扫描，不绕过 1 秒最小重试与持久时间；Worker 周期扫描补偿通知丢失。到期扫描以租户→会话顺序跳过忙锁并推进游标，模型策略不匹配暂停领取期间也继续执行；原 API deadline 不延长。任何既有模型预留、工具、输出、音频或不支持重放的扩展会阻止自动等待，不能将此能力解释为任意任务的安全自动重试。

### 执行准备与恢复门禁升级

V61 增加 `agent_run.recovery_mode`，Worker 在预算与扩展执行前持久标记 PREPARING，实际纯文本内置执行链通过检查后才标记 REPLAYABLE。只有 UNSTARTED / REPLAYABLE 且全 Run 无模型预留、工具、输出并未耗尽恢复次数时才自动重排；已获准的模型即使没有输出也转 RECOVERY_REQUIRED，应用协议保持 FAILED / task.failed，不自动创建新 task。

升级前备份并暂停受理和领取，排空或停止旧 Worker，迁移数据库后统一升级执行节点。旧 RUNNING 和 `execution_epoch>0` 的旧 CREATED 标为 UNKNOWN，后续门禁转 RECOVERY_REQUIRED，需核对后明确创建新 Run；真正尚未领取的旧 CREATED 仍可执行。旧 Worker 不维护准备证明，也不检查模型用量阻断，不能混合运行或直接降级后宣称新保证仍成立。不要手工重置模式或删除模型预留来放行旧任务。没有新增容量或自动恢复开关，原 `AGENT_WORKER_RECOVERY_MAX_RESTARTS` 继续约束可重排任务。

### 上下文正文保留升级

V59 为应用上下文资源增加正文回收时间与维护水位。先备份数据库并统一升级 Gateway / Runtime / Worker；迁移不清空已有正文，`AGENT_API_CONTEXT_UNUSED_RETENTION_MS` 与 `AGENT_API_CONTEXT_TERMINAL_RETENTION_MS` 默认均为 0，不执行扫描。API 元数据增加 `body_retained` 与可空的 `purged_at`，上传、任务绑定和结果协议保持。

保留策略由部署配置控制，各 Worker 使用相同参数，仅 `worker` / `all` 定时维护。启用正保留期前确认历史资源也将适用此策略，先保留 `AGENT_API_CONTEXT_CLEANUP_DRY_RUN=true` 检查指标，确认后才允许实际回收；dry-run 可推进维护水位，但不会清空正文或释放正文配额。运行中、等待、待恢复及仍有执行租约的引用继续保护正文。回收保留元数据、引用及上传幂等墓碑，不重置元数据条数配额。所有参数、终态条件和升级后恢复约束见[上下文资源保留](context-resources.md#可配置的正文回收)。

### 统一执行事件升级

V49 新增 v3 父任务的持久事件、消费者 ACK 及保留水位。升级前备份数据库，暂停任务受理并停止旧版本的父任务写入者（Gateway / 协调 Worker），完成迁移并统一升级各角色后恢复受理。旧二进制会修改父状态却不写新日志，不能仅靠数据库迁移保证混合版本下的事件完整性。历史活跃任务在下一次协调时建立持久基线；历史终态没有虚构事件，查询返回只读快照。具体恢复语义见[统一执行事件](executions.md#父任务事件与恢复)。

应用 SSE 与 `/api/v{1,2,3}/tasks/{id}/events/ws` 共用 SQL 订阅租约：同应用跨 Gateway 最多 8 条、单 Gateway 最多 128 条，租约 30 秒、单连接最长 300 秒。反向代理须允许 WebSocket Upgrade、关闭 SSE 缓冲；现有 Compose 和 Gateway API 路径已覆盖这些接口。入口闲置超时应大于 15 秒心跳间隔。断连释放订阅资源，持久任务继续运行，重连由事件游标或可选的业务 ACK 恢复。

### 定义治理升级

V50 仅新增统一定义草稿、应用活动绑定及历史表，保留原发布内容、授权、事件和幂等记录。备份后完成迁移并升级处理管理与 v3 请求的 Gateway，再使用新后台或 `capability_binding` 字段。旧 Gateway 不识别该选择器，应先统一入口版本；v3 / 处理器 / V49 的其他角色升级约束继续生效。绑定切换在应用准入事务中串行化，新任务冻结解析后的版本；旧任务与原幂等重放不重新解析绑定。操作与回滚步骤见[定义治理](execution-governance.md)。

### 条件与静态子流程升级

V51 为工作流节点新增 `source_path`、`skip_reason`、持久结果和完成时间。发布后的新定义还冻结条件与展开子图，旧二进制不能安全理解这些执行语义；数据库新增列本身不提供混合版本兼容。先备份数据库，暂停受理并停止旧父任务写入者，完成迁移，统一升级 Gateway / Runtime / Worker 后再发布或受理新定义。部署开关沿用原配置，不自动开启 v2 / v3。仅迁移 schema、仅升级 Gateway 或只滚动替换部分协调器均不满足此条件。

子流程发布时展开到一个父任务，最多 8 个叶、3 层引用；根并发 / 期限不高于任一传递子定义，所有传递子定义及叶授权持续复核。条件跳过结果写 SQL，SSE / WebSocket 只公开来源和跳过原因；不需要新端口、scope 或消费者协议。停用顶层或子定义可阻止后续派发，但不能把已受理的新图交给旧二进制执行；回退构建前须停止新图受理并让相关任务收敛。本机统一实例已于 2026-10-28 完成离线备份、整体升级与重启，运行数据库迁移至 V51，v2 / v3 开关沿用原值且仍关闭；见[部署记录](application-api.md#2026-10-28-条件与子流程版本部署)。其他环境仍须独立完成上述升级步骤。

### 持久人工输入升级

V52 新增工作流持久交互、回答命令记录及活动执行计时。备份后暂停受理并停止旧协调器，应用迁移、统一升级所有处理 v3 / 工作流的 Gateway / Runtime / Worker 后，再发布包含 `humanInput` 或 `maxWaitSeconds` 的新定义。旧二进制无法解析人工节点与等待计时，不能在有新任务时混合运行或直接回退。

人工等待不保持 Worker 线程或模型连接；恢复位置、冻结输入、回答修订与幂等回执均在 SQL。活动执行仍受最多 300 秒预算约束，只有整个图没有已派发或可运行普通任务时才暂停该计时；等待总预算最多 7 天，单交互最多 1 天。周期扫描兜底通知丢失、进程重启与期限处理，待回答父任务仍占应用父任务额度。取消 / 撤权 / 过期关闭交互，迟到回答不能恢复终态任务。

需要回答的应用及 Key 应显式授予 `tasks:respond`；升级不自动增加权限，v2 / v3 开关沿用原值。业务通过原 HTTPS 入口的交互 HTTP 子路径操作，SSE / WebSocket 只公开等待摘要；不需要新端口。回退前停止新定义受理并使已存在人工任务完成或取消，保留交互与命令记录，不清空数据库绕过版本限制。当前本机发布与功能开关见 [README](../README.md#标准应用-api-接入)，迁移已应用不代表 v3 已开启。

HTTP / WSS 在反向代理终止 TLS 时，配置 AGENT_GATEWAY_ALLOWED_ORIGINS 为准确的 HTTPS Origin 列表（逗号分隔）。不信任任意 X-Forwarded-* 头来推断 Origin；未配置时只接受当前 Host 的 HTTP 本机演示 Origin。原生 `/ws` 必须持有合法 Session 凭证；应用事件 WebSocket 使用升级头中的应用 API Key，并沿用应用 API 的 HTTPS / 可信代理配置。

## 关闭与故障语义

Worker 以最高 SmartLifecycle 停止阶段先 drain，再允许 HTTP / Reactor 网络资源销毁；真实 HTTP SSE 停机测试验证该顺序。Worker 关闭时先停止领取，在 AGENT_WORKER_DRAIN_MS（默认 10 秒，最多 90 秒）内等待现有任务，并主动续租，随后协作取消尚未完成的任务。不会中断 JDBC 所在线程。编排器终止宽限时间必须大于 drain 加上 HTTP / RPC 清理时间。实例强杀、超过 drain 的长任务或模型网络中断，仍可能进入 RECOVERY_REQUIRED；这不是模型请求的精确续流。

| 故障 | 已接受任务与输出 |
|---|---|
| Gateway 退出 / 切换 | Worker 继续执行，客户端连接任意 Gateway 补发 |
| Runtime 退出 | RPC / WS 中断，Worker 仍执行；Runtime 恢复后按游标补发 |
| Worker 退出 | 未执行任务由其他 Worker 领取；满足 V61 准备门禁且没有模型 / 工具 / 输出的过期任务有界重排，其余 RECOVERY_REQUIRED，显式 retry 创建新 Run |
| Redis 故障 | 数据库回源，投影恢复后重建缓存 |
| 数据库不可用 | readiness 失败，不能确认未落库命令 / 输出；Worker 丢失租约后不能继续提交 |

外部模型、工具或 Kafka 的副作用不由数据库 fencing 自动回滚。Outbox 仍是至少一次投递，多副本 relay 可能重复投递业务事件；消费者需按 event_id 去重及 business_seq 处理乱序 / 缺口。Kafka 不参与实时文字交付，服务端输出顺序由数据库日志和 server_seq 保证。

## Compose 演示

1. 将 deploy/distributed/.env.example 复制为 deploy/distributed/.env，填入独立随机数据库、Redis、RPC 密钥；真实 .env 被 Git 忽略。
2. 在仓库根目录执行：

```bash
docker compose --env-file deploy/distributed/.env -f deploy/distributed/compose.yml up -d --build --scale gateway=2 --scale runtime=2 --scale worker=2 --wait
```

入口为 http://127.0.0.1:18080，默认 fake 模型、纯文字。Nginx 动态解析 Gateway DNS，保持升级头，代理超时为 90 秒，关闭响应缓冲，阻止访问 /actuator 和 /api/admin，并限制创建 Session 的请求速率。请求体默认限制为 64 KiB；会话知识上传 `/api/sessions/{session}/knowledge` 与租户委派共享知识上传 `/api/tenant-admin/knowledge/{library}/documents` 单独允许 1 MiB，以容纳最多 64,000 字符的 UTF-8 和转义 JSON。应用仍检查文档字符数、知识配额与身份授权，管理接口不会因此开放。默认未配置生产身份源；按 [身份与租户治理](security-tenancy.md) 配置 JWT / JWKS、issuer 和 audience，可在所有角色启用认证。管理员接口由入口代理阻断，需从受控内网访问 Gateway 管理端点。

镜像以 UID 10001 运行，根文件系统只读、去除 capabilities、禁止提权，临时文件为有界 tmpfs，正文目录使用持久卷；Compose 为应用实例设置 CPU / 内存上限。构建默认从源码生成 jar；CI 的 packaged target 复用已验证 jar。正式发布应使用镜像仓库的不可变版本 / digest，持续更新 JDK 基础镜像。

可通过 `COMPOSE_TEST_ORIGIN=http://127.0.0.1:18080 node scripts/smoke-distributed.mjs` 验证入口 → Gateway → Runtime → Worker → 可靠输出及指标。停止服务保留数据，`down -v` 会删除演示数据卷，只在明确不再需要数据时执行。

## Kubernetes 模板

[deploy/kubernetes](../deploy/kubernetes/kustomization.yaml) 提供各应用角色 2 副本、独立 Service、PDB、拓扑分散、探针、资源限额、只读根目录、非 root、内部 gRPC mTLS 和网络策略。公共入口使用 **Gateway API**，参考控制器为 **Envoy Gateway v1.9.3**，对应 Gateway API v1.6.1、Kubernetes 1.33–1.36；版本兼容范围见[官方矩阵](https://gateway.envoyproxy.io/news/releases/matrix/)。此模板只用于 Kubernetes，本机 Java 和 Compose 启动不需要安装这些资源。

流量路径为：`客户端 HTTPS/WSS → Envoy Proxy :443 → agent-gateway Service :8080 → 应用 Gateway → Runtime / Worker`。其中 Kubernetes `Gateway agent-edge` 描述外部入口，Java 的 `AGENT_ROLE=gateway` 负责业务接入，两者分别配置。

| 文件 | 职责 |
|---|---|
| [envoy-gatewayclass.yml](../deploy/gateway-api/envoy-gatewayclass.yml) | 平台持有的集群级 GatewayClass，绑定 Envoy Gateway 控制器，独立于应用 Kustomize |
| [edge-gateway.yml](../deploy/kubernetes/edge-gateway.yml) | 两副本 EnvoyProxy、HTTPS Gateway、空闲超时和可信转发策略 |
| [http-route.yml](../deploy/kubernetes/http-route.yml) | 公共 HTTP / SSE / WebSocket 的明确路径白名单 |
| [network-policy.yml](../deploy/kubernetes/network-policy.yml) | 限制入口、内部 RPC 和监控来源 |
| [SCIM HTTPRoute](../deploy/kubernetes-scim/component/http-route.yml) | 可选账号同步路径，与公共入口使用同一 HTTPS 主机 |

Gateway、GatewayClass、HTTPRoute 使用标准 `gateway.networking.k8s.io/v1`。EnvoyProxy 和 ClientTrafficPolicy 是参考控制器的扩展，负责代理部署、空闲超时和转发头清洗；更换控制器时需重新实现这两项策略并调整网络策略，业务 HTTPRoute 白名单可复用。

### 平台准备

应用前替换镜像仓库 / digest、数据库与 Redis 地址，以及 Gateway 和所有 HTTPRoute 的 `agent.example.com`。TLS 证书覆盖实际域名；同时设置 `AGENT_GATEWAY_ALLOWED_ORIGINS`、登录 / OIDC 的准确 HTTPS Origin。基础清单要求共享 RWX StorageClass，默认 `shared-rwx` 是平台占位名；也可选 `deploy/kubernetes-s3`。平台须先提供共享 MySQL / Redis、观测 Collector、支持 NetworkPolicy 的 CNI 和四层 LoadBalancer。

参考控制器安装命令如下，适用于平台尚未安装该控制器的环境。Helm chart 默认包含 Gateway API 和 Envoy Gateway CRD；已有平台统一管理 CRD 时，应按[官方 Helm 安装文档](https://gateway.envoyproxy.io/v1.9/install/install-helm/)协调版本和资源归属。

```bash
helm install eg oci://docker.io/envoyproxy/gateway-helm \
  --version v1.9.3 --namespace envoy-gateway-system --create-namespace \
  --values deploy/gateway-api/envoy-values.yml --wait
kubectl apply -f deploy/gateway-api/envoy-gatewayclass.yml
kubectl wait --for=condition=Accepted gatewayclass/stream-agent-envoy --timeout=120s
```

[values 文件](../deploy/gateway-api/envoy-values.yml)和 EnvoyProxy 均显式使用 `docker.io/envoyproxy/envoy:distroless-v1.39.6`，覆盖 v1.9.3 自带的旧数据面镜像，依据[该版本公告的镜像修正要求](https://gateway.envoyproxy.io/news/releases/notes/v1.9.3/)。正式发布还应固定镜像 digest。

保持默认部署模式：Envoy 数据面在 `envoy-gateway-system`，不启用 `mergeGateways` 或 Gateway Namespace Mode。8080 网络策略同时校验该命名空间和所属 `stream-agent/agent-edge` 的代理 Pod 标签。更换命名空间、Gateway 名称或部署模式时，必须同步修改选择器。LoadBalancer 使用 `externalTrafficPolicy: Local` 保留源地址；负载均衡器需按健康检查将流量送到有就绪代理 Pod 的节点。

准备 `stream-agent` 命名空间及 Secret（不在仓库提交真实值）：`agent-database` 的 `password` / `redis-password`，`agent-rpc` 的 `key`，`agent-rpc-runtime-tls` 与 `agent-rpc-gateway-tls` 的 `tls.crt` / `tls.key` / `ca.crt`，以及公共 HTTPS 的 `agent-ingress-tls`。保留原 TLS Secret 名称便于迁移，它不再由 Ingress 引用。可选 `agent-model.api-key`、`agent-admin.key`。公共证书与内部 RPC 证书按各自信任域签发；应用 Gateway 和 Runtime 使用各自证书。

### 路由、流式响应与可信转发

入口只监听 HTTPS 443，80 端口不提供 HTTP 或自动跳转。HTTPRoute 路由前端 / 邀请页资源、`/ws`、`/api/config`、`/api/v1`、`/api/v2`、`/api/v3`、`/api/sessions`、`/api/identity`、`/api/login` 与 `/api/tenant-admin`。根路径是 Exact 匹配，不使用 `/` 或 `/api` 的兜底前缀；`/api/admin`、`/actuator` 和内部 gRPC 9090 不对公网发布。SCIM 覆盖通过独立 `agent-scim` HTTPRoute 增加 `/api/scim/v2`；不需要跨命名空间 ReferenceGrant。

所有路由显式设置 `request: 0s`、`backendRequest: 0s`，关闭代理层的请求总时限；`ClientTrafficPolicy.timeout.http.streamIdleTimeout: 90s` 单独限制无流量连接，应用心跳必须小于该间隔。这不会关闭任务执行期限或应用慢客户端保护。Envoy 默认支持 HTTP/1.1 WebSocket 升级，清单没有启用请求 / 响应聚合缓冲；SSE 逐段转发，WebSocket 共用相同 HTTPS 入口。更外层的负载均衡器也需满足长连接空闲时限，不能仅修改应用代理。

公共 TLS 在 Envoy 终止，应用接收 HTTP。ClientTrafficPolicy 在 Envoy 处理请求前清除用户提供的 `Forwarded` 及 `X-Forwarded-*` 信任字段，再由 TLS 和直接对端生成可信 `X-Forwarded-Proto` / `X-Forwarded-For`；原 Host 保留。仅应用 Gateway 设置 `SERVER_FORWARD_HEADERS_STRATEGY=framework`，以正确识别 HTTPS、客户端 IP 和公共地址。该信任依赖清洗策略与 NetworkPolicy 一起生效，不能单独打开转发头信任并开放后端直连。模板假设 Envoy 是第一层 HTTP 代理；若前置 CDN / 七层 TLS 代理，需重新配置可信跳数 / 来源范围并验证客户端 IP，不能直接沿用此配置。

管理后台默认关闭；示例 Compose Nginx 和 Kubernetes HTTPRoute 均不公开 `/api/admin`。如需开放后台，通过受控 HTTPS 管理入口只路由页面及 `/api/admin/console`，配置后台开关和准确 Origin，保持普通运维 API 与 Actuator 的边界。步骤见[管理后台](admin-console.md)。探针使用内部 8081，Prometheus 按[逐 Pod 发现](../deploy/observability/prometheus-kubernetes.example.yml)和[只读 RBAC](../deploy/kubernetes/monitoring-rbac.example.yml)抓取；共享数据库快照按[可观测性](observability.md)的 max 规则聚合。

### 渲染、应用与迁移验收

本地和 CI 对基础、S3、SCIM、S3+SCIM 四套覆盖分别渲染，并检查路径白名单、TLS、可信头、网络来源、内部端口及数据库连接预算。例如（Python 检查器需要 PyYAML）：

```bash
kubectl kustomize deploy/kubernetes > /tmp/stream-agent-kubernetes.yml
python3 scripts/check-kubernetes-routes.py --manifest /tmp/stream-agent-kubernetes.yml
python3 scripts/check-kubernetes-budget.py --plan deploy/database/budget.example.json \
  --manifest /tmp/stream-agent-kubernetes.yml
```

SCIM 两套覆盖的路由检查额外传 `--scim`。配置好平台资源、域名和 Secret 后，先应用 `edge-gateway.yml`（文件中 EnvoyProxy 位于 Gateway 之前），再应用选择的完整覆盖。以下为基础清单示例；执行前命名空间与所需 Secret 必须已经存在：

```bash
kubectl apply -f deploy/kubernetes/edge-gateway.yml
kubectl apply --dry-run=server -k deploy/kubernetes
kubectl apply -k deploy/kubernetes
kubectl -n stream-agent wait --for=condition=Programmed gateway/agent-edge --timeout=180s
kubectl -n stream-agent get gateway/agent-edge httproute/agent-public -o yaml
kubectl -n stream-agent get clienttrafficpolicy/agent-edge -o yaml
```

切换 DNS 前核对：Gateway 的 `Accepted` / `Programmed`、HTTPS listener 的 `ResolvedRefs`，以及每个 HTTPRoute、ClientTrafficPolicy 的 `Accepted` / `ResolvedRefs`（适用时）；状态的 `observedGeneration` 必须对应最新配置。SCIM 启用时也检查 `agent-scim`。从新 LoadBalancer 地址携带实际域名验证证书、登录、API Key 请求、SSE 首事件与持续心跳、WebSocket 升级 / 重连、SCIM，以及管理路径无法从公网到达、普通 Pod 无法直连 8080 / 9090。测试带伪造 `Forwarded` / `X-Forwarded-*` 的请求，确认其不改变应用识别的 scheme、host 和客户端地址。

从旧 ingress-nginx 迁移时，先保留原部署配置和 DNS 记录用于回滚。新网络策略会撤销旧控制器对 8080 的访问，本模板的直接替换需安排维护窗口；不能把它当作无中断双入口切换。`kubectl apply -k` 不会删除旧 Ingress，确认新入口验收和 DNS 切换完成后，显式删除 `stream-agent` 命名空间的旧 `Ingress agent`。集群中的 ingress-nginx 控制器是否卸载由平台统一处理，避免影响其他应用。

模板不包含云数据库高可用、备份恢复、证书自动轮换、平台 OIDC、Alertmanager 通知或自动扩容策略。没有实际应用到用户集群，渲染和静态检查不等于真实代理、网络策略、TLS 或流式交付验收。

2026-10-27 迁移检查：四套覆盖均通过 Kustomize v5.7.1 渲染、路由隔离检查与数据库预算检查；路由检查器 10 项测试、已有预算检查器 5 项测试通过。独立 GatewayClass 及四套渲染中的自定义资源通过 Gateway API v1.6.1 / Envoy Gateway v1.9.3 官方 CRD 的 OpenAPI 字段校验；未执行集群 CEL / admission 校验或控制器联调。CI 已加入路由检查器测试及四套渲染校验。

## 验证

DistributedDeploymentTest 启动五个独立 Java 进程（双 Gateway、双 Worker、Runtime），使用真实 gRPC mTLS / 内部鉴权及共享网络数据库。开发机跑 H2 TCP；CI 再跑 MySQL，配合真实 Redis。验证：排队后强杀 Gateway、跨 Gateway 补发、两个 Worker 唯一领取、强杀领取者后的 fencing / 显式重试、Runtime 退出期间任务完成，以及服务恢复后连续输出重放。

CI 另外构建容器、启动真实 Compose 服务并运行入口文字冒烟；本机没有容器运行时，Docker / K8s 配置不会宣称已经在本机启动。失败时保留子进程与容器日志。现有连接、浏览器、持久指标、Kafka 和供应商 fixture 测试继续回归。


同版项目表和本地 / 共享卷音频已有[离线加密备份与隔离恢复](database-recovery.md)工具。恢复库默认拒绝应用启动，缓存使用每次恢复的独立命名空间；不代替云数据库 HA / PITR、生产恢复审批或流量切换。

## 数据库连接预算

扩副本或滚动发布前，按所有角色最大副本、连接池、surge、仍持有连接的终止副本和维护预留核对数据库总额度；可用[只读预算检查器](database-budget.md)。仓库示例不读取生产参数，也不替代 SQL / 锁竞争压力验证。
