# 加密数据库备份与隔离恢复

当前提供离线逻辑备份和**校验后保持隔离**的恢复工具。范围为同版应用的 MySQL 项目表与本地 / 共享卷 `AudioBlobs`；Redis 不备份。本工具不直接读取 S3；可先使用 audio-transfer.sh export 将当前数据库引用的对象校验导出，在两条命令之间始终保持全部写入和 GC 停止，再以导出目录备份。该离线组合已有本机验证，不包含桶版本 / 孤儿对象或在线联合快照；不能用本地空目录替代 S3 备份，见[音频存储](audio-storage.md)。恢复不会覆盖现有库，不切换应用配置，不授予应用账号访问新库，也不自动恢复执行或开放用户访问。

入口为 `scripts/database-recovery.sh`，使用已构建 JAR 中的独立 main，不启动 Spring、Worker、模型或工具服务。需要 Java 21、MySQL 客户端 `mysql` / `mysqldump`、age 和 POSIX 文件系统。本机验收使用 MySQL 8.4.11、age 1.3.2。CI 已加入原生工具安装及对应测试条件，尚不代表远端 CI 已执行。

## 密钥、凭据和维护窗口

- 备份使用 age X25519 公钥接收者，备份主机不需要解密私钥。私钥保存在恢复运维环境，文件必须属于当前用户且没有组 / 其他用户权限。
- 数据库凭据从 owner-only Properties 文件读取；模板为 [`deploy/recovery/connection.properties.example`](../deploy/recovery/connection.properties.example)。文件不放仓库，不通过命令行或普通日志传密码。反斜线遵循 Java Properties 转义规则。
- 默认要求 `VERIFY_IDENTITY`；仅明确的 `127.0.0.1` / `localhost` / `::1` fixture 可使用 `DISABLED`。私有 CA 需同时配置原生客户端 PEM CA 和匹配的 JVM trust store。不能通过忽略证书验证连接远端库。
- 备份账号需能读取并锁定所有项目表，以及检查库内扩展对象所需的元数据可见性；恢复账号还需在指定服务器创建新库并导入、查询、修改新库。不要将这些运维凭据授予应用用户、租户管理员或模型工具。
- 备份前停止全部 Gateway、Runtime、Worker、管理写入、迁移任务和音频 GC，使用 `--writers-stopped true` 明确该前提。工具另持有项目表 READ 锁直到导出、音频检查和逐表指纹完成；遗漏的数据库写者会等待，不能把它当作无停机在线备份。文件系统写入 / 删除不受数据库锁保护。

