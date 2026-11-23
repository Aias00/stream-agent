# 审阅只读状态

在 `main@679482e` 的现有审阅查询与 Arco 列表/详情上添加状态投影。事件的原始 `state`、任务执行状态、冻结的 Agent/时间摘要和原有响应字段类型不变。没有迁移，也没有执行、发布、准备重试或对账行为变更。

## API

浏览器列表：`GET /api/admin/console/reviews/events`、`GET /api/business/reviews/events`，继续使用 `scope`、`repository`、`before`、`limit`，响应仍为 `{implementation, items, next_before}`。详情仍为对应 `/events/{id}?scope=...`。

应用列表：`GET /api/v1/reviews?repository=...`，响应仍为数组；详情仍为 `GET /api/v1/reviews/{event}`。列表增加可选 `before`（默认最大 long）、`limit`（默认 100，范围 1–100）；每行增加数字 `page_position` 供下一页 `before` 使用，按既有 `created_at DESC,event_id` 顺序读取。

三处列表共用以下可选、区分大小写的参数，多项条件取交集；省略参数保留原有无筛选行为。

| 参数 | 可选值 |
| --- | --- |
| `state` | `PENDING`, `DISPATCHING`, `RUNNING`, `RECOVERING`, `UNKNOWN`, `PREPARATION_HELD`, `SUPERSEDED`, `DONE`, `FAILED`, `ANSWERED`, `MERGED`, `STOPPED`, `WAITING`, `WAITING_INPUT`, `BLOCKED`, `COMPLETED`, `CANCELLED`, `PROCESSING`, `SUBMITTING`, `SUBMITTED`, `DELIVERED`, `IGNORED` |
| `supersession` | `NEWER_EVIDENCE`, `SOURCE_CLOSED`, `SOURCE_MERGED`, `OTHER` |
| `preparation` | `RETRY`, `HELD`, `READY` |
| `reconciliation` | `PENDING`, `HELD`, `EXHAUSTED`, `RECONCILED` |

空值、未知值、大小写变体、空白和 SQL 片段均返回 400 `INVALID_REVIEW_STATUS_FILTER`，不修剪或静默忽略。UI 的“全部”表示省略参数，不能在 API 传 `ALL`。所有状态条件在 SQL `LIMIT` 之前执行。

## 投影语义

列表与详情添加 `read_only_status`：

- `supersession`：仅 `SUPERSEDED` 事件包含固定 `code` / `summary`；未知原因统一为 `OTHER`。`NEWER_EVIDENCE` 明确表示已有更新证据。
- `preparation`：没有合格 ledger 时为 `{}`；有记录时包含 `status`, `active`, `code`, `summary`, `attempts`, `next_retry_at`。只有未导入、未创建任务/工作/输入/尝试、无执行记录，且事件仍为 `PENDING` + `PREPARATION_RETRY_WAIT` / `PREPARATION_HELD` 时，相应 `RETRY` / `HELD` 才是当前准备失败。`READY` 是恢复后的历史。旧记录在已恢复、被取代、执行中、完成或失败事件上 `active=false`；这不把 run FAILED 推断为准备失败。只有当前 RETRY 暴露下次重试时间，其余为数字 0。
- `reconciliation`：包含去重 `states` 与保留各 delivery 的 `operations`。每个 operation 仅含 `delivery_id`, `status`, `attempts`, `next_check_at`, `code`, `hold_code`, `summary`。详情每个 delivery 还添加 `reconciliation`（无合格 ledger 为 `{}`）。只有 PENDING 暴露下次核实时间；HELD / EXHAUSTED / RECONCILED 为数字 0。没有记录时 `states=[]`, `operations=[]`，不推断已核实或发布成功。

准备筛选 RETRY / HELD 只匹配当前失败；READY 匹配恢复 ledger。对账筛选匹配任意合格 delivery 的状态，使用关联 `WHERE EXISTS`，不会使事件行重复或让后续页漏掉匹配事件。列表摘要同时保留同一事件的混合对账状态；详情逐条显示。

## 边界与隐私

