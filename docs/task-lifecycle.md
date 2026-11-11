# 任务生命周期与执行、交付边界

参考 [OpenSuperAgent WorkerControls](https://github.com/thefullgc/opensuperagent/blob/9041cc33fab529ec16a6970ee4c4b4f7fceafb43/src/worker/controls.ts) 的任务、运行、输入和交付分离设计；复用中台现有持久实体，不增加第二套任务状态机。

## 对外投影

Task 查询及 WorkItem 详情、管理列表新增只读 `lifecycle`：`state`、`terminal`、可选 `waiting_reason`。原有 `status`、`stage` 与命令契约保留。

| 统一状态 | 示例阶段 | 语义 |
|---|---|---|
| PENDING | QUEUED、IDLE | 尚未执行 |
| ACTIVE | WORKING、ROUTING、RECOVERING、STOPPING | 执行、转交、恢复或停止中 |
| WAITING | WAITING_INPUT、WAITING_EVENT、BLOCKED | 等待输入、事件或修复；非终态 |
| COMPLETED | COMPLETED、ENDED | 对应实体已完成 |
| FAILED | FAILED、EXPIRED | 当前任务失败或过期 |
| CANCELLED | CANCELLED、STOPPED | 已停止当前实体 |
| UNKNOWN | 未识别阶段 | 不推断成功或终态 |

唯一映射源为 `src/main/resources/task-lifecycle.json`，Java API 与前端图标共用。业务侧 DONE 只表示分析完成；GitHub 审阅发布和 Gmail 发送状态仍独立显示，不能由分析状态推断已交付。

## 持续工作项

```mermaid
stateDiagram-v2
    [*] --> IDLE
    IDLE --> WORKING: 输入被领取
    WORKING --> WAITING_INPUT: 请求补充
    WAITING_INPUT --> IDLE: 授权回答形成新输入
    WORKING --> WAITING_EVENT: 创建预约
    WAITING_EVENT --> IDLE: 到期形成输入
    WORKING --> RECOVERING: 可恢复故障
    RECOVERING --> BLOCKED: 等待修复
    BLOCKED --> RECOVERING: 恢复获准
    RECOVERING --> WORKING: 新执行尝试
    WORKING --> IDLE: 本次执行完成
    IDLE --> ENDED: END 且无未完成事项
    ENDED --> IDLE: RESUME
    IDLE --> STOPPED: STOP
    WORKING --> STOPPED: STOP 并取消活动执行
```

END 守卫拒绝活动执行、PENDING／RETURNED／DISPATCHED 输入、开放待办、恢复中／受阻恢复和预约。命令仍通过修订号和持久幂等记录保护。一次 Run 完成不会自动结束 WorkItem；Task 的结果必须通过校验，Run COMPLETED 也可能投影为 Task FAILED。

停止不撤销已产生的外部业务效果；UNKNOWN 工具或交付结果需要核对。前端投影不授予重试、回答、工具或发送权限。

本轮统一展示语义，不合并各业务持久任务表，也不改变旧 Task API 的终态重试契约。
