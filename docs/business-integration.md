# 业务接入与流程模拟

本文描述原生 Session 会话中的业务工具适配与模拟验证，HTTP/WS 使用原生身份协议。业务后端使用 API Key 时，无工具生成见[v1](application-api.md)，显式 serviceScoped 只读工具任务见已实现但默认关闭的[P1 / v2](agent-tasks.md)。本文的原生用户工具和写入示例不会自动开放给 v2；人工交互与受控写入仍是[后续计划](agent-platform-plan.md)。

本轮实现两个外部业务适配示例：只读FAQ、工单查询与备注写入。两者共用现有HTTP/WS、SessionRuntime、RunWorker、Agent配置、权限、工具账本和输出恢复，不修改这些核心类，也不新增依赖或插件SPI。示例默认关闭，仅在worker/all角色显式启用。

后续增加资源分配、通知入队和配额扣减三个不同语义的场景，正常/异常/边界用例统一记录于[业务验证分类](business-scenario-validation.md)。

这验证了现有`ToolRegistry.register`可作为第一批业务接入点。参考业务API和测试规划模型都是确定性fixture，尚未接入真实业务系统，不代表生产业务验收、模型规划质量或10万规模业务容量。

## 实际交互

```mermaid
flowchart LR
  U[已验证用户] --> S[现有会话API / WebSocket]
  S --> R[Runtime / 持久Run]
  R --> W[现有Worker]
  W --> A[Agent工具白名单与调用者权限]
  A --> T[ToolEngine / 账本 / 并发 / fencing]
  T --> F[FAQ业务适配器]
  T --> B[工单业务适配器]
  F --> API[外部业务API]
  B --> API
  API --> ACL[资源ACL与业务幂等]
```

| Agent | 工具 | 副作用 |
|---|---|---|
| `faq-business` | `example_faq_search` | 只读，返回answer/source |
| `ticket-business` | `example_ticket_get` | 只读，返回ticket_id/status/summary |
| `ticket-business` | `example_ticket_operation_get` | 只读，返回已授权操作的结构化回执 |
| `ticket-business` | `example_ticket_add_note` | 写，执行已登记操作，返回APPLIED回执 |

业务代码位于`src/main/java/org/streamagent/worker/tools/examples/`。注册表、会话、执行器、数据表及协议无需为这两个业务新增分支。参考Agent配置在`examples/business-reference/{faq,ticket}-agent.json`。

## 一条命令验证完整链路

需要Java21、Maven、Python3；没有真实模型、Redis或MySQL依赖，测试使用独立H2、随机端口、验证过的测试JWT及本地模拟业务API：

```sh
JAVA_TOOL_OPTIONS=-Duser.timezone=UTC mvn -B -Dfrontend.skip=true \
  -Dtest=ReferenceBusinessClientTest,ExampleBusinessConfigurationTest,BusinessAdaptersIntegrationTest test
```

测试通过真实HTTP创建指定Agent的会话，经WebSocket提交命令，由原Worker运行确定性模型工具循环，再访问独立Python业务API。确定性模型只存在于测试配置，不修改生产fake模型。

验收包括：取消/撤销会话后迟到的工具计划不产生业务写入、两个Agent共用内核、Agent工具集合隔离、调用者缺少写权限时不访问上游、跨租户/用户资源拒绝、模型伪造tenant参数被schema拒绝、非法业务结果不进入模型上下文、重复客户端命令不重复写、上游幂等键冲突，以及写已发生但连接丢失时记录UNKNOWN且不自动重试；跨Run/业务服务重启核对和重复提交不新增备注、并发提交只产生一份效果、回执关联错误不被接受为成功。

## 业务API契约

所有端点使用POST JSON，固定业务路径，适配器不允许模型提供URL。基地址来自部署配置，仅接受HTTPS origin或localhost/127.0.0.1/IPv6 loopback HTTP origin，不跟随重定向，不包含userinfo、查询参数或路径。响应有16KiB硬上限，期限取剩余工具预算与5秒的较小者。

