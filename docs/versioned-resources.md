# 版本化资源与任务隔离

## 边界与绑定

平台公共对象是资源来源、不可变版本快照及任务引用，不是 GitHub 仓库或 PR。业务适配器决定监听对象、触发条件、base/head SHA、所需文件和报告；平台负责来源授权、版本固定、有界读取、资料绑定、工具权限及生命周期。知识库是资源的可选索引，不替代原始文件；工作区是可操作的执行视图，不等同于一份完整 clone。

应用/租户/用户获得资源来源权限，Agent 获得工具权限；Task 用已有 context_refs 绑定快照；Run 从持久绑定解析资源，不能使用模型自报的租户、来源路径或提交覆盖绑定。一个 Agent 定义可并发处理多个版本，运行上下文独立。

## 首版实施

1. 通用 VersionedResourceProvider 接口；首个实现是本地 Git 对象库，只读，不 checkout、不执行仓库代码、不获取子模块/LFS、不访问网络。
2. 运维预置共享 Git 对象缓存，在平台配置中登记资源别名、provider、本机路径及精确应用/租户/用户授权。业务请求只接受别名和完整提交 SHA，不接受 URL、凭证或本机路径。
3. 创建资源快照：固定版本并选择少量文件，产出可审计的文本资料及 context_ref。通过既有上下文配额、删除/回收及任务绑定机制保存；并发任务共享底层对象，任务资料分别冻结。
4. resource_list/resource_read/resource_search 只访问当前 Run 已绑定的快照。工具调用受既有 Agent/部署/应用权限、取消和期限约束。只读源码不需要创建工作目录；写代码/构建/测试的独立写入层留待后续，不复用可写 checkout。
5. repo-triage 可选配置“业务仓库→资源来源别名”，以 PR 的 base/head SHA 创建资料并绑定；默认流程保持 API 证据分析。平台无 PR 实体，连接器无 GitHub 业务规则。

首版不提供自动远程 clone/fetch、凭证托管、向量索引、可写工作区或 Sandbox 挂载。缓存更新由受信运维完成，先保留所有已绑定版本；缺失提交明确拒绝，绝不退回 branch HEAD。运维清理必须避开绑定版本；不可用时任务失败，不读取另一版本。分布式节点需配置同一别名、同一版本内容与一致授权，本机路径可以不同；不宣称自动分发缓存。

## 存储与容量

复用 context_resources 的不可变正文、所有权、幂等、配额、保留与 tombstone。额外快照表只保存连接器版本定位，不复制 Git 对象或每任务检出目录。原 context_refs 的 revision/sha256 表示资料正文完整性；资源 version 表示原始材料版本，两者不能混用。

连接器限定并发进程、每次期限、输出字节、文件数及单文件大小；拒绝软链接、子模块、非文本和路径穿越。搜索是有界字面量匹配，结果必须标注截断。仓库材料始终是不可信数据，不赋予工具权限。

## 配置与 API

为每个来源在所有参与节点的私有 Spring 配置中登记别名与精确身份。例如 properties 文件（不包含远程凭证，路径不能由应用调用方提交）：

```properties
agent.resources.enabled=true
agent.resources.sources.source-a.enabled=true
agent.resources.sources.source-a.kind=git
agent.resources.sources.source-a.location=/private/resource-cache/source-a.git
agent.resources.sources.source-a.client-id=repo-triage-development
agent.resources.sources.source-a.business-tenant=engineering
agent.resources.sources.source-a.business-subject=repo-triage-bot
```

通过 `spring.config.additional-location` 加载私有配置。默认关闭；授权变更通过统一配置发布与重启生效，不能仅修改一个副本就宣称已全局撤权。别名属于平台，业务只维护到它的映射。Git 缓存必须是受信的本地 bare 仓库，服务以只读权限访问；运维准备/补充目标提交，不 checkout。只读分析不创建 task 工作目录。Git 提供程序当前调用 `/usr/bin/git`，部署需安装并核对路径。

运维获取版本时应为每个将绑定的提交建立保留引用，例如 `refs/resource-versions/<SHA>`，避免后续 fetch/prune/GC 清掉仍被任务使用的对象。平台只读连接器不会代为写引用；不要在共享缓存中并发执行会清除这些引用的 mirror/prune 操作。示例（由受信运维执行，URL和SHA不来自模型）：

```bash
git init --bare /private/resource-cache/source-a.git
git --git-dir=/private/resource-cache/source-a.git fetch --no-tags --depth=1 \
  https://github.com/OWNER/REPOSITORY.git \
  <FULL_SHA>:refs/resource-versions/<FULL_SHA>
```

仓库同时提供受信运维入口 `scripts/resources/prepare_git.py`：固定 HTTPS 来源、完整 SHA、跨进程文件锁、保留引用、64版本上限、存储/时间预算；不创建checkout。只继承网络代理变量，不把应用/模型/管理员凭证带入Git子进程。同一版本重复准备复用已有对象，来源变更拒绝。例：

