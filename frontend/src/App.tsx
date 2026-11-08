import {
  createContext,
  useContext,
  useEffect,
  useMemo,
  useRef,
  useState,
  useSyncExternalStore,
} from "react";
import {
  AssistantRuntimeProvider,
  MessagePrimitive,
  ThreadPrimitive,
  useAuiState,
  useExternalStoreRuntime,
  type AppendMessage,
  type ThreadMessageLike,
} from "@assistant-ui/react";
import { MarkdownTextPrimitive } from "@assistant-ui/react-markdown";
import { RunInsights } from "./RunInsights";
import {
  Activity,
  ArrowRight,
  ArrowUp,
  AudioLines,
  Check,
  CheckCheck,
  ChevronRight,
  CircleHelp,
  Copy,
  FileText,
  History,
  LoaderCircle,
  LogOut,
  Menu,
  MessageSquare,
  Mic,
  PanelRight,
  Pencil,
  Plus,
  RotateCcw,
  ShieldCheck,
  Sparkles,
  Square,
  Terminal,
  Waves,
  X,
} from "lucide-react";
import {
  createChatController,
  type ChatController,
  type ChatRun,
  type ChatSnapshot,
} from "/chat-controller.js";
import { UserAccountLogin } from "./UserAccountLogin";
import { TenantManagement } from "./TenantManagement";
import { AccountSecurity } from "./AccountSecurity";

const ControllerContext = createContext<ChatController | null>(null);
const labels: Record<string, string> = {
  CREATED: "等待执行",
  RUNNING: "正在生成",
  COMPLETED: "已完成",
  CANCELLED: "已停止",
  FAILED: "执行失败",
  RECOVERY_REQUIRED: "需要重新执行",
};
const retryable = new Set(["FAILED", "CANCELLED", "RECOVERY_REQUIRED"]);
const active = (run: ChatRun) => ["CREATED", "RUNNING"].includes(run.status);
const ignoreReportedError = () => {};

function useController() {
  const controller = useContext(ControllerContext);
  if (!controller) throw new Error("Chat controller is missing");
  return controller;
}

function Badge({ status }: { status: string }) {
  return (
    <span className={`run-badge status-${status.toLowerCase()}`}>
      {status === "COMPLETED" ? (
        <Check size={12} />
      ) : active({ id: "", status }) ? (
        <LoaderCircle size={12} className="spin" />
      ) : (
        <span className="badge-dot" />
      )}
      {labels[status] || "等待更新"}
    </span>
  );
}

function BrandMark({ small = false }: { small?: boolean }) {
  return (
    <span className={`brand-mark${small ? " small" : ""}`} aria-hidden="true">
      <Waves size={small ? 17 : 23} strokeWidth={2.2} />
    </span>
  );
}

async function copyText(text: string) {
  if (navigator.clipboard?.writeText) {
    await navigator.clipboard.writeText(text);
    return;
  }
  // IP HTTP pages have no Clipboard API; retain a user-gesture copy fallback.
  const element = document.createElement("textarea");
  element.value = text;
  element.style.cssText = "position:fixed;top:-9999px;left:0";
  const previous = document.activeElement as HTMLElement | null;
  document.body.append(element);
  element.select();
  try {
    if (!document.execCommand("copy")) throw new Error("复制失败");
  } finally {
    element.remove();
    previous?.focus();
  }
}

function DownloadReply({ text }: { text: string }) {
  return <button type="button" className="text-action" aria-label="下载回复 Markdown" onClick={() => {
    const url = URL.createObjectURL(new Blob([text], {type: "text/markdown;charset=utf-8"}));
    const link = document.createElement("a");
    link.href = url; link.download = "agent-response.md";
    document.body.append(link); link.click(); link.remove();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  }}>下载 Markdown</button>;
}

function CopyReply({ text }: { text: string }) {
  const [result, setResult] = useState("");
  useEffect(() => {
    if (result) {
      const timer = setTimeout(() => setResult(""), 2200);
      return () => clearTimeout(timer);
    }
  }, [result]);
  return (
    <button
      type="button"
      className="text-action"
      aria-label="复制回复"
      onClick={() =>
        copyText(text)
          .then(() => setResult("已复制"))
          .catch(() => setResult("复制失败，请手动选择"))
      }
    >
      {result === "已复制" ? <Check size={14} /> : <Copy size={14} />}
      <span aria-live="polite">{result || "复制"}</span>
    </button>
  );
}

function MarkdownText() {
  return (
    <MarkdownTextPrimitive
      className="markdown"
      smooth={false}
      skipHtml
      components={{
        // External content stays text/Markdown. Never enable raw HTML or remote images.
        img: ({ alt }) => (
          <span className="image-description">
            {alt ? `[图片：${alt}]` : "[图片]"}
          </span>
        ),
        a: ({ href, children }) => (
          <a href={href} target="_blank" rel="noopener noreferrer">
            {children}
          </a>
        ),
      }}
    />
  );
}

function UserMessage() {
  return (
    <MessagePrimitive.Root className="user-message">
      <div className="user-bubble">
        <MessagePrimitive.Parts />
      </div>
      <span className="user-avatar" aria-hidden="true">
        你
      </span>
    </MessagePrimitive.Root>
  );
}

