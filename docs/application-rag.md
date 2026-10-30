# 应用知识库与 Agent 检索策略

V62 为外部应用增加独立知识库、不可变检索策略版本和能力发布绑定。Food、Interview 等业务继续通过原有任务接口调用；知识库范围由后台发布配置和任务持久身份决定。资料存放在共享数据库，Gateway 与 Worker 不依赖本机文件或内存索引。

本版提供托管纯文本 / Markdown、BM25 检索及后台管理 API。管理页面的 v1 和 Sandbox v2 能力发布表单可填写策略所属应用、ID 和版本，也会显示已发布绑定；接入应用页面同时提供知识库创建、资料范围选择、导入删除、策略发布与启停；策略参数通过 JSON 编辑，下面的 API 继续可用。暂未提供向量检索、重排模型、外部检索连接器或业务 API Key 的资料写入接口。

## 配置与调用关系

```mermaid
flowchart LR
    App[业务后端：API Key + 租户 / 用户] --> Task[已授权能力版本]
    Task --> Profile[冻结的检索策略版本]
    Profile --> Scope[按持久业务身份过滤资料]
    Scope --> KB[授权知识库中的分块]
    KB --> Rank[BM25 排名与证据预算]
    Rank --> Context[不可信参考数据 + 任务材料]
    Context --> Model[模型调用与结果校验]
```

一个策略属于一个应用，可以组合多个知识库。一个基础能力版本绑定一个策略版本；单 Agent、工作流节点、规划器和多 Agent 成员分别沿用所引用基础能力的冻结配置。v3 父任务受理时检查全部叶子能力，派生子任务时再次检查。无需为每个家庭或用户复制能力版本。

| 知识库 scope | 文档管理时指定的身份 | 执行时可检索的资料 |
|---|---|---|
| `APPLICATION` | 租户、用户均为空 | 此应用的公共资料 |
| `TENANT` | 业务租户非空，用户为空 | 当前业务租户的资料 |
| `SUBJECT` | 业务租户、用户均非空 | 当前业务租户内当前用户的资料 |

库的 scope 创建后不可改变。可为 Food 配置 `recipes-public`、`recipes-household` 和 `preferences-user` 三个库，由同一菜单策略组合检索；Interview 出题与评估可以分别使用题库和评分标准库。个人简历、当前 JD 继续使用 [context_refs](context-resources.md)，与自动检索同时生效。实时库存、订单或权限状态仍应通过受控业务工具查询。

API Key 标识应用；`X-Agent-Tenant` / `X-Agent-Subject` 是可信业务后端确认的身份声明，业务必须先验证自身登录态和资源权限。中台使用受理时保存的身份，不从 `input` 或 `business_reference` 推导权限。应用、业务租户和用户均需匹配；业务身份保留大小写，数据库按摘要定位后再精确比较原文。

## 管理接口

机器可读契约：[应用知识管理 OpenAPI 3.1](api/application-knowledge-openapi.json)。

以下相对路径统一以 `/api/admin/console/integrations/clients/{clientId}` 为前缀。沿用管理员 Cookie、Origin 和写操作 CSRF 校验，业务 API Key 不具备管理权限。生产使用 HTTPS；只有明确启用的 loopback 开发入口可用 HTTP。

| 方法与相对路径 | 用途 |
|---|---|
| `GET /knowledge-bases` | 查询应用知识库及当前 revision |
| `PUT /knowledge-bases/{id}` | 创建或修改库，携带当前 revision；新建为 0 |
| `GET /knowledge-bases/{id}/documents?businessTenant=...&businessSubject=...` | 查询指定资料范围的元数据，不返回正文 |
| `POST /knowledge-bases/{id}/documents` | 提交 `{expectedRevision, document}`，原子写入文档和分块 |
| `DELETE /knowledge-bases/{id}/documents/{documentId}?revision=...` | 按库 revision 删除资料并终止依赖的活动任务 |
| `GET /retrieval-profiles` | 查询策略版本及启用状态 |
| `POST /retrieval-profiles` | 发布不可覆盖的策略版本 |
| `PUT /retrieval-profiles/{id}/versions/{revision}` | `{enabled: false/true}` 停用或启用版本 |

库和策略 ID 使用小写字母开头的字母、数字、下划线或连字符，最长 64 字符。应用 ID 以已有登记值为准。库的 `allowedAgents` 是显式 Agent 白名单；发布和执行均要求所用 Agent 在名单内。

创建应用共享库示例：

```json
{
  "id": "recipes-public",
  "revision": 0,
  "name": "公共菜谱资料",
  "enabled": true,
  "scope": "APPLICATION",
  "allowedAgents": ["menu-agent"]
}
```

资料上传示例，`expectedRevision` 使用刚查询到的库 revision：

```json
{
  "expectedRevision": 1,
  "document": {
    "title": "番茄炒蛋参考",
    "source": "manual://recipes/tomato-egg",
    "text": "示例资料正文……",
    "businessTenant": "",
    "businessSubject": ""
  }
}
```

