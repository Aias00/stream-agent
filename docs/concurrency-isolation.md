# 多任务并发与上下文隔离

完整的分层调度、资源治理、背压与容量边界见[高并发处理说明](high-concurrency.md)。

本页说明应用任务与原生聊天的隔离边界，以及用于防止串上下文、串消息的回归。测试使用本地确定性模型与工具，不访问 Food、生产模型或外部业务数据；它验证功能正确性，不代表目标环境容量或长期稳定性验收。

## 哪些状态独立

| 对象 | 隔离方式 |
|---|---|
| 外部应用任务 | 每个基础任务创建独立 Session 与 Run；相同 API Key、Agent 或模型配置不表示共用对话 |
| 模型上下文 | v1/v2 能力要求零历史；上下文按当前 Session 组装，工具多轮消息属于每个 `Conversation` |
| 模型响应解析 | 每次订阅创建独立协议解析器和工具调用状态；文本缓冲区属于当前运行 |
| 工作流分支 | 每个叶节点独立执行，只按同一父任务内声明的结果绑定传递已校验数据 |
| 输出 | 写入绑定 Session / Run，检查状态、Worker、执行代次和租约；失效运行不能继续提交 |
| 公共 SSE / WebSocket | 订阅绑定应用与任务；持久事件 ID 为 `task_id:sequence`，跨任务游标被拒绝 |
| Redis 投影 | 按数据库恢复命名空间与 Session 分键，读取时复核载荷中的 Session 和序号 |

原生聊天的同一个 Session 当前采用“新请求取代旧活动 Run”的语义。独立业务任务应通过任务接口分别创建；不能把多个业务操作塞进同一原生 Session，期待旧请求和新请求同时持续生成。取消前已经提交的旧消息仍可能在重放中出现，它属于原 Run，接入方不能把它追加到新请求的输出。

## 接入方如何保持归属

业务后端仍负责最终用户对任务的读取权限。接口拥有应用级授权，不表示所有使用同一业务应用的用户可以互相读取任务。

V54 可选[业务租户与用户身份](application-business-tenants.md)进一步要求任务操作匹配创建时冻结的家庭/用户等通用身份；同应用 Key 不能在省略头时读取 scoped 任务。历史无头任务保持原有边界。

1. 以 `task_id` 保存每项任务的状态、结果、输出缓冲区和事件游标；工作流进度再按 `node_id` / 子任务 ID 归类。原生会话额外按 `run_id` / generation 归类。
2. 同一任务内按事件 ID 去重、按序推进；断开后携带该任务的游标重连。多个任务之间不建立全局到达顺序，分支事件交错是正常行为。
3. 业务操作有自己的 `Idempotency-Key`。同一操作超时重试沿用原键和原正文；不同操作不用相同键。返回原任务或幂等冲突不属于串消息。
4. 切换任务、应用或登录用户时，取消旧订阅；异步回调同时检查发起时的任务 ID 和页面代次，不能只写入全局“当前回答”变量。
5. consumer ACK 是任务内的逻辑消费进度。同一任务的独立消费者使用不同 consumer ID；多个连接复用同一 consumer 表示有意共享确认进度，不保证各自都再次收到已被其他连接确认的前缀。

## 扩展插件契约

处理器与工具 Invoker 默认共享，允许并发调用。实现须无任务级共享可变字段；参数及配置按只读处理，用户、凭据、消息、缓冲区及取消状态保持在调用局部。模型 wrapper 的可变状态在 `Flux.defer` 内创建，例如：

```java
public Flux<Models.ChatChunk> wrap(ExecutionContext context, JsonNode config,
                                  Supplier<Flux<Models.ChatChunk>> next) {
    int limit = config.path("max_characters").intValue();
    return Flux.defer(() -> {
        long[] count = new long[1]; // 只属于这次订阅
        return next.get().handle((chunk, sink) -> {
            count[0] += chunk.content().codePointCount(0, chunk.content().length());
            if (count[0] > limit) sink.error(new IllegalStateException("output limit"));
            else sink.next(chunk);
        });
    });
}
```

