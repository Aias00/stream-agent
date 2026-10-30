# 可恢复的批量结构化执行

`examples/api/batch-client.py` 把一批输入映射为独立的标准 API v1 任务。每项有稳定的业务 `item_id`、持久幂等键、服务端 task ID 和独立结果；部分失败不会覆盖已成功项。服务端没有新增 batch 根任务，应用权限、业务租户配额、能力版本和结果 Schema 沿用[应用 API](application-api.md)。

客户端面向业务后端及离线作业，要求 Python 3.10+、POSIX 文件锁和本机可持久保存的文件系统，不需要第三方 Python 包。不适合浏览器，也不能把 journal 放到多个主机共享的 NFS/SMB 目录来冒充集群协调器。

## 输入与运行

先准备自己的已发布 v1 能力与授权 API Key。下面只展示调用方式，不会在安装、测试或默认运行时提交任务；示例域名必须替换为实际接入地址，输入必须符合对应能力的 inputSchema。

```json
{
  "items": [
    {"item_id": "menu-20261029-001", "input": {"dishName": "番茄炒蛋", "servings": 3, "preference": "少油"}},
    {"item_id": "menu-20261029-002", "input": {"dishName": "清蒸鲈鱼", "servings": 2, "preference": "清淡"}}
  ]
}
```

`item_id` 由业务方稳定分配；允许 1–64 个 ASCII 字母、数字及 `_.-`，同批唯一。文件只能含 `items`，每项只能含 `item_id` 与对象 `input`。最多 128 项、文件最多 2 MiB；每个完整 POST 请求体（包括 capability、version 和 input）最多 64 KiB。能力 ID 使用相同字符集、最长 100 个字符，能力版本最长 32 个字符。

v1 的 `ApiTasks.boundedInput` 还有更严格的**单个 input 紧凑 JSON**上限：4000 个 Java UTF-16 code units、16000 个 UTF-8 字节、从 input 根节点 level 0 开始最大深度 24。客户端逐项预检这些约束，包含属性名、引号及转义字符的开销；例如 emoji 通常占 2 个 UTF-16 单元，换行转义后也占 2 个。Python/Jackson 的浮点表示可能有微差，客户端为每个浮点数额外预留 24 个字符/字节，边界输入可能被更早拒绝。重复属性、非有限数值、超过 1000 字符的整数及无效 Unicode 也被拒绝。这是保守容量预检，能力自己的已发布 inputSchema 仍由服务端执行。

```bash
mkdir -m 700 -p .batch-state
export AGENT_API_URL='https://agent.example.com'
# 通过已有密钥注入机制提供 AGENT_API_KEY，勿提交到代码库。
export AGENT_API_TENANT='family-123'
export AGENT_API_SUBJECT='user-456'

# 只校验输入与配置；不创建 journal，不调用远端。
python3 examples/api/batch-client.py batch-input.json \
  --journal .batch-state/menu.sqlite --capability food.recipe.generate --version 1

# 明确提交；恢复时复用原输入、配置和 journal，再运行同一条命令。
python3 examples/api/batch-client.py batch-input.json \
  --journal .batch-state/menu.sqlite --capability food.recipe.generate --version 1 \
  --concurrency 4 --timeout 300 --execute
```

默认仅 HTTPS，系统证书校验开启，任何重定向都不会跟随。只有显式 `--allow-loopback` 才接受 `http://127.0.0.1`、`http://[::1]` 或 `http://localhost`；不能用该选项允许其他明文服务。客户端直接连接指定 origin，不继承 HTTP 代理配置。

`AGENT_API_TENANT` / `AGENT_API_SUBJECT` 必须一起设置，分别作为 `X-Agent-Tenant` / `X-Agent-Subject` 发送到每次创建、状态及结果请求；两者都空则保留应用级身份方式。业务方必须先完成自身登录态与成员关系校验，平台不会把可伪造的输入字段当作租户身份。一份 journal 只属于一组身份；不同家庭、用户或应用必须分开。

## 状态与恢复规则

所有 item 的幂等键在第一次网络请求前，通过 SQLite 事务写入 journal。提交前先持久化 `SUBMITTING`。如果服务端已经接受、但响应丢失，客户端只使用原来的键和相同输入重试；服务端去重仍以原有 API 幂等契约为准，不能保证任意外部工具天然只执行一次。

| 本地已知状态 | 再次运行相同命令 |
|---|---|
| `NEW` | 使用已持久化的幂等键提交 |
| `SUBMITTING`，尚无 task ID | 用原键查询式重试同一创建请求，不生成新键 |
| 已有 task ID，`QUEUED` / `RUNNING` | 只查询原任务 |
| `COMPLETED`，结果未保存 | 只读取原任务结果 |
| `COMPLETED`，结果已保存 | 直接使用已保存结果 |
| `FAILED` / `CANCELLED` / `EXPIRED` | 保留终态，不自动重建任务 |

单次请求最多尝试三次，只对传输不确定及 HTTP 429/502/503/504 使用有界退避。其他 HTTP、协议或绑定错误保留本地状态及固定错误码，供恢复或人工检查。客户端不会自动改变能力版本、换 API Key、刷新身份、申请权限、取消任务或修复后重放失败项。

