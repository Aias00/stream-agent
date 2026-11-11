# 全 Linux 容器压测汇总（2026-10-24 UTC）

**最新结果：10 万连接保持 600 秒通过，活动任务阶段失败，整轮验收未通过。** [完整报告](local-100k-linux-24g-4gw-20261024.md)与[JSON](local-100k-linux-24g-4gw-20261024.json)记录配置、指标和证据。不能把10万在线连接表述为10万模型请求并发，也尚未完成1小时稳定性验证。

## 最新部署与结果

宿主M4 Pro14核/48GiB；经用户授权将OrbStack VM从16GiB增加到24GiB并重启，Docker实际可用约23.5GiB。原先10个其他项目容器和Ubuntu已恢复，测试后仍运行。当前保留24GiB设置。

所有应用、Redis、MySQL和四个客户端在同一个隔离Linux Docker内部网络，服务名直连，无应用/依赖端口发布到Mac，模型fake。绕开此前已独立复现退化的[Linux VM到Mac TCP路径](local-tcp-path-diagnosis-20261024.md)。

| 角色 | 数量 | 堆/直接内存MiB | 容器MiB/实例 | CPU/实例 |
|---|---:|---:|---:|---:|
| Gateway | 4 | 768/128 | 1280 | 1 |
| Runtime | 2 | 1792/512 | 2816 | 2 |
| Worker | 2 | 192/128 | 384 | 0.5 |
| MySQL | 1 | buffer1024 | 2048 | 2 |
| Redis | 1 | maxmemory384 | 512 | 0.5 |
| 客户端 | 4 | Node heap384 | 512 | 0.5 |
| 指标观察器 | 1 | — | 256 | 0.25 |

测试容器上限合计16GiB/13.75CPU，CPU为配额非独占。MySQL max_connections160，应用池合计112。测试容器禁用swap；心跳15秒/45秒、gRPC ready2秒、Redis1秒、Hikari3秒、SQL5秒、租约90秒均未放宽。VM可用内存1GiB、swap增长128MiB、Mac压力等级>=2等停止保护保留。

1万/30秒、6万/120秒、8万/180秒、10万/600秒全部完成。随后四客户端以有限任务并发运行fake任务，目标300秒并做100次跨Gateway/Runtime重连；活动开始约7.5秒后出现Worker JDBC获取连接超时，控制器停止，后两项未通过。在线保持不等于高并发模型吞吐。

两个Worker池当时均active8/max8、idle0、pending12/16；MySQL连接约60，未达服务端上限。首错定位至Worker获取连接等待，具体占用事务/SQL根因尚未确认，不能直接认定扩大池即解决。故障时VM仍有约6.5GiB可用、swap0，Mac压力正常。后续取证/停止期间6个应用容器OOM，反映容器预算余量不足，时间晚于首个JDBC错误，不能倒推唯一首因。

## 历史轮次（全部保留）

| 轮次 | 结果 |
|---|---|
| [16GiB冒烟](local-linux-smoke-20261024.md) | 100连接、64fake任务、100次跨节点重连通过 |
| [初始容器预算](local-100k-linux-initial-budget-20261024.md) | 最高45401，健康探测超时，容器内存压力/CPU限流/swap |
| [16GiB提高预算](local-100k-linux-budget-20261024.md) | 6万/120秒，最高68812；首个gRPC就绪超时早于取证期OOM |
| [24GiB双Gateway](local-100k-linux-24g-guarded-20261024.md) | 8万/180秒；10万保持约33秒后触发Mac内存压力保护 |
| [24GiB精简双Gateway](local-100k-linux-24g-lean-20261024.md) | 8万/180秒，最高93795，单次健康抓取超时 |
| [24GiB四Gateway冒烟](local-linux-24g-4gw-smoke-20261024.md) | 100连接、64任务、100次跨节点重连通过 |
| [24GiB四Gateway正式](local-100k-linux-24g-4gw-20261024.md) | 10万/600秒通过，活动阶段Worker获取JDBC连接超时 |

精简轮后修正观察器未消费health响应body的问题；最新轮完整消费JSON并核对statusUP，指标也消费body，health/metrics均保持2秒截止时间。四Gateway轮同时改变拓扑，不能将差异归因于单个修复。

## 现场与验证边界

最新现场`.omx/capacity-runs/linux-run-20261024T135532Z-6ea3e871`；旧现场和独立报告不覆盖、不删除。全部16个测试容器、3个命名卷及网络停止并保留；完整指标gzip、客户端日志、SQL/cgroup、TCP队列、Mac压力记录、故障平台堆栈、SQL导出和Redis RDB保留。

最新轮8个平台堆栈目标文件中7个非空，Gateway0为空，Worker1仅约3.6KB，不能声称完整，仅两个Runtime JFR非空；其他6个角色因故障后的容器OOM没有有效JFR。完整指标gzip可读，SQL gzip/会话表/完成标记与RDB头验证通过，未做整库恢复演练。私有现场含凭据不提交远程。未关闭Issue#1，未声称机器达到绝对上限。

后续取证修正：故障瞬间截取的平台堆栈文件存在为空/未完成，但停止后保存的完整容器日志含全部8个角色的线程转储及Heap段，已提取至私有现场`recovered-platform-stacks/`。因此平台转储输出可以补取；仍不包含全部虚拟线程堆栈，6个角色的JFR为空这一事实不变。JFR原始仓库位于容器`/tmp` tmpfs，退出后无法从停止容器恢复；后续定向诊断改为持久仓库。另核对冻结启动命令发现JFR实际maxsize为64MiB，预算JSON虽标32MiB但当时未被启动器应用，历史实际以冻结命令为准。

最新排查：[10万连接活动阶段Worker连接池超时](local-worker-pool-investigation-20261024.md)，含失败时序、CPU/GC/连接池证据、堆栈恢复和100连接定向对照，尚未证明唯一触发根因。