function AssistantMessage() {
  const run = useAuiState(
    (state) => state.message.metadata.custom.run as ChatRun,
  );
  const controller = useController();
  const text = run.text || run.partial_text || "";
  return (
    <MessagePrimitive.Root
      className="assistant-message"
      id={`run-${run.id}`}
      data-run-id={run.id}
      data-run-status={run.status}
    >
      <BrandMark small />
      <div className="assistant-content">
        <div className="message-heading">
          <span>Stream Agent</span>
          <Badge status={run.status} />
        </div>
        {text ? (
          <MessagePrimitive.Parts components={{ Text: MarkdownText }} />
        ) : (
          <p className="message-placeholder">
            {active(run) ? (
              <>
                <span className="thinking-dots">
                  <i />
                  <i />
                  <i />
                </span>
                正在整理思路
              </>
            ) : (
              "本次任务未生成完整回复。"
            )}
          </p>
        )}
        {run.status === "RECOVERY_REQUIRED" && (
          <p className="run-notice">
            本次执行已中断，已保存的内容仍在。重新执行会创建新任务，可能再次调用模型并计费；涉及工具操作请先核对结果。
          </p>
        )}
        {run.status === "FAILED" && (
          <p className="run-notice">
            {run.error || "本次执行未完成，可以重新执行。"}
          </p>
        )}
        <div className="message-actions">
          {text && <CopyReply text={text} />}
          {text && run.status === "COMPLETED" && <DownloadReply text={text} />}
          {retryable.has(run.status) && (
            <button
              className="text-action retry-action"
              onClick={() =>
                controller.retryRun(run.id).catch(ignoreReportedError)
              }
            >
              <RotateCcw size={14} />
              重新执行（新任务）
            </button>
          )}
        </div>
      </div>
    </MessagePrimitive.Root>
  );
}

function messagesFor(runs: readonly ChatRun[]): ThreadMessageLike[] {
  return runs.flatMap((run) => [
    {
      id: `${run.id}:user`,
      role: "user" as const,
      content: run.input || "语音输入",
    },
    {
      id: `${run.id}:assistant`,
      role: "assistant" as const,
      content: run.text || run.partial_text || "",
      status: active(run)
        ? { type: "running" as const }
        : run.status === "COMPLETED"
          ? { type: "complete" as const, reason: "stop" as const }
          : {
              type: "incomplete" as const,
              reason:
                run.status === "CANCELLED"
                  ? ("cancelled" as const)
                  : ("error" as const),
            },
      metadata: { runId: run.id, custom: { run } },
    },
  ]);
}

function conversationDate(timestamp: number) {
  if (!timestamp || !Number.isFinite(timestamp)) return "";
  const date = new Date(timestamp), today = new Date();
  const yesterday = new Date(today.getFullYear(), today.getMonth(), today.getDate() - 1);
  if (date.toDateString() === today.toDateString()) return "今天";
  if (date.toDateString() === yesterday.toDateString()) return "昨天";
  return `${date.getMonth() + 1}月${date.getDate()}日`;
}

