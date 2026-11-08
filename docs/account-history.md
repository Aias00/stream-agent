# 账号级历史与跨设备恢复

原生聊天的会话和消息持久化到中台数据库。浏览器 IndexedDB 继续保存该设备的缓存、待确认命令、音频状态与恢复凭证；它不再是会话列表的唯一来源。现有账号拥有的 CHAT 会话可直接被查询，不迁移、不复制消息到新会话，也不混入应用 Task 或应用持久会话。

## 接入协议

以下接口使用当前登录签发的 `Authorization: Bearer <identity-token>`，不是 Session resume token 或应用 API Key。响应禁止缓存。

| 接口 | 行为 |
|---|---|
| `GET /api/account/conversations?limit=30&cursor=...` | 分页返回当前租户、用户可访问的原生会话元数据；不返回恢复密钥 |
| `GET /api/account/conversations/{id}/history?before=<client_seq>&limit=20` | 返回按顺序排列的一页已接受输入及可公开回答、状态；`next_before=0` 表示到头 |
| `POST /api/account/conversations/{id}/restore` | 显式接管输入连接，原 Session 与 Run ID 保持不变 |
| `PATCH /api/account/conversations/{id}` | 更新账号级会话标题，正文为 `{"title":"..."}` |

会话列表游标按创建时间与 ID 稳定推进；已加载列表按最近活动显示。空且未命名的废弃会话不进入服务端列表。消息翻页按输入序号推进，避免同一时间戳造成漏项或重复。旧身份凭证过期后，当前账号仍可读取原归属的历史；明确撤销的会话和被撤权的资源不可恢复。调用方仅有 `runs:read` 可查看历史；恢复和改标题还要求当前 Agent 上的 `runs:execute`。

恢复请求：

```json
{
  "client_stream_id": "new-device-stream-id",
  "resume_token": "client-generated-cryptographically-random-secret",
  "expected_connection_epoch": 12
}
```

先读取 history 获取 `connection_epoch`。恢复必须用当前身份核对租户、用户、原生会话类型和权限，并在会话事务锁内校验 epoch。客户端生成并在本机持久保存新随机凭证，服务端只保存哈希。相同凭证与 stream 的重试返回当前快照，不再改变 epoch；并发接管导致 epoch 不匹配时返回 409，要求显式重新选择，不能无限自动争抢。恢复不创建 Run，不重复提交输入，不因换设备重新调用模型。

## 多设备、多 Channel

启用 `AGENT_ACCOUNT_CHANNELS_ENABLED=true` 后，原生账号 CHAT 使用 HTTP 命令与 SSE 持久事件。选择会话即可发送，不需要声明接管。逻辑 Channel（web、mobile、voice）与底层 Netty Channel 不同。

连接身份为租户、用户、会话、Channel、设备。历史与输入排序共享；连接 epoch、输入序号、事件游标、播放确认独立。同设备同 Channel 的重连只替换自己的旧连接。稳定 command_id 去重；同一会话按中台输入序号执行，不隐式取消前一个任务。显式取消仍作用于指定 Run。每个 Run 冻结提交身份与权限上限，继续校验撤权。

路径基于 `/api/account/conversations/{id}/channels/{channel}/devices/{device}`，使用当前账号 Bearer：

| 方法与后缀 | 用途 |
|---|---|
| POST `/open` | 返回设备 epoch、下一输入序号、待确认命令回执 |
| POST `/commands` | JSON 文字/取消/重试；PCM 使用 octet-stream 与命令元数据头 |
| GET `/events?connection_epoch=...&after=...` | SSE 持久事件；未传 after 时接受数值 Last-Event-ID |
| POST `/ack` | 该设备事件与播放确认，不推进其他设备游标 |

文字和状态同步到各端；音频默认只给提交输入的 Channel/设备，其他端收到同序号 audio.skipped。未发送文字、未提交录音仍在原设备；历史音频不自动重播。SSE 按需求分页读库，复用读准入、通知、周期兜底与出口背压；断流不取消 Run。

默认每会话 16 个 Channel、每 Channel 32 个活动设备、每网关 128 条订阅、每账号 16 条订阅，配置项为 `agent.account.channels.max-channels/max-devices/max-streams/max-account-streams`。七天不活跃且租约过期的设备停用，保留序号与回执。浏览器默认 Channel 为 web，通过 `agent.account.channels.web-channel` 配置。不同 Channel 使用独立缓存和写入锁；同浏览器同 Channel 仍保留单标签页写入保护，防止同时修改离线待发队列。

应用 API Key 持久会话保持既有协议。关闭新开关时使用旧 WS/gRPC 与显式 restore。采用新协议输入的会话拒绝旧协议新增写入，旧页面需刷新；已接受命令的重试保持幂等。

## 存储与验证

V81 增加 Channel、设备、输入来源、回执、播放状态及 Run 身份快照；V80 增加 `agent_conversation_metadata`，现有 Session/Run/事件结构继续复用。发布前备份数据库与配置，再执行增量迁移。

验证覆盖：分页不重不漏、不同租户/用户与应用隔离、只读身份不能接管、过期身份续接、恢复幂等与旧凭证失效、恢复不重复创建 Run，以及两个独立浏览器的历史发现、继续输入、旧设备只读同步和刷新恢复。

显式恢复成功会记录 `conversation_restored` 审计事件，包含会话、账号、先前 epoch 与登录会话标识，不记录恢复密钥。恢复候选凭证仅保存在该设备的持久层，不进入公开 React 状态。


## 旧缓存升级与输出序号恢复

旧只读历史缓存可能已有每个 Run 的 output_seq，但事件游标仍为 0。直接改为可写 Channel 会让第一条重放输出与缓存计数冲突。客户端使用 channel_projection_version 标记一致的事件投影；首次接入已有历史或检测到序号缺口时，先读取当前授权会话的持久日志位置，再从日志重建本地事件／输出计数。

重建保留会话、已有最终文字、待发命令 ID 和明确的丢弃标记，不重新执行已接受任务。原有命令回执继续去重。网络断开后从已提交游标续传，不从头反复重置；校准完成后清除重建标记。真正的事件和输出序号检查仍然保留，未通过校验的消息不会被确认。

重建范围内的历史音频只推进顺序，不再次缓存或播放；范围之后的新音频正常投递。旧本机播放缓冲和过时播放 ACK 清理，但不删除服务端独立设备回执。恢复错误作为可恢复连接状态处理并去重，重连成功后清除，避免重复堆积“输出序号缺口”提示。

回归包含旧只读缓存升级、已有任务不重复提交、连接运行期间投影损坏后的自动校准、IndexedDB 事务、重放音频跳过及同一 Run 后续新音频正常接收。
