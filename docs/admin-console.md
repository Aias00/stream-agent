# 管理后台与多个 Agent

## Agent 编辑与 AI 草稿

日常编辑保留名称、业务指令、接收新任务和工具选择；上下文预算、工具重试和执行处理器默认折叠。实际生效面板通过 `GET /api/admin/console/agents/limits` 获取部署上限，逐项显示设置、部署、生效值，并可显式恢复部署默认预算。用户权限和租户配额仍会进一步收紧，写工具仍受部署开关控制。

保存前统一调用 agents/validate，再使用原 revision 保存；预检不代表占有版本，真正保存仍会检查并发冲突。保存 Agent 不会发布或修改冻结的业务能力版本；需要在“应用接入”显式发布新版本。

AI 助手使用 `POST /api/admin/console/agents/assist`，需要有效管理员 Cookie、Origin 和 CSRF。部署设置 `AGENT_ADMIN_AI_ENABLED=true` 且默认模型为 compatible 才可用，默认关闭。复用默认模型的部署地址和凭据，不接受浏览器提供模型地址、密钥或工具执行请求。它生成新建 Agent 的 ID、名称、提示词、工具选择与全部预算表单项。工具只能来自部署允许目录，预算不得超过部署上限；编辑时保留原 ID，新建时允许生成 ID，版本、启停和处理器始终保留。它不能提升用户权限或部署权限。

输入不超过 4000 字符，每个进程最多同时 2 个请求，35 秒超时、输出上限 2048 token，不自动重试。跨副本没有共享 AI 助手限流或费用配额；调用会产生模型费用，尚未纳入业务 Run 的用量台账。自定义 Provider 必须支持非流式 OpenAI Chat Completions。模型响应进行 JSON/字段/工具引用校验，并再次预检；不合法则拒绝，不保存配置。AI 输出通过校验后直接填入当前表单，无需再点击应用；管理员检查并点击保存才会创建或更新。生成期间表单若被修改，迟到响应会丢弃，避免覆盖编辑。空白新建表单也能直接生成。

生成时会将描述、当前可生成的表单字段（不含处理器、启停或版本信息）、部署允许工具名和预算上限发送到部署模型，请勿填入密钥或隐私。没有通用业务工具调用、知识库绑定、自动发布或自动试运行；本轮不改变模型连接、知识库和能力版本的管理方式。可继续完全手工配置，不依赖 AI 可用性。

验证：AgentAssistantTest 覆盖本地 HTTP 生成、受保护字段、工具越权、预算越界、空白新建表单、重复/多余 JSON、关闭和 fake 模式；admin-processors 浏览器测试覆盖高级折叠、生效限制、草稿确认、迟到响应、预检和保存冲突。测试仅使用本地模拟 Provider，不调用真实模型。

V53 源码新增[应用后端委派与连接登记](application-delegations.md)：按应用固定用户声明及授权范围，执行 / 人工回复复核失效；连接仅引用部署目录，尚未增加业务 HTTP / 写入适配器。当前运行服务仍是 V51。

管理页面位于 `/admin/`，聊天页面提供“管理后台”入口。后台可以管理多个 Agent、组织成员与角色、查看租户与用户目录、设置权限上限与租户配额、阻断身份，以及查看操作审计。后台默认关闭，没有内置管理员密码、公开测试密码或自动创建的生产账号。

![管理后台实际页面，模拟模型与匿名聊天部署](images/admin-console.png)

## 首次启用

管理登录使用部署方自行生成的 `AGENT_ADMIN_KEY`。它与普通用户 JWT 独立；拿到用户 scope 或某个聊天会话的恢复凭据，不能登录后台。全局后台仅供平台管理员。可通过[租户管理员委派](tenant-administration.md)分别授予受限成员 / 角色 / 普通账号维护、已有密码重置与管理审计能力，受委派成员使用聊天页的独立用户身份入口。成员邀请和更多后台管理角色尚未实现。

已有 `.env` 时编辑原文件；首次部署可复制 `.env.example`。在自己的终端生成随机密钥，例如运行 `openssl rand -hex 32`，将输出仅保存到本机 `.env` 或部署 Secret 的 `AGENT_ADMIN_KEY`，不要提交、截图或发给普通用户。启用时要求密钥至少为 32 个 UTF-8 字节。

```dotenv
AGENT_ADMIN_CONSOLE_ENABLED=true
# AGENT_ADMIN_KEY 填写在本机生成的私有随机值，此处没有可用默认值。
AGENT_ADMIN_KEY=
AGENT_ADMIN_COOKIE_SECURE=true
# 反向代理终止 HTTPS 时设置准确的外部 Origin，不带路径。
AGENT_ADMIN_PUBLIC_ORIGIN=https://your-management-host.example
```

本机 HTTP 开发可显式设置 `AGENT_ADMIN_COOKIE_SECURE=false`，同时保持服务只对本机或受控网络开放；默认的 Secure Cookie 用于 HTTPS。不要在共享机器、公共 HTTP 入口或面向普通用户的页面公开管理密钥。管理后台和用户聊天共用应用 HTTP 端口，Actuator 的独立管理端口不承载该页面。

根目录 Docker Compose 已传入这些配置、JWT 认证配置与租户配额。保存后执行：

```bash
docker compose up -d --build --wait --wait-timeout 300
```

本机无 HTTPS 代理的开发入口是 `http://127.0.0.1:8080/admin/`，此时需选择上面的显式 HTTP Cookie 配置，`AGENT_ADMIN_PUBLIC_ORIGIN` 留空或设为完全相同的 HTTP Origin。仅 `docker compose restart` 不会更新容器环境变量。裸 Java 使用 `scripts/dev.sh` 会加载 `.env`；直接运行 JAR 需自行导出环境变量。

