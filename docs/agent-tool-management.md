# Agent 工具管理

工具中心定义工具、版本、输入 Schema、执行适配器及所需权限。Agent 定义只保存工具引用，不重复工具定义，也不在每个工具下保存权限。

```json
{
  "id": "repo-triage",
  "revision": 12,
  "name": "Repository triage",
  "enabled": true,
  "systemPrompt": "...",
  "contextMaxCharacters": 64000,
  "historyTurns": 0,
  "ragTopK": 1,
  "maxInputTokens": 64000,
  "maxOutputTokens": 24000,
  "maxRunTokens": 88000,
  "maxToolCalls": 1,
  "maxToolRetries": 0,
  "updatedAt": 1793871949603,
  "tools": [{"ref": "github_review_submit@1"}]
}
```

绑定工具不等于拥有资源权限。对资源、动作的授权以 Agent 为主体独立管理，见 [Agent ACL](agent-acl.md)。没有引入 policyRef、Agent 角色或 ABAC 表达式。

## 管理接口

| 接口 | 用途 |
|---|---|
| GET /api/admin/console/tools | 部署安装的工具及权限映射 |
| GET /api/admin/console/agents | 包含 tools 引用的 Agent 列表 |
| GET /api/admin/console/agents/{id} | 完整 Agent 配置 |
| POST /api/admin/console/agents/validate | 预检 Agent 配置及版本 |
| POST /api/admin/console/agents | 创建 Agent，revision=0 |
| PUT /api/admin/console/agents/{id} | 使用 Agent revision 原子更新行为配置与工具选择 |

工具由可信代码或部署配置安装，管理页面只能选择已登记的工具。执行器由目录决定，不在 Agent 配置中指定；读写授权不取决于调用发生在推理还是交付阶段。

管理页面在 Agent 表单内选择工具，在独立 ACL 面板维护应用、租户下的资源权限。创建新 Agent 不复制原 Agent 的工具或资源授权。tools=[] 解绑所有工具；权限记录不随解绑删除，但没有绑定工具仍不能执行。操作与资源字段不能放回公开 tools 列表。

## 兼容与当前边界

内部保留 allowedTools 及旧工具绑定结构作为执行兼容投影，公开管理 API 只返回 ref；旧 allowedTools 请求仍可接收，历史发布快照不改写。旧 delivery-tools 管理接口不能替代 Agent ACL 授权。

maxToolCalls、maxToolRetries 仍对应模型工具循环，未扩展为所有外部适配器调用的统一配额。GitHub 读取仍是业务预取，提交使用受控适配器；本次没有开放 shell、任意 URL 或凭据给模型。

[OpenAPI](api/agent-tools-openapi.json) · [ACL 与升级说明](agent-acl.md) · [外部写操作台账](task-delivery-tools.md)

自动数据注入、工具资源契约、搜索缓存撤权及工作流／Supervisor 的权限上限见 [V79 授权补强](agent-acl.md#数据访问与编排授权上限v79)。

### 固定版本资源差异读取

resource_diff@1 为通用只读工具。两个资源必须都绑定当前任务并属于同一资源源；只读取固定 commit，不执行代码、网络或外部 diff。分页通过 offset/next_offset/has_more 推进，超过 4 MiB 明确报错。授权叠加 Agent 工具绑定、tool:resource_diff 的 invoke ACL、任务绑定和资源源撤权检查。业务负责使用 PR merge-base，而非 base 分支 tip 作为差异起点。

只读工具任务可归档旧完整调用/结果对以限制模型窗口，原始观察保留在持久台账，原始指令与最新一轮观察不丢弃。写工具任务不使用此归档。默认限额不变，部署可显式允许最长 3600 秒和最多 256 次工具调用。

Chat 兼容流对工具索引仅作无歧义归一化：单个初始工具调用缺省 index 视为 0；唯一已开启调用的纯参数续片可省略 index；数字字符串 0..3 可归一化。多工具缺省、非法类型、超范围仍拒绝，有限错误分类写入诊断，不保存原始模型响应。
