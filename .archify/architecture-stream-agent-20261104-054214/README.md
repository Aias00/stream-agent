# stream-agent 架构图集

入口：`index.html`。三个子目录分别保存 `candidate.json`、独立 HTML、交付校验记录和浏览器检查。

依据提交 `8653fb8f8e9cd1e9cb4658aab00d9cfe0fbebbeb` 的已提交源码，未包含未提交的成本与客户端观测能力。整体架构是逻辑职责，工作流聚焦共享 Task 内核，恢复图是审阅业务复合状态投影。

使用参考仓库 Archify 的 `archify/bin/archify.mjs finalize` 重新生成，并通过 `--repo-root` 指向该提交的干净检出。不要直接编辑生成的 HTML；应更新 JSON 图源、核对源码并重新校验。