| 配置 | 默认值 | 行为 |
|---|---|---|
| `AGENT_ADMIN_CONSOLE_ENABLED` | `false` | 关闭时 `/api/admin/console` 管理接口不可用 |
| `AGENT_ADMIN_KEY` | 空 | 启用管理后台时需至少 32 字节；不下发到页面配置 |
| `AGENT_ADMIN_COOKIE_SECURE` | `true` | 管理会话 Cookie 标记 Secure；HTTP 开发须显式关闭 |
| `AGENT_ADMIN_PUBLIC_ORIGIN` | 空 | 未设置时匹配请求自身 Origin；设置后只接受该准确外部 Origin |

多应用 Gateway 部署共享数据库和相同管理配置。示例分布式 Nginx 默认阻断 `/api/admin` 和 `/actuator`；Kubernetes Gateway API 公共 `HTTPRoute` 也不发布这两类接口及 `/admin/` 页面。启用后台后仍需通过受控管理入口配置准确路由、TLS 与 Origin，不要把所有运维接口一起放开。管理域名必须同时提供页面资源与 `/api/admin/console`，保证 Cookie 与 CSRF 同源。Kubernetes 入口与转发头信任边界见[分布式部署](distributed-deployment.md)。

## 管理会话与浏览器安全

登录请求为 `POST /api/admin/console/login`，正文 `{ "key": "本机输入的管理密钥" }`。前端提交后清空输入，不把部署密钥写入 localStorage、IndexedDB、聊天上下文或普通 API 请求头。服务端验证后创建持久化管理会话，数据库保存凭据摘要；Cookie 为 `stream_agent_admin`，具有 `HttpOnly`、`SameSite=Strict`，路径限制在 `/api/admin/console`。会话绝对有效期为 30 分钟。

管理页面从已认证会话取得 CSRF token，保留在页面内存。写操作需要管理 Cookie、准确的 `Origin` 以及 `X-CSRF-Token`；登录也校验 Origin。服务端不根据任意 `X-Forwarded-*` 头猜测可信外部地址，TLS 代理应设置 `AGENT_ADMIN_PUBLIC_ORIGIN`。页面遇到 401 会清理已载入的管理数据并返回登录；退出会撤销服务端管理会话。

管理密钥轮换会使旧管理 Cookie 失效；多 Gateway 应同步更新配置，避免节点之间使用不同密钥。普通服务重启在数据库、密钥和有效期保持不变时可恢复管理会话，刷新页面会重新取得内存 CSRF token。

后台入口开关与用户认证开关独立：匿名开发时可以配置 Agent，但用户权限、租户配额与身份阻断的变更要求 `AGENT_AUTH_ENABLED=true`，未开启时返回 409。使用这些功能前，必须在 Gateway、Runtime、Worker 配置一致的可信 JWT / JWKS 身份源，详见 [身份与租户治理](security-tenancy.md)。管理后台不签发用户 JWT，也不负责账号注册或登录跳转。

登录限流为当前节点看到的每个来源 IP 每分钟 10 次、节点总计每分钟 60 次，成功和失败均计入。最多保留 1024 个来源状态；不信任客户端提供的转发 IP。反向代理后的多个用户可能共用代理 IP 的额度，各节点也不共享限流计数。超过限制返回 429。

管理 JSON API 均位于 `/api/admin/console`，响应禁止缓存：

| 路径 | 方法与用途 |
|---|---|
| `/login`、`/session`、`/logout` | POST 登录、GET 恢复管理会话与内存 CSRF、POST 退出 |
| `/integrations/execution-definitions`、`/integrations/execution-definitions/{id}/versions/{version}` | GET 版本目录、POST 不可变三模式发布、PUT 启停；要求统一执行开关 |
| `/integrations/execution-drafts`、`/execution-drafts/{id}` 及其 `/preflight`、`/publish`、`/archive`、`/diff` | 草稿摘要 / 明细、CAS 保存、预检、原子发布、归档及版本差异；子路径同属 integrations 前缀 |
| `/integrations/clients/{id}/execution-bindings`、`/{name}`、`/{name}/history` | 应用活动版本、CAS 切换 / 停用 / 回滚、不可变变更历史 |
| `/integrations/agent-capabilities`、`/integrations/sandbox-policies` | GET v2 工具能力与部署沙箱策略目录；POST agent-capabilities 发布冻结工具契约，后台可选择预置 Sandbox 策略 |
| `/integrations/clients/{id}/execution-grants` | GET / PUT 独立统一能力授权，使用 expectedRevision；基础能力授权仍须满足 |
| `/integrations/clients/{client}/execution-trials` 及其能力目录、任务、结果和取消子路径 | 使用管理 Cookie 和所选有效 Key ID 进行真实试运行、分页查询及明确 CAS 取消；详见[试运行契约](api/execution-trials-openapi.json) |
| `/overview` | GET 供应商公开概况、部署工具上限、身份开关、计数与权限目录 |
| `/agents`、`/agents/{id}` | GET 目录 / 配置，POST 新建，PUT 更新指定 Agent |
| `/execution-processors` | GET 当前管理节点已部署且获白名单允许的处理器目录，含类型、版本、说明及可选配置 Schema |
| `/agents/validate` | POST 完整 Agent 配置进行保存前预检；不保存配置 |
| `/integrations/capabilities/validate`、`/integrations/agent-capabilities/validate` | POST v1 / v2 发布正文进行组合预检；与对应发布接口一样接受可选查询参数 `expectedAgentRevision` |
| `/tenants`、`/tenants/{tenant}/users` | GET 分页目录 |
| `/tenants/{tenant}/users/{user}/permissions` | GET 策略；PUT 提交 revision、permissions、allowedAgents |
| `/tenants/{tenant}/quota` | GET / PUT 租户配额 |
| `/tenants/{tenant}/resources` | GET / PUT 租户在线连接与执行并发上限 |
| `/tenants/{tenant}/organization` | GET / PUT 组织策略与版本 |
| `/tenants/{tenant}/roles`、`/roles/{role}` | GET 角色目录、PUT 角色策略与版本 |
| `/tenants/{tenant}/members`、`/members/{user}` | GET 成员分页 / 明细、PUT 成员角色与版本 |
| `/tenants/{tenant}/blocked`、`/tenants/{tenant}/users/{user}/blocked` | PUT 提交 `{ "blocked": true/false }` |
| `/audit` | GET 分页审计，可用 tenant 限定租户 |

