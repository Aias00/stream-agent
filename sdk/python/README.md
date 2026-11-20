# Python SDK and admission helpers

标准库 HTTP/SSE 客户端覆盖 Phase4 平台接口，并保留原容量／背压辅助包的名称、导出与行为。业务持久存储和结果验收由宿主负责。
部署业务时固定并安装该目录的制品，或将固定版本的 `stream_agent` 包随应用打包；不要让生产进程依赖相邻源码 checkout。

```sh
python3 -m pip install ./sdk/python
PYTHONPATH=sdk/python python3 -m unittest discover -s sdk/python/tests
```

HTTP/SSE 客户端只依赖 Python 标准库，包名 `stream-agent-admission` 保持兼容，既有 `CapacityGate`、`PressureGate`、`PressurePolicy` 与 `validate_capacity` 均继续导出。

`CapacityGate(request)` 接收宿主的认证 HTTP 回调。`allow('tasks')` 或 `allow('executions', units=2)` 读取一次 `/api/v1/capacity` 并给出建议；提交前调用 `reserve(units)` 扣除本轮本地余量。每轮处理创建一个 Gate；快照不是分布式预留，不能替代中台提交时的权限与配额校验。

`PressureGate(load, save, PressurePolicy(...), clock)` 提供通用的积压／派发高低水位、重试份额和 429／503 冷却；`load/save` 是宿主持久状态适配器，调用应由宿主写锁串行保护。组件没有业务表、PR、GitHub、数据库选择或线程池。宿主负责统计 pending/inflight、事务、已接受操作的对账和源游标语义。

`rejected(status, reason, retry_after, operation_key)` 只保存受控原因和等待信息；`known_rejection` 用于区分已明确拒绝的请求与结果未知的原幂等请求。新请求可暂停，已接受操作仍应继续查询与恢复。调用方必须保留原请求身份，不能为了重试创建新的业务操作。


## Platform HTTP/SSE clients

```python
import os
from stream_agent import Client, Identity, TaskDeliveryTools, StreamAgentError
client = Client('https://agent.example', os.environ['AGENT_KEY'], Identity('workspace', 'user'))
resource = client.context_resources.upload(
    {'name': 'notes.md', 'media_type': 'text/markdown', 'text': '# Notes'}, stored_upload_key)
accepted = client.tasks.submit(frozen_v2_request, stored_task_key)
snapshot = client.tasks.get(accepted['id'])  # includes recovery_decisions
result_envelope = client.tasks.result(accepted['id'])
# Check task_id, capability_version, validation == VALIDATED and frozen schema_hash,
# validate your business DTO, then persist the formal result in your host transaction.
page = client.work_items.list(cursor=None, limit=50)
next_page = client.work_items.list(cursor=page['next_cursor'], limit=50) if page['next_cursor'] else None
v1_delivery_tools = TaskDeliveryTools(client, protocol=1)  # client.delivery_tools defaults to v2
conversation = client.conversations.create(
    {'capability_id': 'chat', 'capability_version': '1'}, stored_conversation_key)
client.conversations.turn(conversation['id'], {'text': 'Hello'}, stored_turn_key)
stream = client.tasks.events(accepted['id'], committed_cursor, preview=False, consumer='worker_1')
try:
    for frame in stream:
        commit_event_and_cursor(frame)  # host-owned transaction; don't commit received partial data
finally:
    stream.close()  # closes only local observation
```

The keys, frozen request, committed cursor and commit callback are host-owned.
Each call makes one request, bounds JSON to 1 MiB by default, rejects redirects,
and sanitizes failures without raw upstream text. Catch `StreamAgentError` and
read `status`, `reason`, `retryable`, `retry_after_seconds` on HTTP_ERROR. Decide
when to retry from persisted evidence; preserve the original key/body. Client
`identity=None` explicitly selects application-only scope; conversations require
an Identity. HTTPS is required except when `allow_insecure_loopback=True` is
explicitly selected for local tests. Connection/JSON timeout defaults to 15 s;
streams are bounded to 180 s, 8 MiB, 8,192 frames and 128 KiB per frame.

All five facade classes are also directly importable. Python uses snake_case
names (`get_turn`, `cancel_turn`, `submit_input`); all other methods and exact
request shapes are listed in the [platform contract](../platform.md).
The normal `python3 -m unittest discover -s tests` command, run from sdk/python,
consumes every shared v2 platform case through a local fake HTTP server. Capacity
and pressure tests remain part of the same discovery command. No live API or
third-party HTTP/JSON runtime is required.