function Sidebar({
  snapshot,
  open,
  close,
  selectRun,
  selectedRunId,
  narrow,
}: {
  snapshot: ChatSnapshot;
  open: boolean;
  close: () => void;
  selectRun: (run: ChatRun) => void;
  selectedRunId?: string;
  narrow: boolean;
}) {
  const controller = useController();
  const runs = snapshot.state?.runs || [];
  const [newAgent, setNewAgent] = useState("");
  useEffect(() => {
    if (newAgent && !snapshot.agents.some(agent => agent.id === newAgent)) setNewAgent("");
  }, [newAgent, snapshot.agents]);
  const busy = snapshot.switching || snapshot.stopped || snapshot.recording ||
    snapshot.recordingStarting || snapshot.authPrompt || !snapshot.sessionId;
  return (
    <>
      {open && (
        <button className="sidebar-scrim" aria-label="关闭导航" onClick={close} />
      )}
      <aside
        id="workspace-navigation"
        className={`sidebar${open ? " is-open" : ""}`}
        aria-label="工作空间导航"
        role={narrow && open ? "dialog" : undefined}
        aria-modal={narrow && open ? true : undefined}
        inert={narrow && !open}
      >
        <div className="sidebar-heading">
          <a className="brand" href="/">
            <BrandMark />
            <span>
              stream<span className="brand-light">agent</span>
              <span className="brand-period">.</span>
            </span>
          </a>
          <button type="button" className="icon-button sidebar-close" aria-label="关闭侧栏" onClick={close}>
            <X size={18} />
          </button>
        </div>
        <div className="workspace-label">
          对话工作空间 <span>个人</span>
        </div>
        <div className="agent-picker">
          <label htmlFor="new-conversation-agent">新对话使用的 Agent</label>
          <div>
            <select id="new-conversation-agent" value={newAgent} disabled={busy} onChange={event => setNewAgent(event.target.value)}>
              <option value="">自动选择</option>
              {snapshot.agents.map(agent => <option key={agent.id} value={agent.id}>{agent.name}</option>)}
            </select>
            <button type="button" className="icon-button" aria-label="刷新 Agent 列表" disabled={busy} onClick={() => controller.refreshAgents().catch(ignoreReportedError)}><RotateCcw size={14} /></button>
          </div>
          <span>当前：{snapshot.agents.find(agent => agent.id === snapshot.agentId)?.name || snapshot.agentId}</span>
        </div>
        <button
          id="new-conversation"
          className="conversation-link"
          disabled={busy}
          onClick={() => {
            close();
            controller.newConversation(newAgent || undefined).catch(ignoreReportedError);
          }}
        >
          <span className="new-conversation-icon">
            {snapshot.switching ? <LoaderCircle size={17} className="spin" /> : <Plus size={18} />}
          </span>
          <span>{snapshot.switching ? "正在切换…" : "新建对话"}</span>
          <ArrowRight size={15} className="new-conversation-arrow" />
        </button>
        <div className="sidebar-middle">
          <section className="saved-conversations" aria-labelledby="conversations-label">
            <div className="sidebar-section-label" id="conversations-label">
              我的对话 <span>{snapshot.conversations.length}</span>
              {snapshot.historyEnabled && <button type="button" disabled={snapshot.historySyncing || busy} onClick={() => controller.syncConversations().catch(ignoreReportedError)}>{snapshot.historySyncing ? '同步中…' : '同步历史'}</button>}
            </div>
            {snapshot.historyError && <p role="status">{snapshot.historyError}</p>}
            <nav className="conversation-list" aria-label="保存的对话">
              {snapshot.conversations.map((conversation) => {
                const generating = conversation.status === "RUNNING" || conversation.status === "CREATED";
                return (
                  <div className={`conversation-row${conversation.active ? " active" : ""}`} key={conversation.id}>
                    <button
                      type="button"
                      data-conversation-id={conversation.id}
                      aria-pressed={conversation.active}
                      disabled={busy}
                      title={snapshot.historyEnabled ? `${conversation.title} · 查看历史不会影响另一台设备` : conversation.title}
                      onClick={() => {
                        close();
                        controller.switchConversation(conversation.id).catch(ignoreReportedError);
                      }}
                    >
                      <span className="conversation-icon" aria-hidden="true">
                        {generating && conversation.active
                          ? <LoaderCircle size={16} className="spin" />
                          : <MessageSquare size={16} strokeWidth={1.6} />}
                      </span>
                      <span className="conversation-copy">
                        <span className="conversation-title">{conversation.title}</span>
                        <span className="conversation-meta">
                          <span>{conversation.runCount ? `${conversation.runCount} 个任务` : "新的开始"}</span>
                          <span className="meta-separator" aria-hidden="true">·</span>
                          <span>{conversationDate(conversation.updatedAt) || "已保存"}</span>
                        </span>
                        {(conversation.pendingCount > 0 || generating) && (
                          <span className="conversation-activity">
                            {conversation.pendingCount > 0 && <span>{conversation.pendingCount} 条待确认</span>}
                            {generating && <span>{conversation.active ? "正在生成" : "切回更新"}</span>}
                          </span>
                        )}
                      </span>
                      {conversation.active && <span className="conversation-selected" aria-hidden="true" />}
                    </button>
                    <button
                      type="button"
                      className="conversation-rename icon-button"
                      aria-label={`重命名对话 ${conversation.title}`}
                      title="重命名对话"
                      disabled={busy}
                      onClick={() => {
                        const title = window.prompt("对话名称（最多 80 字）", conversation.title);
                        if (title !== null) controller.renameConversation(conversation.id, title).catch(ignoreReportedError);
                      }}
                    >
                      <Pencil size={14} />
                    </button>
                  </div>
                );
              })}
            </nav>
            {snapshot.historyEnabled && snapshot.hasMoreConversations && <button type="button" disabled={snapshot.historySyncing || busy} onClick={() => controller.syncConversations(true).catch(ignoreReportedError)}>加载更多对话</button>}
          </section>
          <section className="current-tasks" aria-labelledby="tasks-label">
            <div className="sidebar-section-label" id="tasks-label">
              <History size={13} /> 当前对话任务 <span>{runs.length}</span>
            </div>
            <nav className="task-history" aria-label="当前会话的任务记录">
              {runs.length ? (
                [...runs].reverse().map((run) => (
                  <button
                    key={run.id}
                    aria-current={run.id === selectedRunId ? "true" : undefined}
                    title={run.input || "语音任务"}
                    onClick={() => {
                      selectRun(run);
                      close();
                    }}
                  >
                    <span className={`history-indicator status-${run.status.toLowerCase()}`} />
                    <span>{run.input || "语音任务"}</span>
                    <ChevronRight size={13} />
                  </button>
                ))
              ) : (
                <div className="history-empty">
                  <span className="history-empty-icon"><MessageSquare size={17} strokeWidth={1.5} /></span>
                  <p>从第一条消息开始<span>任务会随对话自动记录</span></p>
                </div>
              )}
            </nav>
          </section>
        </div>
        <div className="sidebar-footer">
          <a className="admin-entry" href="/admin/" target="_blank" rel="noopener noreferrer"><ShieldCheck size={15} />管理后台<ArrowRight size={13} /></a>
          <div className="persistence-note">
            <ShieldCheck size={17} />
            <div>
              <strong>对话自动保存</strong>
              <span>保存在此浏览器，随时切回</span>
            </div>
          </div>
          <div className="profile" data-account-key={snapshot.account?.accountKey}>
            <span className="profile-avatar">{snapshot.account ? Array.from(snapshot.account.displayName || snapshot.account.user)[0]?.toUpperCase() : "S"}</span>
            <div>
              <strong id="account-display-name">{snapshot.account?.displayName || "我的工作空间"}</strong>
              <span id="account-owner" title={snapshot.account ? `${snapshot.account.tenant} / ${snapshot.account.user}` : undefined}>{snapshot.account ? `${snapshot.account.tenant} / ${snapshot.account.user}` : "本地开发环境"}</span>
            </div>
            <span className={`connection-dot${snapshot.ready ? " online" : ""}`} />
          </div>
          {snapshot.account && <div className="account-actions">
            {snapshot.config.user_login?.enabled&&<AccountSecurity accountKey={snapshot.account.accountKey}/>}
            <TenantManagement controller={controller} />
            <button type="button" id="switch-account" onClick={() => controller.logoutAccount().catch(ignoreReportedError)}><RotateCcw size={13} />切换账户</button>
            <button type="button" id="logout-account" onClick={() => controller.logoutAccount().catch(ignoreReportedError)}><LogOut size={13} />退出登录</button>
          </div>}
        </div>
      </aside>
    </>
  );
}

