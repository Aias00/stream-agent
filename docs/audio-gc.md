# 音频对象离线回收

`scripts/audio-gc.sh` 为同版 MySQL 数据库提供 local / S3 孤儿对象回收。先生成计划，执行时要求可信计划 SHA-256，重新核对当前引用和完整对象清单。只选择没有任何可靠事件引用、且超过最小年龄的对象；对象移出活动存储前，全部候选都保存到新的私有隔离目录并校验。工具不修改数据库、应用配置、恢复隔离闸门或运行时权限。

这里的“回收”指移出活动目录 / S3 当前对象命名空间，不代表全部数据已销毁或物理空间已释放。隔离副本不自动删除；S3 版本桶可能仅新增删除标记，历史版本仍存在并可能计费。隔离目录放在同一文件系统也不会减少该文件系统总占用。隔离副本保留、审查及最终销毁需要单独的运维保留流程，当前没有自动 purge。

## 前提与权限

- 先 drain 并停止所有 Gateway、Runtime、Worker、管理写入、迁移及其他 GC，保持停止到本次操作结束。数据库读锁阻挡遗漏的 SQL 写者，但不能锁住文件系统 / S3 写者；这不是在线 GC。
- 音频目录或 S3 prefix 必须专属于当前数据库，覆盖该库全部租户。共享同一目录 / prefix 的其他数据库、恢复分支或外部应用不会被自动发现；这种共享方式不能使用本工具。`--storage-exclusive true` 是操作者对这一前提的明确声明，不是工具自动检测结果。
- 可恢复的历史备份必须自带音频副本，例如现有 age 数据库 / 音频备份。仅保存旧数据库而依赖活动存储取音频的恢复点，不受当前引用扫描保护，不能直接执行本工具；须先建立独立音频保留方案。当前没有外部备份引用清单或 PITR 保留协调。
- MySQL 使用仓库外的 0600 [连接配置](../deploy/recovery/connection.properties.example)，需要匹配版本的完整项目表可见性、读取及表读锁权限。隔离恢复库拒绝回收。
- S3 使用独立的运维身份及 [存储配置](../deploy/recovery/audio-storage.properties.example)，需要 bucket 上受 prefix 限制的 ListBucket，以及对应对象的 GetObject / HeadObject / DeleteObject。应用运行时身份无需新增这些维护权限。工具不调用 DeleteObjectVersion、桶生命周期修改或桶删除。
- S3 服务必须提供有序 ListObjectsV2、可信 HEAD 元数据及 ETag 条件删除；不支持时停止，没有无条件删除降级。当前针对通用 S3 桶，不支持无序目录桶列表。协议参照 [AWS 条件删除](https://docs.aws.amazon.com/AmazonS3/latest/userguide/conditional-deletes.html)。

## 计划与执行

```sh
JAVA_HOME=/path/to/jdk-21 scripts/audio-gc.sh plan \
  --backend local --connection-file /private/mysql.properties \
  --audio-dir /durable/audio --writers-stopped true --storage-exclusive true \
  --report /private/audio-gc-plan.json
```

S3 模式改为 `--backend s3 --storage-file /private/s3.properties`，不传 audio-dir。计划为只读操作，不删除源对象；会核对引用、序号、高水位、事件身份、对象内容和清单元数据。默认保留至少 7 天，`--min-age-ms` 最低 86400000、最高 31536000000。即使已经很老，仍被事件引用的对象也不会选入。

详细计划包含数据库 host / port / schema、存储目录身份或 S3 namespace、引用摘要、完整清单、候选对象及固定年龄截点。stdout 返回计划文件 SHA-256，应保存到可信运维记录，再审查对象数、来源、目标及候选内容。文件本身不是签名，不应从不可信来源同时获取计划与摘要。

```sh
JAVA_HOME=/path/to/jdk-21 scripts/audio-gc.sh apply \
  --backend local --connection-file /private/mysql.properties \
  --audio-dir /durable/audio --writers-stopped true --storage-exclusive true \
  --plan-file /private/audio-gc-plan.json --expected-sha256 TRUSTED_PLAN_SHA256 \
  --work-dir /private/new-audio-quarantine --report /private/new-audio-gc-result.json
```

计划一小时后失效，apply 不允许重新指定 min-age-ms。源数据库、引用集合、对象清单、文件身份 / 修改时间或 S3 ETag / 版本变化，都令旧计划失效，必须重新预检。报告、隔离目录必须是新路径，位于操作者所有的私有父目录中，且不能位于活动音频目录内。隔离目录为 0700，副本、计划及日志为 0600。local 要求文件系统提供稳定文件身份。

执行步骤：

1. 持有数据库读锁，重新计算并比较完整计划。
2. 把全部候选复制到 work-dir/objects，校验哈希并落盘文件、目录及其父目录。
3. 再核对源清单，逐个先写入并落盘 actions.jsonl 的 prepared 记录，再移出源对象。
4. local 再检查文件身份和内容后删除活动文件；S3 再检查 HEAD 并发送 If-Match 条件删除，核对当前对象已不可见。日志写 retired，记录返回的删除标记 / 版本号。
5. 核对最终清单后才发布 completed 报告及摘要。

S3 版本桶不永久删除历史版本，报告的 retiredBytes 只是移出当前命名空间的对象字节数。只有退出码 0、报告状态 completed 且摘要匹配才表示整次操作完成。

## 失败、重试与限制

删除跨文件系统 / S3 不是原子事务。中断、拒绝、ETag 冲突或超时可能发生在部分对象已经移出之后；不会签发整批成功报告。隔离目录保留所有候选副本及逐对象日志，prepared 而没有 retired 的对象结果可能未知，需先核对源存储。不得直接重用旧计划或旧工作目录；处理完失败状态后，重新生成计划，只处理仍符合条件的对象。工具不自动回滚、恢复源对象或清空隔离目录。

保持隔离副本供调查和人工恢复；向活动存储恢复时也必须遵循哈希不可变、目标不覆盖、权限校验及停写维护流程。没有计划 / 日志 / 内容完整性校验的目录不能当作可靠恢复副本。

每次默认最多 100000 个对象、总量 64 GiB、1800 秒；max-objects 不超过 100000，max-bytes 最大 64 TiB，timeout-seconds 最大 21600。总量包含被保护对象和候选对象，不静默截断清单。任务期限在扫描 / 对象边界检查，不抢占在途 I/O；JDBC 网络期限 30 秒，S3 沿用存储配置的 SDK 期限。需要为完整候选副本预留隔离存储空间；复制未全部成功前不会开始删除。

当前验证为真实 MySQL 与真实 AWS SDK 对本机协议 fixture，以及本地文件系统。它不等同于生产 S3 / IAM、跨主机容量、断电故障注入、在线 GC、隔离副本 purge 或完整合规销毁验收。
