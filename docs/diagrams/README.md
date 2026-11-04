# Stream Agent 架构图集

复用 Archify 生成的三张图。README 嵌入独立 SVG，GitHub 根据深浅色主题选择版本；交互 HTML 下载后可直接用浏览器打开，支持缩放、节点查看与导出。GitHub 文件页本身不会执行 HTML。

图依据提交 `8653fb8f8e9cd1e9cb4658aab00d9cfe0fbebbeb`，表示逻辑职责、共享任务链路及审阅业务的复合恢复状态。后续任务名称和输入输出观测增强未单列为组件；当前能力及开关以[中台总览](../platform-capabilities.md)为准。

## 业务接入与中台架构

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="architecture-dark.svg" />
  <img src="architecture-light.svg" alt="业务后端、任务执行、数据及事件交付架构" width="100%" />
</picture>

[下载交互 HTML](architecture.html) · [可编辑图源](architecture.source.json)

## 一次任务的完整链路

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="workflow-dark.svg" />
  <img src="workflow-light.svg" alt="任务提交、持久执行、工具调用与结果交付" width="100%" />
</picture>

[下载交互 HTML](workflow.html) · [可编辑图源](workflow.source.json)

## 审阅业务的恢复状态

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="recovery-dark.svg" />
  <img src="recovery-light.svg" alt="技术恢复、业务等待及结果交付状态" width="100%" />
</picture>

[下载交互 HTML](recovery.html) · [可编辑图源](recovery.source.json)

这是业务与平台的复合状态视图，不是单张 SQL 表的状态枚举；技术失败、业务人工等待和外部效果未知需要分别处理。业务规则见[PR / Issue 流程](../repo-triage-business-flow.md)。

## 更新图

图源由 Archify 使用，包含固定源码版本及证据；修改拓扑时应同步核对代码、更新图源，通过 Archify finalize 与浏览器检查后重新导出。不要直接修改生成的 SVG / HTML 来伪装成新的源码校验产物。

本轮仅将既有图通过 Viewer 的正式 SVG 导出功能导出为 light/dark 版本，未修改原图拓扑。原 HTML 与图源保留，便于追溯。Archify 的软件声明保留在导出文件中；工具来源见 [tt-a1i/archify](https://github.com/tt-a1i/archify)。
