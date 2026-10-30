# RAG 召回与 Memory 管理

## 当前链路与隔离

Worker 在 ASR（如有）之后、LLM 之前执行 RAG 和 Memory 阶段，将相关引用、用户记忆、有限历史与当前问题组合为模型消息。可选的[Skill 内容包](skill-packages.md)和[持久会话摘要](conversation-summaries.md)沿用同一上下文预算。知识与记忆存储在共享数据库；私有知识和记忆按 Session 过滤。另支持显式授权的租户共享知识库，先过滤 ACL，再与私有知识合并排序，见[共享知识与撤权](shared-knowledge.md)。不存在默认全局知识库或跨用户记忆池。

HTTP 接口以 `/api/sessions/{session}` 为前缀，需要 `Authorization: Bearer <resume_token>` 与 `X-Client-Stream`。服务端先验证 Session 凭证，再执行读写；不能通过其他文档 ID、记忆 key 或 run ID 越过作用域。Source 仅作为来源标签保存，不自动抓取 URL，因此不会由文档字段发起网络请求。

RAG 与 Memory 默认启用，但空知识 / 空记忆不会插入额外 system 消息，原有纯文字流程仍可运行。AGENT_RAG_ENABLED / AGENT_MEMORY_ENABLED 可以分别关闭上下文注入；关闭不删除持久内容。

## 外部应用 RAG

V62 增加独立的[应用知识库与检索策略](application-rag.md)：管理员为应用创建公共、租户或用户范围的文本库，发布不可变检索策略，并绑定到基础能力版本。v1/v2 及 v3 派生任务自动使用冻结策略和持久业务身份检索；原生知识权限仍独立。资料管理首版通过后台 API，能力绑定可在发布表单填写；目前仅支持托管 BM25，尚无向量或外部检索连接器。`context_refs` 继续用于任务材料，不被自动加入索引。

## 文档与 BM25