function EmptyState({ choose }: { choose: (text: string) => void }) {
  const prompts = [
    {
      icon: FileText,
      title: "梳理一个想法",
      description: "把复杂的问题拆成清晰的步骤",
      prompt: "帮我把一个项目想法拆成可执行的计划，先问我需要补充哪些信息。",
    },
    {
      icon: Terminal,
      title: "一起解决问题",
      description: "分析代码、排查问题或比较方案",
      prompt: "我想排查一个技术问题，请帮我逐步分析并验证可能的原因。",
    },
    {
      icon: Sparkles,
      title: "探索新的可能",
      description: "换个角度，找到更好的答案",
      prompt: "我想探索一个新方向，请帮我从目标、限制和可行方案三个角度梳理。",
    },
  ];
  return (
    <section className="welcome" aria-label="开始对话">
      <div className="welcome-eyebrow">
        <span className="sparkle-box">
          <Sparkles size={14} />
        </span>
        留一点空间，给新的想法
      </div>
      <h1>
        从一个问题，
        <br />
        <span>开始下一步。</span>
      </h1>
      <p className="welcome-description">
        一起思考、拆解和推进。把想法写下来，
        <br className="desktop-break" />
        让每一次对话都有所进展。
      </p>
      <div className="prompt-grid">
        {prompts.map(({ icon: Icon, title, description, prompt }) => (
          <button
            className="prompt-card"
            key={title}
            onClick={() => choose(prompt)}
          >
            <Icon size={20} strokeWidth={1.5} />
            <strong>{title}</strong>
            <span>{description}</span>
            <ArrowUp size={15} className="prompt-arrow" />
          </button>
        ))}
      </div>
      <div className="welcome-footnote">
        <span /> 专注当下的想法，其余交给 Agent
      </div>
    </section>
  );
}

function ClientAlerts({ snapshot }: { snapshot: ChatSnapshot }) {
  const controller = useController();
  return (
    <div id="client-alerts" className="client-alerts">
      {snapshot.errors.map((error) => (
        <div role="alert" className="client-alert" key={error.id}>
          <CircleHelp size={17} />
          <p>{error.message}</p>
          <button
            className="icon-button"
            aria-label="关闭提示"
            onClick={() => controller.dismissError(error.id)}
          >
            <X size={14} />
          </button>
        </div>
      ))}
      {snapshot.stopped && (
        <div className="client-alert">
          <RotateCcw size={17} />
          <p>
            当前页面的连接已停止，已保存的消息仍保留。确认其他标签页已关闭后，可以刷新重连。
          </p>
          <button className="text-action" onClick={() => location.reload()}>
            刷新页面重连
          </button>
        </div>
      )}
    </div>
  );
}

function Login({ visible, cancellable, creating, accountGate = false }: { visible: boolean; cancellable: boolean; creating: boolean; accountGate?: boolean }) {
  const controller = useController();
  const snapshot = useSyncExternalStore(controller.subscribe,controller.getSnapshot);
  const [token, setToken] = useState("");
  useEffect(() => {
    if (!visible) setToken("");
  }, [visible]);
  if(snapshot.config.user_login?.enabled)return <UserAccountLogin controller={controller} snapshot={snapshot} visible={visible} cancellable={cancellable} creating={creating} />;
  return (
    <form
      id="identity-login"
      className="login-panel"
      hidden={!visible}
      onSubmit={(event) => {
        event.preventDefault();
        const current = token;
        setToken("");
        controller.login(current).catch(ignoreReportedError);
      }}
    >
      <ShieldCheck size={20} />
      <div className="login-content">
        <label htmlFor="identity-token">{accountGate ? "登录你的账户" : "验证身份后继续"}</label>
        <p>{accountGate ? "输入登录系统签发的访问令牌。令牌仅保留在当前页面，刷新后需重新登录。" : "输入当前账户的新访问令牌；切换用户请先退出登录。"}</p>
        <div className="login-input-row">
          <input
            id="identity-token"
            type="password"
            value={token}
            onChange={(event) => setToken(event.target.value)}
            autoComplete="off"
            placeholder="访问令牌"
            required
          />
          <button type="submit" className="primary-button">
            {accountGate ? "登录" : "连接"} <ArrowRight size={14} />
          </button>
          {cancellable && <button type="button" id="cancel-identity" className="text-action" onClick={() => controller.cancelLogin().catch(ignoreReportedError)}>{creating ? "取消新建" : "取消认证"}</button>}
        </div>
      </div>
    </form>
  );
}

