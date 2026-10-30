# 连接存活、流控与资源边界

本文描述当前实现，适用于纯文字流程，也覆盖共用连接上的音频。连接只是可靠日志的交付通道；断连、背压、限流不会取消已经接受的任务。未收到命令 ACK 的客户端保留原 command_id / client_seq，重连后幂等重发。

## IP 入口与浏览器兼容

支持非 localhost 的 HTTP 文字页面，例如 `http://100.81.82.84/`，可以绕过客户端 MagicDNS 故障。Tailscale Serve 在 tailnet 内提供 TCP 转发，应用继续监听 loopback，不需要对公网开放端口或启用 Funnel。

macOS 官方 Tailscale App 的 CLI 示例：

```bash
/Applications/Tailscale.app/Contents/MacOS/Tailscale serve --bg --tcp=80 --yes tcp://127.0.0.1:18080
```

这里使用 TCP 转发以保留 IP Host 访问。Serve 的 `--http=80` 反向代理会按域名匹配 Host，直接以 IP 访问可能返回 404。配置后访问 `http://100.81.82.84/`，无需添加 `:18080`；入口使用其他端口时，URL 与允许的 Origin 都应带上对应端口。

应用启动时，在 `agent.gateway.allowed-origins` 中加入 `http://100.81.82.84`；使用默认 80 端口时 Origin 不带 `:80`。若保留 HTTPS 入口，应将原有 HTTPS Origin 一并保留，以逗号分隔。HTTP 页面使用同一地址上的 `ws://`，HTTPS 页面使用 `wss://`。gRPC 仍为服务端内部链路，浏览器无需连接 gRPC 端口。

HTTP 非安全上下文没有 Web Locks 和 `crypto.randomUUID()`。客户端用 `crypto.getRandomValues()` 生成符合 UUID v4 格式的命令和流标识；IndexedDB 中的写入租约保证匿名存储或同一认证账号分区只有一个页面写入，不同账号可分别打开页面。HTTPS / localhost 可使用 Web Locks 时仍优先使用，持久状态事务同时校验 IndexedDB 租约。账号分区与退出流程见[多用户隔离](user-isolation.md)。

租约有效期为 15 秒，页面每 2 秒续约。新页面不能接管尚未过期的写入者；正常关闭时释放租约，异常退出后等租约过期可由新页面接管。持久状态写入在同一个事务内检查租约归属和有效期，旧页面在租约丢失后停止连接，不能覆盖新页面的发件箱或游标。后台冻结和系统休眠可能导致租约过期；保留一个页面并刷新后可恢复，不能将浏览器后台计时器视为可靠执行器。已被服务端接受的任务继续执行。

刷新或关闭页面时，先永久停止旧客户端，并同步将匹配其 owner / epoch 的停止证明写入 localStorage，再尝试异步释放 IndexedDB 租约。页面销毁可能中止后者；新页面可凭精确匹配的停止证明，在 IndexedDB 事务内接管旧租约，避免正常刷新等待 15 秒。localStorage 只保存停止证明，不能分配写入权；互斥仍由 IndexedDB 事务决定。证明不可写且异步释放未完成时不会强行接管，应等租约到期后刷新。等待登录的旧页面恢复时，创建 / 更新会话的 HTTP 请求也必须重新检查写入权，不能绕过这一限制。

浏览器对非 localhost 的 HTTP 禁止麦克风采集和 AudioWorklet 录音，页面禁用录音并提示使用 HTTPS。文字输入、服务端任务执行、事件持久化与恢复继续工作。语音播放仍需用户点击授权。tailnet 传输经过 Tailscale 加密，但 HTTP 页面本身仍属于浏览器的非安全上下文，不能据此开启麦克风权限。

浏览器按 Origin 隔离 IndexedDB。`http://100.81.82.84`、`http://100.81.82.84:18080` 和原有 HTTPS 域名分别拥有独立会话；切换入口不会合并本地历史或待发命令。不要清除原入口的浏览器数据来排障，否则会删除其中的恢复凭据和未确认命令。

## 心跳与 keepalive

浏览器在 WebSocket 打开后每 15 秒发送 `{"type":"heartbeat","request_id":"UUID"}`。Gateway 将其转为 protobuf heartbeat，经 `SessionService.Connect` 到达 Runtime；Runtime 返回 `heartbeat.pong`，保留相同 request_id。只有匹配当前探测 ID 的 pong 才算成功。心跳不落库、不进入 Kafka、不分配 server_seq，也不能代替事件接收 ACK。

