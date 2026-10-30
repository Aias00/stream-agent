# 应用内业务租户与用户配额

V54 在应用 API Key 之下增加通用业务租户与用户身份。平台不识别家庭、门店或企业等业务实体；业务后端验证自己的登录和资源权限后，声明不透明 ID。Food 使用家庭作为业务租户。本文描述源码实现，启用前需完成文末的协调升级。

本地中台及 Food 已于 2026-10-28 完成协调升级，Food 新任务身份要求已启用；实际发布、备份与验收见[部署记录](validation.md#2026-10-28-v54-与-food-业务租户接入部署)。其他环境仍按文末步骤单独启用。

## 身份与任务归属

```text
应用 API Key → client_id → api:<client_id>（应用总配额）
                              └─ X-Agent-Tenant（业务租户配额）
                                  └─ X-Agent-Subject（该租户内用户配额）
                                      └─ Session / Run / 工作流
```

例如 Food 后端发送 `X-Agent-Tenant: household:<familyId>` 和 `X-Agent-Subject: user:<userId>`。两头必须同时存在、各只有一个值，且匹配 `[A-Za-z0-9][A-Za-z0-9._:@/-]{0,127}`；区分大小写。API Key 仍是唯一应用凭据，业务头不能代替它，也不证明终端用户已登录。业务后端是管理员信任的身份声明方。

任务创建时冻结 `(clientId, businessTenant, businessSubject)`。v1/v2 任务、v2 工作流、v3 三种执行模式，以及查询、结果、取消、SSE、WebSocket、consumer ACK、人工输入回复均复核原身份。不同家庭或不同用户访问返回 404。此版本采用创建用户私有任务语义，同家庭协作访问仍须另外设计明确授权。

工作流及动态协作的子任务从持久父记录继承身份；重启恢复和内部结果验收也使用持久身份。业务身份不作为自然语言指令放入模型提示词。`business_reference` 或输入中的 `user_id` 不参与授权。

相同应用下不同业务身份可以使用同一个 `Idempotency-Key`，命名空间互不冲突。身份不变时，重试仍返回原任务。旧的无头请求保持原幂等哈希，只能访问无作用域历史任务；缺失头不是通配，带头请求也不能认领旧任务。

可选 v3 委派同样冻结这两个值；签发时 `subject` 必须与 `X-Agent-Subject` 一致，其他作用域不能查看、撤销或引用该委派。委派仍需满足应用已获准的权限和资源范围。

## 配额与管理

管理员在“接入应用”选择应用，打开业务租户政策面板。也可使用已有管理员会话和 CSRF 保护调用：

```text
GET /api/admin/console/integrations/clients/{id}/business-tenant-policy
PUT /api/admin/console/integrations/clients/{id}/business-tenant-policy
```

保存采用 `revision` 比较更新，不能覆盖其他管理员的新版本。首次启用示例：

```json
{
  "clientId": "food-development",
  "enabled": true,
  "required": false,
  "revision": 0,
  "tenant": {
    "maxPending": 8,
    "maxRunning": 2,
    "requestsPerMinute": 60,
    "dailyTokens": 250000,
    "monthlyTokens": 7750000
  },
  "subject": {
    "maxPending": 4,
    "maxRunning": 1,
    "requestsPerMinute": 30,
    "dailyTokens": 100000,
    "monthlyTokens": 3100000
  },
  "maxTenants": 1024,
  "maxSubjectsPerTenant": 1024
}
```

- 政策默认 `enabled=false, required=false`。显式启用后，受信后端声明的身份自动登记，分别受最多租户数和每租户最多用户数限制，登记记录不会自动删除。
- `required=true` 要求新的公开任务携带身份；历史无头任务的读取、已接受请求的幂等重放及父流程继续执行不受此开关影响。受保护的后台试运行保留独立的 legacy 身份。
- `enabled=false` 禁止新的 scoped 根任务。已登记身份可继续读取历史，已经接受的任务及派生步骤继续受当前配额约束；停止既有任务使用取消操作。
- 应用、业务租户、租户内用户三层限制同时生效。业务层上限即使高于应用总额，也不能绕过总额。
- `maxPending` 是排队加运行。工作流父任务与执行叶节点分别计数，避免父任务占用所有叶节点准入名额。人工等待不占 Worker 运行名额，但占父任务未完成额度。
- Worker 在应用租户数据库行锁内重新检查三层运行数，多个副本共享限制。候选扫描跳过已满业务租户或用户，减少同应用队首任务遮挡其他可执行任务。仍不承诺严格加权公平或最长等待 SLA。
- 请求频率是固定分钟窗口，查询与订阅握手也计入，多个 API Key 共用计数。持续流的每个事件不计作新 HTTP 请求。
- Token 在模型调用前预留，按 UTC 日/月分别计数。任一层超额会回滚该次所有层的预留；实际 usage 另外记录，暂不回退预留差额。它不是供应商最终账单。

业务限额满时返回 `BUSINESS_TENANT_QUEUE_LIMITED` / `BUSINESS_SUBJECT_QUEUE_LIMITED` 或相应 `RATE_LIMITED`，HTTP 429。Worker 运行名额满时保持排队。流连接和工具许可继续受已有应用及全局限制，这轮没有为每个家庭增加独立工具/连接额度，也没有 CPU、堆内存或模型供应商 RPM/TPM 的硬隔离。

业务身份按哈希键计数，并对原字符串做精确比较，避免 MySQL 大小写不敏感排序规则合并两个不透明 ID。登记/请求计数与客户端锁配合；模型预算、任务准入和运行名额遵循应用租户 → 会话的既有锁顺序。

## Food 协调升级

1. 备份中台数据库，统一升级 Gateway、Runtime、Worker 并迁移到 V54。旧 Worker 不执行子配额，禁止与新受理节点混跑。
2. 为 Food 启用业务租户政策，先保留 `required=false`。原 API Key 和应用总配额保持有效。
3. Food 执行 `202610280003_agent_business_tenancy` 迁移和 Prisma 生成，部署新 API；新增 `AiAttempt.agentTenantId/agentSubject` 为可空字段。
4. 在 Food 设置 `STREAM_AGENT_BUSINESS_TENANCY_ENABLED=true` 后重启 API。新任务从已认证的家庭成员关系冻结两个字段。提交、查询、SSE 重连及过期结果恢复都复用快照，配置切换不改历史任务身份，4xx 不自动降级到无头请求。
5. 等旧无头未完成任务与模糊提交重试处理完，再将中台 `required=true`。历史字段双空继续按 legacy 访问，不回填、不重新归属。

这轮代码与测试不会自动修改运行配置或升级现有业务数据库。新协议仍要求 Food 保管 API Key，验证当前登录用户、家庭成员资格及任务归属；浏览器伪造业务头不能决定中台身份。