function RejectedCommand({ snapshot }: { snapshot: ChatSnapshot }) {
  const controller = useController();
  const rejection = snapshot.state?.rejection,
    head = snapshot.state?.pending[0];
  const visible = Boolean(rejection && head && snapshot.halted);
  const editable =
    head?.type === "text.submit" && rejection?.kind !== "protocol";
  const [text, setText] = useState("");
  useEffect(() => setText(head?.text || ""), [head?.command_id]);
  const description = {
    input: "这条输入被拒绝，可修正或丢弃后继续。",
    permission: "当前权限不足，可重新登录更新权限，再重试原消息。",
    quota: "当前配额不足，可在额度恢复后重试原消息。",
    protocol: "命令状态存在冲突，原消息已保留，不能直接修改或丢弃。",
  };
  return (
    <section
      id="rejected-command"
      className="rejection-panel"
      hidden={!visible}
      aria-label="处理被拒绝的命令"
    >
      <p id="rejection-message">
        {rejection && (rejection.code === "agent_disabled"
          ? "此 Agent 已暂停。请管理员重新启用后，重试原消息；也可新建对话选择其他 Agent。"
          : description[rejection.kind])}
        {visible &&
          !snapshot.canResolveRejected &&
          " 请先重试，以确认当前连接中的命令状态。"}
      </p>
      <textarea
        id="rejected-text"
        aria-label="修正被拒绝的文字"
        hidden={!editable}
        maxLength={4000}
        value={text}
        onChange={(event) => setText(event.target.value)}
      />
      <div className="rejection-actions">
        <button
          id="correct-rejected"
          hidden={!editable}
          disabled={!snapshot.canResolveRejected}
          onClick={() =>
            controller.resolveRejected(text).catch(ignoreReportedError)
          }
        >
          修正后发送
        </button>
        <button
          id="discard-rejected"
          disabled={!snapshot.canDiscardRejected}
          onClick={() =>
            controller.resolveRejected().catch(ignoreReportedError)
          }
        >
          丢弃这条被拒绝的命令
        </button>
        <button
          id="refresh-identity"
          hidden={!(snapshot.authRequired && rejection?.kind === "permission" && rejection?.code !== "agent_disabled")}
          onClick={() =>
            controller
              .retryPending({ refreshIdentity: true })
              .catch(ignoreReportedError)
          }
        >
          重新登录以更新权限
        </button>
      </div>
    </section>
  );
}

function Details({
  snapshot,
  run,
  close,
  navigationBlocked,
}: {
  snapshot: ChatSnapshot;
  run?: ChatRun;
  close: () => void;
  navigationBlocked: boolean;
}) {
  const controller = useController();
  const runs = snapshot.state?.runs || [];
  return (
    <aside className="details-panel" aria-label="任务概览" inert={navigationBlocked}>
      <div className="details-heading">
        <span>
          <Activity size={15} />
          任务概览
        </span>
        <button
          className="icon-button"
          aria-label="关闭任务概览"
          onClick={close}
        >
          <X size={16} />
        </button>
      </div>
      <div className="details-summary">
        <span>本轮对话</span>
        <strong>
          {runs.length.toString().padStart(2, "0")}
          <small>个任务</small>
        </strong>
        <div>
          <span>
            <i className="summary-dot" />
            {runs.filter((r) => r.status === "COMPLETED").length} 已完成
          </span>
          <span>{runs.filter(active).length} 进行中</span>
        </div>
      </div>
      {run ? (
        <section className="selected-task">
          <div className="detail-label">当前查看</div>
          <h2>{run.input || "语音任务"}</h2>
          <Badge status={run.status} />
          <dl>
            <div>
              <dt>任务编号</dt>
              <dd title={run.id}>{run.id.slice(0, 8)}</dd>
            </div>
            <div>
              <dt>输出</dt>
              <dd>
                {(run.text || run.partial_text || "").length.toLocaleString()}{" "}
                字符
              </dd>
            </div>
          </dl>
          {retryable.has(run.status) && (
            <p>重新执行会创建新任务，原记录继续保留。</p>
          )}
          <RunInsights
            controller={controller}
            run={run}
            ready={snapshot.ready}
            mode={snapshot.config.mode}
          />
        </section>
      ) : (
        <section className="details-empty">
          <MessageSquare size={26} strokeWidth={1.2} />
          <h2>每一次进展，都有记录</h2>
          <p>发送第一条消息后，在这里查看任务的执行状态。</p>
        </section>
      )}
      <div className="details-bottom">
        <ShieldCheck size={16} />
        <p>已接受的任务在连接中断后继续执行；重连后补回已保存的输出。</p>
      </div>
    </aside>
  );
}

