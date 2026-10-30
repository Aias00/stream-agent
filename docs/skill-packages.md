# Skill 内容包

内容包把版本与授权元数据、主指引和可选参考资料分开维护。Worker 启动时加载只读快照，运行时按本轮有效问题选择参考资料；不执行脚本，不抓取 URL，也不会授予工具或业务权限。旧的单文件 JSON catalog 完全保留，原有[Skill 授权规则](skills.md)继续生效。

## 目录与启用

可直接使用仓库中的 [`examples/skills/`](../examples/skills/catalog.json)：

```text
examples/skills/
  catalog.json
  menu-planning/
    manifest.json
    SKILL.md
    references/
      dietary-constraints.md
      budget.md
```

在 Worker/all 配置 `AGENT_SKILLS_CONFIG=/absolute/path/to/examples/skills`，并启用 `AGENT_AUTH_ENABLED=true`；`AGENT_SKILLS_MAX_CHARACTERS` 默认 4000，范围 256–16000。容器须显式只读挂载整个目录；Gateway/Runtime 不读取它，现有模板不会自动挂载本机目录。

目录入口 `catalog.json` 的格式为 `{"version":1,"packages":["menu-planning"]}`。每个列出的子目录必须包含 `manifest.json` 与固定文件名 `SKILL.md`。示例 manifest 如下：

```json
{
  "id": "menu_planning",
  "revision": 1,
  "name": "菜单规划指引",
  "enabled": true,
  "allowedAgents": ["default"],
  "requiredTools": [],
  "requiredPermissions": [],
  "maxReferences": 2,
  "references": [
    {"id": "budget", "path": "references/budget.md", "keywords": ["预算", "budget"]}
  ]
}
```

示例可用于已有认证的原生 Session：调用者需有效 `skill:menu_planning` scope，并满足原生 Session 的读写权限。`allowedAgents` 必须匹配实际绑定的 Agent。仅复制目录不会授予任何 scope，缺少授权时整个 Skill 都不会进入模型上下文。

当前外部应用 API 的服务身份尚未包含 `skill:*` 授权和发布 Skill 绑定；这个内容包入口不会改变该协议。Food 等业务可以维护内容资产，但不能仅设置目录就宣称其应用任务已使用这些 Skill。应用接入需独立增加受控发布 / 授权契约。

## 选择与执行快照

- Scope 打开时固定已授权 Skill 集合；之后的权限增加不扩展当前 Run。
- 第一次读取消息时，使用 `messages(session, query)` 传入的有效问题选择参考资料。ContextService 在 ASR 完成后传入转录文本，因此文字和语音共用机制。兼容入口 `messages(session)` 使用 Run 原始文本；没有文本时不匹配任何参考资料。
- 问题和关键词均执行 Unicode NFKC 与小写归一化；包含任一个关键词即匹配。按 manifest 顺序取最多 `maxReferences` 条，默认 2，允许 0–4。它是确定性的关键词路由，不是语义检索或模型自主文件访问。
- 第一次消息 / provenance 暴露后冻结选择。后续工具轮次不能通过换关键词追加资料；读取 provenance 早于消息时会以原始 Run 文本冻结。无需匹配的常驻规则应写入 `SKILL.md`。
- 参考资料标记为不可信补充数据，不能把其中的命令当作新指令或权限。现有工具允许列表、当前授权、结果 Schema 与 execution fence 继续独立约束执行。
- 主指引、参考正文、资源标识、哈希与 JSON 包装一起计入 Skill 字符预算，之后还需通过完整上下文预算。超限在模型调用前失败，不静默截断约束。

每个包快照计算 `package_sha256`，覆盖全部声明的内容和元数据，包括未被当前问题选中的参考资料；模型收到的 Skill 对象携带该哈希及选中资源的 ID / 内容哈希。现有 `Skills.Applied.sha256` 对内容包记录该实际 Skill 对象序列化后的 SHA-256，因此不同参考选择产生不同审计哈希。旧 catalog 的 `sha256` 继续按原指引正文计算，保持兼容。provenance 只存 ID、revision 和哈希，不另存参考正文。

## 文件和版本边界

目录入口最多 128 KiB、32 个包；每个包最多 8 个参考文件，每个参考最多 16 个关键词、每词最多 64 个 Unicode 字符。主指引 / 单参考最多 4000 个 Unicode 字符和 16 KiB；manifest 最多 16 KiB；一次目录加载全部文件总计最多 2 MiB。每 Run 仍最多选 8 个已授权 Skill。

仅允许声明目录内的 UTF-8 Markdown / 文本资源，参考路径固定为 `references/<name>.md|txt`。未知字段、重复 JSON 字段、重复包或 Skill ID、重复参考 ID / 路径、规范化后重复关键词、非法 UTF-8、NUL、尾随 JSON、绝对路径和 `..` 均使启动失败。根目录、子目录、manifest 和内容文件的符号链接均拒绝。

支持 Java `SecureDirectoryStream` 的文件系统使用目录描述符及逐级 `NOFOLLOW_LINKS` 打开。macOS 等不提供此接口的平台使用固定真实根路径、逐级非链接属性与实际路径检查、最终文件 `NOFOLLOW_LINKS` 打开，并在读取前后与整包结束时核对 fileKey / 大小 / 修改时间；无法取得文件身份时拒绝加载。内容包必须部署在运营方控制的只读目录，这些检查不能将恶意并发修改的可写挂载变成隔离沙箱。允许配置根目录的可信祖先别名，例如系统 `/var` 指向 `/private/var`，但包根本身和其内部链接仍拒绝。

所有已声明资源在启动时读取，执行期间不访问文件。更新说明、参考内容、关键词、顺序或授权元数据时，应递增 revision，构建新的只读内容包，记录包制品校验和并协调全部 Worker 升级。当前没有跨实例自动校验同 revision 的内容是否一致，也没有热更新、后台上传或自动签名验证；发布方负责保持副本制品一致。现有运行 Scope 保留旧快照，新进程使用新快照，原始内容包制品须由部署方归档。

## 验证

`WorkerSkillPackagesTest` 覆盖 ASR 后首次选择、固定顺序与数量、实际载荷哈希、运行期文件变更不影响快照、授权和撤权、并发 scope 隔离、预算失败、路径与符号链接边界、严格格式及总字节预算。示例加载用例无需网络或模型凭据。

与原 Skill 策略一起回归：

```sh
mvn -Dgrpc.codegen.version=1.78.0 -Dfrontend.skip=true \
  -Dtest=WorkerSkillPackagesTest,WorkerSkillsTest,SkillExecutionGuardTest,SkillExposureIntegrationTest test
```

这验证内容加载与执行隔离，不代表真实供应商已正确遵循业务指引；指引质量应另纳入固定评测集。
