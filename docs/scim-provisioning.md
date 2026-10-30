# 企业账号同步实施边界

已提供默认关闭的 SCIM Users HTTP 接口与内部生命周期事务，基址为 `/api/scim/v2/{tenant}`。当前是应用支持的单值 User 属性配置，不支持全部企业目录默认映射；目标身份源仍需配置 subject 扩展并进行联调。没有宣称通过通用 SCIM 兼容认证或已经接入生产目录。

协议实现以 [RFC 7644](https://www.rfc-editor.org/rfc/rfc7644) 的认证、租户隔离、Users 资源和条件修改语义为依据。后续互通验证须覆盖所选企业身份源，不把内部组件测试作为 SCIM 兼容认证。

## 已实现的授权基础

`ScimSettings` 默认关闭。启用要求应用账号登录与 OIDC 同时开启，且至少配置一个租户。最多 1000 个租户，每租户最多两个 SHA-256 凭据摘要用于轮换；摘要必须是 64 位小写十六进制，不接受原始凭据。租户 ID、摘要跨租户重复、空角色集合及超额配置在启动绑定时拒绝。

`ScimAccess` 仅接受单个 Bearer Header，凭据格式为 43 位 Base64URL 字符。运维应以密码学安全随机源生成 32 字节再编码，向身份源交付原值，应用配置仅存摘要。校验访问全部配置摘要，并使用固定时间摘要比较；只有凭据所属租户与请求路径租户相同才返回授权。未知凭据、未知租户和跨租户请求使用相同拒绝类别。摘要数量仍影响校验工作量，此处不声称整个服务具有恒定响应时间。

授权结果只携带租户、固定角色集合和当前 OIDC provider key，不产生用户登录、浏览器 Cookie 或业务权限。角色只能由运维配置，不能由未来请求体指定。配置和授权对象的字符串表示不包含租户、摘要或凭据。两把轮换密钥必须只属于同一租户；移除旧摘要并重启所有服务副本后才能完成吊销，当前没有配置热更新。

## 已实现的内部资源事务

1. 为新建同步账号建立单独的资源所有权记录；不通过邮箱、externalId 或 userName 自动接管已有本地账号。只允许同步组件维护自己创建的普通账号。
2. 使用明确的不可变 OIDC subject 扩展，不从邮箱或 externalId 推断 subject。记录创建时 provider key；全局管理员改变绑定后，自动同步应拒绝所有权不匹配的更新。
3. 新建无本地密码的账号，在一个租户事务内创建成员、绑定、资源映射和审计。默认角色取运维配置，同时复核组织与角色是否有效，拒绝对受保护管理员的间接控制。
4. 增停用复用账号撤销、任务 fencing、审计及 V28 在途登录版本保护。删除采用停用和解除绑定，保留旧历史的账号身份，重新创建分配新身份，不能恢复旧资源访问。

V29 的 agent_scim_user 保存独立资源 UUID、账号、provider key、subject 摘要、可选 externalId、资源版本和受控账号 / 成员版本。V30 将 externalId 摘要从唯一约束改为普通查询索引，保留既有记录；同一客户端可使用重复 externalId，它只是关联值，不用于接管或关联旧账号。删除墓碑清除查询摘要但保留原关联记录。userName 按已有账号规则转为小写，可在版本匹配时修改；subject 不可修改。

内部修改和删除要求当前资源版本。HTTP 可带上次响应的 `ETag: W/"1"` 作为 `If-Match`，过期返回 412；不带条件或使用 `*` 时，在租户锁内读取最新版本并修改，仍要求资源存在。当前接受单个本服务弱 ETag 或 `*`，不支持多个候选 ETag。除绑定、密码、邀请和管理员授权检查外，账号 / 成员版本必须与上次同步提交相同，角色集合必须匹配固定配置；人工介入导致不同版本时拒绝，不会自动恢复所有权。包含停用的管理员委派记录及与其他管理员共享的角色均受保护。单项读取也复核所有权；列表排除所有权已改变的记录，避免一次人工接管阻塞整个目录分页。HTTP 错误正文不返回内部身份详情。

全部修改在租户锁内提交，审计失败回滚账号、绑定、资源映射、登录撤销及身份版本。删除保留禁用账号，解除 OIDC 绑定，并将登录名改为服务器生成的退役名称；重建使用新账号 UUID，因此不会获得原账号的 Session。组织停用时不允许新建；读取、停用与删除保留相应管理路径。

## HTTP 支持范围

| 路径 | 行为 |
|---|---|
| `/Users` | POST 新建、GET 分页 |
| `/Users/{id}` | GET、PUT、PATCH、DELETE |
| `/ServiceProviderConfig` | 声明 PATCH、过滤、ETag 支持及能力上限 |
| `/ResourceTypes`、`/ResourceTypes/User` | User 类型与必需的 OIDC 扩展 |
| `/Schemas`、`/Schemas/{schemaURI}` | 支持的 User 字段和 subject 扩展定义 |

请求使用 `application/scim+json` 或 `application/json`，响应为 `application/scim+json`。错误包含 SCIM Error schema、字符串 status 和固定 detail；适用时带 invalidSyntax / invalidValue / invalidPath / invalidFilter / mutability 等类别。全部响应 no-store，不设置浏览器 Cookie。只凭同步 Bearer 授权，无需浏览器 Origin / CSRF，应用登录 Cookie、管理员密钥或用户访问 Token 不能替代该凭据。

User 支持 userName、displayName、active、externalId，以及私有扩展 `urn:stream-agent:params:scim:schemas:extension:oidc:2.0:User` 的 subject。userName 使用应用的 3–128 位 ASCII 账号规则；displayName 最多 128 字符，缺省采用 userName；active 缺省 true；externalId 可省略，最多 255 字符；subject 必须显式指定，沿用当前 OIDC 的可打印 ASCII / 255 字符规则。创建示例：

```json
{
  "schemas": [
    "urn:ietf:params:scim:schemas:core:2.0:User",
    "urn:stream-agent:params:scim:schemas:extension:oidc:2.0:User"
  ],
  "userName": "alice@example.com",
  "displayName": "Alice",
  "externalId": "directory-object-id",
  "active": true,
  "urn:stream-agent:params:scim:schemas:extension:oidc:2.0:User": {
    "subject": "explicit-issuer-subject"
  }
}
```

PATCH 使用标准 PatchOp schemas / Operations，每次最多 32 项。支持单值属性路径与无路径对象的 add / replace，remove 可清除 externalId、displayName 或 active（后两者采用上述缺省值）。subject 只能重复相同值，不能修改或移除；roles、password、组成员等不在此配置内，拒绝写入。属性名与 op 不区分大小写；重复 JSON 字段及仅大小写不同的重复属性均拒绝。整组操作先校验，再提交一次修改。

GET 过滤支持 and / or / not 与括号；优先级为括号、not、and、or，not 使用 `not (...)`。属性和运算符名不区分大小写，布尔 / null 字面量使用 JSON 的 true / false / null。支持以下固定字段与运算符，未知字段、类型不匹配或未支持的运算返回 400 invalidFilter：

| 字段 | 运算符 | 值规则 |
|---|---|---|
| userName、externalId、id、OIDC 扩展的完整 URI 加 `:subject` | eq / ne / co / sw / ew / pr | 字符串比较；userName 不区分大小写，其他字段区分大小写 |
| active | eq / ne / pr | 布尔比较，false 仍是已提供的值 |
| meta.created、meta.lastModified | eq / ne / gt / ge / lt / le / pr | 带秒及时区的 ISO 日期时间字符串，可有 1–9 位小数 |

核心字段也接受 `urn:ietf:params:scim:schemas:core:2.0:User:` 前缀。eq / ne 可以比较 null；externalId 未提供时 eq null 为真，ne 非空字符串及 `not (externalId pr)` 也能匹配该记录。字符串不支持大小顺序比较，日期和布尔不接受字符串包含运算。co / sw / ew 使用字面子串，百分号、下划线和反斜杠不会变成 SQL 通配符；尾部空格保持实际含义。时间与响应中的毫秒数据比较，亚毫秒值不会被截断后误认为相等，范围边界按实际精度处理。

示例（作为 URL 参数时需编码）：

```text
(userName sw "alice" or userName eq "bob") and active eq true
not (externalId pr)
meta.lastModified ge "2026-10-01T00:00:00Z"
```

表达式最多 1024 字符、256 个词法 Token、32 个属性判断、16 层括号；比较字符串最多 255 字符。解析器只从字段表生成 SQL 标识符，值全部绑定参数，完整表达式始终在租户与资源所有权条件内分组。SQL 不返回其他租户、墓碑或已被人工接管的账号。表达式限制约束解析和 SQL 大小，不代表任意数据量的扫描成本上限；包含、否定和时间范围查询可能扫描较多租户数据，仍受入口名额 / 请求速率和应用 JDBC 查询超时约束，需要目标数据量验收。

支持 `startIndex`、`count`、`attributes` 或 `excludedAttributes`；默认每页 100 条，上限 100，负 count 按零处理，低于一的起始位置按一处理。按资源 UUID 固定排序，最大 offset 10000，超出返回 tooMany。排序、Groups、Bulk、POST search 和多值 / 方括号 valuePath 过滤尚未支持，未宣称支持整个 SCIM 过滤语言。

列表通过一条只读 SQL 同时返回总数与当前页，在当前 MySQL / H2 配置下使用同一语句快照，不获取租户策略写锁，也不因为读取创建租户策略记录。中间候选集合只选择合格资源 ID，响应字段随后连接最多一页的 ID，所有外层连接继续限定租户。count=0 或页位置超出结果时，仍返回正确 totalResults 和空 Resources。

与变更重叠的已开始读取可能返回变更前的完整快照；变更提交后发起的新读取看到新状态。分页的不同请求不共享长期快照。身份停用与权限变更仍独立提交并撤销登录，不能把目录页中的旧 active 值或旧版本当作当前写入授权；带旧 ETag 的条件更新仍返回 412。内部列表 API 拒绝嵌入已有写事务，防止继承旧快照或调用方持有的写锁。SQL 读取仍占用数据库连接、扫描资源及请求名额，因此不据此保证任意数据量下的查询或撤权延迟。

## 配置、准入与部署

先用全局后台创建受管组织和普通用户角色，再在受保护的 Spring 附加配置文件设置：

```yaml
agent:
  scim:
    enabled: true
    http-concurrency: 8
    tenant-requests-per-minute: 60
    global-requests-per-minute: 1200
    mutation-requests-per-minute: 60
    tenants:
      - id: team
        token-hashes: ["填写独立随机凭据的64位小写SHA-256摘要"]
        role-ids: [member]
```

通过 `SPRING_CONFIG_ADDITIONAL_LOCATION=file:/run/secrets/scim.yml` 交给应用，容器部署须自行只读挂载文件，所有副本保持相同配置。示例占位值不能通过启动校验，必须替换；没有默认同步凭据。原始凭据只交付企业目录，避免放在 URL、日志、源码或配置中。生产须使用 HTTPS 入口、准确的 `agent.login.public-origin`，并限制绕过 HTTPS 代理的后端访问；loopback HTTP 仅用于本机验证。响应 location 使用配置的公开 Origin，不从客户端 Host 推断。

每进程独立的无队列并发名额默认 8，上限 64；名额覆盖请求体读取及实际 JDBC 执行。请求体最多 32 KiB、完整读取期限 5 秒；客户端取消后，已经开始的 JDBC 操作继续占用名额直到结束。请求还受共享 DatabaseTasks 的总准入限制。同步名额或数据库准入满额返回 SCIM 503 / Retry-After: 1；租户默认每分钟 60 次、实例全局 1200 次固定窗口，超额返回 429 / Retry-After: 60。全局额度包含非法凭据尝试，进程内租户计数仅对已认证的配置租户建立。这层所有请求的额度按副本数相加，窗口边界可突发。

V31 另在租户策略行保存共享的变更预算，`mutation-requests-per-minute` 默认 60、范围 1–10000，跨所有使用同一数据库和一致配置的副本共享。POST 新建、PUT、PATCH 和 DELETE 在 JSON 完整解析及前置参数检查后、业务修改前占用一次额度；GET、发现接口、未认证 / 读体超限 / 读体超时请求不占用这层变更额度。业务请求非法、资源冲突、审计或业务事务回滚均不退回已提交的额度。因此它计量写入尝试，不是成功修改的账号数。

共享计数与窗口在现有租户行中更新，不为请求或密钥创建新表记录。读取数据库时间、持有租户锁后检查窗口；时间回退不会重置额度。达到上限返回 429 / Retry-After: 60，数据库不可用时拒绝执行账号变更。窗口由首次合格请求建立，一分钟过期后下次合格请求重新建立；不提供跨窗口的平滑速率。密钥轮换或应用重启不重置数据库计数，配置额度变更也不清空当前窗口，所有副本必须采用一致配置。备份恢复保留计数及窗口，仍受恢复隔离约束。目标目录同步风暴、多 JVM 和目标网络下的时效仍需负载验收。

从旧版本升级已有 SCIM 部署时，先关闭同步入口，完成全部 Gateway 升级和一致配置后再启用。V31 数据库迁移本身不会阻止旧版本 Gateway 继续执行原有写入；混用旧入口期间不能据此保证新的共享总额度。

指标 `agent.scim.http.active` / `limit` 表示名额占用和上限；`agent.scim.http.responses{outcome}` 仅含 success / unauthorized / not_found / conflict / limited / busy / invalid / unavailable 固定分类，无租户、账号、subject、凭据或异常标签。响应数不等于实际同步用户数，取消且未返回响应的请求不计入响应计数。

`agent.scim.mutation.admission{outcome=accepted|limited|unavailable}` 记录共享变更预算的准入结果。accepted 表示额度已提交，即使后续账号操作回滚也保留；unavailable 表示预算事务无法完成，不能据此当作账号操作已经成功。没有身份或异常标签。

后续继续完成目标企业目录的字段映射、真实同步 / 停用时效和多副本故障压力验收。Groups / 角色同步需要独立授权策略，不能直接把企业组名称视为应用管理员角色；人工介入后的所有权重新交接仍需显式管理流程。

## 双进程验证与复现

`ScimMultiProcessTest` 使用打包 JAR 的只读快照启动两个独立应用 JVM，每个包含 Gateway / Runtime / Worker 与独立数据库连接池，共用一个隔离 MySQL 测试库。同步配置写入权限受限的临时 YAML，只含摘要，通过 `SPRING_CONFIG_ADDITIONAL_LOCATION` 加载，两个节点和重启进程使用同一文件，清理时删除。它从两个 HTTP 入口并发提交 12 次不同账号写入，额度设为 5，验证总成功 5、限流 7；轮换密钥与重启一个节点后额度仍保留，另一租户独立，跨租户凭据拒绝。

同一场景从一个节点发起 OIDC、经另一个节点回调，再跨节点使用应用 Cookie / Token；在第二节点建立实际 WebSocket 与已接收任务，从第一节点发起 SCIM 停用，验证两端旧 Token 均失效、任务取消、连接 epoch 推进和 WebSocket 关闭。重新启用不恢复旧 Token，新 SSO 可再次访问两端。

当前场景还要求在明确确认身份失效后收到应用私有关闭码 4401；客户端据此启动 HTTP 身份续验，仍以 HTTP 结果决定是否重新认证，不清除待发命令。额外分类复核的名额满或使用旧服务版本时，仍可通过普通恢复路径复核授权，见[连接治理](connection-governance.md)。

测试需要 Java 21、已构建 JAR、专用 MySQL 测试实例及该工程现有测试凭据；未同时设置两个环境变量时默认跳过，不访问生产库。构建后执行：

```bash
MYSQL_TEST_URL=jdbc:mysql://127.0.0.1:3306/stream_agent \
AGENT_SCIM_TEST_JAR="$PWD/target/stream-agent-0.1.0-SNAPSHOT.jar" \
mvn -B -Dfrontend.skip=true -Dtest=ScimMultiProcessTest test
```

创建与删除的是随机 agent_test_ 测试库，两个子进程仅绑定 loopback。夹具使用 fake 模型、本机签名身份源、关闭 Redis / Kafka，并延长 Worker 轮询以保留待执行任务；不调用付费模型或企业目录。测试日志与去身份化 result.json 位于权限 700 的 target/scim-process-logs/cluster-*，凭据只放在子进程环境、不写入报告；运行使用的 JAR 快照在清理子进程后删除。CI 在 package 后显式执行同一场景。

该验证证明本机双 JVM 的共享计数、重启保留与跨节点撤权链路，不代表万连接负载、实际推理中的取消、生产 IdP、TLS、Redis 故障或撤权延迟 SLO。时延报告包含停用 HTTP 请求、两端授权检查和观察连接关闭，是一次夹具观测，不是分位数或吞吐结果。

## Compose 配置文件挂载

仓库提供可选覆盖文件。将上述 YAML 保存到仓库外的绝对路径，确保容器 UID 10001 可以读取，并导出 `AGENT_SCIM_CONFIG_FILE`。不要将原始同步凭据放进该文件，只填写摘要。覆盖文件不自动开启账号登录或 OIDC，仍须先完成两者配置。

在工程根目录启动本地完整栈：

```bash
export AGENT_SCIM_CONFIG_FILE=/absolute/private/scim.yml
docker compose -f compose.yml -f deploy/scim/compose.local.yml up -d --build --wait --wait-timeout 300
```

分角色部署使用对应的环境文件和两个清单：

```bash
docker compose --env-file deploy/distributed/.env -f deploy/distributed/compose.yml -f deploy/scim/compose.distributed.yml up -d --build --wait --wait-timeout 300
```

配置文件以只读方式挂载到 `/run/secrets/scim.yml`，源文件不存在时禁止自动创建目录。分角色覆盖为 Gateway、Runtime、Worker 使用同一配置，原有环境和音频卷由 Compose 合并保留。自定义扩容或多主机部署须在每台机器提供相同内容。修改后重新创建全部应用容器；后续操作持续使用相同的 `-f` 文件组合。若已有 `SPRING_CONFIG_ADDITIONAL_LOCATION`，先合并所需配置位置再使用覆盖文件，避免覆盖已有附加配置入口。

## Kubernetes 可选入口与配置挂载

默认 Kubernetes Gateway API 入口不发布 SCIM 路由。需要账号同步时，使用 `deploy/kubernetes-scim` 覆盖：它增加独立的 `HTTPRoute agent-scim`，将同一 TLS 主机上的 `/api/scim/v2` 前缀绑定到基础 `Gateway` 的 HTTPS 监听器，并为三个应用 Deployment 挂载同名 `agent-scim` Secret 的 `scim.yml`。入口证书继续使用 `agent-ingress-tls` Secret；SCIM 主机名须与基础 HTTPS 入口一致。保留原登录、WebSocket、存储和管理接口路由边界，不提供 Secret 默认内容。Gateway API CRD、Envoy Gateway 及转发信任设置按[分布式部署](distributed-deployment.md)准备。

先按基础部署流程准备 namespace、数据库及其他必需 Secret，并完成登录 / OIDC 配置。随后从受保护的本地文件创建同步配置 Secret，再应用覆盖：

```bash
kubectl -n stream-agent create secret generic agent-scim \
  --from-file=scim.yml=/absolute/private/scim.yml \
  --dry-run=client -o yaml | kubectl apply -f -
kubectl apply -k deploy/kubernetes-scim
```

文件只包含同步摘要、固定角色和准入设置。卷只读，权限 0440，基础 Pod 的 fsGroup 10001 提供读取权限；Secret 或必需 key 缺失时 Pod 不会以空配置继续启动。不要把渲染后的 Secret 保存到仓库或普通日志。此覆盖基于默认本地音频存储清单；同时使用 S3 时选择 `deploy/kubernetes-s3-scim`，它复用同一同步组件并继承 S3 存储补丁。准备相同的 agent-scim Secret、实际私有 bucket / region 和云端访问身份后，用 `kubectl apply -k deploy/kubernetes-s3-scim` 代替上述应用命令。联合覆盖移除本地音频 PVC，不会迁移已有音频；已有数据须先按音频迁移说明处理。

Secret 更新不热加载 Spring 配置，更新后须滚动重启 Gateway、Runtime、Worker 并等待全部完成。轮换先并存两个摘要，全部副本更新后切换目录凭据，再移除旧摘要并再次完成滚动更新；如需立即吊销，先阻断同步入口并等待全部旧副本退出。变更共享额度时同样需要一致配置。应用覆盖前替换示例 TLS 主机和证书，并验证外部目录能够到达入口。清单渲染通过不代表实际集群、Gateway API 控制器与数据面或企业目录联调已通过。
