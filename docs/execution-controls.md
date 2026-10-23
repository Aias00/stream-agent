# 召回质量、工具重试与 token 预算

本页对应可运行实现。此前只有 BM25 top K、字符上限、工具总调用数 / 轮数 / 总时限；现在补齐召回过滤、只读瞬态重试、持久化模型预算预留与供应商 usage。当前范围是文字及工具规划，不计 ASR/TTS 的音频费用。

可在[管理后台](admin-console.md)为不同 Agent 分别设置上下文、历史轮数、自动 RAG top K、单请求 / Run token 上限、允许工具、逻辑调用总数与额外重试次数。下表环境变量提供默认 Agent 初始值或部署级控制；保存到数据库的 Agent 配置不因重启而被默认值覆盖。执行开始后固定使用该次配置，运行中的请求不会读到一半更新的预算或工具列表；显式重试按新 Run 的当时配置执行。

Agent 配置不能增加部署未注册或未开放的工具，也不能绕过当前用户的 JWT 与服务端策略交集。用户权限或 Agent 访问范围被即时收紧时，原任务仍会取消并受执行 epoch 隔离；执行内配置快照不会冻结用户授权。多个 Agent 共用部署的供应商、模型与 API 凭据，租户日 / 月预留跨这些 Agent 累计。

## RAG 质量如何控制

| 环境变量 | 默认 | 含义 |
|---|---:|---|
| `AGENT_RAG_TOP_K` | 4 | Worker 自动召回数量，1–10；搜索 API 的 top_k 可覆盖数量 |
| `AGENT_RAG_MIN_SCORE` | 0 | 原始 BM25 最低分，非负；仍要求 score > 0 |
| `AGENT_RAG_MIN_COVERAGE` | 0 | 查询归一化词项在分块中出现的比例，0–1 |
| `AGENT_RAG_RELATIVE_SCORE` | 0 | 至少达到本次最高分的此比例，0–1 |
| `AGENT_RAG_MAX_PER_DOCUMENT` | 10 | 同一文档最多入选的分块，1–10 |

流程为 Session 隔离 → BM25 → 最低分 / 覆盖率 → 排序 → 相对最高分 / 单文档上限 → top K / 字符裁剪。相对阈值以通过最低分和覆盖率筛选后的最高分为基准。API、Worker 和 knowledge_search 工具共享过滤规则；工具自身仍取 top 4。自动上下文审计保存当时规则、命中 ID、分数和正文 hash。默认保留此前召回行为，可先尝试 coverage=0.3、relative=0.2、每文档=2，再用标注数据调优；这些值不是通用最佳值。

BM25 分数不是“精度百分比”。中文覆盖率按已有单字 / 双字词项计算，并非按自然语言单词；较严格的阈值可能降低召回。当前没有 embedding、语义 reranker 或自动标注，不能宣称生产召回率已达到某个数值。

独立标注文档级相关性，准备 JSONL（document_id 使用当前测试 Session 上传结果）：

```json
{"query":"断线后如何恢复消息","relevant_document_ids":["文档UUID"]}
```

复用当前客户端 Session 的 ID、token 和 client_stream，分别通过 `RAG_SESSION_ID`、`RAG_SESSION_TOKEN`、`RAG_CLIENT_STREAM` 环境变量提供，然后执行：

```sh
python3 scripts/evaluate-rag.py /path/to/labels.jsonl --url http://127.0.0.1:18080 --k 4
```

脚本调用真实搜索 API，输出宏平均 Precision@K、Recall@K、MRR。分块按文档去重后计算；Precision 分母固定为 K，少返回不能虚增精度。API 最多返回 K 个分块，因此重复分块占用位置会降低文档指标；这也可用于评估单文档上限。每条查询至少一个相关文档；无答案查询应单独评估误召回率，不混入此指标。参数对比应保持语料、标注、K 不变，并保留独立验证集。仓库测试中的小型中英文语料只验证行为，不代表业务质量。

## 工具重试如何控制

| 环境变量 | 默认 | 范围 / 行为 |
|---|---:|---|
| `AGENT_TOOLS_MAX_RETRIES` | 2 | 额外重试次数，0–5；每次逻辑调用最多 1 + retries 次 |
| `AGENT_TOOLS_RETRY_BACKOFF_MS` | 100 | 初始退避，1–2000ms；指数增长，封顶 2 秒，加入 50%–100% 随机抖动 |
| `AGENT_TOOLS_MAX_CALLS` | 8 | 模型请求的逻辑工具调用总数，1–16，失败也占用 |
| `AGENT_TOOLS_MAX_ROUNDS` | 3 | 规划轮数，1–8 |
| `AGENT_TOOLS_BUDGET_MS` | 20000 | 规划、调用和退避共用的总时限 |

