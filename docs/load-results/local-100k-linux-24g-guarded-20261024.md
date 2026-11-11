# 全 Linux 容器压测记录

目标 100000，结果 **failed**；最高在线采样 100000，控制器中止前最高采样 100000。

服务、MySQL、Redis 和四个客户端位于同一 `--internal` Docker 网络，通过服务名通信，无宿主机发布端口。模型为 fake，JWT/租户 fixture；JDK 为官方 OpenJDK21.0.2 Linux ARM64，发行包与官方SHA-256核对。

## 已完成保持档位

| 连接数 | 保持秒数 |
|---|---:|
| 10000 | 30 |
| 60000 | 120 |
| 80000 | 180 |

## 资源配置

宿主为M4 Pro14核/48GiB；本轮VM内存配置与容器资源见JSON。其他项目仍运行；24GiB轮次已获用户授权重启并恢复原有服务。CPU配额是上限，不是独占核心。

| 角色 | 数量 | 堆MiB/实例 | 容器MiB/实例 | CPU/实例 |
|---|---:|---:|---:|---:|
| gateway | 2 | 1280 | 2048 | 2 |
| runtime | 2 | 2048 | 3072 | 2 |
| worker | 2 | 256 | 512 | 0.5 |

客户端各 512MiB / 0.5CPU；MySQL2048MiB/2CPU、buffer1024MiB/max_connections160，Redis768MiB/0.5CPU、maxmemory384MiB。应用池8/32/8，总上限96。全角色FD65535；心跳15秒/超时45秒、ready2秒、Redis1秒、租约90秒、检查点新鲜度1秒，均未放宽。

JDBC获取连接超时采样最大累计 0；Redis独立探测错误 0 次。观测最小VM可用内存 7721.3MiB、最大swap 0.0MiB，包含收尾时段，不能单独当作首错因果。

## 停止原因

`host memory pressure warning/critical`。先保存现场再停止；未完成档位不计通过。

## 证据与边界

现场：`.omx/capacity-runs/linux-run-20261024T124402Z-0222b678`。所有测试容器、卷、网络均保留。SQL gzip/会话表/完成标记及RDB头验证通过，未做整库恢复演练。

连续JFR、平台堆栈、客户端诊断、逐实例指标、SQL锁链、cgroup和TCP队列按实际文件保留。被内核OOM杀死的JVM无法保证写出JFR或堆转储；Java HeapDumpOnOutOfMemoryError不能捕获内核SIGKILL。此轮取证方法见JSON的snapshotMethod字段。jcmd轮次会额外消耗目标cgroup内存；SIGQUIT轮次只输出平台堆栈，连续JFR在正常退出时落盘，不声称已保存全部虚拟线程堆栈。

本轮与此前原生Mac部署的实例数、CPU/内存、Redis实现及操作系统均不同，不作单因素容量比较。未进入的高负载任务/重连阶段不计通过；首次故障之后的在线数不能作为稳定容量。

结构化结果：[JSON](local-100k-linux-24g-guarded-20261024.json)。总体结论与后续计划见[全容器压测汇总](local-linux-capacity-20261024.md)。