export function App() {
  const [generation, setGeneration] = useState(0);
  return <AccountWorkspace key={generation} restart={() => setGeneration(current => current + 1)} />;
}

function AccountWorkspace({ restart }: { restart: () => void }) {
  const [controller] = useState(createChatController);
  const snapshot = useSyncExternalStore(
    controller.subscribe,
    controller.getSnapshot,
  );
  useEffect(() => controller.attach(), [controller]);
  useEffect(() => {
    if (!snapshot.accountLoggedOut) return;
    let current = true;
    controller.logoutAccount({broadcast:false}).then(() => {
      if (current) restart();
    }).catch(ignoreReportedError);
    return () => { current = false; };
  }, [controller, snapshot.accountLoggedOut]);
  const drafts = useRef(new Map<string, string>());
  const draftAccount = useRef<string | undefined>(undefined);
  const accountKey = snapshot.account?.accountKey || (snapshot.authRequired ? "locked" : "anonymous");
  if (draftAccount.current !== accountKey) {
    drafts.current.clear();
    draftAccount.current = accountKey;
  }
  return (
    <ControllerContext.Provider value={controller}>
      {snapshot.accountLocked ? <AccountGate snapshot={snapshot} restart={restart} /> : <ConversationWorkspace key={`${snapshot.accountEpoch}:${snapshot.sessionId || "initial"}`} controller={controller} snapshot={snapshot} drafts={drafts.current} />}
    </ControllerContext.Provider>
  );
}

function AccountGate({ snapshot, restart }: { snapshot: ChatSnapshot; restart: () => void }) {
  const controller=useController();
  return <main id="account-gate" className="account-gate" aria-label="账户登录">
    <a className="brand" href="/"><BrandMark /><span>stream<span className="brand-light">agent</span><span className="brand-period">.</span></span></a>
    <section className="account-gate-card">
      <span className="account-gate-icon"><ShieldCheck size={28} strokeWidth={1.5} /></span>
      <p className="account-gate-eyebrow">你的对话，只属于你的账户</p>
      <h1>验证身份，继续对话。</h1>
      <p className="account-gate-description">登录成功后恢复此账户保存在当前浏览器的历史与待确认消息。切换账户后，各自的对话独立保存。</p>
      <Login visible={snapshot.authPrompt} cancellable={false} creating={false} accountGate />
      {snapshot.logoutPending && <p role="status">正在退出服务器登录会话…</p>}
      {snapshot.logoutError && <div role="alert"><p>{snapshot.logoutError}</p><button id="retry-server-logout" disabled={snapshot.logoutPending} onClick={()=>controller.retryLogout().then(restart).catch(ignoreReportedError)}>重试服务器退出</button></div>}
      {!snapshot.authPrompt && !snapshot.stopped && <p id="status" className="account-gate-status" role="status"><LoaderCircle size={15} className="spin" />{snapshot.status}</p>}
      <ClientAlerts snapshot={snapshot} />
      <p className="account-gate-note">验证成功前不会打开本地会话历史。退出登录不会删除已保存的对话。{snapshot.config.user_login?.enabled ? '账号登录退出后会撤销该登录会话，并取消由它接受的活动任务。' : '已接受的任务继续执行。'}</p>
    </section>
    <a className="account-gate-admin" href="/admin/" target="_blank" rel="noopener noreferrer"><ShieldCheck size={14} />管理后台<ArrowRight size={13} /></a>
  </main>;
}

