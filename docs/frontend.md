# 浏览器前端

页面使用 React、TypeScript、Vite 与 [assistant-ui](https://github.com/assistant-ui/assistant-ui) 组件。采用官方 [External Store Runtime](https://www.assistant-ui.com/docs/runtimes/custom/external-store) 的接入方式，将现有任务投影成用户消息和助手消息。Markdown、代码块和流式回复在聊天界面呈现；执行失败、中断和服务重启后需要恢复的任务保留原记录，并提供“重新执行（新任务）”。

本项目使用 assistant-ui 的组件与公开 API，前端工程由本仓库维护。assistant-ui 及 `@assistant-ui/react-markdown` 使用 [MIT 许可](https://github.com/assistant-ui/assistant-ui/blob/main/LICENSE)，允许修改及商业使用，分发时应保留其版权和许可声明。React、Vite、Lucide 等依赖各自的许可证以锁定版本所附文件为准。

构建会收集运行时依赖许可到 `/third-party-notices.txt`，页面底部提供入口，原始归属说明见 [第三方声明](../THIRD_PARTY_NOTICES.md)。左侧提供本机保存的会话列表与新建入口；当前会话包含任务记录与可展开的任务概览，展示真实任务状态、输出长度、执行步骤、Token 用量、工具记录和召回来源。

## 数据与协议

```mermaid
flowchart LR
    UI[React / assistant-ui] --> Adapter[External Store 适配]
    Adapter --> Controller[浏览器会话控制器]
    Controller --> Client[DurableClient]
    Client <--> IDB[(IndexedDB)]
    Client <--> WS[Java WebSocket 网关]
    WS <--> RPC[gRPC / Runtime / Worker]
    RPC --> DB[(持久任务与事件日志)]
```

`useExternalStoreRuntime` 读取 DurableClient 管理的任务状态，不另外保存一份独立聊天历史，也不直接调用模型供应商。文字提交、打断、失败重试仍生成原协议命令；`command_id`、`client_seq`、确认状态和恢复游标由现有客户端维护。

- 提交后先保存 IndexedDB 发件箱，再发送。ACK 丢失或断线后使用相同命令 ID 和序号重发，服务端去重。
- 回复事件与客户端游标原子保存，刷新后恢复同一会话。任务被服务端接受后，浏览器离线不会停止执行；重连后按序补回输出。
- 服务进程中断时，无法接续的模型流会保留为需要恢复的任务。点击重试创建新任务，保留旧任务和已有输出。
- 匿名存储和每个认证账号分区分别保留单写入标签页规则。HTTPS / localhost 使用 Web Locks；普通 IP HTTP 入口使用 IndexedDB 写入租约和 fencing。旧页面失去写入权后不能继续改写消息。
- 权限不足、配额不足和输入拒绝仍通过原拒绝处理流程解决，不自动丢弃待发命令。重新认证需要原租户和用户；身份 JWT 不持久化到 IndexedDB。

认证、可靠性和输出缓存的详细边界见 [身份与租户治理](security-tenancy.md)、[消息顺序与重启恢复](reliability.md) 和 [输出重放与 Redis Streams](output-replay.md)。

## 多会话管理

“新建对话”支持选择当前用户可用且已启用的 Agent。Agent 与新会话同事务固定绑定，旧对话切换、刷新和任务重试保持原 Agent；不能通过修改页面选项改变已有会话的归属。首个会话按服务端可用性自动选择，后续通过已鉴权的会话目录接口读取 ID / 名称，不把完整提示词、配置或供应商凭据发送到聊天页面。

侧栏将“我的对话”和“当前对话任务”分区展示，会话卡片显示标题、最近更新日期、任务数量及待确认状态；当前会话与当前查看任务分别标记。桌面将重命名按钮收在悬停或键盘聚焦状态，触屏始终显示。手机使用更宽的侧栏抽屉，支持关闭按钮、Esc 关闭及焦点回到菜单；打开时键盘 Tab 留在抽屉内，关闭后隐藏导航不会拦截焦点。手机工具按钮的点击区为 44px，短屏空对话从顶部开始显示，内容可滚动查看，输入框持续可用。

左侧“新建对话”通过现有 `POST /api/sessions` 创建独立服务端会话。原会话会保留在列表中，可随时切回；刷新后恢复最后选中的会话。会话标题默认来自首条文字输入，也可以本地重命名。列表中的标题作为纯文本显示，重命名不会改变会话 ID、任务或恢复凭据。未提交的文字草稿按会话保存在当前页面内存中，切换后可以继续编辑；刷新或关闭页面不保证保留草稿，已经入队的命令则由 IndexedDB 发件箱持久化。

每个会话分别保存恢复凭据、`client_seq`、服务端事件游标、未确认发件箱、拒绝记录、任务和未播放音频。新会话的命令序号从 1 开始，切换不会把旧会话的命令或回复混入新会话。新建请求失败或取消登录时，仍保留原来选中的会话和连接。

切换只改变浏览器当前订阅的会话。已被服务端接受的任务继续运行；切回后按该会话的游标补回切换期间的输出。当前页面不同时维持所有会话的 WebSocket，后台会话的状态和任务记录在切回时刷新，因此列表中的后台状态可能暂时滞后。旧会话尚未确认的命令保留在它自己的发件箱中，切回并恢复连接后以原 `command_id` 和序号重发，服务端负责去重。仍未被服务端接受的本地命令，需要切回原会话后才能继续发送。

匿名存储使用原 IndexedDB `stream-agent-v2`；认证存储在服务端验证登录后使用 `stream-agent-account-<accountKey>`，保留数据库版本 2。不同账号不会共用会话目录或写入租约。每个分区内仍使用以下键：

| 存储位置 | 内容 |
|---|---|
| `state/session` | 当前选中会话的完整活动快照，兼容原单会话版本 |
| `state/conversation:<session_id>` | 各会话独立的可靠状态与恢复凭据 |
| `state/conversations` | 本地列表元数据：标题、时间、预览、任务与未确认数量 |
| `audio/[session_id,server_seq]` | 按会话隔离的未播放 PCM 片段 |

启动时在持有写入权的事务中将原单会话归档到目录，并将旧版数字音频键迁移为复合键；保留原凭据、历史、序号、未确认命令和音频内容。不会为了启用多会话而清空 IndexedDB 或重新创建已有会话。同账号切换继续遵守该账号分区的单写入规则，包括普通 IP HTTP 下的 IndexedDB 租约与 fencing。旧全局库中的认证会话逐项通过服务端 owner 接口校验后迁移，不能直接展示整个旧目录。

会话目录保存在**当前浏览器的同一 Origin**，用于本机保存和切换；它不是服务端账户的全量会话列表，也不跨浏览器、设备、域名、协议或端口同步。清除站点数据、无痕窗口结束或更换浏览器配置会丢失本地目录与恢复凭据；服务端任务与事件是否仍保留取决于服务端保留策略。当前没有删除会话入口，不会在新建或切换时默认删除旧会话。

启用认证时，首次进入与页面刷新均先验证登录系统签发的身份令牌，再打开该账号分区；验证前只显示登录门，不挂载聊天 runtime、历史或草稿。JWT 仅在当前页面内存保存，后续 Session HTTP 与 WebSocket 恢复同时携带当前身份和原会话恢复凭据。新对话使用当前账号，刷新身份必须仍为相同 tenant / user；换账号需明确退出或切换，不能通过新建会话混入另一个账号。

退出立即清除已载入页面、草稿、音频与详情，关闭连接和请求，等待存储释放后回到登录门；原账号持久发件箱与历史保留，重新登录原账号继续恢复。已接受的服务端任务不会因退出而主动取消，仍受身份有效期与撤权限制。详细协议、旧数据迁移和边界见[多用户账号隔离](user-isolation.md)。

## 管理后台

聊天页面的管理入口打开 `/admin/`。该页面独立加载，不创建聊天 Session、不占用聊天标签页写入租约；可以在另一个标签页配置 Agent 和用户权限。它使用管理 Cookie 与页面内存 CSRF token，不使用聊天恢复凭据，也不保存部署管理密钥。返回 401 时清理敏感页面数据；版本冲突保留未提交编辑，由管理员选择重新加载。

管理页提供 Agent 列表、新建及完整配置表单，用户与租户目录 / 手填 ID、明确 scope 上限、允许 Agent 范围、配额、身份阻断和审计。身份认证关闭时相关用户 / 租户变更控件禁用；后台本身默认关闭，首次部署与 API 契约见[管理后台说明](admin-console.md)。当前没有 Agent 删除、管理角色委派、用户密码管理或恢复 scope 全继承的入口。

## 构建与开发

源码位于 `frontend/`，JavaScript 协议与音频模块仍位于 `src/main/resources/static/`。根目录 `package.json` 和 `package-lock.json` 管理统一依赖。

普通本地启动保持：

```bash
./scripts/dev.sh
```

Maven 构建自动下载固定版本 Node.js / npm 到 `target/frontend-toolchain/`，安装锁定依赖并构建页面。首次构建需要联网下载 Maven、Node 和 npm 依赖；本机不需要单独安装 Node。产物位于 `target/frontend-dist/`，再作为静态资源打入 JAR。运行时只需 Java，不需要 Node 服务或额外前端端口。

需要热更新时，先启动 Java 服务，再用本机 Node.js 22 / npm 运行：

```bash
npm ci
npm run dev:web
```

Vite 开发服务器仅监听本机，通过源码别名加载会话控制器及其协议依赖，将 `/api`、WebSocket 和音频 worklet 等请求代理到 `http://127.0.0.1:8080`。后端使用其他端口时：

```bash
AGENT_WEB_BACKEND=http://127.0.0.1:18080 npm run dev:web
```

访问终端显示的 Vite 地址。Vite 开发地址与 Java 正式地址属于不同 Origin，各自有独立的 IndexedDB 会话；热更新用于页面开发，恢复行为应以正式构建验收。

构建及浏览器验证：

```bash
npm ci
npm run build:web
mvn -Dfrontend.skip=true package -DskipTests
npx playwright install chromium
npm run test:browser
```

`build:web` 包含 TypeScript 检查。`-Dfrontend.skip=true` 仅跳过 Maven 的 Node 安装和页面构建步骤，前提是 `target/frontend-dist/` 已存在；执行 `mvn clean` 后需要重新构建前端，或直接让 Maven 完成默认构建。浏览器测试启动打包 JAR，因此修改页面后必须先重新打包，再运行测试。

Docker 使用 Node 构建阶段生成页面、Maven 阶段打包，最终镜像仍只运行 JRE。现有 `docker compose up -d --build --wait` 即可构建并访问页面，无需另起前端容器。中间件和数据卷行为见 [Docker 本地部署](docker-local.md)。

## 能力与边界

当前页面支持本浏览器保存的多会话列表、新建、切换与本地重命名。每个会话支持持续多轮文字对话、任务状态、流式 Markdown、打断、失败重试、登录和断线恢复；服务端全量会话列表、跨设备同步和删除管理尚未实现。

模型模式和供应商配置来自后端 `/api/config`，模型密钥只配置在服务端；页面不会要求输入供应商 API Key。匿名开发默认仍为 `fake`，真实接口需按 [README](../README.md#接入-openai-兼容服务) 配置。

录音、AudioWorklet 采集和可靠 PCM 播放沿用现有实现。普通非 localhost HTTP IP 地址支持文字聊天，浏览器限制麦克风访问，页面明确禁用录音并说明需要 HTTPS 或本机地址。未播放片段可以刷新恢复，已确认片段不会自动重播。设备麦克风和真实语音效果仍需实际设备与供应商凭据验证。

开启 TTS 时，浏览器无法初始化或授权播放不会阻止文字提交；页面报告音频问题，文字任务继续走可靠命令。新消息未成功入队时，仍可显式停止原运行任务。页面失去写入权或启动失败后保留本地状态，并提供刷新重连入口。

Markdown 渲染不执行模型输出中的 HTML / script，不允许 `javascript:` 等危险链接，也不自动加载模型输出中的远程图片。代码块作为文本呈现；页面显示不改变可靠日志保存的原始回复内容。

任务概览展开后，通过会话恢复凭据读取以下只读接口；运行中每 2.5 秒刷新，结束时再读取最终结果。关闭面板、切换任务和断线会取消过期请求；读取失败和权限拒绝在对应区域显示，不触发重发任务或重新建立 WebSocket。

| 内容 | 数据接口与语义 |
|---|---|
| 排队 / 首个输出耗时 | `GET /api/sessions/{session}/metrics`，持久 Run 时间字段 |
| 执行步骤 | `GET /api/sessions/{session}/runs/{run}/steps`，真实 `agent_step` 记录，校验会话凭据与 `runs:read` 权限 |
| Token 用量 | 同 Run 的 `/context` 中 `model_usage`，分别显示实际输入 / 输出、预算预留和输入估算；不相加作为账单 |
| 工具调用 | 同 Run 的 `/tools`，显示实际工具名、状态、尝试次数和结果；UNKNOWN 提示先核对结果 |
| RAG 来源 | 同 Run 的 `/context` 中 `provenance.knowledge`，显示文档 / 分块 ID、BM25 得分和上下文字符数；分数不当作召回精度 |

供应商未返回实际用量时显示“未上报”，部分请求缺失时标明“部分记录”，不填成 0。fake 模式不会伪造供应商用量。没有知识来源或工具调用时明确显示空记录，不创建演示数据。知识库编辑、全量工具管理、跨设备会话同步和生产身份系统接入仍属于后续能力。

浏览器回归以任务 ID、状态属性和可访问控件定位，避免依赖页面布局。现有认证、音频、HTTP IP、ACK 丢失、进程强杀和心跳恢复测试继续覆盖同一可靠协议；新增页面测试覆盖 Markdown 安全与刷新、失败任务显式重试、小屏长代码布局、真实用量与缺失用量、详情权限的局部降级。控制器故障注入覆盖 StrictMode、TTS 降级、停止生命周期、凭据隔离和详情取消；步骤接口另有数据库与授权测试。多会话验收位于 `tests/conversations.spec.js`，使用真实 Java / WebSocket 与受控模型流，验证旧存储升级、新建与切回、后台任务回放、离线发件箱、ACK 丢失去重、失败或取消时保留原会话、标题安全与 HTTP 标签页互斥。
