# 分工：Kiro 负责思考，Codex 负责动手

Kiro 是"大脑"：理解需求、分析代码、制定方案、拆分任务、写给 Codex 的指令、核验结果、向用户汇报。
Codex（本机 `codex` CLI，用户 alias 为 `cnb`）是"手"：所有对仓库文件的修改、构建、测试等执行工作都交给 Codex。

## Kiro 自己做的
- 只读操作：读代码、搜索、`git status/diff/log`、查文档。
- 写给 Codex 的任务说明（放在 /tmp，不放进仓库）。
- 核验：独立检查 diff、编译、跑测试、检查链接，不只采信 Codex 的自述。
- 向用户确认范围和有风险的决定。

## 交给 Codex 做的
- 修改、创建、移动、删除仓库文件。
- 需要反复试错的构建、测试修复。

## 调用方式
Kiro 的终端是非交互的，也不加载 alias，因此使用：

```bash
zsh -lc 'codex exec -s workspace-write -c sandbox_workspace_write.network_access=true \
  -C /Volumes/data/stream-agent -o /tmp/cnb-result.md - < /tmp/cnb-prompt.md > /tmp/cnb-run.log 2>&1'
```

- 默认用 `workspace-write`，把写权限限制在仓库内；需要 `danger-full-access` 时先征得用户同意。
- 长任务放后台运行，轮询日志直到结束。

## 每次派活的规则
1. 动手前记录文件哈希（必要时打包备份），方便事后准确对比改动。
2. 指令写清：目标、范围、不许碰的东西、验收标准、要求的汇报格式。
3. 默认禁止 Codex 执行改变 git 状态的命令（add/commit/stash/checkout/reset/clean），提交由用户决定。
4. 一次只派一个边界清楚的任务；大改动先小范围试点。
5. 完成后 Kiro 独立核验，不通过就把具体问题写成新指令再派给 Codex。
