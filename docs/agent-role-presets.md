# 通用 Agent 角色预设

借鉴 [OpenSuperAgent 的 Worker 划分](https://github.com/thefullgc/opensuperagent/tree/9041cc33fab529ec16a6970ee4c4b4f7fceafb43/seed/definitions)，中台提供10个职责模板。指令为按当前平台能力重新编写的内容，继续使用既有 Agent 实体、工具引用、独立 ACL、模型配置、审计和发布机制，不新增 Worker 角色表或另一套权限。

| ID | 角色 | 建议模型档位 |
|---|---|---|
| triage | 需求分流 | fast |
| research | 研究调研 | strong |
| coding | 通用开发 | strong |
| backend | 后端开发 | strong |
| frontend | 前端开发 | strong |
| review | 变更审查 | strong |
| qa | 质量验证 | strong |
| docs | 技术文档 | fast |
| data | 数据分析 | strong |
| ops | 运行诊断 | strong |

工作台 → 角色设定 → 通用角色预设：使用预设打开已有编辑器中的新建草稿，仍需保存；若同名角色已存在则查看原配置，不覆盖。保存后的配置与普通 Agent 一样支持修改、停用、单独选择模型／Provider及后续发布。模板建议档位只是提示，默认不绑定虚构的 fast/strong 路由，继承部署模型。查看目录使用管理员只读接口 `GET /api/admin/console/agent-presets`，不创建任务或改变权限。

模板源位于 `src/main/resources/agent-presets/catalog.json`，带版本与参考来源。接口根据当前部署工具目录生成草稿，仅选择确认可用、MODEL 执行、READ 效果的工具；不可用、未知效果、WRITE 或外部交付工具不自动绑定。刷新目录会重新核对部署状态，保存时继续走既有服务端校验。

当前部署缺少通用文件写入、Shell 和浏览器执行工具，因此开发、测试和运行诊断角色主要做授权资料分析、修改建议和验证计划。它们不能仅靠提示词实际修改或运行命令。需要增强时，应先登记受控工具并按 Agent 和资源授权。角色不自动获得用户会话访问权、仓库权限、Gmail 或 GitHub 写权限；业务 Agent 和已有发布快照不受影响。

`recommendedSkills` 是待选工作方法提示，不表示已经安装或授予。既有技能的 allowedAgents、账号权限和工具依赖继续独立校验。通用角色不把 Food、Interview、社区提名等业务知识硬编码进平台；业务仍通过技能、知识、工具、能力发布与任务参数组合。
