# 数据库连接预算检查

所有访问同一数据库的 Gateway、Runtime、Worker、副部署和维护客户端共用连接容量。`scripts/check-database-budget.mjs` 是 Node 22+ 的离线只读计算器，检查操作者声明的部署上限；不访问数据库 / 集群、不改参数、不限制实际副本，也不自动证明声明与线上配置一致。

```sh
node scripts/check-database-budget.mjs --plan /private/production-budget.json
```

输出 JSON 报告。退出 0 表示声明的预算足够，1 表示预算超限，2 表示文件或配置非法；发布流程应检查退出码。输入必须完整，不接受缺失的终止副本额度、重复工作负载名、未知字段或非法数值。

输入格式见 [示例](../deploy/database/budget.example.json)：

| 字段 | 必须填写的实际约束 |
|---|---|
| maxConnections | 为本次全部工作负载与预留共同分配的数据库连接额度，不能超过服务器、代理或应用账号的实际限制 |
| reservedConnections | 其他应用、管理、迁移、备份、监控和故障处理的预留连接数 |
| workloads[].name | 同库每个独立部署的唯一名称；蓝绿、灰度或多个环境同时连库时分别列入 |
| maxReplicas | 实际允许的最大副本数，启用 HPA 时使用其最大值，不能只取当前 replicas |
| poolMax | 每副本实际生效的 Hikari 上限，核对配置覆盖及运行指标 |
| maxSurge | 每部署滚动更新额外副本，整数或 0–100% 整数百分比；百分比向上取整 |
| terminatingReplicas | 预计同时尚未完全退出、仍可持有连接的旧副本上限，必须明确填写 |

每工作负载峰值为 `(maxReplicas + surge + terminatingReplicas) × poolMax`，所有工作负载相加后再加 reservedConnections。默认假定所有部署可能同时更新，不擅自假定按角色依次发布。数据库专用运维连接不作为普通应用可用容量。

仓库 K8s 模板的三个角色各 2 副本、池上限各 12，稳态 72；按每角色 25% surge（向上取整为 1），更新部分为 108。如果每角色另保留 2 个终止中副本，共为 180；再加预留 32，需要 212。示例选择额度 256，仅用于展示计算，不表示数据库已经设置或测得该值；额度改为 151 时退出 1。

终止中副本未必受 replicas + maxSurge 约束；上述 terminatingReplicas 是运维约束声明，不能仅用单次滚动更新的旧副本数证明它。并发更新、异常长停机、重启或人工扩容可能超出声明，需要限制重叠发布、监测实际连接并重新计算；没有可执行的终止副本上界时，不能把计算结果当作安全发布许可。

上线前读取服务器 max_connections、应用账号限制、代理额度和已有其他客户端占用，核对最大扩容、灰度及终止上界，再生成真实计划。计算通过只说明连接数量预算，仍须压测 SQL 延迟、事务竞争、CPU / IO、池等待和数据库故障；不能据此提高模型并发或宣称万连接 SLA。当前 CI 只验证计算器及示例，不读取或批准生产配置。

## 渲染清单与预算一致性

`scripts/check-kubernetes-budget.py` 在运行上述计算器后，核对已渲染的仓库 Kubernetes 工作负载。需要 Node 和 Python 3 / PyYAML（CI 固定 6.0.2）：

```sh
kubectl kustomize deploy/kubernetes > /private/rendered-agent.yml
python3 scripts/check-kubernetes-budget.py \
  --plan deploy/database/budget.example.json --manifest /private/rendered-agent.yml
```

检查标签 app=stream-agent 的三个角色，要求每个预算角色恰好出现一次。以 Deployment replicas 与同 namespace HPA 的 maxReplicas 较大者核对计划上限；从渲染内 ConfigMap 的 envFrom 与显式环境变量解析 AGENT_DB_POOL_MAX_SIZE；按滚动更新默认 25% 或显式 maxSurge 核对额外副本。缺失角色、超出声明、无法解析的配置或不足的总连接额度均以非零退出，只输出固定结果，不打印配置值。

这是针对仓库部署结构的检查，不是通用 Kubernetes 或 Spring 配置解析器。Secret envFrom、带前缀的 envFrom 和由 valueFrom 指定池大小等无法静态确定的情况拒绝；不读取 Secret、不连接集群。它不能发现启动参数、附加 Spring 文件或其他进程带来的覆盖，也不约束人工扩容、其他数据库客户端或终止中副本数。使用额外覆盖配置时须单独核对实际生效池大小和全部客户端，再生成真实预算。CI 对基础、S3、SCIM 三套清单运行该检查，示例额度仍不代表线上已分配容量。