```bash
python3 scripts/resources/prepare_git.py \
  --cache /private/resource-cache/source-a.git \
  --remote https://github.com/OWNER/REPOSITORY.git \
  --revision FULL_SHA --timeout 180 --max-mib 1024
```

该保留策略是首版部署责任，不宣称已经具备跨节点租约或自动GC治理。缓存建议限制服务账号只读、固定磁盘预算；空间不足时拒绝准备新版本，不删除仍被绑定的版本。

应用和 API Key 都需要现有 `context:write`、`context:read`。创建快照：

```http
POST /api/v1/resource-snapshots
X-API-Key: <server credential>
X-Agent-Tenant: engineering
X-Agent-Subject: repo-triage-bot
Idempotency-Key: <stable command key>
Content-Type: application/json

{"source_id":"source-a","version":"<full commit SHA>","paths":["src/example.java"]}
```

响应：`{context_ref:{resource_id,revision,sha256},source_id,version,deleted}`。paths 最多5个；每个 UTF-8 文件最多64KiB，首段摘录最多1000个UTF-16单元，正文总计最多10000。空paths只附带前20个可读文件路径。相同命令精确重放，改变来源/版本/路径顺序冲突。不同命令可生成不同资料行，共享的是底层对象，现有资料配额继续生效。删除不复活旧命令；调用方必须处理 deleted。

将 context_ref 放入已有 v1/v2 `context_refs`；v3继承既有资料传递行为。V64只增加快照定位表，不改变任务请求格式。新任务准入再次校验来源权限，工具读取还需 Run 的持久资料绑定；已接受的源码摘录遵循原资料保留语义，来源撤权不能收回已发送给模型的文本。来源撤权/快照删除后，额外文件访问被拒绝。

动态浏览需显式启用工具、加入部署和 Agent 白名单；v2还需发布相同版本/契约的只读工具。三个服务级工具是 `resource_list`（offset分页）、`resource_read`（start_line读取）、`resource_search`（字面量匹配）。工具不接受来源别名或自报身份，只接受本任务绑定的resource_id。既有无工具v1任务可直接分析已选文件摘录，不因来源接入而隐式升级为工具执行。

## 业务接入

repo-triage 的可选参数：

```bash
python3 examples/repo-triage/scheduler.py \
  --env-file /private/adapter-env.json --repo apache/shenyu \
  --repo-latest-items apache/shenyu=5 \
  --resource-source apache/shenyu=source-a
```

业务从PR快照提取完整base/head SHA，并按新增/删除状态分别选择最多2个文本补丁文件；两个平台快照通过context_refs绑定原任务。Issue没有权威代码版本，首版不自动猜测HEAD。资源准备失败会保留原业务意图、稳定命令和待处理输入，不退回另一提交或创建替代任务。已有Task不追加/替换资源，新配置只影响未来派发。平台未提供的SHA由运维先准备；不得为绕过缺失版本重新建立工作项。

bootstrap默认权限不变，不会自动给现有应用Key扩权；来源模式需管理员显式授予context权限并签发适当Key。本机已按下节完成源码模式部署；其他环境仍需同步服务、来源缓存/授权及业务运行副本后单独验收。

## 本机部署验收（2026-11-02）

已升级V64并恢复同一常驻调度；Shenyu映射到`shenyu-source`，仍每300秒采集最近更新5条、每30秒推进。当前已采集PR的14个base/head版本保留在同一个bare缓存中，大小13,588,066字节（约13MiB），无checkout。

以明确的OPERATOR复核意图为PR #8289新增1个任务，重复命令不重复派发；两个快照通过context_refs进入实际模型，Task COMPLETED、结果VALIDATED、业务DONE，87段SSE预览，首次预览单次18,672ms。该数字不是性能基准或优化效果结论。线上仍为v1有限源码摘录分析；v2动态浏览工具的端到端验证以集成fixture为准，未开启线上v2执行模式。

仅repo-triage应用新增context:read/write，并签发一枚相应范围的Key；原Key保留回滚且实测不能获取context权限。Food/Interview原数据、历史结果与资料保留；管理员与应用密钥未输出。根目录bootstrap重复核对需带`--resource-access`。

当前Git连接器不自动获取未来新SHA。未知版本会拒绝准备并保留原业务意图，运维可用prepare_git.py固定准备后继续，不会退回HEAD或自动重建任务。已等待人工回答的工作项仍保持门禁；不批量重跑历史失败。

## 后续阶段

受控远程获取与凭证托管、跨节点缓存分发/容量回收、版本索引与RAG、可写工作区/写入层和Sandbox挂载分别推进；不把它们伪装成首版已完成能力。