格式或字段无效返回 400，管理会话无效 / 过期返回 401，Origin / CSRF 或安全传输校验失败返回 403，后台未开启或 Agent 不存在返回 404，并发版本冲突返回 409。普通聊天会话凭据不能替代这些接口的管理 Cookie。

## Agent 配置与会话绑定

可创建多个有独立 ID 的 Agent，分别保存名称、系统提示词、启停状态、上下文字符预算、历史轮数、自动 RAG top K、输入 / 输出 / Run token 预算、允许工具、调用总数及只读工具额外重试次数。Agent ID 为 1–64 位字母、数字、下划线或短横线，区分大小写；创建后不能修改 ID，目前不提供删除入口。

各 Agent 共用部署配置中的供应商接口、API 凭据和模型名。后台只显示必要的供应商模式、模型标识和“密钥是否已配置”，不读取或修改 API 密钥、Base URL、JWKS、MCP 凭据或 Sandbox 主机权限；这些仍由部署方通过环境变量或 Secret 管理。`fake` 模式下修改 Agent 提示词不会将模型切换为真实供应商。

Agent 的工具集还受部署注册目录、`AGENT_TOOLS_ENABLED`、`AGENT_TOOLS_ALLOWED` 和写开关约束。后台允许列表只能从部署已开放的工具中选择，不能注册任意工具、开启宿主命令或绕过用户资源权限。输入、输出及调用预算保存前有服务端边界校验；无效配置返回 400，不静默改为其他数值。

聊天端创建新对话时可选择有权使用且已启用的 Agent。`POST /api/sessions` 正文支持 `client_stream_id` 和可选 `agent_id`；省略 ID 时优先选择有权使用且启用的 `default`，否则使用首个可用 Agent。没有可用 Agent 时拒绝创建。服务端同事务保存 `agent_session.agent_id`，旧会话升级时绑定 `default`；后续文字、音频、打断、重试和恢复始终使用该会话的 Agent，客户端不能借助命令字段换绑。

创建会话时按已验证 JWT 主体检查 Agent 权限；已有会话可通过 `GET /api/sessions/{id}/agents` 读取按权限裁剪的可用列表，只返回 ID 与名称，需要该会话的恢复凭据和 `X-Client-Stream`，启用用户认证时还需要当前同一所有者的 JWT `X-Identity-Token`。当前没有单独的 JWT Agent 目录接口。后台目录中的完整配置不下发到普通聊天端。普通聊天的[账号隔离](user-isolation.md)独立于管理 Cookie，退出或切换用户不会改变管理员权限。会话历史在当前浏览器按原有规则保存，切换 Agent 不会把已有对话历史、知识或记忆自动复制给新对话。

执行开始时读取该会话绑定的 Agent 配置，在该次执行内固定使用同一份配置。修改提示词、工具或预算影响后续执行；已开始执行的任务继续按自己的配置处理。快照是当前执行内的一致配置，不提供模型输出中间的跨重启续跑；显式重试产生新 Run，并读取当时配置。停用 Agent 阻止新会话和新任务，不自动取消此前已接受的任务，旧会话的历史仍可读取；若要立即撤销某个用户对 Agent 的访问，应调整用户的允许 Agent 范围或阻断身份。每个 Run 仍由一个 Agent 执行；[v3 统一执行](executions.md)可通过已发布的单 Agent、固定模板或有界动态协作协调持久子任务。“应用接入 → 统一执行能力”提供模式、Schema、预算和模式 JSON 的版本编辑、发布、复制及启停；应用另有独立统一能力授权。没有图形流程编辑器或定时调度。

“统一执行能力”默认使用持久 JSON 草稿：保存后预检，再发布当前修订；原直接发布表单位于折叠的兼容入口。支持从已发布定义复制、比较版本、归档草稿；应用授权旁提供活动绑定和历史回滚。网络结果未知时锁定重复提交，读取同一记录核对，保留本地编辑。完整行为见[定义治理](execution-governance.md)。

Agent 和用户策略都使用 `revision` 检查并发修改。已有配置更新必须提交刚读取的版本；版本不一致返回 409，页面保留未提交内容，由管理员选择重新加载后再编辑，避免覆盖另一个管理员的新配置。

## 执行处理器与保存前检查

Agent 编辑页可添加、删除和上下移动已部署的执行处理器，保存为有序的 `processors.bindings`，最多 16 项，同一个 `id@version` 不能重复。列表顺序决定同类处理器的装配顺序，执行阶段仍由内核固定；移动列表不能把结果验收改成模型调用前执行。模型处理器按列表顺序嵌套包装，靠前者在外层。未配置处理器的 Agent 继续使用原执行流程。

