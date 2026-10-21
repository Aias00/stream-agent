# 企业级分布式能力落地计划

目标是让可靠文字 Agent 支持分布式部署、执行控制和租户治理。支持多个可配置 Agent，每个 Session 固定绑定一个 Agent，保留单 Run 单 Agent 执行语义、OpenAI 兼容调用、数据库 fencing 和持久输出日志。各版本的实际测试数量与 CI 链接统一记录在 [验收记录](validation.md)。

## 已落地能力

| 能力 | 当前实现与边界 | 说明 |
|---|---|---|
| 连接与恢复 | 双向业务心跳、gRPC keepalive、手动流控、ACK 窗口、有界队列、退避重连；数据库保存状态与输出，Redis 可回源 | [连接治理](connection-governance.md) |
| 分布式执行 | Gateway / Runtime / Worker 独立进程，共享数据库与输出存储；mTLS、内部鉴权、执行租约与 epoch fencing、优雅停机 | [分布式部署](distributed-deployment.md) |
| 可观测性 | 持久 trace context、模型 / 召回 / 工具阶段 span、逐实例指标与数据库权威汇总、Collector / Tempo / Prometheus / Grafana | [观测](observability.md) |
| RAG 与 Memory | Session 隔离的 BM25、知识分块、显式记忆 / TTL、有界历史和来源审计；未接入语义向量召回 | [RAG 与 Memory](rag-memory.md) |
| 执行控制 | 召回过滤与 Precision@K / Recall@K / MRR 评测、只读瞬态工具重试、模型请求上限及持久 token 预留 / 实际 usage | [执行控制](execution-controls.md) |
| 工具 / MCP / Sandbox | 工具目录裁剪、调用前授权、参数 / 结果 schema、次数 / 超时 / 输出预算、持久台账、受限容器；默认按允许列表开启 | [工具执行](tools-mcp-sandbox.md) |
| 身份与资源权限 | HS256 或 HTTPS JWKS / RS256、issuer / audience / claim 检查、身份刷新、profile 白名单、跨租户与 Session 资源隔离 | [身份与租户](security-tenancy.md) |
| 租户治理 | 跨 Session 活动任务上限、UTC 日 / 月 token 预留、用户 / 租户阻断、管理审计、撤权时取消并 fencing；MySQL 身份列区分大小写 | [身份与租户](security-tenancy.md) |
| 管理后台与多个 Agent | 独立 Cookie / CSRF、Agent 提示词 / 工具 / 预算、固定会话绑定、JWT 权限上限与允许 Agent、目录 / 配额 / 审计；默认关闭 | [管理后台](admin-console.md) |

## 当前收尾与验收

认证多实例测试覆盖双 Gateway、Runtime、双 Worker 间的身份刷新、资源隔离、租户 admission 和撤权。Compose 冒烟开启认证，并验证六副本的文字任务和观测数据；JWKS 与签名使用测试身份源，目标生产 IdP 尚未接入。

步骤状态改用原子 upsert，避免跨 Session 首次写入时“先 UPDATE、不存在再 INSERT”的 MySQL 间隙锁死锁风险。回归覆盖多个独立 Run 并发首写、步骤时间字段及旧 epoch / 过期 lease 拦截。Worker 失败增加脱敏诊断；Collector 在应用启动前接入网络并通过就绪探测。最终成功版本以 [验收记录](validation.md) 为准。

## 后续优先级

1. **目标环境接入与恢复演练**：配置真实 IdP 的 JWKS / claim、真实模型凭据、外部 MCP 资源授权与幂等策略；在目标数据库验证备份 / 恢复、密钥轮换及撤权。代码中的 fixture 验证不代表已接入这些系统。
2. **容量与租户公平性**：按目标并发压测连接、重放、租约和模型流；补充租户级在线连接 / 工具并发 / 等待队列公平调度。当前活动 Run 和 token 配额不覆盖所有资源。
3. **共享存储生命周期**：按部署需要补 S3 / Blob 后端、引用清理与保留策略，结合数据库恢复点验证；纯文字当前不依赖音频 Blob。
4. **检索质量与平台管理**：基于业务标注集决定是否接入向量 / 混合召回；组织成员管理、共享知识库 ACL、OIDC 登录跳转和费用结算仍待实现。

## 公共约束

- 任务状态与已提交输出以数据库为准，Redis 和进程内状态不替代恢复依据。排队任务可重新领取；进程崩溃后在途任务标记 RECOVERY_REQUIRED，显式重试创建新 Run。
- 工具 UNKNOWN 必须核对，外部写操作不承诺 exactly-once；撤权不回滚已发生的外部副作用。
- 原始 JWT、prompt、模型错误正文和敏感工具参数不进入诊断日志。任务 / 用户 ID 不作为 Prometheus label。
- token 预留用于预算约束，实际 usage 可能缺失；尚无价格表和金额账单。
- Compose / CI 验收和 Kubernetes 清单构建不表示已部署到用户生产环境。真实供应商质量、容量和灾备分别验收。
