# Agent Provider 绑定与默认继承

Agent 选择的是 **Provider 接入＋模型**，不是单独的模型名称。同一个模型名可能存在于不同 Provider，实际请求必须使用所选 Provider 的端点、凭据和协议。

配置分为三层：

| 层级 | 内容 |
|---|---|
| Provider | 部署登记的接入 ID、供应商标识、端点、凭据、协议、启停及可选默认模型 |
| Provider 绑定 | 可复用的 Provider ID＋具体模型组合，有名称、启停和乐观锁 revision |
| Agent | 仅保存 providerBindingId；省略或为 null 时继承部署默认 Provider 和模型 |

Agent 示例：

```json
{"id":"review-agent","providerBindingId":"review-provider"}
```

该引用指向：

```json
{
  "id":"review-provider",
  "revision":1,
  "name":"Review provider",
  "enabled":true,
  "providerId":"magpie",
  "model":"free"
}
```

端点、密钥和协议不复制到 Agent。Provider ID 是具体部署接入的身份；供应商标识或模型名相同，不意味着接入身份相同。不同凭据、地址或区域可登记为不同 Provider ID。

## Provider 登记与默认模型

Provider 复用现有部署路由，默认 Provider ID 为 `default`，使用 `agent.models.base-url/api-key/protocol/chat-model`。其他 Provider 使用命名路由：

```yaml
agent:
  models:
    routes:
      magpie:
        base-url: ${MAGPIE_BASE_URL}
        api-key: ${MAGPIE_API_KEY}
        provider: magpie
        protocol: openai-chat
        model: free
        enabled: true
```

路由别名是旧实现的存储名称，在新 Provider API 中称为 providerId。命名 Provider 的 model 是该 Provider 的可选默认模型。登记 Provider 地址和凭据继续由部署方负责；管理接口仅允许引用已登记 Provider，不能临时提交 URL、密钥或协议覆盖。

新建／修改 Provider 绑定时，model 可省略、为 null 或空白，此时解析该 Provider 的默认模型。没有默认模型则返回 `PROVIDER_DEFAULT_MODEL_REQUIRED`，不跨 Provider 借用其他模型。解析出的模型名称写入绑定；之后修改 Provider 默认模型不会改变已有绑定。需再次保存绑定或创建新绑定来使用新的默认模型。

## 选择优先级

| 场景 | 生效顺序 |
|---|---|
| 原生聊天 | Agent 的 Provider 绑定 → 部署默认 Provider 和模型 |
| 应用 v1/v2 任务、v3 单 Agent | 能力发布显式绑定 → Agent Provider 绑定 → 部署默认 Provider 和模型 |
| Workflow、Supervisor／多 Agent | 节点、规划器、成员分别按其叶能力和 Agent 的上述顺序选择 |
| 应用持久会话 | 会话能力发布显式绑定 → Agent Provider 绑定 → 部署默认 Provider 和模型 |

分类器作为 Agent／能力接入后同样适用；当前规则快速路径不调用分类模型。默认配置是部署默认 Provider＋模型，不是 ID 为 default 的 Agent 的专用绑定。

原生聊天在执行开始时读取并固定绑定，结束后清理作用域。应用能力和持久会话在发布时冻结实际 Provider ID、模型及绑定 revision；后续编辑绑定或 Agent 不修改旧发布版本。停用绑定会阻止继续使用，Provider 部署状态和端点可用性仍由实际 Worker 校验。省略新字段的历史发布不会动态继承之后给 Agent 配置的新绑定。

Provider 端点、协议与凭据仍由部署当前配置提供，不写入发布快照；凭据轮换无需将秘密复制到历史定义。推理 Provider 选择保留原生语音输出，ASR／TTS 继续使用已有 SpeechPolicy。

## 管理入口与兼容

后台 Agent 编辑页的“Provider 选择”显示 Provider ID 和模型，支持“使用部署默认 Provider 和模型”。“接入应用 → Provider 与执行配置”维护同一份绑定目录。

