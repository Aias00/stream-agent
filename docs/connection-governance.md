# 连接存活、流控与资源边界

本文描述当前实现，适用于纯文字流程，也覆盖共用连接上的音频。连接只是可靠日志的交付通道；断连、背压、限流不会取消已经接受的任务。未收到命令 ACK 的客户端保留原 command_id / client_seq，重连后幂等重发。

## 心跳与 keepalive

浏览器在 WebSocket 打开后每 15 秒发送 `{"type":"heartbeat","request_id":"UUID"}`。Gateway 将其转为 protobuf heartbeat，经 `SessionService.Connect` 到达 Runtime；Runtime 返回 `heartbeat.pong`，保留相同 request_id。只有匹配当前探测 ID 的 pong 才算成功。心跳不落库、不进入 Kafka、不分配 server_seq，也不能代替事件接收 ACK。

浏览器直接处理 pong，避免被 IndexedDB 的业务处理队列阻塞。每次只允许一个待响应探测，45 秒内无对应 pong 主动废弃连接并安排重连，不等待 WebSocket 关闭握手结束。计时使用单调时钟。实际检测时长最多为心跳间隔 + 等待超时 + 一次计时器调度延迟；浏览器休眠 / 后台节流会延长该时间，不能保证后台精确秒级检测。

Gateway / Runtime 连续 45 秒没有上行消息也会关闭连接；Runtime 要求连接创建后 10 秒内完成 session.resume，其他消息不能无限延长未认证连接的寿命。浏览器同样限制建连及历史恢复等待时间，默认 10 秒。大规模历史重放可调高此值。事件 ACK 30 秒没有进展时，即使心跳正常，也会关闭慢连接释放资源。

浏览器读取配置、创建 Session、检查身份及刷新身份的 HTTP 请求也使用 connect_timeout_ms，并覆盖响应体读取。身份检查 / 刷新超时会中止请求并退避重试，保留待发命令；等待用户输入登录凭据不受 HTTP 超时限制。停止页面或启动新一轮连接会取消旧请求，旧请求不能再打开 WebSocket 或安排过时的重试。

内部 gRPC 的客户端、服务端都配置 HTTP/2 PING：keepalive 30 秒，响应超时 10 秒。客户端仅在存在活动 RPC 时发送；服务端仅允许活动 RPC 的探测，允许的最小间隔与客户端一致。HTTP/2 PING 证明传输可达，业务 pong 证明 Runtime 能处理请求，两者都不证明客户端已经保存输出。长会话不套短 unary deadline；建连、空闲、ACK 与单轮模型请求分别计时。

默认 all 模式使用同 JVM / loopback gRPC；也已支持独立 Gateway / Runtime / Worker、mTLS、服务密钥及 round_robin，见 [分布式部署](distributed-deployment.md)。代理 idle timeout 建议超过 75 秒；跨主机 GOAWAY / 网络分区和目标平台仍需实际验证。

## 双向流控

```mermaid
flowchart LR
    C[浏览器本地持久队列] -->|单个在途命令| G[Gateway]
    G -->|isReady + 顺序发送| R[Runtime]
    R -->|处理完才 request 1| G
    W[Worker] --> D[可靠输出日志]
    D -->|最多 32 条未确认事件| R
    R -->|isReady + 有界队列| G
    G -->|下游消费才 request 1| C
    C -->|IndexedDB 提交后 event.ack| R
```

- WS 上行在 Netty 缓冲仍有效时先解码，随后 `concatMap(..., 1)` 顺序等待 gRPC 可写，最多等待 2 秒。不能把未保留的 pooled buffer 带入异步等待。
- 连接关闭和 Worker 取消均使用协作式停止，不中断可能正在执行 JDBC 的线程；H2 文件通道可能因线程中断被关闭。流取消、连接取消和已接受任务的生命周期分开处理。
- Runtime 关闭 gRPC 自动入站请求，每处理完一个 ClientEvent 才请求下一个，防止业务处理队列被网络输入无限灌入。
- Gateway 关闭 gRPC 自动响应请求，初始请求 1 条，下游消费响应队列时再请求 1 条。Runtime 每次发送前检查 isReady，发送不就绪时暂停，100 ms 轮询恢复。
- 持久事件另有固定 32 条 ACK 窗口。浏览器事务提交后才能 ACK；达到窗口即暂停读日志。心跳、命令 ACK 等控制包不占持久事件窗口，但仍受总队列预算和 HTTP/2 流控限制，没有绕过已排入 TCP 数据的专用通道。
- Runtime、Gateway 的显式队列默认限制 128 项 / 4 MiB；服务端字节预算按 protobuf 序列化大小计算，JSON 编码与传输层会有额外开销。浏览器业务队列按收到的 UTF-8 / 二进制大小限制 128 项 / 4 MiB，达到上限立即废弃连接。
- 浏览器 WebSocket 发送缓冲上限 64 KiB；文字与控制包均检查 bufferedAmount。单个文字 JSON 包默认最多 32 KiB，超限输入在本地入队前拒绝。服务端也独立校验消息大小，内部 gRPC 上行硬上限 66560 B。