Runtime 在 `session.ready` 后也每 15 秒发送非持久 `heartbeat.ping`，携带 request_id。浏览器直接在 WebSocket 消息回调中回复同 ID 的 `heartbeat`，由 Runtime 返回 `heartbeat.pong`；无需等待浏览器定时器或 IndexedDB 业务队列。这样后台标签页即使被节流到每分钟才运行一次定时器，仍可通过网络消息维持连接。服务端发送探测本身不会续期，必须收到客户端上行消息；心跳仍不能替代事件 ACK。

浏览器直接处理 pong，避免被 IndexedDB 的业务处理队列阻塞。浏览器主动探测每次只允许一个待响应请求，45 秒内无对应 pong 主动废弃连接并安排重连，不等待 WebSocket 关闭握手结束。计时使用单调时钟。实际检测时长最多为心跳间隔 + 等待超时 + 一次计时器调度延迟；操作系统休眠或整个页面被冻结时，网络回调也无法执行，连接仍会超时，并在恢复后重连补发。

Gateway / Runtime 连续 45 秒没有上行消息也会关闭连接；Runtime 要求连接创建后 10 秒内完成 session.resume，其他消息不能无限延长未认证连接的寿命。浏览器同样限制建连及历史恢复等待时间，默认 10 秒。大规模历史重放可调高此值。事件 ACK 30 秒没有进展时，即使心跳正常，也会关闭慢连接释放资源。

浏览器读取配置、创建 Session、检查身份及刷新身份的 HTTP 请求也使用 connect_timeout_ms，并覆盖响应体读取。身份检查 / 刷新超时会中止请求并退避重试，保留待发命令；等待用户输入登录凭据不受 HTTP 超时限制。停止页面或启动新一轮连接会取消旧请求，旧请求不能再打开 WebSocket 或安排过时的重试。

Runtime 明确确认当前身份失效时，以带专用标记的 UNAUTHENTICATED 结束 RPC；Gateway 丢弃该流尚未发送的排队输出，发送应用私有关闭码 **4401**。内部 RPC 服务密钥错误、无标记的鉴权状态、存储故障、连接替换和普通断线不据此判定用户身份失效。握手阶段只有当前所有者身份验证失败才产生该标记；单独的恢复凭据错误保留原协议拒绝。

客户端收到 4401 后安排有退避的 HTTP 身份续验，不直接依据关闭码清除账号或待发箱。已有证明仍有效时可完成续验；收到明确的 HTTP 身份拒绝才进入同账号重新认证流程。身份 HTTP 服务返回 5xx / 超时时继续保留续验要求和未确认命令，恢复后重发原命令 ID / 序号，不新建替代会话。其他关闭码继续走普通连接恢复路径；较旧的服务端或客户端仍依靠 HTTP 权限复核保证授权。

失效连接的额外身份分类复核有独立无队列名额，上限等于 runtime maintenance concurrency（默认 4，范围 1–16）。名额满时直接关闭旧连接并保留普通恢复路径，由后续 HTTP 复核身份，不排队等待或无限增加数据库查询；存储复核异常也保持服务故障路径。稳定连接的批量 checkpoint 不增加逐连接权限查询。agent.runtime.identity.check.active 表示分类复核占用，runtime.identity_check / deferred 记录回退次数；该标记是恢复体验优化，不替代数据库 fencing 或业务授权。

内部 gRPC 的客户端、服务端都配置 HTTP/2 PING：keepalive 30 秒，响应超时 10 秒。客户端仅在存在活动 RPC 时发送；服务端仅允许活动 RPC 的探测，允许的最小间隔与客户端一致。HTTP/2 PING 证明传输可达，业务 pong 证明 Runtime 能处理请求，两者都不证明客户端已经保存输出。长会话不套短 unary deadline；建连、空闲、ACK 与单轮模型请求分别计时。

默认 all 模式使用同 JVM / loopback gRPC；也已支持独立 Gateway / Runtime / Worker、mTLS、服务密钥及 round_robin，见 [分布式部署](distributed-deployment.md)。代理 idle timeout 建议超过 75 秒；跨主机 GOAWAY / 网络分区和目标平台仍需实际验证。

## 双向流控

本节的 `event.ack` 属于原生 Session WS/gRPC 协议，表示内置客户端的 IndexedDB 状态与接收游标已提交；当前客户端在 ACK 之后才调用 `onEvent` 回调，因此不能把这个 ACK 解释为任意外部业务事务已经完成。