// A runtime owns a message repository; remount it when selecting another session.
function ConversationWorkspace({ controller, snapshot, drafts }: {
  controller: ChatController;
  snapshot: ChatSnapshot;
  drafts: Map<string, string>;
}) {
  const draftKey = snapshot.sessionId || "initial";
  const [draft, updateDraft] = useState(() => drafts.get(draftKey) || "");
  const setDraft = (value: string | ((current: string) => string)) => {
    const next = typeof value === "function" ? value(drafts.get(draftKey) || "") : value;
    drafts.set(draftKey, next);
    updateDraft(next);
  };
  const [submitting, setSubmitting] = useState(false);
  const [sidebarOpen, setSidebarOpen] = useState(false);
  const [narrow, setNarrow] = useState(() => window.matchMedia("(max-width: 760px)").matches);
  const [detailsOpen, setDetailsOpen] = useState(false);
  const [selected, setSelected] = useState<string>();
  const closeSidebar = () => {
    setSidebarOpen(false);
    if (narrow) requestAnimationFrame(() => document.querySelector<HTMLButtonElement>(".mobile-menu")?.focus());
  };
  useEffect(() => {
    const media = window.matchMedia("(max-width: 760px)");
    const changed = () => {
      setNarrow(media.matches);
      if (!media.matches) setSidebarOpen(false);
    };
    media.addEventListener("change", changed);
    return () => media.removeEventListener("change", changed);
  }, []);
  useEffect(() => {
    if (!sidebarOpen || !narrow) return;
    const navigation = document.getElementById("workspace-navigation");
    const frame = requestAnimationFrame(() => navigation?.querySelector<HTMLButtonElement>(".sidebar-close")?.focus());
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === "Escape") {
        event.preventDefault();
        closeSidebar();
      } else if (event.key === "Tab") {
        const controls = Array.from(navigation?.querySelectorAll<HTMLElement>('a[href], button:not(:disabled), [tabindex="0"]') || [])
          .filter((element) => element.getClientRects().length > 0);
        const first = controls[0], last = controls.at(-1);
        if (first && (!navigation?.contains(document.activeElement) || (event.shiftKey ? document.activeElement === first : document.activeElement === last))) {
          event.preventDefault();
          (event.shiftKey ? last : first)?.focus();
        }
      }
    };
    document.addEventListener("keydown", onKeyDown);
    return () => {
      cancelAnimationFrame(frame);
      document.removeEventListener("keydown", onKeyDown);
    };
  }, [sidebarOpen, narrow]);
  const inputRef = useRef<HTMLTextAreaElement>(null);
  const runs = snapshot.state?.runs || [];
  const messages = useMemo(() => messagesFor(runs), [snapshot.state?.runs]);
  const sendText = async (text: string) => {
    await controller.submitText(text);
  };
  const runtime = useExternalStoreRuntime<ThreadMessageLike>({
    messages,
    convertMessage: (message) => message,
    isRunning: runs.some(active),
    activeRunId: runs.findLast(active)?.id,
    onNew: async (message: AppendMessage) => {
      const text = message.content
        .filter((part) => part.type === "text")
        .map((part) => part.text)
        .join("\n");
      await sendText(text);
    },
    onCancel: () => controller.interrupt(),
  });
  const selectedRun = runs.find((run) => run.id === selected) || runs.at(-1);
  const choose = (text: string) => {
    setDraft(text);
    inputRef.current?.focus();
  };
  const submit = async () => {
    if (submitting || snapshot.switching || snapshot.stopped) return;
    const text = draft;
    setSubmitting(true);
    try {
      await sendText(text);
      setDraft((current) => (current === text ? "" : current));
    } catch {
      /* The controller publishes the actionable error. Keep the draft. */
    } finally {
      setSubmitting(false);
      inputRef.current?.focus();
    }
  };
  return (
      <AssistantRuntimeProvider runtime={runtime}>
        <div className={`workspace${detailsOpen ? " with-details" : ""}`}>
          <Sidebar
            snapshot={snapshot}
            open={sidebarOpen}
            close={closeSidebar}
            selectedRunId={selectedRun?.id}
            narrow={narrow}
            selectRun={(run) => {
              setSelected(run.id);
              setDetailsOpen(true);
              requestAnimationFrame(() =>
                document
                  .getElementById(`run-${run.id}`)
                  ?.scrollIntoView({ behavior: "smooth", block: "center" }),
              );
            }}
          />
          <main className="main-workspace" inert={narrow && sidebarOpen}>
            <header className="topbar">
              <div className="breadcrumb">
                <button
                  className="icon-button mobile-menu"
                  aria-label="打开导航"
                  aria-controls="workspace-navigation"
                  aria-expanded={sidebarOpen}
                  onClick={() => setSidebarOpen(true)}
                >
                  <Menu size={20} />
                </button>
                <span className="breadcrumb-home">工作空间</span>
                <ChevronRight size={13} />
                <strong title={snapshot.conversations.find((item) => item.active)?.title}>{snapshot.conversations.find((item) => item.active)?.title || "当前对话"}</strong>
              </div>
              <div className="topbar-actions">
                <span className="mode-badge">
                  <span />
                  {snapshot.config.mode === "fake" ? "模拟模式" : "兼容模型"}
                </span>
                <span className="topbar-divider" />
                <button
                  className={`icon-button${detailsOpen ? " selected" : ""}`}
                  aria-label="切换任务概览"
                  aria-expanded={detailsOpen}
                  onClick={() => setDetailsOpen((value) => !value)}
                >
                  <PanelRight size={18} />
                </button>
              </div>
            </header>
            <ThreadPrimitive.Root className="chat-surface">
              <div className="conversation-heading">
                <span>
                  <span
                    className={`connection-dot${snapshot.ready ? " online" : ""}`}
                  />
                  <span id="status" role="status">
                    {snapshot.status}
                  </span>
                </span>
                <span className="conversation-type">文字对话</span>
              </div>
              {snapshot.historyEnabled && snapshot.hasMoreMessages && <button type="button" disabled={snapshot.switching} onClick={() => controller.loadOlderMessages().catch(ignoreReportedError)}>加载更早消息</button>}
              <ThreadPrimitive.Viewport
                id="log"
                className={`conversation-viewport${runs.length ? "" : " is-empty"}`}
                autoScroll={runs.length > 0}
                aria-label="对话消息"
                aria-live="polite"
              >
                {!runs.length && <EmptyState choose={choose} />}
                <div className="messages">
                  <ThreadPrimitive.Messages>
                    {({ message }) =>
                      message.role === "user" ? (
                        <UserMessage />
                      ) : (
                        <AssistantMessage />
                      )
                    }
                  </ThreadPrimitive.Messages>
                </div>
                <ClientAlerts snapshot={snapshot} />
                {runs.length > 0 && (
                  <div className="conversation-end">
                    <CheckCheck size={13} />
                    输出随对话自动保存
                  </div>
                )}
              </ThreadPrimitive.Viewport>
              <div className="composer-area">
                <Login visible={snapshot.authPrompt} cancellable={snapshot.authCancellable} creating={snapshot.switching} />
                <RejectedCommand snapshot={snapshot} />
                {snapshot.connectionBlocked && (
                  <button
                    id="reconnect-session"
                    className="recovery-button"
                    onClick={() =>
                      controller.connect().catch(ignoreReportedError)
                    }
                  >
                    <RotateCcw size={14} />
                    {snapshot.config.account_channels ? "重试连接" : snapshot.historyEnabled ? "在此设备继续" : "重新连接或登录"}
                  </button>
                )}
                <button
                  id="retry-pending"
                  className="recovery-button"
                  hidden={!(snapshot.state?.pending.length && snapshot.halted)}
                  onClick={() =>
                    controller.retryPending().catch(ignoreReportedError)
                  }
                >
                  <RotateCcw size={14} />
                  重试未确认命令
                </button>
                <form
                  id="chat"
                  className="composer"
                  onSubmit={(event) => {
                    event.preventDefault();
                    void submit();
                  }}
                >
                  <textarea
                    ref={inputRef}
                    id="text"
                    aria-label="输入消息"
                    rows={2}
                    maxLength={4000}
                    placeholder="写下你的问题，或展开一个想法…"
                    value={draft}
                    disabled={snapshot.switching || snapshot.stopped}
                    onChange={(event) => setDraft(event.target.value)}
                    onKeyDown={(event) => {
                      if (
                        event.key === "Enter" &&
                        !event.shiftKey &&
                        !event.nativeEvent.isComposing
                      ) {
                        event.preventDefault();
                        void submit();
                      }
                    }}
                  />
                  <div className="composer-bottom">
                    <span>
                      <span className="composer-dot" />{" "}
                      {snapshot.ready
                        ? "准备好，一起向前"
                        : snapshot.authPrompt
                          ? "验证身份后即可开始"
                          : snapshot.config.account_channels ? "多设备已同步，可直接发送" : "消息会先保存在本机"}
                    </span>
                    <div>
                      <span className="character-count">
                        {draft.length ? `${draft.length} / 4000` : "Enter 发送"}
                      </span>
                      <button
                        id="send"
                        className="send-button"
                        type="submit"
                        disabled={submitting || snapshot.switching || snapshot.stopped}
                        aria-label="发送消息"
                      >
                        <ArrowUp size={20} />
                      </button>
                    </div>
                  </div>
                </form>
                <div className="composer-tools">
                  <div>
                    <button
                      id="record"
                      className={`text-action${snapshot.recording ? " recording" : ""}`}
                      disabled={
                        !snapshot.canRecord || snapshot.recordingStarting || snapshot.switching
                      }
                      title={
                        snapshot.canRecord
                          ? "录音转文字，最长 30 秒"
                          : "录音需要 HTTPS 或本机地址"
                      }
                      onClick={() =>
                        controller.toggleRecording().catch(ignoreReportedError)
                      }
                    >
                      {snapshot.recording ? (
                        <Square size={13} />
                      ) : (
                        <Mic size={14} />
                      )}
                      {snapshot.recording ? "结束录音并可靠提交" : "开始录音"}
                    </button>
                    <button
                      id="enable-audio"
                      className="text-action"
                      aria-label="启用语音播放"
                      onClick={() =>
                        controller.enablePlayback().catch(ignoreReportedError)
                      }
                    >
                      <AudioLines size={14} />
                      {snapshot.playbackEnabled ? "语音已启用" : "语音播放"}
                    </button>
                    <button
                      id="stop"
                      className="text-action"
                      aria-label="打断回复"
                      disabled={snapshot.switching || snapshot.stopped}
                      onClick={() =>
                        controller.interrupt().catch(ignoreReportedError)
                      }
                    >
                      <Square size={12} />
                      停止
                    </button>
                  </div>
                  <span className="composer-hint">Shift + Enter 换行</span>
                </div>
                <p id="recording-support" className="recording-support">
                  {!snapshot.canRecord &&
                    "当前地址支持文字聊天；录音需要 HTTPS 或本机地址。"}
                </p>
                <p id="pending" className="delivery-status">
                  <span>
                    本地未确认命令 {snapshot.state?.pending.length || 0}
                  </span>
                  <span>已恢复事件 {snapshot.state?.cursor || 0}</span>
                  <span>
                    待播放片段 {snapshot.state?.audio_pending.length || 0}
                  </span>
                </p>
              </div>
            </ThreadPrimitive.Root>
            <footer className="workspace-footer">
              <span>
                STREAM AGENT <span className="footer-dot">·</span> THINK. MAKE.
                CONTINUE.
              </span>
              <a
                href="/third-party-notices.txt"
                target="_blank"
                rel="noopener noreferrer"
              >
                开源许可 <ArrowRight size={11} />
              </a>
            </footer>
          </main>
          {detailsOpen && (
            <Details
              snapshot={snapshot}
              run={selectedRun}
              navigationBlocked={narrow && sidebarOpen}
              close={() => setDetailsOpen(false)}
            />
          )}
        </div>
      </AssistantRuntimeProvider>
  );
}