共享类为 `org.streamagent.domain.review.ReviewReadOnlyStatus`，不依赖 gateway/runtime/worker。每页最多 100 事件，只增加两次 ledger 批量 SELECT；空页不查询 ledger，没有逐事件 enrichment。

筛选与 enrichment 共用关联路径：review delivery → operation → task → session business scope → 同 scope / repository 的配置 → 同 client 的 reconciliation。还核对 delivery 的 event、scope、repository、item number、head、非导入属性和 event 的 task。旧的空业务 scope 任务允许缺少 session scope 行，但仅当配置的 tenant 和 subject 都为空；存在 scope 行时必须同时匹配 client / tenant / subject，不把缺失行作为通配符。

新增摘要仅选择允许的错误码并映射固定说明；未知码统一为 `PREPARATION_UNAVAILABLE` / `RECONCILIATION_UNAVAILABLE`。不读取 ledger 的自由文本 reason、请求体、内部路径、snapshot hash 或任何租约字段。原应用详情 `preparation_failure` 保持数组和各字段类型，`error_code` / `reason` 也改为安全固定值，非当前重试的 `due_at` 为 0。其他既有技术快照/审计字段不属于新增摘要，其权限与结构保持原样。

原浏览器登录和仓库 grant、应用 key / reviews:read / 业务边界，以及所有写入、CSRF 和发布门控保持不变。新增 ledger 查询不锁行、不领取、不 sweep、不写库、不调用引擎或 GitHub。导入历史不参与准备/对账投影；PURGED 列表与原控制台详情隔离保持。

UI 的状态选项固定，不依赖当前页数据。审阅状态筛选采用本页面的普通文本选值组件，避免已选值的悬浮提示遮挡下拉选项；未修改全局 UiSelect。准备失败按白名单代码展示预算、临时读取、来源/权限校验、外部格式及资源可用性等固定说明，未知码不回显。分页携带全部筛选；筛选/仓库切换会中止旧请求并检查代次，即使 API 适配器忽略 AbortSignal，迟到的首屏/分页结果也不能覆盖或追加。详情关闭和范围变化同样隔离迟到结果。搜索文字仍仅搜索已加载事项。

## 验证与回退

最终代码的受影响验收：

| 检查 | 通过 | 失败 | 错误 | 跳过 |
| --- | ---: | ---: | ---: | ---: |
| 后端 8 个测试类（H2、HTTP、独立 MySQL） | 128 | 0 | 0 | 0 |
| 审阅状态 Node 单测（新增 5 项、既有 2 项） | 7 | 0 | 0 | 0 |
| 审阅组件浏览器（新增 6 项、既有元信息 2 项） | 8 | 0 | 0 | 0 |

类型检查与生产构建通过；`check-backend-packages.py` 检查 499 个生产 Java 文件，0 违规。精确限定本次 8 个 Java 类的 Spotless 检查与 `git diff --check` 通过。迟到筛选响应的组件用例在修复悬浮提示遮挡后另连续运行 3 次，全部通过；最终完整组件套件无重试、0 flaky。桌面 1440px、手机 390px 均验证抽屉与页面宽度、逐条交付状态、固定错误说明、未知码脱敏及 GET-only 行为。

后端 128 项包括 `ReviewReadOnlyStatusTest` 40 项、`ReviewReadOnlyStatusHttpTest` 8 项、`ReviewSupersessionTest` 23 项、`PrReviewPipelineRecoveryTest` 24 项、`DeliveryReconciliationTest` 12 项、`AdminConsoleSecurityTest` 6 项、`ApplicationBusinessScopeHttpTest` 6 项、`UnifiedRoleLoginHttpTest` 9 项。

既有 `AdminConsoleSecurityTest` 的五项用例原先未启用它们所测试的 legacy login 模式，在基线实现下均被 `legacy_admin_login_disabled` 拒绝。本分支只在测试夹具显式设置两个既有开关，并新增一项验证缺少任意开关仍拒绝登录；没有修改生产 AdminSecurity 或放宽默认权限。