四个内置处理器提供专用表单：补充上下文 `context.static@1`、模型输出字符上限 `model.output-limit@1`、禁止调用的工具 `tool.deny@1`、结果必需字段 `result.required-fields@1`。结果字段指顶层字面名称，字段值不能为 `null`；例如 `recipe.name` 表示一个带点号的字段名，不会解析为嵌套路径。其他已部署处理器使用 JSON 配置编辑，可查看实现方提供的 `configSchema`；该 Schema 可以为空，服务端校验才是最终依据。

目录来自 `GET /api/admin/console/execution-processors`，返回当前管理节点可用的实现，不是插件安装入口或所有 Worker 的在线清单。目录读取失败或已有版本缺失时，页面保留原配置，不自动删除或替换。可显式移除缺失项后重新校验；也可在其他配置保持不变时，仅关闭“接收新任务”。这种纯停用操作仍检查当前 `revision`，但不会因本节点失去处理器或工具实现而阻止停用；同时修改其他字段或重新启用仍需完整校验。

保存涉及处理器的 Agent 时，页面先调用 `POST /api/admin/console/agents/validate`，再提交创建或更新。预检正文与保存使用同一份完整 Agent 配置，返回 `agentId`、`revision`、`processorPlanSha256` 和 `processorCount`。预检不保存配置、不执行模型或工具、不创建任务，也不写操作审计；最终保存仍重新校验并执行 revision 检查。修改 Agent 不会自动发布新能力版本，已发布能力继续使用冻结的处理器计划。

## 能力发布前检查与 Agent 版本

应用接入的 v1 能力和 v2 Sandbox 能力表单会先做发布预检，再发送真正的发布请求。接口分别是 `POST /api/admin/console/integrations/capabilities/validate` 与 `POST /api/admin/console/integrations/agent-capabilities/validate`，正文沿用各自发布格式：v1 是能力对象，v2 是包含 `capability` 和 `agentTaskPolicy` 的对象。检查使用服务端已保存的 Agent，不接受浏览器未保存草稿作为发布快照。

发布预检检查 Schema、模型绑定、执行配置、Agent / 工具约束、处理器版本与配置，并检查能够明确判定的组合冲突。例如结果 Schema 禁止某个字段或只允许其值为 `null`，而处理器要求该字段非空时，会拒绝发布。组合不兼容返回 `422 PROCESSOR_PUBLICATION_INCOMPATIBLE`。这不是通用 Schema 可满足性证明，也不能保证自定义插件全部语义正确、模型一定产生合格结果或存在在线兼容 Worker。

Agent 系统指令仍允许最多 8,000 字符。能力发布生成的格式约束和结果 Schema 单独冻结，不占用这个编辑上限；二者合计仍受 Agent 与部署上下文上限的较小值约束，并至少保留 1,000 字符余量。确定超出时预检与发布返回 `422 PUBLICATION_CONTEXT_EXCEEDED`，页面提示缩减内容或调整上下文配置。实际请求的输入、身份、技能和模型 Token 预算仍在执行时检查。

预检响应包含 `capabilityId`、`version`、`agentId`、`agentRevision`、`protocolVersion`、`processorPlanSha256` 和 `processorCount`。页面用该 Agent 版本作为后续发布的前置条件，例如 `POST /api/admin/console/integrations/capabilities?expectedAgentRevision=3`；v2 表单同时将所选 Agent 的 revision 用于预检与发布。预检与发布读取到的版本不符时返回 `409 AGENT_REVISION_CONFLICT`，应核对最新配置后重新检查。参数可选，旧客户端不传时仍按发布当时读取的 Agent 配置生成快照；它不是能力版本号，也不会进入冻结定义 JSON。

预检不执行模型、工具或 Sandbox，不创建任务、不发布能力、不写操作审计，也不会预留能力版本。正式发布会重新检查并写入不可变定义与发布审计；其他管理员仍可能先发布相同 `id@version`，此时返回 `409 CAPABILITY_VERSION_EXISTS`。发布结果未知时先核对目录，不自动重复发布或另换版本。

