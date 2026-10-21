# 企业级能力首版验收记录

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