这些是应用层预算，不能当作 JVM / 浏览器进程总内存上限；Netty、HTTP/2、TCP、JSON 对象和 IndexedDB 历史还有独立占用。Worker 继续生产并写可靠日志，慢消费者不会倒逼删除未确认输出。数据库容量与磁盘告警仍需要部署方配置。

## 限额和重连

Gateway WS 和 Runtime RPC 各自最多 256 个活动连接，按进程计数。超过 WS 上限返回 close 1013；超过 RPC 上限返回 RESOURCE_EXHAUSTED。连接取消、超时、正常结束均释放许可；未 resume 的连接也占配额并受超时约束。

每个已绑定连接的业务命令使用令牌桶：20 条 / 秒，突发 40 条；文字、重试、打断、audio.end 都计入，重复业务命令也计入。超过速率关闭连接；未确认命令继续保留原 ID。心跳、接收 / 播放 ACK 不消耗业务令牌，但仍受消息大小、手动流控和有界队列限制。此限流不是按账号 / IP 的分布式防刷；公网入口还需鉴权及共享配额。

客户端只有一个未确认业务命令在途，等待命令 ACK 超过 10 秒触发重连。本地发件箱最多 64 条、约 5 MB（文字编码和音频正文计入）。重连采用带随机抖动的指数退避：首次 0.5–1 秒，随后 1–2、2–4 秒，最高 15–30 秒；恢复就绪并稳定 30 秒后重置重试次数。页面离开时清理全部定时器，旧连接回调不能重新激活连接。

## 配置

Spring 属性均以 `agent.transport.` 开头，对应环境变量见 [.env.example](../.env.example)。`GET /api/config` 的 transport 字段下发客户端需要的探测和队列参数，不包含凭证。

| 属性后缀 | 默认值 | 含义 |
|---|---:|---|
| max-connections | 256 | 每进程 WS / RPC 各自连接上限 |
| queue-events / queue-bytes | 128 / 4194304 | 每连接显式队列预算 |
| max-frame-bytes | 32768 | WS 文字 JSON 上行字节上限，可配置 1024–65536 |
| commands-per-second / command-burst | 20 / 40 | 每连接业务命令令牌桶 |
| heartbeat-interval-ms / heartbeat-timeout-ms | 15000 / 45000 | 探测间隔 / pong 等待及服务端上行空闲超时 |
| connect-timeout-ms | 10000 | Runtime 等待 resume / 浏览器建连恢复及初始化、身份 HTTP 请求超时 |
| ack-timeout-ms | 30000 | 已发送持久事件没有确认进展的超时 |
| ready-timeout-ms | 2000 | Gateway 等待 gRPC 上行可写超时 |
| grpc-keepalive-ms / grpc-keepalive-timeout-ms | 30000 / 10000 | HTTP/2 PING 间隔 / 超时 |

非法限制会启动失败。keepalive 间隔至少 10 秒，心跳超时至少为间隔的两倍；调整时必须同步评估后台浏览器、慢存储和代理超时。

## 验证

`ConnectionGovernanceTest` 走真实 WebSocket / gRPC，验证心跳关联且不改变持久游标、空闲与未 resume 超时、命令突发限制、超大 UTF-8 输入拒绝、连接限额和释放，以及不 ACK 时只交付 32 条、Worker 仍完成、重连恢复全部文字。浏览器 recovery.spec.js 模拟 WebSocket 保持打开但服务端消息被丢弃，验证心跳触发重连、命令幂等重发及文字恢复。RestartRecoveryTest 额外覆盖文件数据库上的连续换连接和取消，失败时 CI 保留子进程日志。原有强杀重启、Redis 回源和音频恢复测试继续作为回归检查。
