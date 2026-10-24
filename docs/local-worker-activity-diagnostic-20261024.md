# 全 Linux 容器压测记录

目标 100，结果 **passed**；最高在线采样 100，控制器中止前最高采样 100。

服务、MySQL、Redis 和四个客户端位于同一 `--internal` Docker 网络，通过服务名通信，无宿主机发布端口。模型为 fake，JWT/租户 fixture；JDK 为官方 OpenJDK21.0.2 Linux ARM64，发行包与官方SHA-256核对。

## 已完成保持档位

| 连接数 | 保持秒数 |
|---|---:|
| 100 | 5 |

## 资源配置

宿主为M4 Pro14核/48GiB；本轮VM内存配置与容器资源见JSON。其他项目仍运行；24GiB轮次已获用户授权重启并恢复原有服务。CPU配额是上限，不是独占核心。

| 角色 | 数量 | 堆MiB/实例 | 容器MiB/实例 | CPU/实例 |
|---|---:|---:|---:|---:|
| gateway | 4 | 768 | 1280 | 1 |
| runtime | 2 | 1792 | 2816 | 2 |
| worker | 2 | 192 | 768 | 0.5 |

客户端各 512MiB / 0.5CPU；MySQL2048MiB/2CPU、buffer1024MiB/max_connections160，Redis512MiB/0.5CPU、maxmemory384MiB。应用池Gateway/Runtime/Worker每实例8/32/8，总上限112。全角色FD65535；心跳15秒/超时45秒、ready2秒、Redis1秒、租约90秒、检查点新鲜度1秒，均未放宽。

JDBC获取连接超时采样最大累计 0；Redis独立探测错误 0 次。观测最小VM可用内存 15337.2MiB、最大swap 0.0MiB，包含收尾时段，不能单独当作首错因果。

完成 576 个任务、100 次重连；协议错误/意外关闭为 0/0。

## 证据与边界

现场：`.omx/capacity-runs/linux-run-20261024T153308Z-91a11a40`。所有测试容器、卷、网络均保留。SQL gzip/会话表/完成标记及RDB头验证通过，未做整库恢复演练。

连续JFR、平台堆栈、客户端诊断、逐实例指标、SQL锁链、cgroup和TCP队列按实际文件保留。被内核OOM杀死的JVM无法保证写出JFR或堆转储；Java HeapDumpOnOutOfMemoryError不能捕获内核SIGKILL。此轮取证方法见JSON的snapshotMethod字段。jcmd轮次会额外消耗目标cgroup内存；SIGQUIT轮次只输出平台堆栈，连续JFR在正常退出时落盘，不声称已保存全部虚拟线程堆栈。

本轮与此前原生Mac部署的实例数、CPU/内存、Redis实现及操作系统均不同，不作单因素容量比较。未进入的高负载任务/重连阶段不计通过；首次故障之后的在线数不能作为稳定容量。

结构化结果：[JSON](local-worker-activity-diagnostic-20261024.json)。总体结论与后续计划见[全容器压测汇总](local-linux-capacity-20261024.md)。

## 定向复现的含义

本轮仅100条连接、持续60秒任务，完成576个fake任务和100次跨节点重连，无JDBC超时、协议错误、意外关闭或OOM。它不是10万容量复测。

Worker CPU0.5、堆192MiB、直接内存128MiB、连接池8、max-active16保持原值；为取证将Worker容器384→768MiB，JFR实际64→32MiB、仓库从tmpfs移到持久目录，并启用GC/safepoint日志；指标周期5→1秒。多项差异使本轮不能作为单因素因果证明。8个角色JFR均有有效FLR头，SQL/RDB格式检查通过，容器、卷、网络全部停止并保留。

低连接数下没有复现，排除了“配置8连接就必然在同样任务并发下失败”的说法，但不能据此排除10万维护流量下的池等待，也不能证明无任何泄漏。
