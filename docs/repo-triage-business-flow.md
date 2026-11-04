# PR / Issue Agent 业务完整流程

本文以当前 PR / Issue 自动审阅业务为主线，覆盖业务接入、Agent 执行、结果修复、人工协作、预约续办与 GitHub 回写。GitHub 采集、分批审阅、业务判断和回写属于 `examples/repo-triage`；身份准入、持久执行、流式事件、结果修复和工作项预约属于通用中台。

图中预约与人工分支表达中台已提供的接入能力。PR 适配器可通过 `--followup-ci-seconds` 显式启用未结束 CI 的预约复查，不表示已自动采用所有等待分支。预约到期只生成输入，后续执行仍由业务后端刷新证据后显式派发。

```mermaid
flowchart TB
    START([业务开始])

    subgraph BIZ[一、业务工程：采集与任务组织]
        POLL[定期检查 PR、Issue、讨论与 CI]
        COLLECT[采集证据：源码版本、完整差异、讨论、检查状态]
        CHANGE{有新的有效证据？}
        SKIP[无变化：保留游标，等待下一轮]
        SAVE[持久保存事件与证据快照，业务事件去重]
        WORK[创建或复用 WorkItem，每个 PR / Issue 独立管理]
        INPUT[追加持久 Input，记录来源与因果链]
        PREPARE[选择已发布能力，准备输入与上下文资源]
        SPLIT{需要分批审阅？}
        BATCH[固定 head / base，按文件或 hunk 分批并记录覆盖]
        DISPATCH[显式派发：API Key、业务身份与幂等键]
    end

    subgraph CORE[二、通用中台：准入与持久执行]
        AUTH{凭证、权限、身份、能力、配额和期限通过？}
        REJECT[拒绝请求，返回明确错误]
        TX[同事务创建 Task、Run 与 Attempt]
        QUEUE[持久队列：提交后通知 Worker，周期扫描兜底]
        CLAIM[领取租约，校验 epoch、取消和截止时间]
        CONTEXT[装配指令、技能、RAG、记忆、资源与裁剪]
        MODE{能力配置的执行模式}
        SINGLE[单 Agent]
        GRAPH[固定工作流：节点、条件、子流程]
        TEAM[多 Agent：Supervisor 分派与汇总]
        EXEC[模型与工具执行：独立超时、受控重试、迭代上限]
        STREAM[持久事件，经 SSE / WebSocket 推送]
        STATUS{正常收敛？}
        FAIL[持久记录失败、超时或取消，传播取消并释放资源]
        CANDIDATE[生成最终候选]
    end

    subgraph RESULT[三、通用中台：结果校验与修复]
        SCHEMA{符合发布 Schema？}
        ENABLED{应用启用修复？}
        ORIGINAL[保存原始候选，登记修复尝试]
        NORMALIZE[确定性格式规范，不调用模型或改写字段值]
        NORMALOK{规范后合法？}
        POSSIBLE{可可靠解析且次数、时间允许？}
        REPAIR[独立无工具模型调用：仅 Schema 与原候选]
        FACTS{Schema 合法且业务事实一致？}
        INVALID[结果无效：保留审计，不自动重跑业务]
        ACCEPT{结果验收与最终事务校验通过？}
        DONE[持久提交结果，完成 Task，记录实际用量]
    end

    subgraph DECISION[四、业务工程：汇总与后续决策]
        RECEIVE[读取最终 result，流式预览不作为最终结论]
        MORE{还有未完成分片？}
        SUMMARY[汇总分片，核对覆盖与当前 commit]
        NEXT{可信业务后端判定下一步}
        READY[提交 READY，本轮已验收]
        QUESTION[提交 WAITING_INPUT，创建人工待办]
        ANSWER[授权用户补充事实或决策]
        ANSWERINPUT[生成新 PENDING 输入，继承因果链]
        RETRY[记录错误或阻塞，业务决定补证、重试或停止]
    end

    subgraph FOLLOWUP[五、通用中台：持久预约与续办]
        TIMER[业务显式创建预约：源输入、时间、说明、幂等键]
        WAIT[持久等待，不占执行槽、不调用模型]
        SCAN[到期扫描，重启补扫，事务锁避免重复]
        VALID{工作项和身份状态}
        CANCEL[停止、过期或源输入被处置：取消预约]
        DEFER[身份停用：记录原因并延后复查]
        LIMIT{因果深度和执行次数未超限？}
        BLOCK[标记 BLOCKED，停止自动续办]
        WAKE[事务生成一条 PENDING 输入，关联父输入并增加深度]
        PICK[业务读取输入，刷新证据，决定是否派发]
    end

    subgraph OUTPUT[六、业务工程：回写与收尾]
        TYPE{业务对象}
        ISSUE[Issue：保存分析与建议，供业务处理]
        VERDICT{PR 结论及发布条件}
        APPROVE[APPROVE：明确通过、覆盖完整、CI 通过等条件满足]
        CHANGES[REQUEST_CHANGES：已验证且可定位的阻断问题]
        COMMENT[COMMENT：证据不足或不满足批准条件]
        INTENT[保存发布意图，按仓库、PR、commit、类型去重]
        CHECK{重新核对权限、commit 与回执}
        REFRESH[证据变化：重新采集，禁止发布旧结论]
        SEND[业务适配器调用 GitHub，模型不持有写凭证]
        RECEIPT{有确定回执？}
        UNKNOWN[响应未知：查询远端核对，未确认不盲目重发]
        CONFIRMED[保存 Review ID、类型和链接]
        MERGED{确认 PR 已合并？}
        KEEP[继续跟踪，审阅通过不自动合并]
        ENDWORK[满足结束条件后 END 工作项]
        CLEAN[按保留策略清理资源，保留必要回执与审计]
        END([业务闭环完成])
    end

    subgraph OBS[贯穿全程：可观测与管理]
        TRACE[Langfuse：Task / Run / Agent / 模型 / 工具链路]
        METRICS[Prometheus：队列、执行、用量、修复、预约及告警]
        UI[管理后台与业务页面：过程、结果、待办、预约和回执]
    end

    START --> POLL --> COLLECT --> CHANGE
    CHANGE -- 否 --> SKIP --> POLL
    CHANGE -- 是 --> SAVE --> WORK --> INPUT --> PREPARE --> SPLIT
    SPLIT -- 是 --> BATCH --> DISPATCH
    SPLIT -- 否 --> DISPATCH
    DISPATCH --> AUTH
    AUTH -- 否 --> REJECT --> RETRY
    AUTH -- 是 --> TX --> QUEUE --> CLAIM --> CONTEXT --> MODE
    MODE --> SINGLE --> EXEC
    MODE --> GRAPH --> EXEC
    MODE --> TEAM --> EXEC
    EXEC -. 过程事件 .-> STREAM
    EXEC --> STATUS
    STATUS -- 否 --> FAIL --> RETRY
    STATUS -- 是 --> CANDIDATE --> SCHEMA
    SCHEMA -- 是 --> ACCEPT
    SCHEMA -- 否 --> ENABLED
    ENABLED -- 否 --> INVALID
    ENABLED -- 是 --> ORIGINAL --> NORMALIZE --> NORMALOK
    NORMALOK -- 是 --> ACCEPT
    NORMALOK -- 否 --> POSSIBLE
    POSSIBLE -- 否 --> INVALID
    POSSIBLE -- 是 --> REPAIR --> FACTS
    FACTS -- 否 --> INVALID
    FACTS -- 是 --> ACCEPT
    ACCEPT -- 否 --> INVALID
    ACCEPT -- 是 --> DONE --> RECEIVE
    INVALID --> RETRY
    RECEIVE --> MORE
    MORE -- 是 --> PREPARE
    MORE -- 否 --> SUMMARY --> NEXT
    NEXT -- 本轮验收通过 --> READY --> TYPE
    NEXT -- 需要补充 --> QUESTION --> ANSWER --> ANSWERINPUT --> PICK
    NEXT -- 等待复查 --> TIMER
    NEXT -- 失败或受阻 --> RETRY
    RETRY -- 显式补证或重试 --> PREPARE
    TIMER --> WAIT --> SCAN --> VALID
    VALID -- 已失效 --> CANCEL
    VALID -- 身份停用 --> DEFER --> WAIT
    VALID -- 可继续 --> LIMIT
    LIMIT -- 否 --> BLOCK
    LIMIT -- 是 --> WAKE --> PICK
    PICK -- 决定执行 --> PREPARE
    PICK -- 无需执行 --> NEXT
    TYPE -- Issue --> ISSUE
    TYPE -- PR --> VERDICT
    VERDICT -- 通过 --> APPROVE --> INTENT
    VERDICT -- 阻断 --> CHANGES --> INTENT
    VERDICT -- 证据不足 --> COMMENT --> INTENT
    INTENT --> CHECK
    CHECK -- 证据变化 --> REFRESH --> COLLECT
    CHECK -- 允许且未发布 --> SEND --> RECEIPT
    CHECK -- 已有回执 --> CONFIRMED
    RECEIPT -- 是 --> CONFIRMED
    RECEIPT -- 否 --> UNKNOWN
    UNKNOWN -- 远端确认 --> CONFIRMED
    CONFIRMED --> MERGED
    MERGED -- 否 --> KEEP --> POLL
    MERGED -- 是 --> ENDWORK
    ISSUE -- 业务确认完成 --> ENDWORK
    ENDWORK --> CLEAN --> END
    EXEC -.-> TRACE
    REPAIR -.-> TRACE
    DONE -.-> METRICS
    SCAN -.-> METRICS
    STREAM -.-> UI
    QUESTION -.-> UI
    CONFIRMED -.-> UI
```