age 安装和发布验证参照[维护者说明](https://github.com/FiloSottile/age#installation)。格式定义见 [age v1](https://age-encryption.org/v1)。MySQL 一致性和 DDL 限制见[官方 mysqldump 文档](https://dev.mysql.com/doc/refman/8.4/en/mysqldump.html)。本工具额外加表锁、固定清单与指纹校验，不将单个 `--single-transaction` 参数当作完整恢复证明。

在恢复工作站生成密钥，再仅将公钥提供给备份主机：

```bash
umask 077
mkdir -m 700 /secure/offline /secure/catalog
age-keygen -o /secure/offline/identity.txt
age-keygen -y /secure/offline/identity.txt > /secure/catalog/recipient.txt
```

目录应位于受控加密存储。备份阶段 SQL 直接流入加密 ZIP，不落明文 SQL 文件；临时 MySQL option file 含凭据。恢复必须暂存已验证密文和明文 SQL / 音频，临时目录 0700、文件 0600，结束时清理。删除不是安全擦除，恢复工作区应使用加密临时盘并安排生命周期清理。目录必须已有且归当前用户，禁止组 / 其他用户访问。

## 创建备份

先完成正常应用版本升级和数据库迁移，再进入维护窗口。工具本身不自动升级源库。源迁移历史须与当前 JAR 相符，不接受待执行 / 未来迁移；另检查完整项目表名清单。本工具不替代生产 schema 漂移审计。

```bash
umask 077
mkdir -m 700 /secure/backups /secure/receipts
# 连接文件已由密钥管理流程生成，并 chmod 600。
recovery_recipient="$(cat /secure/catalog/recipient.txt)"
JAVA_HOME=/path/to/jdk-21 scripts/database-recovery.sh backup \
  --connection-file /secure/mysql.properties \
  --mysql-bin-dir /path/to/mysql/bin --age-bin /path/to/age \
  --recipient "$recovery_recipient" --writers-stopped true \
  --audio-dir /mounted/application/audio \
  --output /secure/backups/snapshot.age \
  > /secure/receipts/snapshot.json
```

成功 stdout 为单个 JSON 收据，含 `backupId`、密文 `sha256` 和字节数。输出必须此前不存在；完整加密流成功关闭、文件同步和摘要计算后才独占发布，不覆盖同名文件。备份和收据需纳入独立的保留、访问控制及不可变存储策略。

**收据应保存在独立可信目录 / 备份目录服务。** 公钥加密不能证明发送者身份。恢复必须提供由可信收据取得的密文摘要；不能对来源不明的下载文件重新计算摘要，再把这个值当作来源校验。私钥只能解密，不代替备份目录审批或来源信任。

备份包含：

| 内容 | 校验 |
|---|---|
| 项目 SQL schema 与数据、Flyway 历史 | 原生 mysqldump、SQL 文件 SHA-256；逐表行数及按主键排序的逐列内容指纹 |
| 组织、角色、用户、双登录、委派、共享知识 ACL | 与其他项目表一起锁定和完整导出，二进制身份键 / Unicode 数据保留 |
| 任务、消息、可靠事件、Outbox、工具台账和预算 | 原始值保留在加密包；恢复后另做运行隔离 |
| 哈希命名音频 | 文件名与内容 SHA-256、长度、事件引用一致 |
| 加密内部 manifest | 包版本、schema 版本、备份 ID、时间、表和文件清单 |

表清单由同版迁移模型推导，不能仅根据备份账号“看得见的表”决定完整性。缺表、多表、非 InnoDB、可见视图 / 触发器 / 例程 / 事件或跨数据库外键均拒绝；这不是任意业务 MySQL 库的通用导出器。音频目录中的未引用哈希对象也会包含，`pending-*.pcm` 临时文件不归档；缺失或损坏的被引用文件会使备份失败。已有[停写窗口下的孤儿音频回收](audio-gc.md)，回收前保存隔离副本，不提供合规全量销毁能力；保留期不能仅靠 SQL 删除完成。

## 隔离恢复

推荐在独立恢复服务器 / 账号和网络中执行。新库名必须以 `agent_restore_` 开头，并且不存在；新音频目录与报告路径也必须不存在。`agent_restore_` 是保留恢复命名空间，不用于普通新部署。不要提前修改应用连接串或开放流量。

```bash
recovery_digest="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["sha256"])' \
  /secure/trusted-catalog/snapshot.json)"
JAVA_HOME=/path/to/jdk-21 scripts/database-recovery.sh restore \
  --connection-file /secure/recovery-mysql.properties \
  --mysql-bin-dir /path/to/mysql/bin --age-bin /path/to/age \
  --identity-file /secure/offline/identity.txt \
  --archive /downloaded/snapshot.age --expected-sha256 "$recovery_digest" \
  --target-database agent_restore_20261021 \
  --audio-target /secure/restore/audio-20261021
```

工具先复制密文到私有工作区并核对可信摘要，随后只解密该固定副本，避免校验后原路径被替换。只有 age 完整验证结束、ZIP 清单 / 大小 / 文件哈希全部通过后，才创建目标数据库。拒绝重复条目、目录、绝对路径、路径穿越和未声明文件；条目一律写为新建普通文件，不跟随或创建符号链接。支持的条目只有 `database.sql`、`manifest.json` 和 `audio/<sha256>.pcm`。

新库先创建隔离闸门，SQL 导入不包含源库的运行闸门。新库的数据库级默认字符集 / 排序规则为 `utf8mb4` / `utf8mb4_bin`；表和列的原始 DDL 由 dump 保留。服务器配置和数据库级默认参数仍需在迁移审核中核对，不作为自动切换配置。原生客户端不读取用户 login-path 覆盖项，导入关闭本地文件载入与批处理中的客户端命令。导入后执行：

1. 核对完整表清单、全部逐表行数 / 内容指纹及同版 Flyway 历史。
2. 逐个验证包括复合租户键在内的外键；重新检查事件序号、高水位、Protobuf 身份及全部音频引用。
3. 将 `CREATED` / `RUNNING` 标记为 `RECOVERY_REQUIRED`，推进执行 epoch、清除租约；在途工具改为 `UNKNOWN`，运行步骤改为恢复状态。
4. 隔离旧连接和会话恢复凭据，撤销应用登录、清除短期 token、OIDC flow、账号邀请摘要与工具许可。已完成历史、账号配置及权限事实保留；原包仍保存隔离前原始记录。
5. 发布校验后的新音频目录和 0600 JSON 报告，状态为 `verified_quarantined`。

每次恢复有独立 `recoveryId`，与可重复使用的 `backupId` 不同。应用的 Redis key 前缀会包含恢复 ID；即使同一备份多次恢复并共用原配置前缀，也不会复用旧分支缓存。不清空其他实例的 Redis 数据。

V21 `agent_recovery_state` 在迁移前后检查隔离。隔离或缺失 / 损坏状态的恢复库不能启动任何应用角色，迁移前检查也阻止新版本先修改隔离数据库。保留恢复前缀下的空库不会被当作全新部署自动启用。操作失败后不删除已创建的新库，以便检查；它仍是隔离的失败尝试，不能当作已完成恢复。不要手工更改闸门或旧 token 绕过检查。

## 限额与运行边界

默认解包总量上限 64 GiB，最多 100000 个条目，manifest 最多 64 MiB。`--max-bytes` 可显式调整；`--timeout-seconds` 默认 1800、范围 1–21600，限制每个原生命令。JDBC 使用分批游标，逐表 / 逐行计算指纹，BLOB / TEXT 按流读取，数值与时间使用稳定文本表示；相关驱动行为见[Connector/J 游标说明](https://dev.mysql.com/doc/connector-j/en/connector-j-connp-props-performance-extensions.html)。

这仍是维护窗口逻辑备份，不提供 binlog 归档 / PITR、云快照、跨区域复制、自动 failover、恢复审批或生产切换。RPO 受最近一次有效快照和后续业务事实影响，RTO 必须在目标数据量、磁盘和网络测量。小规模本机演练不作为生产容量 / 灾备验收。

## 开放访问前仍需补齐的恢复流程

当前命令故意没有 `activate`。解除隔离还需要核对备份后发生的账号停用、角色 / ACL / IdP 绑定变化、密码和密钥轮换、实际 token 费用、Outbox 消费及外部工具副作用。快照后的已接受 / 已投递操作可能不在包中；`UNKNOWN` 不能盲目重试，不能宣称 exactly-once。

旧会话凭据已永久隔离，现有浏览器 outbox 不可直接重放。历史保存在恢复库中，但安全的用户历史重新绑定、恢复审批和新凭据签发还未实现；这一步必须和业务幂等 / 外部核对一起设计。恢复工具验证数据和隔离，不表示已经恢复面向用户的生产服务。

V22 增加输出维护分片表。备份按同版迁移清单包含它并校验内容；隔离恢复在校验后删除维护租约与扫描游标，源库保持原值。该表不保存用户事件或交付 ACK，不应复用为恢复后的进度证明。

V23 增加活跃投影目标、注册互斥行和合并提示表。快照完整校验后清空提示与目标登记，保留互斥行；恢复分支不会继承旧投影任务或目标列表。

V27 增加 OIDC 后台退出事件、全局互斥行及 sid 摘要。备份完整包含并验证；隔离恢复保留事件与互斥行，同时继续撤销全部旧登录并清除授权流程，不绕过恢复隔离。

V28 的租户登录序号、组织身份版本、账号身份版本及流程序号纳入当前 schema 与备份内容。隔离恢复保留身份版本，继续清除短期 OIDC 流程并撤销旧登录；这些版本不能替代恢复后对快照之外撤权操作的核对。

V29 增加同步账号资源所有权清单。备份与隔离恢复保留资源 UUID、账号关联、身份源与 subject 摘要、外部关联及版本和删除墓碑；不把现有手工账号自动加入清单。恢复仍撤销全部旧登录并阻止应用启动，清单本身不能解除隔离，也不能证明快照之后的企业目录状态已经核对。

V30 将 externalId 查询摘要改为非唯一索引，既有资源记录保持原样。恢复清单继续完整包含该表；不能把 externalId 当作跨租户或跨账号的唯一身份用于恢复关联。

V31 在租户策略行增加 SCIM 变更预算计数和数据库时间窗口；备份与隔离恢复保留二者，不因进程重启或恢复自动清零。窗口过期仍由数据库时间判断；这些计数不改变原有账号、配额及恢复隔离规则。