journal 绑定整个有序输入的 SHA-256、每项 input hash、目标 origin、协议、能力 ID/版本和认证头摘要。API Key 不落盘，输入正文也不复制到 journal；结果正文会持久保存。更换 Key（即使仍属于同一应用）、更换业务身份、改输入内容/顺序或能力版本均拒绝复用。当前没有强制覆盖绑定的选项，避免把未知提交再次变成另一份业务意图。

SQLite 使用完整同步事务，进程间非阻塞文件锁和进程内互斥防止两个客户端同时操作同一 journal。journal、锁及已有 SQLite sidecar 必须是当前用户拥有的私有普通文件，拒绝符号链接和硬链接；新建文件权限为 `0600`。父目录必须由当前用户拥有且不可被其他用户写入。使用可信的本地持久目录；本实现不防御同一操作系统用户恶意替换文件。

务必保留原 journal 并安排备份。删除它后重新执行会分配新的批次和幂等键，可能重复业务副作用。不要手工删失败项、编辑 SQLite 或将任务 ID 复制到另一份 journal；需要重做时由业务系统明确决定新的业务意图，并继续使用自己的副作用幂等键或审批机制。

## 并发、期限和结果

本地并发默认 4、最大 8；一次 invocation 的时间预算默认 300 秒、最大 3600 秒。达到预算后不再开始新的项或重试，未完成项保留待恢复状态；该预算不修改已接受任务的服务端 deadline，也不取消已运行的任务。单次 HTTP 交换还有至多 20 秒的 socket 超时及定时中断，响应体限制为 256 KiB，不接受压缩响应。操作系统 DNS 解析和本地磁盘同步不受 Python socket 定时器的绝对保证，因此这不是能强制中断所有 OS 调用的硬实时截止时间。

客户端检查任务 ID、能力 ID/版本和远端状态；结果必须对应同一 task ID、能力版本，具有 `validation=VALIDATED`、合法 SHA-256 schema_hash 和对象 `data`。服务端公开 Schema 仍是结构验证权威，客户端没有拿未发布的本地 Schema 替代它。语义质量、业务写入约束和用户当前的资源权限仍需业务侧检查。

标准输出是一份 JSON 报告，每项包含 `item_id`、`task_id`、状态、结果或固定错误码。`complete` 表示全部项都有终态，且成功项的结果已保存；它不表示全部成功。`succeeded` 为已保存结果的数量。退出码 `0` 表示全成功，`2` 表示部分失败或尚未完成，`1` 表示输入/环境/journal 错误。报告和 journal 包含业务结果，需按业务数据保存；诊断异常不会输出 Key、原始远端错误响应或输入正文。

## 可选结果验收器 `result.items@1`

对于**一个任务本身就需要返回一组固定条目**的能力，可选用 `ItemResultsAcceptance`。这是独立 Spring Bean，通过现有 external processor 注册路径安装；默认部署 allowlist 不包含它。管理节点和相关 Worker 必须采用一致配置，显式保留现有规则并追加：

```text
AGENT_EXECUTION_PROCESSORS_ALLOWED=context.static@1,model.output-limit@1,tool.deny@1,result.required-fields@1,result.items@1
```

在 Agent 的 `processors.bindings` 中添加如下绑定，再按现有预检、发布流程发布新能力版本：

```json
{
  "kind": "RESULT",
  "id": "result.items",
  "version": "1",
  "config": {
    "expected_ids": ["nutrition", "cost"],
    "require_all_success": false
  }
}
```

对应结果示例：

```json
{
  "items": [
    {"item_id": "nutrition", "status": "SUCCESS", "result": {"summary": "待业务验证的营养说明"}},
    {"item_id": "cost", "status": "FAILED", "error": "缺少采购价格"}
  ]
}
```

验收要求：`items` 是数组，数量等于 expected_ids；每个 ID 恰好出现一次；状态只能为 `SUCCESS` 或 `FAILED`。成功项的 `result` 必须为对象，`error` 必须缺省或为 null；失败项的 `error` 必须是 1–512 字符的非空白字符串，`result` 必须缺省或为 null。条目内未知字段被拒绝，顶层附加字段仍由能力的公开结果 Schema 约束。设置 `require_all_success=true` 时任一失败项使整个结果验收失败。

配置最多 128 个预期 ID，每个 ID 最长 64 个字符，仍受现有单 binding 8192 字符上限限制。结果 JSON 最多 256 KiB，并继续受宿主更严格的输出/Schema/深度限制。发布预检拒绝已能证明的矛盾，例如 Schema 禁止 `items`、将其声明为非数组或数组数量范围不可能包含预期数量；它不声称能静态证明任意 Schema 的全部语义。

`expected_ids` 是发布时冻结的配置，不从本次请求动态读取，也不自动绑定批量客户端的动态 item_id。普通批量客户端按**一个 item 一个任务**进行关联，已经由 journal 与标准 Schema 完成逐项结果检查，不必使用该验收器。处理器只否决结果，不授予权限，不调用工具，不自动重试、拆分、修复或重放副作用。

## 离线回归

```bash
python3 scripts/batch-client.test.py
```

Python 回归使用假传输和临时 loopback HTTP fixture，覆盖未知提交的原键恢复、部分失败、已知任务结果补取、身份/输入/版本误用、互斥与私有文件、并发上限、期限、重定向、响应预算和默认无网络模式。不会连接当前部署服务或模型供应商。Java `ItemResultsAcceptanceTest` 覆盖真实处理器 scope、Schema 元数据、显式启用、数量/ID/状态/一致性、发布检查与并发隔离，由工程统一测试命令执行。