应用 v1/v2 SSE 另有可选的持久 `consumer` 与 REST 业务 ACK：业务后端先提交自己的业务更新、去重和处理游标，再累计确认事件 ID。Gateway 持久保存该消费组的 `last_ack_seq`，重连从下一条补推；浏览器 EventSource 自动记录的 `Last-Event-ID` 和服务端取页水位 `delivered_seq` 均不代表业务处理完成。该 ACK 保护日志保留，不替代下面原生连接的流控窗口；应用 SSE 的内存仍由取页需求、字节预算和网络写入保护约束。未注册消费者的普通 SSE 保持原游标与保留期语义。接入边界见[持久业务消费与 ACK](application-api.md#持久业务消费与-ack)。

```mermaid
flowchart LR
    C[浏览器本地持久队列] -->|单个在途命令| G[Gateway]
    G -->|isReady + 顺序发送| R[Runtime]
    R -->|处理完才 request 1| G
    W[Worker] --> D[可靠输出日志]
    D -->|32 条与字节 ACK 窗口| R
    R -->|isReady + 有界队列| G
    G -->|下游消费才 request 1| C
    C -->|IndexedDB 提交后 event.ack| R
```

- WS 上行在 Netty 缓冲仍有效时先解码，随后 `concatMap(..., 1)` 顺序等待 gRPC 可写，最多等待 2 秒。不能把未保留的 pooled buffer 带入异步等待。
- 连接关闭和 Worker 取消均使用协作式停止，不中断可能正在执行 JDBC 的线程；H2 文件通道可能因线程中断被关闭。流取消、连接取消和已接受任务的生命周期分开处理。
- Runtime 关闭 gRPC 自动入站请求，每处理完一个 ClientEvent 才请求下一个，防止业务处理队列被网络输入无限灌入。
- Gateway 关闭 gRPC 自动响应请求，初始请求 1 条，成功编码响应并交给下游时再请求 1 条；这不代表浏览器已收到或持久保存。Runtime 每次发送前检查公开的 `isReady`，不就绪时暂停；`onReady` 只合并唤醒已有有界维护流程，发送前仍复核新鲜授权检查点，轮询保留作兜底。
- 持久事件同时受固定 32 条与默认 4 MiB 未确认字节窗口限制。字节按真正交给 gRPC `onNext` 的 protobuf 大小计数，不能用“已从日志读出”代替已发送；累计 `event.ack` 释放对应字节信用。浏览器事务提交后才能 ACK；窗口满时暂停后续交付，单个持久事件大于字节窗口则关闭该 RPC，不截断或跳过事件。心跳、命令 ACK 等非持久控制包不占该字节窗口，但仍受总队列预算和 HTTP/2 流控限制，没有绕过已排入 TCP 数据的专用通道。
- Runtime、Gateway 的显式 protobuf 队列仍默认限制 128 项 / 4 MiB。Gateway 另对实际 UTF-8 JSON 或二进制出站 payload 限制每帧 4 MiB；音频自带的 72 字节协议头计入，WebSocket framing/TLS 开销不计入此 payload。编码直接写入有界缓冲，不先构造无限 JSON 字符串。浏览器业务队列按收到的 UTF-8 / 二进制大小限制 128 项 / 4 MiB，达到上限立即废弃连接。
- WebSocket 网络层另限制同一响应中已提交而 write promise 未完成的 payload 总量，默认 4 MiB。只在存在未完成写入时计写入停滞，30 秒没有完成进展就关闭连接；空 payload 控制帧也有写入生命周期，pending bytes 为 0 不等于无 pending write。gRPC 持续 `isReady=false` 使用独立的 30 秒就绪超时，不将可写回调视为 socket 写入完成。
- 浏览器 WebSocket 发送缓冲上限 64 KiB；文字与控制包均检查 bufferedAmount。单个文字 JSON 包默认最多 32 KiB，超限输入在本地入队前拒绝。服务端也独立校验消息大小，内部 gRPC 上行硬上限 66560 B。

这些是应用层预算，不能当作 JVM / 浏览器进程总内存上限；Netty、HTTP/2、TCP、JSON 对象和 IndexedDB 历史还有独立占用。Worker 继续生产并写可靠日志，慢消费者不会倒逼删除未确认输出。数据库容量与磁盘告警仍需要部署方配置。

WS pending 字节只覆盖已进入网络写入处理器的帧；Netty sender 的有限预取中，已编码但尚未进入该处理器的帧不在其中。旧 protobuf 队列在编码交接时扣减，而 gRPC 未 ACK 字节主要约束持久事件；普通控制包仍走各自队列和传输限制。这些预算分别限制不同阶段，没有共享预留机制，不能相加后宣称是精确的每连接内存硬上限。

gRPC 的就绪停滞只在已有待发送控制包、未确认输出或已知新持久输出时启动；新鲜检查点确认已经追平、没有待发送内容的空闲连接不会仅因 `isReady=false` 被此时钟关闭。后续 `session.ready` 或 heartbeat 确实需要发送时仍受保护，业务心跳和身份期限继续独立生效。

WebSocket 编码超限会尝试以 1009 关闭；网络帧超限、待完成字节超限或写入停滞会直接关闭该 WS，不能保证关闭帧能送达。关闭会取消 Gateway–Runtime 的观察 RPC，释放连接资源，不调用任务取消。正常重连仍携带原身份、恢复凭据及最后持久化的 `server_seq`；未收到命令 ACK 时重发原命令 ID/序号。单帧持续超限需核对预算或读取已有任务快照，不应把重连改成重复创建任务。

WebSocket 与应用 SSE 的保护范围使用和 Spring 路由相同的路径段匹配，覆盖路由接受的百分号编码与分号参数。Netty 层从原始请求 URI 解析一次，避免重复解码；路径别名不会遗漏编码帧预算、待完成写入预算或写入停滞保护。

授权和隔离边界保持不变：resume 复核当前身份与 Session 所有者，发送仍受连接 epoch 和授权检查点约束；失效身份使用 4401 触发独立身份续验。`isReady`、网络 write promise 完成、业务 `event.ack` 与音频 `playback.ack` 是不同确认层级，不能相互代替。已经交给传输层的字节无法通过后续撤权撤回。`recovery.gap` 的快照只有实际发送后，其高水位才可被 ACK；不会因增加字节窗口而拒绝正常快照恢复。

## 限额和重连

Runtime 为每连接提供有界串行队列，由虚拟线程处理，维护共用定时器及有界批次执行器，同一连接至多有一个维护检查在途。关闭连接移出维护集合，停机不打断 JDBC。默认每批 128 个连接、4 个维护批次并发，完成即补充下一批；空闲输出检查逐步退避至约 1s，有活动任务或业务输入时恢复快速检查。未完成握手、ACK 窗口耗尽及慢消费者仍受最小检查间隔约束。恢复绑定时查询活动任务，随后依据有序事件更新提示状态；该提示不参与任务授权或 fencing。

批量检查读取 epoch、租约、身份期限和输出高水位，复用一次数据库检查时间。已追平的连接不查询 Redis 或事件表；新输出按已知高水位验证缓存，缺项仍回源。检查结果过期时不发送正文，命令及资源 ACK 保留完整授权。近期检查有效、通道可写且没有待发送正文时，纯心跳可直接回复，不扩大权限或延长身份期限。撤权及旧连接关闭仍可能延迟到下一次有效检查。配置和边界见[容量说明](capacity.md)。

V13 增加 `(session_id,status)` 索引，用于活动任务查询，也覆盖 Session 取消和租户活动计数中的相关过滤。`RuntimeSchedulingTest` 验证虚拟线程与共享定时器，`ConnectionCheckpointTest` / `RuntimeCheckpointTest` 验证批量查询、续租与准入锁、撤权 fencing、批次补充和慢消费者。已有本机认证万连接短时 fixture；目标环境多实例、长时间稳定性与故障压力仍需验收，不能只提高连接上限。

Gateway WS 和 Runtime RPC 各自最多 256 个活动连接，按进程计数。超过 WS 上限返回 close 1013；超过 RPC 上限返回 RESOURCE_EXHAUSTED。连接取消、超时、正常结束均释放许可；未 resume 的连接也占配额并受超时约束。

每个已绑定连接的业务命令使用令牌桶：20 条 / 秒，突发 40 条；文字、重试、打断、audio.end 都计入，重复业务命令也计入。超过速率关闭连接；未确认命令继续保留原 ID。心跳、接收 / 播放 ACK 不消耗业务令牌，但仍受消息大小、手动流控和有界队列限制。此限流不是按账号 / IP 的分布式防刷；公网入口还需鉴权及共享配额。

客户端只有一个未确认业务命令在途，等待命令 ACK 超过 10 秒触发重连。本地发件箱最多 64 条、约 5 MB（文字编码和音频正文计入）。重连采用带随机抖动的指数退避：首次 0.5–1 秒，随后 1–2、2–4 秒，最高 15–30 秒；恢复就绪并稳定 30 秒后重置重试次数。页面离开时清理全部定时器，旧连接回调不能重新激活连接。

收到任务取消或含已取消任务的恢复快照时，客户端在同一 IndexedDB 事务中保存状态与事件游标、删除对应 PCM 并记录丢弃标记。事务提交后即使断线，重连仍会补发丢弃确认；播放前及异步读取缓存后也检查持久取消状态。界面回调仅负责停止已经安排的播放，不承担持久取消清理。

## 配置

下表既有属性以 `agent.transport.` 开头，对应环境变量见 [.env.example](../.env.example)。`GET /api/config` 的 transport 字段下发客户端需要的探测和队列参数，不包含凭证；新增服务端出站参数不改变该客户端配置结构。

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

新增的原生出站预算独立于应用 API SSE，已投影到两套 Compose、示例 env 和 Kubernetes ConfigMap：

| Spring 属性 | 环境变量 | 默认值 |
|---|---|---:|
| `agent.grpc.flow-control.write-stall-ms` | `AGENT_GRPC_FLOW_CONTROL_WRITE_STALL_MS` | 30000 |
| `agent.grpc.flow-control.max-unacked-bytes` | `AGENT_GRPC_FLOW_CONTROL_MAX_UNACKED_BYTES` | 4194304 |
| `agent.transport.ws-max-frame-bytes` | `AGENT_TRANSPORT_WS_MAX_FRAME_BYTES` | 4194304 |
| `agent.transport.ws-max-pending-bytes` | `AGENT_TRANSPORT_WS_MAX_PENDING_BYTES` | 4194304 |
| `agent.transport.ws-write-stall-ms` | `AGENT_TRANSPORT_WS_WRITE_STALL_MS` | 30000 |

gRPC 就绪超时允许 100–300000 ms，未确认字节窗口允许 16384–67108864；它们分别限制公开 readiness 持续不就绪和未收到业务 ACK 的持久输出，不测底层写完成。WS 出站帧至少 128 字节，pending 预算至少容纳一帧，停滞期限必须为正。WS 入站 `max-frame-bytes=32768` 保持原用途；不能直接把该入站限制当作 `text.final` 或 `recovery.gap` 快照的出站大小上限。

非法限制会启动失败。keepalive 间隔至少 10 秒，心跳超时至少为间隔的两倍；调整时必须同步评估后台浏览器、慢存储和代理超时。

ACK 超时从实际发送后开始计时；原 `ready-timeout-ms=2000` 仍表示 Gateway 等待 gRPC 上行可写，新增 `agent.grpc.flow-control.write-stall-ms` 则属于 Runtime 下行。WS write-stall 又是 Gateway 网络写入的期限，三个时钟不会互相覆盖。调整限额时应按输出帧、应用队列、未确认窗口和传输 pending 的不同口径分别核对。

## 验证

`ConnectionGovernanceTest` 走真实 WebSocket / gRPC，验证心跳关联且不改变持久游标、仅响应服务端探测即可保持连接、停止响应后仍会超时、未 resume 超时、命令突发限制、超大 UTF-8 输入拒绝、连接限额和释放，以及不 ACK 时只交付 32 条、Worker 仍完成、重连恢复全部文字。浏览器 recovery.spec.js 模拟 WebSocket 保持打开但服务端消息被丢弃，验证心跳触发重连、命令幂等重发及文字恢复；另暂停浏览器心跳定时器，将页面放在后台，验证超过原有 45 秒超时窗口仍保持同一连接。client-lifecycle.spec.js 验证业务队列阻塞也不会延迟回应服务端探测。RestartRecoveryTest 额外覆盖文件数据库上的连续换连接和取消，失败时 CI 保留子进程日志。原有强杀重启、Redis 回源和音频恢复测试继续作为回归检查。

新增 `RuntimeGrpcFlowControlTest` 覆盖就绪期限、ACK 字节信用、拒绝超前 ACK、`recovery.gap` 快照确认及空闲连接；`RuntimeGrpcBackpressureTest` 使用真实 Netty gRPC 与 H2 验证不消费响应时的隔离、恢复、任务继续和序号重放。部署默认值及非默认覆写通过 `node --test scripts/api-deployment-config.test.mjs` 检查；该脚本不读取运行 `.env`，不启动服务，也不替代目标环境网络与容量回归。

WebSocket 专项入口为 `WebSocketEventEncoderTest`（UTF-8 与含 72 字节头的音频 payload）、`WebSocketWriteGuardTest`（待完成写入、超限、零字节帧与停滞）、`WebSocketWriteTransportTest`（真实传输安装、隔离和关闭）、`GatewayOutputFailureTest`（编码超限关闭及 RPC 请求竞态中的精确释放）。

2026-10-27 本轮共验证 26 个测试类、136 个后端用例，失败、错误和跳过均为 0；重复执行不重复计数。包括 9 项 gRPC 新增测试、16 项 WebSocket 专项、既有原生连接/ACK/授权/音频/重放回归，以及 SSE 与原生 WebSocket 在同一 Gateway 并存。旧批量检查点测试已适配数据库时钟的连接回调，仍验证整批只读取一次时钟。部署配置另有 5 项通过。本轮数据库夹具使用 H2，未执行 MySQL、目标环境容量验收，也未重启演示服务。

`tests/http-ip.spec.js` 使用映射到 loopback 的测试域名，运行真实非安全 HTTP 上下文，明确检查 Web Locks / `randomUUID` 不可用，再验证文字提交、刷新、断线补发、双标签页互斥及原页面关闭后的接管。另将旧页面冻结并模拟租约到期，新页面接管后恢复旧页面，检查旧页面无法修改发件箱或增加任务。该测试无需开发者将 HTTP Origin 标记为安全，也不跳过浏览器安全检查。

## 断连后的在途工作与连接名额

Runtime 的连接名额覆盖连接初始化、活动连接，以及断连后尚未完成的串行工作。物理断线先从活动集合移除，但只有每连接执行器真正终止才归还名额；不通过中断 JDBC 来腾出名额。这样持续建立 / 取消连接不能绕过 maxConnections 累积仍在等待数据库的旧连接执行器。收尾中的名额可能使新连接暂时收到 RESOURCE_EXHAUSTED，客户端按原重连退避处理。

`agent_runtime_connections` 表示仍在活动集合中的连接，`agent_runtime_connection_slots_inuse` 表示已占用的容量名额，二者在断连收尾期间可以不同；指标不是原子联合快照。后者与独立归还队列的 active / pending 也不同：串行工作终止后，有限队列可继续归还数据库租约。

确定性回归将 attach 阻塞，取消连接后验证第二条连接仍被容量拒绝；释放 attach、排入归还并终止执行器后才重新允许连接。此项不等同于新的万连接或完整网络压力验收。

流初始化异常也必须守恒名额：自动流控配置或状态构造失败时释放已获取名额；取消处理器 / 首次 request 注册失败时关闭已创建状态，通过执行器终止释放；onCompleted 即使向下游抛错也在 finally 关闭。取消处理器在首次 request 前安装，取消与初始化异常叠加或重复关闭只归还一次。故障注入用例覆盖这五类路径，并验证下一条连接可被接纳、名额不会膨胀；这是可控回调故障验证，不代替所有真实网络断开交错。

Gateway 在 gRPC 已开流而 WebSocket receive / send 装配同步失败时，会尝试取消已启动 RPC，再传播原始错误；即使取消操作自身抛错，也不覆盖原始失败或阻止外层名额归还。正常订阅结束仍使用既有 finally 取消。可控 Channel / WebSocketSession 回归验证 receive 与 send 两类同步失败、取消自身失败，以及下一条连接仍可接入；底层取消失败不等于远端已立即结束。


## Redis 驱动输出唤醒

启用 Redis 后，Runtime 订阅已提交 Stream 投影的会话 / seq 通知，通过本地连接索引和共享 5ms 合并唤醒启动批量检查。每个连接仍串行处理，通知不能绕过身份期限、连接 epoch、ACK 窗口或输出连续性校验。订阅正常时，活动连接的无输出检查退避到约 1s，定期对账保证丢失通知可恢复；数据库权限和租约检查仍保留。

`AGENT_REDIS_REQUIRED=true` 必须搭配 `AGENT_REDIS_ENABLED=true`，并在所有角色一致配置。Redis 不健康时，各进程就绪检查 DOWN，新 Session / WS / RPC 和新任务命令停止准入，Worker 暂停新领取；Runtime 还要求本机订阅健康。独立角色不自动汇总其他 Runtime 的订阅状态，取消与撤权仍可使用 SQL。故障状态每秒探测、最多保留 2s，因此不是零延迟拒绝。已提交输出保留，恢复后重连补读；Redis 异常不触发集中 SQL 回源。详见[输出重放](output-replay.md#redis-输出通知与必需模式)。