## 状态与责任边界

| 状态 / 动作 | 含义与责任 |
|---|---|
| Task COMPLETED | 一次执行完成，不代表业务目标完成 |
| Report READY | 可信业务后端验收本轮结果，不代表 GitHub 批准 |
| GitHub APPROVE | 满足业务发布条件的审阅结论，不自动合并代码 |
| WorkItem END | 无活动执行、待处理输入、未回答待办及有效预约后，业务确认目标完成 |
| 预约 FIRED | 只追加一条输入，不附带模型执行或外部副作用授权 |
| 人工回答 | 创建新输入，由业务后端决定下一次执行，不恢复原 Run |
| 结果修复 | 默认关闭、应用显式启用；只修格式，禁止编造缺失事实或改变结论 |
| 失败 / 响应未知 | 保留记录并按策略处理，不等于可以无条件重跑业务或重发 Review |

PR 批次任务可以共享不可变源码证据，但每个 PR、事件与 Task 的业务输入和执行状态独立。GitHub 写凭证只由业务适配器持有。发布前还需检查非草稿、非本人 PR、当前 HEAD、覆盖完整性、CI 与可合并状态等具体规则，以业务适配器实现及文档为准。

## 当前实现与接入范围

- 当前部署由业务定期调度器驱动采集、分批审阅与自动 Review 回写；无需依赖仓库 Webhook 配置权限。
- 中台已实现持久预约扫描、取消、替换和因果链限制，但不自动选择能力、准备新证据或派发模型任务。PR 业务可选 CI 复查有变化才进入新分析，无变化不调用模型、不自动重约。
- 续办时重新校验当前凭证、能力、身份、配额和期限；不克隆旧模型会话或自动恢复已释放资源。
- 流式事件用于过程展示，最终结构化结果以 result 接口为准；业务 ACK 为既有可选消费协议。
- Langfuse 链路、指标和后台记录互补，不代表原始业务正文或完整源码默认上传 Trace。

## 相关文档

- [PR / Issue 业务接入与发布规则](../examples/repo-triage/README.md)
- [持久工作项、人工待办与预约协议](work-items.md)
- [结果修复与 Autoloop 参考改造](agent-autoloop-adoption.md)
- [Langfuse 可观测](langfuse.md)