| 路径 | 请求正文 | 成功正文 |
|---|---|---|
| `/knowledge/search` | `{"query":"…"}` | `{"answer":"…","source":"…"}` |
| `/tickets/get` | `{"ticket_id":"ticket-a"}` | `{"ticket_id":"ticket-a","status":"open","summary":"…"}` |
| `/operations/get` | `{"operation_id":"op-a"}` | 结构化PREPARED/APPLIED回执 |
| `/tickets/add-note` | `{"operation_id":"op-a"}` | APPLIED回执；相同操作只生效一次 |

业务系统另有`POST /operations/prepare`，接收`operation_id/ticket_id/note`，验证身份、资源ACL并保存不可变意图；它不注册为模型工具，也不在参考Worker客户端的允许端点内。业务端自行分配并保存operation_id，不能由模型生成新ID绕过去重。

工具参数/结果有严格schema和长度限制，未知参数被拒绝。请求头中的`X-Business-Tenant`和`X-Business-User`只能来自ToolEngine从会话读取的已验证身份；服务端部署凭据放在Authorization Bearer中，不交给模型。写操作的Idempotency-Key为业务端已登记的operation_id，X-Tool-Call-Id保留账本call_id作为调用审计。

业务服务必须先验证服务凭据，再验证用户/租户对具体资源的权限。这些头本身不是可供公网用户自证身份的签名凭据。已有工具scope允许调用某工具，不等于拥有所有工单的权限；system prompt中的明确意图提示也不构成持久化审批，敏感写业务仍需服务端批准机制。生产业务应校验可信服务身份及其委派范围，按自己的ACL执行查询和写入。

本示例约定400/401/403/404/409/422是明确拒绝且没有新增副作用；适配器将其记录为确定失败。其他异常状态、超时、连接中断或不可解析的写响应均保留不确定语义；不能以模糊5xx声明“肯定没写成功”。读请求可沿用现有只读重试策略，写请求不自动重试。本轮已区分业务operation_id和工具call_id：新Run可以产生新call_id，但同一个业务操作仍使用原operation_id。业务端校验主体、资源和不可变参数摘要，不接受用同一ID更换载荷；换新operation_id表示新的业务操作，不能当作原操作重试。

## 手工启动模拟业务服务

在独立终端设置自己的演示凭据，再启动：

```sh
export REFERENCE_BUSINESS_SERVICE_TOKEN="$(openssl rand -hex 24)"
python3 examples/business-reference/server.py --port 18090 --database data/business-reference.sqlite3
```

将同一凭据安全地提供给本地演示Worker：

```text
AGENT_EXAMPLES_BUSINESS_ENABLED=true
AGENT_EXAMPLES_BUSINESS_BASE_URL=http://127.0.0.1:18090
AGENT_EXAMPLES_BUSINESS_SERVICE_TOKEN=<与模拟服务相同的凭据>
AGENT_AUTH_ENABLED=true
AGENT_TOOLS_ENABLED=true
AGENT_TOOLS_ALLOW_WRITES=true
AGENT_TOOLS_ALLOWED=example_faq_search,example_ticket_get,example_ticket_add_note,example_ticket_operation_get
```

使用独立端口和数据库的演示部署，沿用[本地环境隔离](local-load-testing.md)。分角色部署时服务凭据仅注入Worker，工具部署白名单在管理端与Worker保持一致。开启示例但未开启身份认证、缺少凭据或基地址无效时启动失败；关闭示例时无需这些配置。

通过[管理后台](admin-console.md)创建两个Agent，配置字段可参考上述JSON，也可经已有`POST /api/admin/console/agents`提交（仍需管理员Cookie/Origin/CSRF）。会话创建使用现有`POST /api/sessions`的`agent_id`选择业务，已验证身份仍需具有该Agent权限。

手工演示需要能实际选择工具的兼容模型，原生产`fake`模型只返回文字，不会主动调用业务工具。无模型凭据时运行上述集成测试即可验证确定性完整流程。模拟API为tenant-a/tenant-b的alice/bob返回各自FAQ；工单ticket-a仅允许tenant-a的alice访问。请使用身份源真实签发、且与这些演示主体匹配的凭据；没有这些主体时以集成测试为参考接入自己的业务API和ACL。

模拟服务仅绑定127.0.0.1；操作、载荷摘要、备注和回执保存于指定SQLite库，写入效果和APPLIED回执在同一事务提交。重启同一库继续核对与去重；仍是参考实现，未验收真实业务部署。`--faults`仅用于契约测试，启用断连等故障和经服务凭据保护的fixture元数据端点；请求历史仅在该模式记录，最多保留最新256条。正常演示不收集请求历史，也不暴露诊断端点。

