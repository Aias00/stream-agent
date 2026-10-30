# 可复现的质量评测与版本对比

评测沿用现有 Session 知识接口，新增固定语料、独立验证集和 JSON / Markdown 报告。实现位于 [`scripts/quality-evaluate.py`](../scripts/quality-evaluate.py)，仅依赖 Python 标准库。它不改变任务协议、模型路由或发布权限，也不会自动发布、回滚能力。

旧命令 `python3 scripts/evaluate-rag.py labels.jsonl --url ... --k 4` 及其五个输出字段保持兼容。新命令也可写为 `python3 scripts/evaluate-rag.py --suite <subcommand> ...`。

## 固定资产与统计边界

[`examples/evaluation/`](../examples/evaluation/) 包含完全虚构的服务说明，无个人数据：

- `fixtures.json`：6 份文档的稳定 ID、相对路径和标题。
- `dataset-v1.jsonl`：20 条独立标注的问题，开发集 `dev` 与验证集 `holdout` 各 10 条；每组覆盖直接事实、同义表达、跨段证据、多轮指代、无答案问题。
- `run-config.json`：模型别名、Prompt hash、能力版本及检索配置的声明模板，不接受密钥或任意配置字段。
- `synthetic-observations.jsonl`：人工构造的正确命中，用于验证脚本和统计口径。它不是运行服务或真实模型的基线，不可用于声称产品质量已经达标。

每条样本包含 `id`、`split`、`tags`、`query`、`relevant_fixtures`、`evidence` 和 `should_reject`，可携带 `history`。证据必须实际存在于对应 fixture 中；跨段样本的两个锚点间隔超过当前 700 字符分块尺寸。新增正式样本应发布新的数据文件，不修改已归档评测所依赖的版本。

当前搜索 API 只接收 `query`，因此在线评测明确标记 `history_mode=query-only`，不会把 `history` 私自拼到问题中。多轮样本在这里衡量原始问句的召回限制，不代表完整对话或查询改写的质量。完整生成评测可导入实际业务执行产生的观测；本工具不隐式启动模型调用。

## 离线运行

下面的命令只读取固定资产，输出到未纳入 Git 的 `target/`，不访问服务：

```bash
python3 scripts/quality-evaluate.py offline \
  --fixtures examples/evaluation/fixtures.json \
  --dataset examples/evaluation/dataset-v1.jsonl \
  --config examples/evaluation/run-config.json \
  --results examples/evaluation/synthetic-observations.jsonl \
  --observation-source synthetic \
  --split dev --k 4 \
  --out target/quality-evaluation/synthetic-dev
```

生成同前缀 `.json` 和 `.md` 两个文件，已有文件不会覆盖。默认 `--split dev`；终评使用 `--split holdout`，调参阶段保持验证集独立。`--split all` 仅适用于已明确需要全样本复查的运行。

真实外部运行的观测可通过 `--observation-source imported` 导入。每行以样本 ID 关联，不依赖问题顺序；重复或未知 ID 拒绝。允许一个文件包含两个 split，运行时只选择当前 split。没有观测的样本记录 `MISSING_OBSERVATION`，整份报告为 `incomplete`，进程退出码为 2，不能把漏跑当作零命中或成功。

观测示例：

```json
{"id":"fact-01","status":"ok","hits":[{"fixture":"tasks","text":"任务受理后返回 task_id，结果通过任务查询接口领取。"}],"latency_ms":{"retrieval":12.4,"generation":850.0,"total":870.0},"generation":{"status":"ok","rejected":false,"faithfulness":"unreviewed","input_tokens":180,"output_tokens":55}}
```

请求失败使用 `{"id":"fact-01","status":"error","error_code":"TIMEOUT"}`。错误码只允许固定大写标识，报告不接收原始异常、供应商响应或凭据。生成可以单独使用 `status=error` 或 `not_run`；`ok` 必须明确提供是否拒答，忠实度默认为 `unreviewed`。人工复核可标记 `pass`、`fail`、`unsure`；工具不根据“有来源”自动判断忠实度。

## 在线检索与显式导入

在专用测试实例中创建一个新的原生 Session，使用具有 `knowledge:read` / `knowledge:write` 权限的测试身份。沿用创建会话时返回的 `session_id`、`resume_token` 和 `client_stream_id`，分别提供以下环境变量：

```bash
export RAG_SESSION_ID='<test-session-id>'
export RAG_SESSION_TOKEN='<test-resume-token>'
export RAG_CLIENT_STREAM='<test-client-stream-id>'
```

不要使用 API 应用 Key 替代原生 Session 的恢复凭证。测试身份应没有额外共享知识授权，避免评测混入业务语料。创建会话与身份要求沿用[身份与租户](security-tenancy.md)、[RAG 接口](rag-memory.md)。

导入语料必须同时指定 `--execute` 和 `--allow-fixture-write`，且指定 Session 的私有知识列表必须为空：

```bash
python3 scripts/quality-evaluate.py prepare \
  --fixtures examples/evaluation/fixtures.json \
  --mapping target/quality-evaluation/session-map.json \
  --url http://127.0.0.1:18080 \
  --execute --allow-fixture-write
```

