# Python admission helpers

这是无运行时第三方依赖的容量／背压辅助包，不是完整的 Agent HTTP、SSE 或业务 SDK。
部署业务时固定并安装该目录的制品，或将固定版本的 `stream_agent` 包随应用打包；不要让生产进程依赖相邻源码 checkout。

```sh
python3 -m pip install ./sdk/python
PYTHONPATH=sdk/python python3 -m unittest discover -s sdk/python/tests
```

`CapacityGate(request)` 接收宿主的认证 HTTP 回调。`allow('tasks')` 或 `allow('executions', units=2)` 读取一次 `/api/v1/capacity` 并给出建议；提交前调用 `reserve(units)` 扣除本轮本地余量。每轮处理创建一个 Gate；快照不是分布式预留，不能替代中台提交时的权限与配额校验。

`PressureGate(load, save, PressurePolicy(...), clock)` 提供通用的积压／派发高低水位、重试份额和 429／503 冷却；`load/save` 是宿主持久状态适配器，调用应由宿主写锁串行保护。组件没有业务表、PR、GitHub、数据库选择或线程池。宿主负责统计 pending/inflight、事务、已接受操作的对账和源游标语义。

`rejected(status, reason, retry_after, operation_key)` 只保存受控原因和等待信息；`known_rejection` 用于区分已明确拒绝的请求与结果未知的原幂等请求。新请求可暂停，已接受操作仍应继续查询与恢复。调用方必须保留原请求身份，不能为了重试创建新的业务操作。