## 如何接入第三个业务

1. 新建业务适配类，通过构造注入ToolRegistry及自己的业务客户端，调用已有register，定义参数/结果schema与读写标志。不要修改RunWorker或SessionRuntime。
2. 从Invocation读取可信身份、callId及剩余期限，不从模型参数接受tenant/user、服务密钥或任意URL。保持网络和结果有界。
3. 在业务API内做资源ACL和幂等；不要直接更新框架的session/run表，不把业务写入包在框架数据库长事务中。
4. 显式装配适配类，加入部署工具白名单与Agent白名单，并配置调用者工具scope；写还需部署允许和`tools:write`。
5. 复用本轮测试形态，证明授权拒绝没有副作用、超时不盲目重做写、未知结果可核对，且两个业务之间无越权或历史串用。

应用能力已支持模型绑定、执行配置和结构化生成协议；本文的原生工具适配尚未通过应用 API 开放。工具型应用任务、自定义上下文贡献和持久人工审批按[中台实施计划](agent-platform-plan.md)分阶段交付。

## 业务操作闭环

业务方先登记意图，模型工具只引用操作。示例登记请求如下，服务凭据由可信业务服务持有，不能交给浏览器或模型：

```sh
curl --fail-with-body http://127.0.0.1:18090/operations/prepare \
  -H "Authorization: Bearer $REFERENCE_BUSINESS_SERVICE_TOKEN" \
  -H 'X-Business-Tenant: tenant-a' -H 'X-Business-User: alice' \
  -H 'Content-Type: application/json' \
  --data '{"operation_id":"followup-ticket-a-001","ticket_id":"ticket-a","note":"Please investigate delivery"}'
```

随后以具备权限的身份请求工单Agent执行该operation_id。登记操作不是人工审批机制；真实业务应在自己的批准流程后才允许登记或应用敏感操作。示例共享服务凭据用于演示委派，生产服务还需约束具体服务身份的主体委派权限。

回执示例（具体receipt_id/hash由业务端返回）：

```json
{
  "schema_version": 1,
  "operation_id": "followup-ticket-a-001",
  "resource_type": "ticket",
  "resource_id": "ticket-a",
  "request_hash": "<业务端生成的64位十六进制摘要>",
  "outcome": "APPLIED",
  "receipt_id": "<业务端生成的备注回执ID>"
}
```

PREPARED表示已登记但未应用，receipt_id为空；APPLIED表示事务已提交，receipt_id非空。模型工具结果由schema校验，并关联请求的operation_id；写入前后还核对resource_id/request_hash。未知写保持原工具账本UNKNOWN，后续核对结果记录在新的Run/工具调用中，不改写原始观察。

写工具先查询已登记操作。若已APPLIED，直接返回可信回执，不再发送写请求；若PREPARED，才申请同一操作的业务写入。查询是当时快照，跨调用的并发安全仍由业务端事务和唯一键保证，不依赖“先查后写”本身。未登记ID、其他主体的操作、模型附带note/tenant等额外参数均被拒绝。

目前结构化回执复用现有工具账本/result_json保存，可通过原工具审计接口关联到Run。Run或generation.completed仅代表执行完成，不能替代APPLIED业务回执。应用 `/api/v1/tasks/{id}/result` 返回经过 Schema 校验的生成结果；工具操作的通用可信回执 API、操作登记的框架 HTTP 入口和持久审批状态尚未实现。

## 按业务流程串联模拟

以“配送工单追加跟进备注”为例，串联依据是同一operation_id，而不是把多个Run硬编码为框架内部工作流：业务方登记意图并保存ID，Agent执行一次Run，业务方根据可信回执推进自身状态；若结果未知，新Run负责核对。

| 步骤 | 业务动作 | 框架状态 | 业务状态 |
|---|---|---|---|
| 1 | 业务系统为ticket-a登记备注操作 | 尚无Run | PREPARED，备注数0 |
| 2 | 用户通过ticket-business请求应用操作 | Run执行，工具做预查询与写前复核 | 业务事务写入备注并提交APPLIED回执 |
| 3 | 故障模拟：业务已提交但返回前断连 | 原工具UNKNOWN，原Run失败 | APPLIED，备注数1 |
| 4 | 重启业务服务，新Run查询同一操作 | 新查询Run完成；原UNKNOWN不被改写 | 返回原APPLIED回执及同一receipt_id |
| 5 | 再次提交同一操作 | 写工具预查询后返回回执，不再发送写请求 | 备注数仍为1 |

