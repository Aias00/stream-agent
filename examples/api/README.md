# 应用 API 参考接入

完整协议和启用步骤见 [应用接入文档](../../docs/application-api.md)。所有 JSON 是待管理员登记的配置示例，不含密钥；脚本不会自动创建应用或提权。

按顺序在管理后台登记：

1. `food-recipe-agent.json`：创建专用 Agent。
2. `food-recipe-capability.json`：发布 `food.recipe.generate@1`。
3. `food-client.json`：登记开发应用并设置授权、配额。
4. 在该应用下签发 Key，保存到业务后端环境或 Secret 管理中。

`text-agent.json`、`text-capability.json` 是第二种独立业务能力，接入步骤和协议完全一致。为新应用授权 `text.generate@1` 即可；不需要修改平台核心代码。

独立模型绑定示例：先在“模型与执行配置”登记 `model-binding.json` 和 `execution-profile.json`，再发布 `food-recipe-capability-v2.json`，并为应用增加 `food.recipe.generate@2` 授权。示例选择部署默认兼容端点的 `group/free-models`；不会修改实际部署配置。切换客户端 `--version 2` 即调用新版本，旧版本保持原行为。

Python 3 客户端使用标准库。先在自己的私有环境中设置 `AGENT_API_URL`（如 `https://agent.example.com`）和 `AGENT_API_KEY`，再调用：

```bash
python3 examples/api/client.py examples/api/food-input.json \
  --capability food.recipe.generate --version 1 \
  --idempotency-key food-development-request-123
```

同一业务意图重试必须保留原幂等键；新的生成意图使用新键。客户端仅向配置的 origin 发送凭证，不跟随重定向；遇到 429/503 或网络错误有限重试，并以 3 秒间隔轮询。任务 ID 写入 stderr，校验后的结构化结果写入 stdout。客户端等待超时不会自动取消服务端任务；保留任务 ID，之后查询或取消。

订阅已经存在的任务可使用 `sse-client.py`，它支持普通事件读取和可选的业务 ACK，不创建或重新生成任务：

```bash
python3 examples/api/sse-client.py 11111111-1111-4111-8111-111111111111

# 明确接收未校验的文本预览
python3 examples/api/sse-client.py 11111111-1111-4111-8111-111111111111 --preview

# 从已经处理完成的事件后继续
python3 examples/api/sse-client.py 11111111-1111-4111-8111-111111111111 \
  --last-event-id 11111111-1111-4111-8111-111111111111:3
```

SSE 客户端继续使用私有 `AGENT_API_URL`、`AGENT_API_KEY`，拒绝重定向，支持多行 `data`、注释心跳、事件 ID 去重和有限重连。输出为逐行 JSON，包含 `event/id/data`；进程内断线使用最后处理的事件 ID，跨进程恢复由调用方保存该 ID 并传入 `--last-event-id`。连接级 `task.snapshot` 不带 ID，不推进游标；v3 历史活跃任务的持久基线快照带 ID，按普通持久事件处理。终态后退出；连接中断、客户端超时或退出都不会取消服务器任务。

启用持久业务消费时，固定使用同一个 `consumer` 和状态文件；`--protocol` 是任务协议版本，独立于能力自身的版本号：

```bash
python3 examples/api/sse-client.py "$TASK_ID" --protocol 2 \
  --consumer food-menu --state-file ./food-menu-inbox.sqlite

# 三种统一执行模式的父级进度（不支持 --preview）
python3 examples/api/sse-client.py "$EXECUTION_ID" --protocol 3 \
  --consumer food-execution --state-file ./food-execution-inbox.sqlite
```

`--protocol 3` 订阅统一执行父任务，验证持久 envelope 后再保存和 ACK。父事件只包含任务状态、节点进度及链接；收到 `task.completed` 后使用其 `data.links.result` 获取最终结果，不能把进度事件当作结果正文。节点文本预览与工具进度仍通过节点链接指向的 v1/v2 订阅读取。

业务后端也可使用 WebSocket 库连接 `/api/v{1,2,3}/tasks/{id}/events/ws`，在升级请求中携带 `X-API-Key`，并沿用 `consumer`、`Last-Event-ID` 和 HTTP ACK。服务端推送 JSON 的 `event/id/data` 与 SSE 对应；浏览器不直接持有 Key。握手、消息形状和关闭语义见[应用 WebSocket 接入](../../docs/application-api.md#应用-websocket-事件订阅)。本目录的订阅脚本使用 SSE。

示例在同一 SQLite 事务中持久保存事件与去重游标，再通过 REST ACK。ACK 响应丢失时，重放命中本地去重记录后仍会再次 ACK；残缺 SSE 帧、未提交事务不会被确认。重连位置由服务端 ACK 决定，`--last-event-id` 不能跳过它。状态文件绑定 origin、任务、协议、consumer 和 preview 选项；服务端 ACK 已领先本地状态时脚本会拒绝继续，应恢复原业务数据。

这个 SQLite 收件箱只演示持久交付，并没有完成 Food 菜单写入。生产接入应把业务更新、事件去重和处理游标放入同一业务事务，提交后再 ACK；如果先将事件写入收件箱就确认，后续处理必须由业务服务自己的可靠任务执行机制负责。脚本建议单进程使用；同一 consumer 的多实例需共享并协调业务状态，独立数据库应使用不同 consumer。消费者不会自动失效，未确认事件会持续阻止过期清理。完整约束见[持久业务消费与 ACK](../../docs/application-api.md#持久业务消费与-ack)。

预览默认关闭，开启后仍只是未校验的文本片段。只有完成事件中的 `result` 或结果接口返回的 `VALIDATED` 对象才可进入业务保存流程。应用 Key 不应传给网页或小程序；Food 后端订阅中台后，再通过 Food 自己的认证连接向界面转发。此示例不自动修改 Food 当前的轮询实现或部署中的接入地址。

示例 Food Schema 用于展示版本化结构化输出。Food 应按自己的数据定义补齐结构契约，继续执行其业务校验和权限检查，再由 Food 保存为草稿或菜单。输入和生成结果都不构成业务写入授权。