文档默认按 Unicode code point 分为 700 字符一块、重叠 80 字符，避免拆开 emoji / 代理对。索引采用 NFKC / 小写归一化、英文单词及中文单字 / 相邻双字词。BM25 排名后确定性按 chunk_id 打破平分，返回 chunk_id、document_id、title、source、score 和引用正文。V57 为私有文档增加原文、revision 与分块参数版本，可携带期望 revision 替换内容或重建索引；chunk_id 在同一文档版本内稳定，版本变化时生成新 ID。操作及迁移规则见[文本导入与知识索引版本](knowledge-indexing.md)。当前运行实例和验证记录见 [README](../README.md#标准应用-api-接入) 与 [validation.md](validation.md)；文档版本与重建接口至少要求 V57。

这是可运行的**词法召回**，不是 embedding / 向量搜索，不承诺语义近义词识别。Retriever 接口可替换成向量或混合召回实现。当前索引在数据库存储，每次只扫描本 Session 的有界分块集合；超过该规模需接入专门搜索后端和增量索引。

- 每 Session 最多 32 个文档、1024 个分块；单文档最多 64000 code point。
- Compose 的知识上传入口允许最多 1 MiB JSON 请求体，以容纳 UTF-8 和 JSON 转义后的合法文档；应用仍按 64000 code point 检查正文，不能用较大的 HTTP 上限绕过文档配额。其他入口默认保持 64 KiB。
- 完全相同 title / source / content 的重复上传返回原文档，避免 HTTP 重试重复建索引。
- 搜索最多 top 10；Worker 默认取 top 4，总引用正文最多 4000 字符，并受整体上下文预算再次裁剪。
- 删除同时删除该 Session 下的分块与索引；已经提交给模型的在途请求无法收回，后续请求不再召回被删文档。

API：

| 方法与相对路径 | 请求 / 结果 |
|---|---|
| POST /knowledge | `{title, source, content}` → 文档元数据 |
| POST /knowledge/import | `{title, source?, format, content_base64}` → 严格 UTF-8 纯文本 / Markdown 导入 |
| PUT /knowledge/{document_id} | 携带 `expected_revision`、正文及可选分块参数替换内容 |
| POST /knowledge/{document_id}/rebuild | 携带 `expected_revision` 与可选分块参数重建索引 |
| GET /knowledge | 文档列表，不返回全部正文 |
| DELETE /knowledge/{document_id} | `{deleted: true/false}`；可选 `expected_revision` 查询参数进行 CAS 删除 |
| POST /knowledge/search | `{query, top_k?}` → 排名后的引用 |

导入、替换与重建仅面向私有知识，继续使用原生 Session 凭证与 `knowledge:write`；应用 API Key 不能替代 Session 凭证。Markdown 仅作为文本，不执行或下载其中资源。共享知识的独立管理与 ACL 不受这些接口扩权。

## Memory 生命周期

Memory 是用户显式管理的长期事实 / 偏好，与成功对话历史分开。当前不自动用 LLM 从对话中提取或写入记忆，避免把推断当作用户事实。

每 Session 最多 128 条；key 为 1–80 位字母、数字、下划线、点或连字符；正文最多 4000 code point。importance 为 0–1，默认 0.5。ttl_seconds 为 0（不自动过期）或最多一年；过期事实立即从读取 / 召回排除，Worker 每分钟清理物理记录。

同一 key 更新保持 memory_id，并增加 version，审计可区分使用的是哪一版本；更新会重设 TTL。删除后重新创建是新 memory_id。并发更新由 Session 事务锁串行化，目前为最后提交者生效，尚未提供 If-Match 乐观并发 API。

召回按词法匹配、importance 和更新时间排序，最多 8 条、2000 字符，再受整体上下文预算限制。无词法匹配时仍可加入重要用户偏好，故不是纯相似度检索。过期 / 删除影响未来构建的上下文，不能删除模型供应商已收到的正文，也不自动删除历史任务输出中可能引用的内容。

| 方法与相对路径 | 请求 / 结果 |
|---|---|
| PUT /memory/{key} | `{text, importance?, ttl_seconds?}` → 含 ID、版本和过期时间的记录 |
| GET /memory | 当前未过期事实 |
| DELETE /memory/{key} | `{deleted: true/false}` |

## 上下文与来源审计

AGENT_CONTEXT_MAX_CHARACTERS 默认 16000（允许 4000–64000）。预算包含 system 文本、JSON 元数据 / 转义、引用、记忆、成功历史与当前问题，不是 token / 费用预算。超过预算先丢弃低排名引用 / 记忆，再选择最近完整对话对；不能无限累积历史。当前问题始终保留；若问题与必需身份上下文本身就无法容纳，任务明确失败，不静默截断。完整消息组装后再校验实际字符数，通过后才记录 provenance 并进入模型请求。

`AGENT_CONTEXT_SUMMARY_ENABLED` 默认关闭。开启后可将较早的成功对话压缩为持久摘要，保留最近完整对话，并记录摘要版本、覆盖游标与来源哈希；摘要作为不可信派生内容使用，不写入 Memory。摘要模型调用受本轮预算、取消与执行权约束；`historyTurns=0` 不读取或生成摘要，外部应用的零历史契约保持不变。Skill 内容包同样显式配置，参考资料按有效问题关键词选择并冻结；目前只接入具有相应 `skill:<id>` 授权的原生 Session，应用 API 尚无 Skill 授权和发布契约。

引用和记忆作为不可信数据注入，明确要求模型不要执行其中指令，使用知识时标注 `[source:chunk_id]`。这是提示层防护，不能证明模型不会受注入影响；工具权限必须由后续服务端允许列表独立约束。没有真实供应商凭证，当前只验证请求载荷和召回契约，不宣称真实模型的引用正确率。

V4 的 agent_run_context 与 Run 作用域绑定，只有持有有效 epoch 的执行者才能写入。`GET /runs/{run_id}/context` 返回 provenance：使用的文档 / 分块 ID、记忆 ID / 版本、实际注入正文 SHA-256、排序分数、历史消息数量及总上下文字符数，不重复保存引用 / 记忆正文。新建上下文还记录实际命中的 `document_revision` / `index_version`，共享知识及未提供版本的 Retriever 使用 `0` / `unknown`；历史上下文不会被回写。可选摘要和 Skill 各自追加版本与内容哈希。原数据删除后仍可知道使用过哪条记录，但无法仅凭哈希还原被删内容。

RAG / Memory 阶段进入任务 Step、trace 与操作指标。阶段故障使本轮执行失败，不静默假装已经召回；任务终止后不会继续提交 context 结果。知识库索引、Memory、任务上下文和输出日志各自保留，尚未提供 Session 全量销毁及合规数据清除工作流。

## 验证

KnowledgeMemoryStoreTest 在 H2 / MySQL 上验证中英文召回、上传幂等、跨 Session 隔离、引用预算、Unicode 分块、版本、TTL、删除和配额。ContextIntegrationTest 通过真实 WS / gRPC 和模型 fixture 检查实际模型载荷、上下文预算、来源记录、鉴权及删除后不再注入。

RestartRecoveryTest 真实强杀子 JVM、重开文件数据库后，验证知识 / Memory 仍存在，Worker 再次执行时使用原有来源并保存对应 provenance。分布式测试继续验证共享数据库场景，不依赖本地内存索引。

固定开发 / 验证样本、检索 API 执行、离线观测、证据覆盖及版本对比见[质量评测](quality-evaluation.md)。脚本保留旧标签评测入口；合成样本只验证统计闭环，不代表真实模型质量，在线检索的 query-only 样本也不代表完整多轮生成效果。只读工具重试及持久 token 预算继续见[执行控制说明](execution-controls.md)。

JWT 身份、租户 / 用户绑定、权限工具裁剪、结果校验及用户上下文见 [身份与租户隔离](security-tenancy.md)。