处理器已注册不代表每个执行器都能执行它。`CONTEXT`、`RESULT` 由 Worker 负责；`MODEL`、`TOOL_POLICY` 需要实际 runtime 明确声明并实现支持，native runtime 支持四类。公开 v1/v2 仍使用 `native@1` 契约，API 任务等待兼容 Worker；原生会话若绑定不受其 runtime 支持的处理器计划，会在 ASR / 模型启动前拒绝执行。处理器规则只能收紧行为，不能扩大工具或业务权限。实现边界见[执行扩展](framework-architecture-direction.md#已落地的执行扩展与声明式装配)。

## 用户权限与允许的 Agent

“组织与角色”页面用于预先建立组织、配置角色 scope 与 Agent 范围、添加成员及分配角色。建议先保存未启用成员校验的组织，完成角色和成员后再开启校验，避免将现有用户全部拒绝。组织的租户 ID、成员用户 ID 来自可信登录身份；页面不自动注册用户、签发 JWT 或按邮箱合并身份。

成员角色合并后的授权仍与登录凭证、逐用户上限取交集；同角色不会共享聊天历史或知识。角色与成员均支持停用，组织支持整体停用。授权变更会取消相关活动任务并要求重连，名称修改不影响任务；审计失败时整笔变更回滚。每条策略都要求当前 `revision`，并发冲突保留草稿，管理员可显式重新加载后核对。强制组织模式与详细规则见[组织成员与角色](security-tenancy.md#组织成员与角色)。

租户、用户 ID 与 JWT 保持一致，均区分大小写。后台目录联合已有认证会话、持久策略和身份阻断记录；可输入尚未建立会话的租户 / 用户 ID 预设策略。目录不提供密码、JWT、恢复 token、完整 profile、会话 ID、客户端流 ID或聊天正文。

普通资源权限的有效值始终是：

```text
有效权限 = 已验证 JWT 中的 scope ∩ 服务端用户权限上限
```

没有策略时继承 JWT；权限数组最多 128 个明确 scope，不支持通配符。空数组表示不允许任何资源权限。后台不能授予 JWT 本身没有的 scope；例如勾选 `memory:write`，但用户 JWT 没有它，用户仍无权写入。服务端在 `identity_json` 保留原始已验证 scope，每次鉴权重新读取策略上限；后来提高上限时可重新使用原 JWT 仍拥有的权限，不需要从被裁剪过的快照中推断授权。

自定义权限保存后，当前页面没有“删除策略并恢复继承全部 JWT scope”的入口；之后需要继续维护明确的权限上限。`permissions=[]` 是拒绝全部，不能用来重置继承。Agent 范围的 `allowedAgents=null` 则始终表示允许全部，二者含义独立。

`allowedAgents` 是另外一层访问范围：

| 值 | 含义 |
|---|---|
| `null` | 允许全部 Agent，包括以后新增的；仍受启停状态和资源 scope 限制 |
| `[]` | 拒绝访问全部 Agent，包括已有会话 |
| `['agent-a', 'agent-b']` | 只允许这些准确 ID，最多 64 个 |

权限降低与任务准入、身份创建 / 刷新共用租户锁，并按 Session ID 顺序取得会话锁。只有该会话实际失去资源权限或其绑定 Agent 访问权时才取消活动任务、递增执行和连接 epoch，拒绝旧 Worker 输出；RUNNING 步骤改为 CANCELLED，已完成或失败步骤保持原记录，STARTED 工具改为 UNKNOWN。已经发出的外部副作用无法撤回，仍需核对工具台账。

策略撤权保留原 resume token：用户恢复授权后，可使用原会话继续；撤权期间，该 Agent 会话的读写、attach 及身份刷新都会被拒绝，旧 JWT 或新建 Session 不能绕过服务端策略。单纯提高上限或修改不影响该会话的 Agent 范围，不会因此取消它的任务。

“禁用用户 / 租户”是更强的身份阻断：它会使已有恢复 token 失效。解除阻断后应重新登录建立新会话，不会恢复此前已撤销的 token；详情见 [身份阻断](security-tenancy.md#管理阻断与审计)。

## 配额、目录与审计

租户配额跨同租户的所有 Session 和 Agent 共享，限制活动 Run、UTC 日 / 月 token 预留；Agent 自己的单请求和 Run 预算同时生效。预留与供应商实际 usage 分开，配额不是账单金额。修改部署默认配额只影响新租户；已有租户在后台修改持久策略。详见 [执行控制](execution-controls.md)。

“在线连接与执行并发”分别设置 `maxConnections`（1–100000）与 `maxRunningRuns`（1–10000），由所有实例共享。执行名额用满后，已接受任务继续排队；“活动任务数（含排队）”限制队列与执行任务总量，达到该总量才拒绝新任务。降低资源上限不强制中断已有连接或任务；新准入需等待占用回落，主动撤权仍使用身份阻断。保存资源上限会写入 `resources_updated` 审计。连接租约、崩溃回收与租户轮转语义见 [身份与租户治理](security-tenancy.md#在线连接与执行名额)。

目录与审计采用稳定排序、`limit + 1` 查询判断下一页，每页 1–100 条、偏移最大 10000。概览只计算已知租户 / 用户及 tenant/user 非空的认证会话和活动任务，不包含匿名会话。用户显示名仅取匹配该租户和用户的 `display_name`；“观测权限”是最近最多 128 个会话身份中最多 128 个有效 scope 的并集，供管理员参考，不能作为新的权限来源。它可能包含旧 JWT 已有的权限，应结合当前用户策略与有效 JWT 判断访问。

Agent 配置、权限、配额和身份阻断的修改与操作审计在同一数据库事务中提交；审计失败时修改回滚。审计展示时间、操作、操作者、租户 / 用户和受控变更信息，旧记录缺少 details 时返回 `{}`。管理目录不承担云端聊天历史同步；审计也没有企业级防篡改归档、长期保留清理或费用结算能力。

旧版 `X-Admin-Key` 运维接口保持兼容，用于全局任务汇总、配额及身份阻断；管理页面使用管理 Cookie 与 CSRF，不会逐次把部署密钥放到这些请求中。生产网络仍应限制旧运维路径，详见 [可观测性](observability.md) 与 [分布式部署](distributed-deployment.md)。

## 验证与现有边界

`UserAccessPolicyTest` 覆盖原始 JWT 保留、旧 JWT 无法绕过、权限 / Agent 收紧的任务与输出 fencing、恢复原会话、审计回滚、并发准入与版本冲突、大小写隔离及损坏策略拒绝。`AdminDirectoryTest` 覆盖目录分页、计数、身份白名单、旧审计与大小写隔离。管理登录、CSRF、Agent 配置快照及浏览器功能另有本次实现的回归测试；实际执行结果以 [验收记录](validation.md) 为准，文档不将待运行测试视为通过。

当前已有内置账号密码管理、OIDC 授权码登录及成员 / 角色管理委派，尚未接入具体生产 IdP、身份源生命周期同步、本地 MFA、自助找回密码、跨设备聊天同步、每个 Agent 单独的模型供应商 / 凭据、Agent 删除或工作流可视化管理。部署密钥轮换、HTTPS、管理入口访问控制与数据库备份仍由部署环境负责。

## 登录账号管理

“登录账号”页面按租户分页列举账号，支持创建账号并分配初始角色、更新显示名称、停用及重置密码。密码在提交后立即从输入框清空，不回显；重置密码、停用及重新启用均撤销旧登录。管理重置要求下次改密。先在“组织与角色”保存组织与角色，并启用成员校验；配置步骤见[用户登录](user-login.md)。

部署配置 OIDC 身份源后，账号下会显示“企业身份绑定”，可设置或解除精确 subject 关联。绑定与账号元数据共用 revision，保存时撤销旧登录；未提交的账号名称草稿保留。身份源地址及客户端密钥由部署配置管理，普通管理页面不能修改。具体步骤与权限边界见[企业 OIDC 登录](oidc-login.md)。


组织页面提供[共享知识库](shared-knowledge.md)策略与文档维护，需要可用受管组织。变更采用库 revision 乐观版本控制，取消已使用该库的活动任务并要求重新连接。读者 ACL 或停用会影响旧会话的历史访问；页面不提供全局默认公开库。

共享知识维护可通过独立 `knowledge` 能力向租户成员委派，旧委派默认不获得。此能力允许维护委派 Agent 范围内的内容和读者，不增加普通检索 scope；全局委派表单有独立开关，详见[知识管理委派](tenant-administration.md#共享知识库维护)。

## 租户审计查询索引

V24 为 `agent_admin_audit` 增加 `(tenant_id, created_at, audit_id)` 复合索引，支持按租户筛选后沿时间与审计 ID 倒序分页。全局审计继续使用原有时间索引；委派审计的动作白名单仍在 SQL 中过滤，索引不改变可见范围。

真实 MySQL 回归使用 100 个租户、3000 条交错审计数据验证局部分页，执行计划选用 `admin_audit_tenant_time` 且无 filesort。该结果只验证测试分布的索引选择，不代表生产数据量下的扫描上限或延迟。现有 OFFSET 上限仍为 10000，返回条数和租户过滤约束保持生效。

已有大表升级前需在目标环境评估索引创建时间、磁盘余量及元数据锁等待，并安排对应迁移窗口。V24 通过 Flyway 执行普通 CREATE INDEX，未提供生产零停机 DDL 保证；不要仅凭功能测试直接外推升级耗时。

升级回归另从仅迁移到 V23 的独立测试库写入历史审计，再执行 V24 并校验 Flyway 历史。H2 / MySQL 均验证历史行完整保留、索引列顺序正确、重复迁移无待执行项，且委派动作白名单和大小写区分的租户隔离有效。该用例不等价于旧版打包产物的完整滚动升级或大表在线 DDL 演练。

## 审计游标分页

全局后台和租户管理页面均使用游标翻页，支持超过旧 OFFSET 10000 上限的历史。接口分别为 `GET /api/admin/console/audit?limit=50&cursor=`（可加 tenant）与 `GET /api/tenant-admin/audit?limit=50&cursor=`。首请求必须显式传空 cursor，后续传响应的 nextCursor；为空表示结束。limit 仍限制为 1–100，不能同时传非零 offset。未提供 cursor 的旧接口继续按 OFFSET 规则工作。

游标按 `(created_at, audit_id)` 倒序锚定下一页，校验租户筛选和委派读取范围，拒绝跨范围复用、过长或格式错误的值。它是分页边界，未签名且不是访问凭据；所有读取仍重新鉴权并执行原租户 / 动作过滤。新写入的较新记录不会挤动已选定的后续页，刷新会回到最新页。它不是数据库快照；删除、回填较旧时间戳或其他历史改动仍会影响后续结果。

页面保留已访问页的游标供返回，切换租户筛选或刷新重置到首页。真实 MySQL / H2 回归覆盖 10005 条记录、101 页无重复遗漏；这是功能边界验证，不是大规模查询延迟承诺。全局无租户筛选使用原时间索引，按租户筛选可使用 V24 复合索引。

深游标计划回归在单租户 10005 条历史中选取接近末尾的边界，MySQL 8.4.11 `EXPLAIN ANALYZE` 显示全局时间索引范围扫描、无排序，各节点实际处理 20 行。另在 100 租户交错数据中，租户筛选加游标条件选用 V24 租户时间索引的 range 访问且无 filesort。优化器可依据数据分布选择不同索引，不强制固定索引。此处仅证明测试分布下的执行边界；当委派动作白名单选择性较低时，返回条数仍不等于扫描行数上限。

## 发布 Sandbox 基础能力

在“应用接入 → 受控工具基础能力（v2）”查看已发布工具能力，点击“发布 Sandbox 基础能力”进入专用表单。选择启用、零历史且允许 `sandbox_execute` 的 Agent，以及部署方预置的沙箱策略版本；填写能力 ID、不可变版本、输入 / 结果 Schema，并按需选择已有模型绑定与执行配置。镜像、运行时、权限和资源上限不能在此表单编辑。

发布时冻结管理目录返回的工具契约和策略快照，不执行 Python、不签发 API Key。发布结果未知时页面保留并冻结草稿，先刷新工具能力记录核对，再显式继续编辑；不会自动重试或换版本。修改沙箱策略后需发布新的基础能力版本，已有快照不能通过后台覆盖。

将基础能力 `id@version` 授予应用后，可用于单 Agent、固定工作流节点或多 Agent 成员；使用统一执行还需发布并授权相应 v3 能力。Sandbox 是这些模式中的受控工具，不是第四种执行模式，也不授予应用任意外部业务写权限。部署开关、固定镜像摘要及 Docker 运行环境要求见[Sandbox 接入](agent-tasks.md#发布-sandbox-能力)。

## 统一能力后台试运行

选择接入应用后，在“后台试运行”显式选择有效 Key ID 与已授权能力，检查输入 / 结果 Schema，填写 JSON 并点击提交。这个操作真实执行并使用应用请求、任务、Token 配额；若能力包含 Sandbox，同样使用已冻结策略及当前部署权限。无需粘贴原始 API Key，也不会自动签发凭证、执行或取消。应用与所选 Key 的 scope 必须同时满足：目录 capabilities:read、创建 tasks:create + tasks:read、取消 tasks:cancel、人工回答 tasks:respond。服务端复核当前权限，管理 Cookie 不扩大应用执行范围。

人工节点先显示等待状态和期限；点击“查看人工输入”后读取冻结请求与回答 Schema，填写 JSON 后明确提交。未知回答结果保留原修订、摘要、正文及幂等键；明确 CAS 冲突要求刷新后重新确认，输入草稿保留。只读凭证不会显示为可回答，切换应用 / Key / 任务丢弃迟到交互响应；正文不写 localStorage。交互接口仅允许已登记试运行，不能代理普通业务任务。平台只验证所选应用权限，不宣称已验证最终用户审批身份。

页面可查看节点状态、最终结果及近期试运行；同一应用换 Key 后仍可按当前授权查看。切换选择丢弃旧响应；网络结果未知时只通过显式按钮重试原请求及原幂等键。后台专用归属记录防止通过此入口查询或取消普通生产任务。轮询在隐藏标签页暂停、终态停止，错误时退避；具体接口、V46 升级与恢复边界见[统一执行指南](executions.md#后台试运行)。


## 公网登录连接诊断

当前本机规范入口为 `https://agent.aias.eu.org/admin/`。输入管理密钥后若 POST 的网络响应丢失，前端只额外查询一次 `/api/admin/console/session` 核对是否已建立合法会话，不自动重发带密钥的 POST；明确的401仍提示密钥错误。

登录错误区分浏览器未收到响应（`network`）、代理返回非JSON响应（显示HTTP状态及可用的Cloudflare Ray）和成功响应格式异常。页面不显示原始错误响应正文、提交密钥或Cookie。若仍失败，可提供错误类别和Ray用于排查，不应发送管理密钥。一次成功的本机浏览器验收不能证明所有客户端网络均可达。


## localhost 管理登录

普通账号和管理员使用独立白名单，复用相同的精确 loopback 校验。若需要本机两个入口都可访问，分别配置：

```properties
AGENT_LOGIN_LOCAL_ORIGINS=http://localhost:18080,http://127.0.0.1:18080
AGENT_ADMIN_LOCAL_ORIGINS=http://localhost:18080,http://127.0.0.1:18080
```

原生聊天地址为 `http://localhost:18080/`，管理后台为 `http://localhost:18080/admin/`；使用半角冒号。仅明确登记的地址、同源请求和真实 loopback 对端可例外使用 HTTP。管理员仍需密码和 CSRF；本机 Cookie 使用 HttpOnly、SameSite=Strict，公网 Cookie 保持 Secure。不信任转发头来判断本机身份，不开放任意 IP 或通配 Origin。公网登录地址继续由原 public-origin 配置控制。

### 默认空间与简化设置

管理页默认查询 `/api/admin/console/tenants?scope=interactive`，按登录账号、组织／成员及原生 CHAT 会话的实际归属列出交互空间，不通过租户 ID 前缀猜测类型。只有完整第一页明确包含一个空间（`hasMore=false`）时才自动选择；多空间、分页未完和请求失败均不擅自选择。原 `/tenants` 默认 `scope=all` 保持兼容。

只有一个空间时隐藏租户 ID 表单，保留“管理其他空间”入口；展开后可选择“显示应用与系统资源租户”或输入其他 ID。应用及系统资源配额仍可管理。选择在当前管理会话内的账号、组织、权限和配额页面之间共享，不写入浏览器持久存储；退出管理后清空。所有请求仍携带明确租户，后端权限与归属校验不变。

侧栏将账号、组织、权限及租户配额收入“设置”，Agent 的实际生效限制放入高级设置。创建账号继续沿用当前空间；不会为简化界面自动创建管理员角色、授予工具权限或合并业务用户身份。模型／预算现有默认值与覆盖规则保持原契约，不将已保存的显式配置假称为动态继承。

Agent 展示名称为选填；创建或更新时未提供、空字符串或仅空白都会保存为 Agent ID。显式名称仍去除首尾空白并受长度与控制字符校验；ID 及已有路由、授权身份不变。


工作台新增“问题与人工接手”（`/admin?view=incidents`）。按应用查看最近100条
问题及来源任务、路由决策、诊断结果、历次处理与人工记录。不能自动完成的事项
保留为需要人工处理或等待验证；可认领、补充说明、修正后重试、带验证依据确认
恢复，或说明原因后结束跟进。人工操作复用管理会话与CSRF检查，并发更新通过
revision拒绝覆盖。诊断完成不等于恢复；结束跟进也不等于已修复。

补充证据后重试会作为不可信参考附到下一次处理输入；不会增加工具权限。
历次处理任务独立留存。旧“待验证”记录若诊断结果为NEEDS_EVIDENCE，
后台恢复扫描会校正为人工证据待办，不会错误标记为已恢复。


### 周期任务
工作台的“周期任务”页按应用管理周期、启停、下次运行和最近 50 条执行记录。中台持久保存周期并发放租约，业务进程只映射 job key 到部署方登记的命令。消费者须使用独立的 schedules:execute 密钥，并且租户、用户必须匹配。默认租约失效后的未知效果阻塞周期，管理员核对业务回执、确认执行器已停止后填写说明恢复周期，也可由执行器提交延迟完成回执。暂停只阻止新领取，不会撤销已经提交的外部操作。已完成、失败和已对账的运行记录保留七天；未对账 UNKNOWN 不自动清理。

运行租约的 heartbeat（续租）和 complete（完成回执）不计入应用、业务租户或业务用户的请求限额，避免业务流量耗尽配额后中断租约；claim（领取）仍计入这些请求限额。续租和完成回执仍校验有效密钥、应用启用状态、`schedules:execute` 权限、业务租户及用户归属和租约令牌。

每次 claim、heartbeat、complete 成功通过控制面身份认证时记录应用的 `last_seen_at`，跨实例最多每 15 秒写一次，错误密钥或业务身份不会刷新。租约为 90 秒。Worker 每 5 秒按到期索引最多扫描 256 条 RUNNING，不依赖 claim 或时间轮启用状态：应用最近 90 秒仍有控制面活动时标记 `UNKNOWN / EXECUTOR_LEASE_EXPIRED`（该运行停止续租），否则标记 `UNKNOWN / EXECUTOR_OFFLINE`（执行器离线）。身份认证成功但回执或租约验证失败的请求仍表明执行器在线。可用 `AGENT_SCHEDULE_SWEEP_MS`（`agent.schedules.sweep-ms`）调整扫描间隔；堆积时按批继续处理。

配置字段 `onUnknown`（返回字段 `on_unknown`）支持 `BLOCK`（默认，已有配置均保持 BLOCK）和 `ADVANCE`，与其他配置共用 revision 乐观锁。BLOCK 保留 active_run，直到管理员对账或收到有效延迟回执。ADVANCE 在到期时保留 UNKNOWN 记录、释放 active_run，并从检测时间开始等待一个正常间隔再执行下个周期，不补跑错过的周期。ADVANCE **仅适用于幂等任务**：旧执行可能仍在运行，后续周期可能与之重叠、重复产生外部操作。UNKNOWN 即使不再阻塞也须对账；切换策略不追溯释放已经 UNKNOWN 的活动运行。

complete 携带原运行的有效租约令牌时，可为租约到期的 UNKNOWN 提交延迟成功或失败结果；管理台显示 `completed_late_at`，并记录 `schedule_completed_late` 审计。若仍为 active_run，则按正常完成的间隔和失败退避更新周期；若已推进到其他运行，则仅更新旧运行，不改新运行、失败计数或就绪标记。同一 success/code 重放返回原结果；不同内容返回 `409 SCHEDULE_RECEIPT_CONFLICT`。管理员已对账的运行返回 `409 SCHEDULE_RUN_RECONCILED` 并审计拒绝，管理员决定优先。heartbeat 对 UNKNOWN 始终返回 `409 SCHEDULE_LEASE_LOST`，不会恢复租约。ADVANCE 的历史 UNKNOWN 也可在执行记录中单独对账，不影响当前运行。

告警：`AgentScheduleExecutorOffline` 在有启用调度且最后控制面认证距今 >600 秒持续 5 分钟时发 critical；`AgentScheduleUnreconciled` 在任意策略的 UNKNOWN 未对账数 >0 持续 30 分钟时发 warning。`AgentScheduleRunBlocked` 仅统计 BLOCK 的阻塞运行，>0 持续 5 分钟发 critical；`AgentScheduleOverdue` 迟到 >3 个周期持续 10 分钟发 warning。离线时先检查执行器网络和进程，未知结果需核对外部业务效果后再对账。

### 周期任务的时间轮引擎

Worker 使用共享 Netty HashedWheelTimer 驱动周期任务到期，不在时间轮线程执行业务或访问数据库。到期回调提交给有界数据库队列，校验配置版本、启停、应用状态及数据库时间后，写入持久就绪标记；业务执行器仍通过领取接口获取任务。单实例默认 1 秒刻度、512 槽、4096 个内存登记，数据库队列最多 1024 个回调。拒绝或失败的回调由恢复扫描补载。

时间轮仅加载未来五分钟及已逾期的任务，每 30 秒从数据库恢复一次，配置提交和执行完成后也会通知本机 Worker 刷新。多个 Worker 可重复唤醒同一任务，就绪标记和执行租约仍由数据库去重。重启后恢复到期任务一次，不补跑所有错过的周期。

配置环境变量：AGENT_SCHEDULE_WHEEL_ENABLED、AGENT_SCHEDULE_WHEEL_TICK_MS、AGENT_SCHEDULE_WHEEL_SLOTS、AGENT_SCHEDULE_WHEEL_RECOVERY_MS、AGENT_SCHEDULE_WHEEL_HORIZON_MS、AGENT_SCHEDULE_WHEEL_MAX_PENDING。需要部署 Worker 角色。停用时间轮时可兼容原数据库到期判定模式。

观测包括 agent.schedule.wheel.pending、agent.schedule.wheel.events（ready / failed / deferred）、agent.schedule.ready.lag。就绪延迟是数据库计划时间到就绪标记提交前的时间差；不代表业务执行已开始，也不包含执行器领取等待。定时精度是近似值，受刻度、数据库负载和执行器领取间隔共同影响。实现参考 [Netty HashedWheelTimer](https://netty.io/4.1/api/io/netty/util/HashedWheelTimer.html)。