为执行 MySQL opt-in 用例，ORIGIN 从 Oracle CDN 获取原生 MySQL Community Server 8.4.7，在本 worktree 的 `.codex/native-mysql/` 初始化全新数据目录，用 `--no-defaults` 和本次随机分配的 `127.0.0.1:64360` 启动，禁用 MySQL X 监听。测试只在该实例创建、迁移和删除 fixture 数据库；没有读取既有数据库配置，没有 Docker/Colima 或其他服务操作，也没有连接任何现有 MySQL。MySQL 专用用例实际执行并通过，未用 H2 伪装 MySQL。测试结束后关闭此任务拥有的实例。

### 可复现命令

使用 Java 21 的后端命令（测试 URL 只对应上述临时实例，复跑须先准备新的隔离实例）：

```sh
MYSQL_TEST_URL='jdbc:mysql://127.0.0.1:64360/mysql?allowPublicKeyRetrieval=true&useSSL=false&serverTimezone=UTC' \
JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home \
mvn -Dfrontend.skip=true \
  -Dtest=ReviewReadOnlyStatusTest,ReviewReadOnlyStatusHttpTest,ReviewSupersessionTest,PrReviewPipelineRecoveryTest,DeliveryReconciliationTest,AdminConsoleSecurityTest,ApplicationBusinessScopeHttpTest,UnifiedRoleLoginHttpTest test

JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home \
mvn -Dfrontend.skip=true \
  '-DspotlessFiles=.*(ReviewReadOnlyStatus|ReviewConsole|ReviewStore|ReviewConsoleController|ReviewBusinessController|ReviewReadOnlyStatusTest|ReviewReadOnlyStatusHttpTest|AdminConsoleSecurityTest)\.java' spotless:check

python3 scripts/check-backend-packages.py
git diff --check 679482e
```

独立前端测试入口与配置已随源码提交，不依赖本机 `.codex/` 配置：

```sh
cd frontend
npm run test:review:unit
npm run test:review:browser
npm run typecheck
npm run build
NODE_OPTIONS=--test-reporter=tap npm run test:admin
```

### 全量前端基线限制

额外运行完整 `test:admin`：分支为 **132 项，104 通过、28 失败、0 跳过**。将 `679482e` 的冻结源码提取到本任务 `.codex/baseline-679482e/`，使用本任务相同版本的依赖复跑：基线为 **127 项，99 通过、28 失败、0 跳过**。逐项比较失败名称，两个集合完全一致；分支多出的 5 项新状态测试全部通过。Node 将模块导入错误也计入失败，没有独立 errors 计数。

28 项涉及未修改的 admin-login-transport、admin-processors、agent-model-binding、cancelled-audio、login-consistency、schedules、unified-session、unified-workspace、workspace-auth 模块，包含既有选择器超时、缺失导出及导航预期不一致。未删改这些断言或扩大到无关业务修复。**完整前端套件和冻结后台工作流的全量门禁仍未通过；不能把本次受影响验收通过解释为所有既有测试通过。**

本地原始证据：`.codex/origin-backend.log`、`.codex/origin-committed-unit.log`、`.codex/origin-committed-browser.log`、`.codex/origin-typecheck.log`、`.codex/origin-build.log`、`.codex/origin-spotless-check.log`、`.codex/origin-frontend-full.log`、`.codex/baseline-frontend-unit.log`、`.codex/baseline-comparison.json`。浏览器 JSON 与截图在忽略的 `frontend/test-results/review/`；均不入库。

### Diff 与回退

改动限于审阅读取投影与筛选、现有控制台列表/详情、对应测试和运行入口、上述 legacy 登录测试夹具及本说明；`.gitignore` 增加本地 `.codex/` 排除，防止任务状态、大型测试依赖及证据入库。没有 DB migration、引擎/调度/发布控制或配置变更；Plan B 默认关闭，Pi 行为保持原样。限定 Spotless 同时规范了既有 ReviewConsole / ReviewStore 的长行与导入布局，因此这两个任务文件包含额外格式差异；没有格式化其他无关生产文件。

回退可撤销本功能提交，无需数据库回退或数据回填。数字 `before` 延续原游标语义；相同位置值的跨页稳定性限制仍存在，未引入复合游标。没有新增线上性能结论或线上业务验证。交付仅为独立分支上的本地提交，等待用户评审；未合入 main、推送或部署。
