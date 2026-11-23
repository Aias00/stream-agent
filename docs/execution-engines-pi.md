# Pi 执行引擎、ACP 常驻池与上报

更新：2026-11-19。Pi 已实现并部署。历史RPC设计草案已移至 `archive/execution-engines-pi-before-baseline-20261119.md`。

## 当前实现

`ExecutionEngine` 是外部引擎边界，`ExecutionEngines` 按受控 id/version 登记。`RunWorker` 和 `ExternalEngineExecutor` 保留 Task/Run 领取、租约、epoch fencing、取消、期限、结果收尾和输出持久化权威。引擎自报完成不能替代控制面终态和真实物理清理回执。

Runtime 当前池为 `pi-resident-acp-v1`。容器可常驻，任务仍使用独立 Pi 进程/session、工作目录与 perRun 通道。槽位保持单活；常驻容器不是共享对话，也不是在一个槽上无约束并行。清理回执与所有权不明时不得把槽直接发给下个任务。池故障的 fallback 也需遵守原冻结执行配置及隔离条件。

`worker/engine/PiProcessEngine`、`PiAcpProtocol`、`PiResidentPool`、`EngineContainerLifecycle` 和 `integrations/pi/acp`、`integrations/pi/pool` 实现相关边界。gateway 与 runtime 按各自部署角色启动，不能因引擎同源就互换启动参数。本分支两种装配均使用当前主实现，仅保留经过审计的 gateway 浏览器传输适配；历史覆写可从 `679482e` 及更早来源提交重建。当前选择、兼容性证据与历史重建的区别见 `deployed-source-build.md` 和 `deployed-role-assembly-alignment.md`；构建产物不代表线上版本已经改变。

## 限制由谁执行

模型绑定和发布定义冻结引擎选择与工具集合；Java审查应用/用户/资源权限并执行预算、期限、取消与租约。工具桥及容器再执行路径、挂载、用户、网络和资源限制。ACP用于通信和session生命周期，不能替代平台授权。Pi能理解的提示或限制字段不能代替控制面强制边界。

模型流量经现有受控代理与逐Run关联，不把部署密钥交给不可信业务配置。不得在源码或文档中写入真实token、个人密码或环境变量值。

## 上报与失败上下文

`integrations/pi/reporting` 与上报扩展输出固定、有界元数据，经perRun入口接入Java关联与查询。观测失败不改变原业务结果。保留错误码、明确原因、位置、阶段与执行身份，但不采集完整原始prompt、文件内容或凭据。只有原始回执能支持历史失败因果，局部复现不能冒充历史堆栈。

## 验证边界

已部署事实来自实际挂载与角色/schema/config/池/前端/账本核对，不仅是health UP。基线的隔离ACP协议、Node和并发/故障测试与真实业务运行分别记录。未来业务尚未选择，未通过手动PR/model/发布来做测试。Pi上报、池和ACP既有功能保持，本文不授权新的工具、镜像、账号或服务部署。

池闲置/最大寿命/任务数等有效值应查实际运行配置与 `PiEngineConfiguration`/`PiResidentPool`；不能从历史试验默认值推断线上。调度配置和空闲回收不会覆盖Run内的物理隔离和清理证明。