该命令通过现有 `POST /api/sessions/{session}/knowledge` 导入固定文档。不会创建账户、修改授权、清空数据库或覆盖已有知识。每次导入成功后保存 document ID；中途失败留下 `complete=false` 的部分映射，搜索拒绝使用。若发生响应丢失，实际已写入文档可能多于映射记录，须通过该测试 Session 的知识列表核对；工具不会自动重试或删除可能未知的对象。

映射只存 fixture ID、document ID、语料 hash 及端点 / Session 的 hash，不保存凭证。请保留它用于核对和清理；测试后通过现有知识删除接口删除本次 fixture 文档，再按需要撤销测试 Session。撤销 Session 不等于物理删除其所有持久数据。

然后执行真实检索：

```bash
python3 scripts/quality-evaluate.py search \
  --fixtures examples/evaluation/fixtures.json \
  --dataset examples/evaluation/dataset-v1.jsonl \
  --config examples/evaluation/run-config.json \
  --mapping target/quality-evaluation/session-map.json \
  --url http://127.0.0.1:18080 \
  --split dev --k 4 --timeout 15 --execute \
  --out target/quality-evaluation/live-dev
```

它不调用生成接口；检索后端是否需要 Embedding 由实际部署实现决定。HTTP 仅允许 loopback，其余地址要求 HTTPS；禁止 URL 凭据、查询参数、重定向，客户端不读取环境代理设置。每次交换共用 0.1–60 秒截止时间，响应最多 1 MiB，最多 1000 条输入样本。凭证只用于指定端点的请求，不进入报告。

映射必须属于同一端点、Session 和语料版本。搜索返回了不在映射中的文档时记为 `SEARCH_REQUEST_FAILED`，不输出正文或把其他业务资料纳入指标。每条失败单独记录，继续收集剩余样本；有失败的报告不能用于成功基线比较。

## 指标和来源

| 指标 | 口径 |
|---|---|
| `precision_at_k` / `recall_at_k` | 对可回答且成功检索的样本计算文档级宏平均；文档去重，Precision 分母固定 K |
| `document_rr` | 首个相关文档排名倒数的宏平均，即文档级 MRR |
| `evidence_recall_at_k` | 样本中命中的证据锚点数 / 总锚点数，再宏平均，不冒充标准文档 Recall |
| `evidence_rr` / `evidence_hit` | 所有锚点中的最早命中排名倒数 / 至少命中一个锚点；按片段排名计算 |
| `unanswerable_retrieval.false_retrieval_rate` | 无答案问题仍返回片段的比例；不等于模型未拒答率 |
| `generation_rejection` | 仅用生成成功且有明确拒答标记的样本形成 TP / FP / FN / TN 与 P/R/F1 |
| `faithfulness_review` | 人工复核状态计数；不推断未复核样本质量 |
| `latency` | 各阶段独立样本量与 nearest-rank P50/P95；不相加分位数，不将总耗时称为首 Token 延迟 |
| `usage` | 已观察到的输入 / 输出 Token 总量及各自样本数，完全缺失时总量为 null，不估算价格 |
| `harness_errors` / `generation_errors` | 与质量指标分开计数；存在错误时报告状态为 incomplete |

报告按题型分组，保留每条样本的得分和坏例 ID，不复制问题、历史、命中正文或模型答案。它绑定数据原文 hash、fixture 内容 / 标题 hash、当前仓库 Git SHA 与脏状态、声明的模型 / Prompt / 能力版本、检索配置及测量来源。

运行配置为**操作者声明，非服务端自动证明**：当前搜索接口没有返回完整模型 / 部署配置快照。正式归档前应与实际发布信息核对，使用干净提交和受控配置；脏状态仅提示不可仅靠 Git SHA 重建工作区。`synthetic`、`imported` 和 `live-retrieval` 是不同的观测来源。

## 版本对比

```bash
python3 scripts/quality-evaluate.py compare \
  target/quality-evaluation/baseline.json \
  target/quality-evaluation/candidate.json \
  --allow-change retrieval
```

必须一致：评测器版本、数据 / 语料 hash、split、K、观测来源、历史处理方式、样本集合与各指标的实际测量样本。存在漏跑或生成错误的报告拒绝比较。

可显式声明变化维度：`retrieval`、`model`、`prompt_sha256`、`capability_version`、`source`。例如代码升级使用 `--allow-change source`，模型对比使用 `--allow-change model`；多个变化需要分别声明。运行名称 `label` 可不同。不要把不同数据或不同 K 的报告放到同一基线下。

输出为候选减去基线的指标差值，不宣称统计显著性，也不会直接批准发布。现阶段先积累可复现报告，尚未加入管理后台评分面板或自动质量发布门禁。

## 回归验证

```bash
python3 scripts/quality-evaluate.test.py
```

覆盖独立 split、跨段锚点、文档 / 证据口径、缺失 / 失败样本、拒答与检索弃答分离、用量缺失、各阶段分位数、比较兼容性、配置与文件边界；通过本地 HTTP fixture 验证原生凭证、导入、Session 绑定、陌生文档拒绝、重定向拒绝、响应大小与总期限，并验证旧评测入口兼容。固定离线观测只用于功能回归，未作为真实服务、模型或业务质量验收。
