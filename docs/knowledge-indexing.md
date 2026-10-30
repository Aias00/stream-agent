# 文本导入与知识索引版本

V57 为 Session 私有知识补充受控文本导入、原文保存、文档 revision 和索引参数版本。沿用原生 Session 的凭证、`knowledge:read` / `knowledge:write` 权限、32 个文档 / 1024 个分块的配额；不会把应用 API Key 直接当作 Session 凭证，也不会扩大租户共享知识的授权范围。

## 已支持的范围

- 原有 `POST /knowledge` 的 `{title, source, content}` 继续可用，默认纯文本。相同 title / source / content 仍返回原文档，不额外创建版本。
- 新的导入入口接受 base64 编码的严格 UTF-8，支持 `text/plain` 和 `text/markdown`。最多 64000 Unicode code point、256003 个解码字节（包括可选 UTF-8 BOM）；非法 UTF-8、NUL、未知格式和超额输入拒绝。BOM 去除后保存正文。Markdown 作为文本检索，不执行 HTML、脚本、链接、图片或远程资源。
- 替换和重建保留 `document_id` / `created_at`，成功后 revision 加一，所有分块获得新版本的稳定 ID。分块 ID 只在同一文档版本内稳定，不能把旧分块 ID 解释为新正文。
- BM25 是本轮唯一索引实现。`index_version` 形如 `bm25-v1:700:80`，同时标识算法、分块长度和重叠。现有 `Retriever` 仍允许部署受控的其他实现；本轮没有增加 Embedding、向量库或宣称已具备混合检索。
- 文档处理为有界同步操作。解析和词频构建成功后，才在同一 Session 事务内检查期望版本与净分块额度、替换分块并提交元数据。数据库失败会回滚；其他检索只能看到提交后的完整索引，失败不会留下半套索引。HTTP 授权沿用 Session 锁，因此处理期间仍持有该有界请求的授权事务。

PDF / Office / OCR、大规模离线任务和共享知识库文档的版本化属于后续适配范围。外部解析器应输出受控文本后通过这些接口导入；接入重型解析器时需单独设计持久任务和恢复，不把远程解析或模型调用塞进当前数据库事务。

## 接口

所有路径相对于 `/api/sessions/{session}`，请求包含 `Authorization: Bearer <resume_token>`、`X-Client-Stream` 和 `Content-Type: application/json`。原有 JWT / 当前用户复核继续生效。

| 方法和路径 | 用途 |
|---|---|
| `POST /knowledge/import` | 导入 UTF-8 纯文本 / Markdown |
| `PUT /knowledge/{document}` | 携带 `expected_revision` 替换当前内容 |
| `POST /knowledge/{document}/rebuild` | 使用已验证原文和期望 revision 重建索引 |
| `DELETE /knowledge/{document}?expected_revision=2` | 可选 CAS 删除；不带版本时保留原删除语义 |
| `GET /knowledge` | 返回文档元数据及当前版本，不返回全文 |
| `POST /knowledge/search` | 沿用现有搜索参数，命中项追加实际文档与索引版本 |

导入示例，`content_base64` 为 `Redis guide` 的 UTF-8 base64：

```json
{
  "title": "Redis guide",
  "source": "manual://redis",
  "format": "text/markdown",
  "content_base64": "UmVkaXMgZ3VpZGU="
}
```

从文件编码时可使用 Python `base64.b64encode(pathlib.Path("guide.md").read_bytes()).decode("ascii")`，然后由 JSON 序列化器生成请求体。源路径仅在调用方本机使用，服务端不接受文件路径或主动抓取 URL。

替换示例：

```json
{
  "expected_revision": 1,
  "title": "Redis guide",
  "source": "manual://redis",
  "format": "text/markdown",
  "content": "# Redis\n消息以持久游标恢复。",
  "index": {"chunk_characters": 700, "overlap_characters": 80}
}
```

`format` / `index` 未填写时保持当前值；`source` 未填写时为空标签。title / source / content 与另一文档的幂等指纹冲突会返回 409，不隐式合并或删除另一文档。

重建示例：

```json
{
  "expected_revision": 2,
  "index": {"chunk_characters": 400, "overlap_characters": 40}
}
```

分块长度为 200–2000 code point，重叠为 0 至 `chunk_characters - 64`，最多仍为每 Session 1024 个活动分块。重建按“其他文档分块＋本次新分块”计算配额，不会为临时构建双重占用活动额度。相同参数的显式重建也产生新 revision。期望版本已过期返回 `409 document_changed`；文档不属于当前 Session 或已删除返回 404，不能通过重建重新创建已删除文档。原始内容无法验证时返回 `422 original_document_required`，调用方应重新上传原文。

网络结果不确定时，先读取列表核对版本；不要在收到冲突后自动改成最新 revision 重发，以免覆盖其他编辑者的结果。旧内容和历史索引不做永久归档，回退内容须由调用方保存原文再以当前 revision 替换。

## 来源与升级

私有搜索命中项追加 `document_revision`、`index_version`，与正文在同一次查询中读取；在途命中保留原版本，不会由于随后重建而改写。共享知识及尚未提供版本的外部 Retriever 使用 `0` / `unknown`，表示版本未提供，不能推断是其第一版。原有六参数 `Retriever.Hit` 构造器保留兼容。

V57 不重建旧分块、不修改旧引用 ID，为已知旧 BM25 格式补 revision=1 和 `bm25-v1:700:80`。旧记录没有完整原文时，仅允许按确定的 700 / 80 Unicode 分块规则还原，并校验包含 title / source / 全文的原始 fingerprint；校验失败明确要求原文，不猜测内容。首次成功重建后保存原文。迁移后统一升级 Gateway / Worker 再使用新接口，历史运行上下文与事件不回写。

应用解码与分布式 Nginx 的知识写入路径均允许最多 1 MiB JSON 请求体；base64 最大合法正文约 342 KiB，其他普通 API 仍保持原请求上限。

## 回归

`KnowledgeIndexVersionTest` 覆盖 UTF-8 与大小、幂等、精确命中版本、跨 Session 隔离、并发 CAS、写入故障回滚、净配额、指纹冲突、CAS 删除与 Unicode 旧文档恢复。`KnowledgeIndexHttpTest` 验证真实 HTTP 的授权、错误码、版本查询及最大 UTF-8 导入。`KnowledgeIndexMigrationTest` 验证旧分块和引用在 V57 迁移后保持不变。部署测试校验仅受控知识路径扩大 JSON 上限。实际执行结果见主验证记录；数据库夹具提供 H2 / 可选 MySQL，不代表已完成生产迁移或容量压测。