`source` 仅为来源标签，不抓取 URL。资料以严格 UTF-8 文本接收，不执行 Markdown。成功新增或删除资料会推进库 revision；修改前重新查询，冲突时核对当前资料与 revision。文档不可原位改写；更新用新文档并显式删除旧文档。相同作用域及相同标题、来源、正文的重复上传复用活跃记录，响应丢失后可用原 revision 重放。删除后旧 revision 不能重新创建；管理员使用当前 revision 显式重导会生成新的文档 ID。

发布检索策略示例：

```json
{
  "id": "menu-reference",
  "revision": 1,
  "clientId": "food-development",
  "libraries": ["recipes-public"],
  "strategy": "bm25",
  "topK": 4,
  "maxCharacters": 4000,
  "minScore": 0,
  "minCoverage": 0,
  "relativeScore": 0,
  "maxPerDocument": 2
}
```

管理页面发布能力时，可以点击“选择已发布检索策略”，先选择应用，再选择已启用的策略版本；切换应用会清空上一次绑定。目录支持刷新和应用分页，加载失败不会提供其他应用的旧策略选项。也可以手填引用，最终均由服务端发布校验决定是否允许绑定。

在原有能力发布请求中增加以下字段，输入和结果 Schema 继续采用业务自己的契约：

```json
{
  "retrievalProfile": {
    "clientId": "food-development",
    "id": "menu-reference",
    "revision": 1
  }
}
```

这是发布请求中的字段片段，不是完整能力定义，也不是任务创建字段。发布会解析并冻结完整策略；绑定后的能力只允许该应用调用。先创建应用和策略，再发布能力并将该能力授权给应用。任务仍只提交既有 `capability_id`、`capability_version`、`input` 及可选引用，不能临时覆盖知识库、策略、查询 URL 或 SQL 过滤条件。

## 版本、撤权与预算

发布新策略版本不会覆盖旧版本，也不会让旧任务自动切换。能力保存策略引用和完整快照，任务继承该快照；旧能力没有新增字段时保持旧 JSON 与 hash。修改绑定需发布新的能力版本。开启或关闭某个策略版本是独立操作，重新启用不会恢复已经终止的任务。

冻结的是检索策略，资料采用实际检索时可见的索引。新资料可影响尚未执行检索的任务；已构建的上下文不会因新上传自动更新。库授权收紧、停用策略或库，会在同一授权事务内取消已绑定依赖且仍在排队或执行的叶子 Run；删除资料只影响对应资料作用域。执行门禁继续验证实时授权，拒绝被取消 Run 的新输出和完成提交。

父工作流本身不建立资料依赖。如果没有相关活动叶子，删除资料不会自动终止等待中的父流程，后续检索不再召回被删资料；停用策略或库则阻止需要该授权的新执行。已完成叶子的结果仍可能被后续节点作为输入，父流程也可聚合已有持久结果。已经发送给模型供应商的正文无法撤回，历史子结果及父结果不会因此被删除或重写。

应用检索不授予原生 `knowledge:read`，不开放原生 `knowledge_search`。未绑定的能力继续保持原行为，`context_refs` 仍有独立的资源授权。绑定了检索策略但 RAG 总开关关闭或组件不可用时明确失败，不静默忽略绑定。

检索先按应用、库和业务身份筛选，再在有界分块集合内计算 BM25；支持中文单字 / 双字词和英文词法匹配。Top K 取策略、Agent 和部署配置中的较小值，最大 10。引用正文预算继续受策略上限、4000 字符、有效上下文预算四分之一约束；完整 JSON 转义和元数据计入总上下文预算，必要时剔除低排名引用。无匹配时返回空证据，尚未提供“必须命中才允许生成”的策略。

存储边界：每应用最多 16 个库、256 个策略版本，每策略最多 8 个库；文档上限 64000 个 Unicode 码点 / 256 KiB。文档记录总计最多 512 条，每库 128 条、每库每资料作用域 32 条，删除墓碑仍计数。活跃正文合计最多 16 MiB、每库每作用域 4 MiB；分块总计最多 8192 个、每库每作用域 1024 个。配额和 revision 在同一应用事务门禁内检查，删除释放正文与分块额度，但不释放墓碑记录额度。本版不提供记录无限增长或墓碑自动清理。

## 追溯与升级

沿用 `RAG` 执行阶段与 trace。`agent_run_context.provenance` 记录冻结策略、实际检索配置、知识库版本及最终保留片段的来源映射；每个片段有文档 ID、revision、索引版本、score 和实际注入正文摘要。审计不保存正文或查询全文，预算裁掉的片段不会被记为已注入。

文档采用稳定 ID、revision 1 和带库 ID 的分词 / 分块版本；删除后仅凭摘要不能恢复原文。需要完整资料历史或离线重现时，应由资料来源保留版本和备份。本版不是检索质量评测、无限规模搜索或模型引用正确率保证。

部署先备份数据库，统一升级 Gateway、Runtime 和所有 Worker 至支持 V62 的版本后再发布 RAG 能力。旧 Worker 不理解新增绑定，不能混用执行新能力。迁移仅新增应用知识表，不改写原生知识库、历史发布定义或已有任务。验收证据见 [validation.md](validation.md)。
