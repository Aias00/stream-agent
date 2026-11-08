# Agent 专用模型与默认继承

所有 Agent 使用同一套可选模型引用，不按通用、业务、规划或协作角色另建模型配置。Agent 保存 `modelBindingId`，引用中台模型目录；模型名称、路由、启停、版本修订由模型绑定管理，供应商地址和密钥仍由部署配置管理。

```json
{
  "id": "review-agent",
  "modelBindingId": "review-model"
}
```

省略 `modelBindingId` 或设为 null 表示使用部署默认推理模型。空字符串不是合法引用。字段为可选 JSON 属性，不增加数据库表或迁移；历史定义缺少该字段时维持原行为，序列化不新增 null 字段，保持旧发布指纹兼容。

## 选择优先级

| 场景 | 生效顺序 |
|---|---|
| 原生聊天 | Agent 专用模型 → 部署默认模型 |
| 应用 v1/v2 任务、v3 单 Agent | 能力发布的显式模型 → Agent 专用模型 → 部署默认模型 |
| Workflow、Supervisor／多 Agent | 每个节点、规划器、成员分别按其叶能力及 Agent 的上述顺序选择 |
| 应用持久会话 | 会话能力发布的显式模型 → Agent 专用模型 → 部署默认模型 |

分类器若作为普通 Agent／已发布能力接入，也使用相同字段与发布规则；目前规则路由不调用分类模型，因此设置其他 Agent 的模型不会让规则路由额外发起分类请求。

这里的默认是部署 `agent.models.*` 所定义的默认推理模型，不是 ID 为 default 的 Agent 的专用模型。默认配置允许 fake 测试模式；明确选择专用模型则由对应 compatible 路由执行。指定不存在、停用或不可用的绑定会报配置错误，不会擅自换模型。

## 发布与执行

原生聊天在执行开始时读取 Agent 和模型绑定，并在该次执行作用域内固定。作用域结束后清理选择，避免下一任务沿用前一个 Agent 的模型。

应用能力和持久会话在发布时解析并冻结实际模型绑定的内容和 revision。修改 Agent 或模型绑定后，新发布版本使用新值；已发布版本继续使用原快照。停用模型绑定仍会阻止其被继续执行。未配置专用模型的历史发布版本不会在后续编辑 Agent 时突然继承新模型。

模型专用配置只选择推理模型。原生聊天的语音输出继续沿用原策略；应用结构化任务仍不直接播报 JSON；应用持久会话的 ASR、TTS 和输出策略继续由发布的 SpeechPolicy 管理。

修改工具引用、投递工具或使用 AI 配置助手时保留 Agent 模型引用。发布时显式覆盖模型不要求改变 Agent 的默认偏好。应用任务仍不能在单次输入中临时指定模型、供应商地址或密钥。

## 管理入口

Agent 编辑页的“模型选择”支持选择已登记模型，或清空为“使用部署默认模型”。现有“接入应用 → 模型与执行配置”继续管理同一份模型目录。

通用管理接口不依赖 `agent.api.enabled`：

| 接口 | 用途 |
|---|---|
| GET /api/admin/console/model-bindings?limit=100&cursor=... | 分页查询模型绑定 |
| PUT /api/admin/console/model-bindings/{id} | 使用当前 revision 新建或更新绑定 |
| GET /api/admin/console/model-routes | 查询部署已登记的路由别名 |
| PUT /api/admin/console/agents/{id} | 沿用完整 Agent 编辑协议，保存 modelBindingId |

使用现有管理 Cookie、Origin 和 CSRF 检查；仅返回模型名和路由别名，不返回供应商端点或凭据。已有 `/api/admin/console/integrations/model-bindings` 接口保留，两者访问同一目录。

绑定示例：

```json
{
  "id": "review-model",
  "revision": 0,
  "name": "Review model",
  "enabled": true,
  "route": "default",
  "model": "deployment-supported-model"
}
```

返回的新 revision 用于后续更新。Agent 配置仅引用 `review-model`，不重复携带 route 或 model。

## 验证

覆盖默认继承、专用模型真实 HTTP 请求、清空后恢复默认、原生作用域清理、模型不可用时拒绝、能力显式覆盖优先、发布快照不漂移、持久会话继承、原生 TTS 保留、旧 JSON 兼容，以及关闭应用 API 时的管理登录、CSRF 和模型绑定管理。
