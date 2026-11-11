# 对话首轮分派与执行前检查

原生 CHAT 与 v1/v2/v3 应用任务保持独立契约。对话分派复用 `RuleRouter`，不把应用的已发布执行定义当作原生 Agent，也不修改已发布版本或 Food／Interview 的输入行为。

新建对话未指定 Agent 时，首个文字输入按配置规则选择目标；优先级最高且唯一、可访问、启用、版本匹配的目标才可执行。无规则匹配才使用默认目标。规则命中但目标撤权或不可用时，不降级兜底。明确指定 Agent 的对话保持显式选择。已完成首轮分派的对话保持同一 Agent；后续命中其他 Agent 的规则时，提示新建对话，不转交现有历史。旧会话没有自动分派标记，保持原绑定。

首轮 PCM 尚无转写，不能用自然语言规则判定其意图，先检查绑定 Agent；不会假装理解音频完成任务分类。

每次接受原生输入前检查：Agent 启用与用户访问资格、模型与配置有效性、声明的版本化必需工具是否安装和绑定、工具调用身份权限、声明的资源 ACL、输入 Schema（检查 `{text,channel}`）。知识依赖沿用 SessionSecurity 的检查。执行器仍在实际调用时检查权限，预检不会授予权限，也无法承诺模型一定能完成任意自然语言任务。

不通过时接受命令收据并保存一个 FAILED Run 与结构化预检原因，不进入 Worker、不调用模型、不产生工具操作，不中断同会话其他正在执行的任务。下一条命令可正常提交；重复同一命令不会创建重复 Run。重试是新任务，会重新预检。检查结果保存在 `agent_chat_preflight`，账号侧可通过已有的会话归属校验读取 `GET /api/account/conversations/{id}/runs/{run}/preflight`。

管理入口：工作台 → 角色设定 → 自动分派与执行预检。配置使用乐观 revision，并记录管理审计；接口为 `GET/PUT /api/admin/console/chat-routing`。以下只是配置格式示例，目标必须替换为已创建并授权的 Agent；不自动安装工具或授予资源权限。

```json
{
  "revision": 0,
  "policy": {
    "id": "native-chat",
    "version": "1",
    "rules": [
      {
        "id": "review-command",
        "priority": 100,
        "all": [{"pointer": "/text", "operator": "COMMAND", "value": "/review"}],
        "target": {"id": "reviewer", "version": "current"}
      }
    ],
    "defaultTarget": {"id": "default", "version": "current"}
  },
  "requirements": {
    "reviewer": {
      "tools": ["github_repository_read@1"],
      "permissions": [{"resource": "github:repository:apache/shenyu", "actions": ["repository:read"]}],
      "inputSchema": {"type":"object","properties":{"text":{"type":"string","minLength":8},"channel":{"type":"string"}},"required":["text","channel"],"additionalProperties":false}
    }
  }
}
```

`version` 可为 `current` 或 Agent revision 的十进制字符串。规则支持 RuleRouter 的 EQUALS、EXISTS、COMMAND；当前原生消息 envelope 提供 text、channel，不猜测任务类别和仓库资源。没有配置专用规则时，默认通用 Agent 继续接收普通对话。没有声明依赖不等于能力已被证明，尚未增加 LLM 意图分类器或外部供应商在线健康探测。
