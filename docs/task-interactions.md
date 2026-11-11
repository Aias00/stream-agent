# 统一任务操作描述 v1

工作台使用后端返回的 `interaction` 渲染任务操作，首个实现为 PR / Issue 业务。
通用组件只认识操作标识，不认识 PR、仓库、业务凭证或任务状态机。

```json
{
  "version": 1,
  "target": {"id": "123"},
  "state": "READY",
  "actions": [
    {"id": "supplement", "enabled": false, "reason": "ANSWER_REQUIRED", "input": {"maxLength": 500}},
    {"id": "answer", "enabled": true, "input": {"maxLength": 700, "reference": "attention-id", "question": "请确认期望行为"}},
    {"id": "retry", "enabled": false, "reason": "RECOVERY_NOT_BLOCKED"},
    {"id": "stop", "enabled": false, "reason": "EXECUTION_NOT_STOPPABLE"}
  ]
}
```

- `target.id` 必须与正在查看的任务身份一致；PR 接入中为业务事件 ID，而非 Run ID。
- `READY` 表示可以按描述提供入口，不代表任务成功或所有操作都可用。
- `STOPPING` 仅允许核对原停止意图，其余操作关闭。
- `answer` 必须带问题正文及原问题引用；请求绑定该引用，后端继续检查其未解决状态。
- `input.maxLength` 使用 UTF-16 单元，与浏览器 maxlength 一致；补充 500，回答 700。
- 缺失描述、不支持的版本、重复或未知操作、非法输入上限、目标不匹配均不显示写入口。
- 描述是短期展示提示，不是权限凭证。提交仍使用既有业务会话、CSRF、幂等键和后端授权。
- 刷新期间的状态变化可能让操作失效；后端返回拒绝，页面刷新后重新读取描述。
- 描述不允许指定任意 URL、HTTP 方法、JavaScript、工具或额外权限。宿主提供受控回调。

当前复用 `TaskInteractionPanel` 提供回答、补充、恢复和停止。
GitHub 发布仍走业务特有的确认与交付回执，不混入通用操作协议。
执行监控页继续只读。其他业务接入时实现自己的描述生成和受权回调，
无需复制 PR 状态判断；协议本身不自动给 Food、Interview 或原生聊天增加写接口。

实现：`frontend/src/task-actions.ts`、`frontend/src/TaskInteractionPanel.tsx`；
首个业务描述：`examples/repo-triage/operator_actions.py:describe`。