仅只读工具的网络 I/O、超时、HTTP 429/5xx，以及明确标记的临时不可用 / sandbox 忙 / 共享工具容量满额等错误可重试。MCP 429/5xx 进入该分类；协议错误、参数错误、MCP 404 会话失效、业务 isError、结果超限不重试。写工具不自动重试；外部结果未知时仍停任务，保留 UNKNOWN 和原有幂等台账。

工具实际执行还受[跨 Worker 并发准入](tools-mcp-sandbox.md#跨-worker-并发准入)限制，退避不占用工具许可。每次实际调用前检查执行 fence / deadline，并持久化 attempts；结果 API `/api/sessions/{session}/runs/{run}/tools` 返回该计数。容量拒绝会消耗只读重试预算，但不会增加 attempts；该计数仅在获得许可并完成调用前校验后增加。进程在计数落库后、网络请求前崩溃时，它代表已获准尝试次数，不是远端已执行次数。模型换 call id 再请求算新逻辑调用，也消耗 maxCalls；最坏实际调用数为 maxCalls × (1 + retries)，同时受总时限限制。重启不会自动重新执行未完成工具调用。`agent.operations` 的 operation=`agent.tool.retry` 记录安排的重试。

## token 消耗如何控制与审计

| 环境变量 | 默认 | 含义 |
|---|---:|---|
| `AGENT_MODELS_MAX_INPUT_TOKENS` | 16000 | 单次请求的输入估算上限，64–1000000 |
| `AGENT_MODELS_MAX_OUTPUT_TOKENS` | 2048 | 每轮流式回答 / 工具选择的 `max_completion_tokens`（含模型推理 token），1–128000 |
| `AGENT_MODELS_MAX_RUN_TOKENS` | 64000 | 同一个 Run 所有模型请求的持久预留总上限，最多10000000，至少覆盖输出上限 |

输入估算采用请求 JSON 的 UTF-8 字节数 + 每条消息 / 工具定义 32 的 framing 余量，包含历史、引用、工具 schema、工具结果。它故意偏保守，**不是模型 tokenizer，也不是精确 token 数或计费证明**；自定义供应商 / tokenizer 的实际输入可能与估算不同。超过输入估算上限直接失败，不静默裁剪工具对话。已有字符预算继续生效。

发送每个 compatible 模型请求前，在数据库 Session 锁与 Run fence 下预留 `estimated_input_tokens + max_output_tokens`；工具选择与工具结果回填后的流式续轮都计入。模型 HTTP 请求目前不自动重试。失败、断流、请求可能尚未发出时也不返还预留，避免不确定费用导致预算绕过。同 Run 重新打开预算上下文会读取之前的预留；客户端 ACK / 重放不产生新模型请求，也不会重复计费统计。用户明确创建的新 Run 有独立 Run 预算；启用认证后，其预留还累计到同一租户的 UTC 日 / 月配额，跨 Session 共用租户锁，见[租户治理](security-tenancy.md)。当前不提供金额限额或账单结算。fake 模式没有供应商消耗，不伪造 usage。

供应商应支持 Chat Completions 的 `max_completion_tokens` 和 `stream_options.include_usage=true`。流式解析支持 choices=[] 的 usage 帧；规划解析非流式 usage。实际 prompt_tokens / completion_tokens 与预留分开持久化在 `agent_model_usage`，可通过已鉴权的 `/api/sessions/{session}/runs/{run}/context` 中 `model_usage` 查看。实际字段为 null 表示供应商未返回、断流或进程在 flush 前崩溃，不能按 0 算。预留先落库，usage 在协作 Worker 线程 flush，避免 Reactor 取消中断数据库 I/O。正常完成前 flush；失败和取消在资源关闭时尽力 flush，SIGKILL 时不能保证最终 usage 已持久化。

输出硬上限依赖供应商遵守参数；本地仍有 16000 字符 / 生成总时限保护。预算控制的是应用允许发出的请求预留，不保证供应商账单绝不会超过某精确 token / 金额；不支持这些字段的兼容服务需适配其协议，当前不静默移除限额降级。没有 API key 或真实供应商账单验证时，测试仅能证明 HTTP 协议和预算执行。

Prometheus 提供 `agent.model.tokens`（type=reserved / actual_input / actual_output）及 `agent.model.usage.missing`。计数器是当前进程观测值，重启清零；持久任务查询才是审计来源。多个实例汇总时使用 rate/increase，勿把预留与实际 token 相加。

OpenAI Docs 参考：[Chat Completions create](https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/create)。实际字段支持仍以选用的兼容供应商为准。

## 验证

`ExecutionControlsTest` 覆盖中英文检索标注指标、严格过滤、预算 reopen、缺失 usage、fence；`ToolExecutionIntegrationTest` 验证瞬态读操作成功 / 耗尽重试、持久 attempts 和写操作仅执行一次；`CompatibleToolPlanningTest` 验证每个规划 / 回答带输出限制、空 choices 的 usage 帧入库，以及没有返回 usage 时保留 null。完整回归与容器集成结果见 [validation.md](validation.md)。