该示例只展示状态生命周期；发布校验、预算、权限、取消和持久结果仍由宿主执行。wrapper 不得缓存或共享跨任务模型流，也不能自行重订阅 / 重试。异步回调捕获传入上下文，不能读取其他线程的“当前运行”来确定身份。工具调用 ID 不保证跨运行唯一，不能单独作为全局结果缓存键。

接口约束见 [LifecycleProcessor](../src/main/java/org/streamagent/domain/execution/LifecycleProcessor.java)、[ToolRegistry.Invoker](../src/main/java/org/streamagent/worker/tools/ToolRegistry.java)。宿主不会为任意 Java 插件自动消除共享状态，白名单也不替代并发审阅。

## 回归入口与限制

本轮新增回归覆盖两层：真实任务 → Worker → 模型 SSE → 工具 → 结果的组合链路，以及独立控制事件写入的 WebSocket 传输隔离。另有共享处理器并发回归，检验上下文贡献、输出限制计数、取消与异常后的线程状态清理。具体场景、数量及最终验证结果见[验证记录](validation.md)。

| 回归 | 覆盖场景 |
|---|---|
| [ConcurrentTaskIsolationHttpTest](../src/test/java/org/streamagent/ConcurrentTaskIsolationHttpTest.java) | 24 个 v2 工具任务跨 6 个应用共用同一 Agent，8 个 Worker 槽位；实际模型请求重叠与首轮 SSE 分片交错，至少 4 个工具调用重叠。全部任务首个预览后断开重连，其中 4 个在最终输出首片持久后取消；检查模型上下文、工具结果、数据库账本、消息载荷和最终结果均无外来标记 |
| [ConcurrentTaskWebSocketIsolationHttpTest](../src/test/java/org/streamagent/gateway/api/ConcurrentTaskWebSocketIsolationHttpTest.java) | 6 个同应用 / 同 Agent 的 v1 任务，真实 HTTP 与 WebSocket，测试夹具直接驱动已领取 Run 的有界输出；一个断连补推、一个取消，其余完成。逐条比较各自持久日志，拒绝迟到输出、跨任务游标和跨应用访问，检查观察连接租约独立释放 |
| [ProcessorConcurrencyTest](../src/test/java/org/streamagent/ProcessorConcurrencyTest.java) | 同一处理器注册表同时打开 16 个运行作用域，贡献文本和输出计数独立；部分流取消 / 超限不影响其他流。跨线程使用 scope 被拒绝，单线程 Worker 经异常后再次执行不会残留上次作用域 |

组合模型测试故意让每个运行收到相同的上游 `tool_call_id`，仍要求其持久工具调用 ID 与结果按 Run 独立。SSE 重放合并后的事件 ID、类型和完整 JSON 与当前任务的持久日志逐条相等；包括无 ID 快照在内的帧都检查外来任务标记。WebSocket 测试替换 Worker 调度以控制事件时机，不把它记成第二次真实模型端到端测试。

单独运行新增回归：

```sh
mvn -Dfrontend.skip=true \
  -Dtest=ConcurrentTaskIsolationHttpTest,ConcurrentTaskWebSocketIsolationHttpTest,ProcessorConcurrencyTest test
```

macOS ARM 工具链已由 Maven 自动设置 `grpc.codegen.version=1.78.0`，无需额外传参；命令行显式传入 `-Dgrpc.codegen.version=...` 仍可覆盖。构建及测试使用 Java 21。测试名称沿用 Surefire 默认发现规则，已自动纳入原 Maven 测试流程，无需单独开启压力测试开关。

既有 `ApiWorkflowsTest` / `WorkflowHttpIntegrationTest` 覆盖并行分支绑定，`WorkflowCoordinationRaceTest` 覆盖完成、取消及派发竞争；它们与多任务隔离用例共同构成回归，不代表已经运行了所有执行模式、传输协议与故障的笛卡尔组合。MySQL 多实例、真实上游重试策略、Food 展示层及生产长时间混合负载仍须分别验收。