通用管理接口不依赖应用 API 开关，沿用管理 Cookie、Origin 和 CSRF：

| 接口 | 用途 |
|---|---|
| GET /api/admin/console/providers | Provider 安全元数据：id、供应商标识、协议、启停、默认模型；没有端点或密钥 |
| GET /api/admin/console/provider-bindings?limit=100&cursor=... | 分页查看 Provider＋模型绑定 |
| PUT /api/admin/console/provider-bindings/{id} | 新建／更新绑定，携带当前 revision；只接受 id/revision/name/enabled/providerId/model |
| PUT /api/admin/console/agents/{id} | 沿用完整 Agent 编辑协议，保存 providerBindingId |

创建绑定示例：

```json
{"id":"review-provider","revision":0,"name":"Review provider","enabled":true,"providerId":"magpie"}
```

省略 model 时，上例使用 magpie 的默认模型。绑定更新返回新 revision，旧修订再次写入返回冲突。

兼容原有 modelBindingId：该字段本来已引用 route＋model 组合，并非裸模型名。原有 `/model-bindings`、`/integrations/model-bindings` 和能力／会话发布中的 modelBindingId 继续可用，与新 Provider API 访问同一目录，没有双份配置。Agent 新旧字段只能指定一个；后台读取两种格式，修改选择后写入 providerBindingId 并清空旧字段。

历史 JSON 不自动改名，两个可选字段在为空时均不序列化，避免修改历史发布指纹。无需数据库迁移。工具配置更新、投递工具和 AI 配置助手会保留所选 Provider 绑定。

## 验证

使用两个本地模拟 Provider、相同模型名和不同端点／凭据，验证专用选择确实请求对应 Provider，清空后恢复默认 Provider。还覆盖 Provider 默认模型解析、秘密不进入元数据、未知请求字段拒绝、CSRF、Agent 新旧字段互斥、历史快照不漂移、三种执行模式、原生语音兼容，以及前端选择和清空。


原生聊天的模型首包及流空闲期限分别使用 `AGENT_MODELS_CHAT_FIRST_SECONDS`、`AGENT_MODELS_CHAT_IDLE_SECONDS`，默认各 60 秒，可配置 1–600 秒；命名 Provider 继承这些部署设置。已有发布执行配置的 firstResponseSeconds / idleSeconds 优先，整体执行期限独立生效。


## Published result formatting

Deployment routes declare `structured-output`: `prompt` (default), `json_object`,
or `json_schema`. The default route uses `AGENT_MODELS_STRUCTURED_OUTPUT`; named
routes use `agent.models.routes.<id>.structured-output` independently. Native
formatting currently requires direct `openai-chat` with provider-profile `none`.
Unsupported protocol combinations fail configuration checks rather than silently
claiming schema enforcement. Route declarations must reflect upstream support;
HTTP rejection remains a configuration problem, not an automatic prompt fallback.

The Worker carries the immutable published result schema in a scoped contract.
CompatibleModels copies it into the request on the owning Worker, never from
prompt parsing or a reactive callback. Only explicit final-answer calls and calls
without available tools receive the format. Tool-planning turns, ordinary native
chat and unrelated sessions retain their existing request shape. A normal tool
turn may still end in a direct textual answer; local result validation and
result-only repair remain necessary for that path.

`json_object` constrains JSON syntax, not field types or review correctness.
`json_schema` sends strict schema output only for a deliberately conservative
subset: closed objects, all properties required, primitive types, arrays, enums,
descriptions and titles. Contracts with composition, nullable unions, defaults or
additional validation keywords currently require prompt/json_object mode; strict
mode rejects these before sending rather than stripping rules. Local bounded
schema validation and business review gates always remain authoritative.

Repair feedback includes schema-owned field paths and finite failing keywords,
not candidate values or unknown property names. Every correction still must
preserve declared facts. Strict output does not prove evidence coverage, passing
CI, correct findings, or permission to publish a GitHub review.