可以只运行这条完整故障恢复场景（确定性规划模型、真实HTTP/WS/Worker、本地SQLite业务服务）：

```sh
JAVA_TOOL_OPTIONS=-Duser.timezone=UTC mvn -B -Dfrontend.skip=true \
  '-Dtest=BusinessAdaptersIntegrationTest#uncertainWriteCanBeReconciledAcrossRunsAndBackendRestartWithoutRepeatingTheEffect' test
```

运行整个BusinessAdaptersIntegrationTest则另外覆盖正常读写、越权、伪造参数、重复命令、取消与撤销会话。它是自动化业务模拟入口；默认生产fake模型不会自行调用工具，不应以网页中的模拟回复代替这条验收链路。

## 多步骤适配器的写前复核

ToolEngine创建的Invocation现在携带实时执行/授权检查。适配器应在每个外部请求发送前调用`context.checkActive()`，而不是只在进入整个工具时检查一次。参考客户端已接入此检查，尤其在读完PREPARED后、尚未发送业务写请求时重新核对权限、Run状态、租约和期限。

回归用阻塞预查询分别验证取消、撤销会话、收回工具权限和租约失效，放行查询后写请求数均为0。原有Invocation构造签名保持可用；直接构造的上下文不替代由ToolEngine提供的可信执行/授权检查。

该检查不能原子覆盖框架与外部系统，也不能撤回已经发出的HTTP请求或已提交业务写入。已发送请求的不确定结果仍通过业务回执与幂等核对处理，不承诺取消能回滚外部副作用。

## 其他三种业务场景

三种场景共用现有执行内核，新增代码仅在参考适配器及模拟业务API中。分别创建`resource-business`、`notification-business`、`quota-business`，配置文件在同一examples目录。

| 场景 | 写工具 / 回执查询工具 | 业务语义 |
|---|---|---|
| 资源分配 | example_resource_reserve / example_resource_operation_get | 两用户竞争room-a同一时段的一个名额；一个APPLIED，另一个REJECTED/resource_unavailable |
| 通知入队 | example_notification_send / example_notification_operation_get | 固定接收对象/正文，只入队一次；QUEUED不等于已送达 |
| 配额扣减 | example_quota_consume / example_quota_operation_get | 初始整数配额5，不允许扣成负数；不足时REJECTED/quota_exceeded |

可信业务调用方通过`POST /scenarios/prepare`登记：

```json
{"operation_id":"reserve-001","kind":"resource_reserve","resource_id":"room-a"}
```

```json
{"operation_id":"notification-001","kind":"notification_send","resource_id":"contact-alice","message":"Meeting starts at 10:00"}
```

```json
{"operation_id":"quota-001","kind":"quota_consume","resource_id":"account-alice","units":3}
```

沿用工单示例相同的服务凭据与可信主体头。应用与查询使用`/scenarios/apply`和`/scenarios/get`，正文由适配器构造operation_id及expected_kind；模型参数只允许operation_id，不能指定kind、资源、金额/单位或通知正文。业务端每次复核操作归属及kind，防止把已登记通知交给配额/资源工具执行。

部署白名单需要显式加入上述6个工具，Agent配置仅允许自己领域的两个工具，调用者也需对应tool scope，写还需tools:write。原工单/FAQ工具和回执schema保持兼容。扩展回执新增operation_kind与reason，明确区分已应用、已入队和业务拒绝；已作出的REJECTED决定也持久保存，重提同一ID不变成另一项操作。

只运行这三种场景：

```sh
JAVA_TOOL_OPTIONS=-Duser.timezone=UTC mvn -B -Dfrontend.skip=true \
  -Dtest=ScenarioBusinessIntegrationTest test
```

通知在本地SQLite队列落记录，不会真实发送消息；这些场景没有接入真实模型、支付或资源系统。更多正常、异常、边界与未测范围见[分类验证记录](business-scenario-validation.md)。
