import {Alert} from '@arco-design/web-react';
import {clearAccountSession} from './unified-session';
import {promptText} from './confirm-actions';
import {createUiController} from './create-ui-controller';
import {WorkspaceForm, WorkspaceSection, WorkspaceState} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {UiSelect,UiStatusBadge,ChatButton as UiButton,UiInput,UiTextarea,UiLink} from "./ui";
import {WorkspaceBrand,WorkspaceNavigation} from "./WorkspaceShell";
import {CapabilityRequests} from "./CapabilityRequests";
import {CapabilityGapButton} from "./CapabilityGapButton";
import {PersonalTasks} from "./PersonalTasks";
import {ConversationPage,ConversationWelcome} from "./ConversationPage";
import { GmailDraft } from "./GmailDraft";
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
  ActionBarPrimitive,
  ComposerPrimitive,
  MessagePrimitive,
  ThreadPrimitive,
  useAuiState,
  useExternalStoreRuntime,
  type AppendMessage,
  type ThreadMessageLike,
} from "@assistant-ui/react";
import { MarkdownTextPrimitive, type CodeHeaderProps } from "@assistant-ui/react-markdown";
import { RoutingFlow } from "./RoutingFlow";
import { RunInsights } from "./RunInsights";
import {
  Activity,
  Mail,
  PanelLeft,
  ArrowRight,
  ArrowDown,
  ArrowUp,
  AudioLines,
  Check,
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
} from "./icons";
import {
  createChatController,
  type ChatController,
  type ChatRun,
  type ChatSnapshot,
} from "/chat-controller.js";
import { UserAccountLogin } from "./UserAccountLogin";
import { TenantManagement } from "./TenantManagement";
import { AccountSecurity } from "./AccountSecurity";
import { parseEmailReply, isExecutionPreface, mailComposeLinks } from "./email-reply";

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
    <UiStatusBadge status={status} className={`run-badge status-${status.toLowerCase()}`}>
      {status === "COMPLETED" ? (
        <Check size={12} />
      ) : active({ id: "", status }) ? (
        <LoaderCircle size={12} className="spin" />
      ) : (
        <span className="badge-dot" />
      )}
      {labels[status] || "等待更新"}
    </UiStatusBadge>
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
    try { await navigator.clipboard.writeText(text); return; }
    catch { /* Embedded browsers may expose Clipboard API but deny writes. */ }
  }
  // IP HTTP pages have no Clipboard API; retain a user-gesture copy fallback.
  const element = document.createElement("textarea");
  element.value = text;
  element.readOnly = true;
  element.style.cssText = "position:fixed;top:0;left:0;width:1px;height:1px;opacity:0;pointer-events:none;font-size:16px";
  const previous = document.activeElement as HTMLElement | null;
  document.body.append(element);
  element.focus();
  element.select();
  element.setSelectionRange(0, text.length);
  try {
    if (!document.execCommand("copy")) throw new Error("复制失败");
  } finally {
    element.remove();
    previous?.focus();
  }
}

function DownloadReply({ text }: { text: string }) {
  return <UiButton intent="ghost" type="button" className="text-action" aria-label="下载回复 Markdown" onClick={() => {
    const url = URL.createObjectURL(new Blob([text], {type: "text/markdown;charset=utf-8"}));
    const link = document.createElement("a");
    link.href = url; link.download = "agent-response.md";
    document.body.append(link); link.click(); link.remove();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  }}>下载 Markdown</UiButton>;
}

function CopyReply({ text, label = "复制回复", caption = "复制", compact = false }: { text: string; label?: string; caption?: string; compact?: boolean }) {
  const [result, setResult] = useState("");
  useEffect(() => {
    if (result) {
      const timer = setTimeout(() => setResult(""), 2200);
      return () => clearTimeout(timer);
    }
  }, [result]);
  return (
    <UiButton intent="secondary"
      type="button"
      className={`text-action${compact ? " compact-copy" : ""}`}
      aria-label={label}
      title={label}
      onClick={() =>
        copyText(text)
          .then(() => setResult("已复制"))
          .catch(() => setResult("复制失败，请手动选择"))
      }
    >
      {result === "已复制" ? <Check size={14} /> : <Copy size={14} />}
      <span aria-live="polite" className={compact && !result.startsWith("复制失败") ? "visually-hidden" : undefined}>{result || caption}</span>
    </UiButton>
  );
}

function ComposeEmail({ subject, body }: { subject: string; body: string }) {
  const links=mailComposeLinks(subject,body);
  const [copied,setCopied]=useState(false),[error,setError]=useState("");
  useEffect(()=>{setCopied(false);setError("");},[subject,body]);
  return <div className="mail-compose">
    <GmailDraft subject={subject} body={body} />
    <details className="mail-compose-alternatives"><summary>其他发送方式</summary>
    <div className="mail-compose-options">
      <DownloadReply text={`Subject: ${subject}\n\n${body}`} />
      <div className="mail-compose-links">
        <a href={links.mailto}>打开本地邮件应用</a>
      </div>
      <details className="mail-compose-fallback"><summary>复制正文备用</summary>
        <UiButton intent="ghost" type="button" className="text-action" onClick={()=>{copyText(body).then(()=>{setCopied(true);setError("");}).catch(()=>setError("复制失败，请使用上方正文复制按钮或手动选择正文。"));}}>{copied?"正文已复制":"复制完整正文"}</UiButton>
      </details>
      {error && <WorkspaceState role="alert">{error}</WorkspaceState>}
    </div>
    </details>
  </div>;
}

function ReplyCopy() {
  const copied=useAuiState(state=>state.message.isCopied);
  return <ActionBarPrimitive.Copy asChild copiedDuration={2000}><UiButton intent="ghost" type="button" className="text-action" aria-label="复制回复">{copied?<Check size={14}/>:<Copy size={14}/>}<span>{copied?"已复制":"复制"}</span></UiButton></ActionBarPrimitive.Copy>;
}
function CodeHeader({language,code}:CodeHeaderProps){return <div className="aui-code-header"><span>{language||"text"}</span><CopyReply text={code} label="复制代码" caption="复制代码"/></div>;}
function MarkdownText() {
  return (
    <MarkdownTextPrimitive
      className="markdown"
      smooth={false}
      skipHtml
      components={{
        CodeHeader,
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
  const connection = useSyncExternalStore(controller.subscribe, controller.getSnapshot);
  const waitingForConnection = active(run) && !connection.ready;
  const text = run.text || run.partial_text || "";
  const email = run.status === "COMPLETED" ? parseEmailReply(text) : null;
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
          {waitingForConnection ? <span className="badge">等待恢复连接</span> : <Badge status={run.status} />}
        </div>
        {email ? (
          <>
            <WorkspaceSection className="email-reply" aria-label="邮件内容">
              <div className="email-subject"><span>主题</span><strong>{email.subject}</strong><CopyReply text={email.subject} label="复制邮件主题" compact /></div>
              <div className="email-body-heading"><span>正文</span><CopyReply text={email.body} label="复制邮件正文" compact /></div>
              <pre className="email-body">{email.body}</pre>
            </WorkspaceSection>
            {email.preface && !isExecutionPreface(email.preface) && <details className="reply-preface"><summary>贡献报告与补充说明</summary><p>{email.preface}</p></details>}
          </>
        ) : text ? (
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
                {waitingForConnection ? "连接恢复后核对执行状态；未确认消息仍保留" : "正在整理思路"}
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
        <RoutingFlow controller={controller} run={run} ready={connection.ready} />
        <ActionBarPrimitive.Root className="message-actions" autohide="not-last" hideWhenRunning={false}>
          {text && (email ? <CopyReply text={email.text} label="复制整封邮件" caption="复制邮件"/> : <ReplyCopy/>)}
          {text && !email && run.status === "COMPLETED" && <DownloadReply text={text} />}
          {email && <ComposeEmail subject={email.subject} body={email.body} />}
          {run.error&&<section className="task-error-reason" aria-label="失败原因"><h3>失败原因</h3><p>{run.error}</p></section>}
          {(run.text||run.partial_text)&&<details className="task-result-preview"><summary>{run.status==='COMPLETED'?'执行结果':'当前输出'}</summary><pre>{(run.text||run.partial_text||'').slice(0,6000)}</pre>{(run.text||run.partial_text||'').length>6000&&<p>此处展示前 6000 字，完整结果见对话消息。</p>}</details>}
          {retryable.has(run.status) && (
            <UiButton intent="ghost"
              className="text-action retry-action"
              type="button"
              onMouseDown={(event) => event.preventDefault()}
              onClick={() =>
                controller.retryRun(run.id).catch(ignoreReportedError)
              }
            >
              <RotateCcw size={14} />
              重新执行（新任务）
            </UiButton>
          )}
        </ActionBarPrimitive.Root>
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
  collapsed,
  workspace,
  navigateWorkspace,
}: {
  snapshot: ChatSnapshot;
  open: boolean;
  close: () => void;
  selectRun: (run: ChatRun) => void;
  selectedRunId?: string;
  narrow: boolean;
  collapsed:boolean;
  workspace:string;
  navigateWorkspace:(id:string)=>void;
}) {
  const controller = useController();
  const runs = snapshot.state?.runs || [];
  const [newAgent, setNewAgent] = useState("");
  const [historySearch,setHistorySearch]=useState("");
  useEffect(() => {
    if (newAgent && !snapshot.agents.some(agent => agent.id === newAgent)) setNewAgent("");
  }, [newAgent, snapshot.agents]);
  const busy = snapshot.switching || snapshot.stopped || snapshot.recording ||
    snapshot.recordingStarting || snapshot.authPrompt || !snapshot.sessionId;
  return (
    <div className="chat-sidebar-extra">
        {narrow&&<UiButton intent="ghost" aria-label="关闭对话列表" onClick={close}><X size={16}/>关闭</UiButton>}

        <UiButton intent="secondary"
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
        </UiButton>
        <details className="agent-picker"><summary>Agent · {snapshot.agents.find(agent=>agent.id===newAgent)?.name||"自动选择"}</summary>
          <label htmlFor="new-conversation-agent">新对话使用的 Agent</label>
          <div>
            <UiSelect id="new-conversation-agent" value={newAgent} disabled={busy} onChange={event => setNewAgent(event.target.value)}>
              <option value="">自动选择</option>
              {snapshot.agents.map(agent => <option key={agent.id} value={agent.id}>{agent.name}</option>)}
            </UiSelect>
            <UiButton intent="ghost" type="button" className="icon-button" aria-label="刷新 Agent 列表" disabled={busy} onClick={() => controller.refreshAgents().catch(ignoreReportedError)}><RotateCcw size={14} /></UiButton>
          </div>
          <span>当前：{snapshot.agents.find(agent => agent.id === snapshot.agentId)?.name || snapshot.agentId}</span>
        </details>
        <div className="chat-history-search"><UiInput type="search" aria-label="搜索对话" placeholder="搜索对话" value={historySearch} onChange={e=>setHistorySearch(e.target.value)}/></div>
        <div className="sidebar-middle">
          <WorkspaceSection className="saved-conversations" aria-labelledby="conversations-label">
            <div className="sidebar-section-label" id="conversations-label">
              最近对话 <span>{snapshot.conversations.length}</span>
              {snapshot.historyEnabled && <UiButton intent="secondary" type="button" disabled={snapshot.historySyncing || busy} onClick={() => controller.syncConversations().catch(ignoreReportedError)}>{snapshot.historySyncing ? '同步中…' : '同步历史'}</UiButton>}
            </div>
            {snapshot.historyError && <WorkspaceState role="status">{snapshot.historyError}</WorkspaceState>}
            <nav className="conversation-list" aria-label="保存的对话">
              {snapshot.conversations.filter(conversation=>conversation.title.toLocaleLowerCase().includes(historySearch.toLocaleLowerCase())).map((conversation) => {
                const generating = conversation.status === "RUNNING" || conversation.status === "CREATED";
                return (
                  <div className={`conversation-row${conversation.active ? " active" : ""}`} key={conversation.id}>
                    <UiButton intent="ghost"
                      type="button"
                      className="conversation-select text-action"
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
                    </UiButton>
                    <UiButton intent="ghost"
                      type="button"
                      className="conversation-rename icon-button"
                      aria-label={`重命名对话 ${conversation.title}`}
                      title="重命名对话"
                      disabled={busy}
                      onClick={async () => {
                        const title = await promptText("对话名称（最多 80 字）", conversation.title);
                        if (title !== null) controller.renameConversation(conversation.id, title).catch(ignoreReportedError);
                      }}
                    >
                      <Pencil size={14} />
                    </UiButton>
                  </div>
                );
              })}
            </nav>
            {snapshot.historyEnabled && snapshot.hasMoreConversations && <UiButton intent="secondary" type="button" disabled={snapshot.historySyncing || busy} onClick={() => controller.syncConversations(true).catch(ignoreReportedError)}>加载更多对话</UiButton>}
          </WorkspaceSection>
          <WorkspaceSection className="current-tasks" aria-label="当前对话执行记录">
            <details className="chat-run-history"><summary>当前对话执行记录</summary><nav className="task-history" aria-label="当前会话的任务记录">
              {runs.length ? (
                [...runs].reverse().map((run) => (
                  <UiButton intent="ghost"
                    key={run.id}
                    className="task-history-item text-action"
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
                  </UiButton>
                ))
              ) : (
                <div className="history-empty">
                  <span className="history-empty-icon"><MessageSquare size={17} strokeWidth={1.5} /></span>
                  <p>从第一条消息开始<span>任务会随对话自动记录</span></p>
                </div>
              )}
            </nav></details>
          </WorkspaceSection>
        </div>

    </div>
  );
}

function ClientAlerts({ snapshot }: { snapshot: ChatSnapshot }) {
  const controller = useController();
  return (
    <div id="client-alerts" className="client-alerts">
      {snapshot.errors.map((error) => (
        <Alert role="alert" type="error" className="client-alert" key={error.id}
          content={<>{error.message}{snapshot.config.capability_gaps_enabled && error.capabilityGap && <CapabilityGapButton controller={controller} gap={error.capabilityGap}/>}</>}
          action={<UiButton intent="ghost" type="button" className="icon-button" aria-label="关闭提示" onClick={() => controller.dismissError(error.id)}><X size={14}/></UiButton>}/>

      ))}
      {snapshot.stopped && (
        <div className="client-alert">
          <RotateCcw size={17} />
          <p>
            当前页面的连接已停止，已保存的消息仍保留。确认其他标签页已关闭后，可以刷新重连。
          </p>
          <UiButton intent="ghost" className="text-action" onClick={() => location.reload()}>
            刷新页面重连
          </UiButton>
        </div>
      )}
    </div>
  );
}

function Login({ visible, cancellable, creating, accountGate = false, onRestoringChange }: { onRestoringChange?: (restoring: boolean) => void; visible: boolean; cancellable: boolean; creating: boolean; accountGate?: boolean }) {
  const controller = useController();
  const snapshot = useSyncExternalStore(controller.subscribe,controller.getSnapshot);
  const [token, setToken] = useState("");
  useEffect(() => {
    if (!visible) setToken("");
  }, [visible]);
  if(snapshot.config.user_login?.enabled)return <UserAccountLogin controller={controller} snapshot={snapshot} visible={visible} cancellable={cancellable} creating={creating} accountGate={accountGate} onRestoringChange={onRestoringChange} />;
  return (
    <WorkspaceForm
      id="identity-login"
      className="login-panel workspace-auth-form"
      hidden={!visible}
      onSubmit={(event) => {
        event.preventDefault();
        const current = token;
        setToken("");
        controller.login(current).catch(ignoreReportedError);
      }}
    >
      <div className="login-content">
        <WorkspacePageHeader compact={!accountGate} level={accountGate?1:2} title={accountGate ? "登录 Stream Agent" : "验证身份后继续"} description={accountGate ? "使用登录系统签发的访问令牌。" : "输入当前账户的新令牌；切换用户请先退出登录。"}/>
        <label htmlFor="identity-token">访问令牌</label>
        <div className="login-input-row">
          <UiInput
            id="identity-token"
            type="password"
            value={token}
            onChange={(event) => setToken(event.target.value)}
            autoComplete="off"
            placeholder="访问令牌"
            required
          />
          <UiButton type="submit" intent="primary" className="primary-button">
            {accountGate ? "登录" : "连接"} <ArrowRight size={14} />
          </UiButton>
          {cancellable && <UiButton intent="ghost" type="button" id="cancel-identity" className="text-action" onMouseDown={(event) => event.preventDefault()} onClick={() => controller.cancelLogin().catch(ignoreReportedError)}>{creating ? "取消新建" : "取消认证"}</UiButton>}
        </div>
      </div>
    </WorkspaceForm>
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
    <WorkspaceSection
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
      <UiTextarea
        id="rejected-text"
        aria-label="修正被拒绝的文字"
        hidden={!editable}
        maxLength={4000}
        value={text}
        onChange={(event) => setText(event.target.value)}
      />
      <div className="rejection-actions">
        <UiButton intent="secondary"
          id="correct-rejected"
          hidden={!editable}
          disabled={!snapshot.canResolveRejected}
          onClick={() =>
            controller.resolveRejected(text).catch(ignoreReportedError)
          }
        >
          修正后发送
        </UiButton>
        <UiButton intent="secondary"
          id="discard-rejected"
          disabled={!snapshot.canDiscardRejected}
          onClick={() =>
            controller.resolveRejected().catch(ignoreReportedError)
          }
        >
          丢弃这条被拒绝的命令
        </UiButton>
        <UiButton intent="secondary"
          id="refresh-identity"
          type="button"
          onMouseDown={(event) => event.preventDefault()}
          hidden={!(snapshot.authRequired && rejection?.kind === "permission" && rejection?.code !== "agent_disabled")}
          onClick={() =>
            controller
              .retryPending({ refreshIdentity: true })
              .catch(ignoreReportedError)
          }
        >
          重新登录以更新权限
        </UiButton>
      </div>
    </WorkspaceSection>
  );
}

function ConversationTaskActivity({runs,onSelect}:{runs:readonly ChatRun[];onSelect:(run:ChatRun)=>void}) {
  const [expanded,setExpanded]=useState(false);
  if(!runs.length)return null;
  const running=runs.filter(active),failed=runs.filter(run=>retryable.has(run.status));
  const completed=runs.filter(run=>run.status==='COMPLETED');
  const ordered=[...runs].reverse();
  return <section className="conversation-task-activity" aria-label="当前对话任务进度">
    <div className="task-activity-heading">
      <UiButton intent="ghost" type="button" aria-expanded={expanded} aria-controls="conversation-task-list" onClick={()=>setExpanded(value=>!value)}>
        <Activity size={14}/><strong>任务进度</strong>
        <span>{running.length?`${running.length} 项进行中`:`${runs.length} 项任务`}</span>
        {failed.length>0&&<span className="task-attention">{failed.length} 项需关注</span>}
        {completed.length>0&&<span>{completed.length} 项已完成</span>}
        <ChevronRight size={14} style={{transform:expanded?'rotate(90deg)':undefined}}/>
      </UiButton>
      <UiButton intent="ghost" type="button" onClick={()=>onSelect(running.at(-1)||failed.at(-1)||ordered[0])}>查看详情</UiButton>
    </div>
    {expanded&&<div id="conversation-task-list" className="conversation-task-list">{ordered.map(run=><UiButton key={run.id} intent="ghost" type="button" className="task-activity-row" onClick={()=>onSelect(run)}>
      <span className="task-activity-title">{run.input||'语音任务'}</span><Badge status={run.status}/><ChevronRight size={14}/>
    </UiButton>)}</div>}
  </section>;
}

function Details({
  snapshot,
  run,
  close,
  navigationBlocked,
  onSelect,
}: {
  snapshot: ChatSnapshot;
  run?: ChatRun;
  close: () => void;
  navigationBlocked: boolean;
  onSelect:(run:ChatRun)=>void;
}) {
  const controller = useController();
  const runs = snapshot.state?.runs || [];
  const emailPreface = run?.status === "COMPLETED" ? parseEmailReply(run.text || "")?.preface : undefined;
  return (
    <aside className="details-panel" aria-label="任务概览" inert={navigationBlocked}>
      <div className="details-heading">
        <span>
          <Activity size={15} />
          任务概览
        </span>
        <UiButton intent="ghost"
          className="icon-button"
          aria-label="关闭任务概览"
          onClick={close}
        >
          <X size={16} />
        </UiButton>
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
      {runs.length>1&&<nav className="detail-task-picker" aria-label="切换查看任务">{[...runs].reverse().map(item=><UiButton key={item.id} intent="ghost" type="button" aria-pressed={item.id===run?.id} onClick={()=>onSelect(item)}><span>{item.input||'语音任务'}</span><Badge status={item.status}/></UiButton>)}</nav>}
      {run ? (
        <WorkspaceSection className="selected-task">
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
          {emailPreface && isExecutionPreface(emailPreface) && (
            <details className="task-execution-notes"><summary>执行记录</summary><p>{emailPreface}</p></details>
          )}
          <RunInsights
            controller={controller}
            run={run}
            ready={snapshot.ready}
            mode={snapshot.config.mode}
          />
        </WorkspaceSection>
      ) : (
        <WorkspaceSection className="details-empty">
          <MessageSquare size={26} strokeWidth={1.2} />
          <h2>每一次进展，都有记录</h2>
          <p>发送第一条消息后，在这里查看任务的执行状态。</p>
        </WorkspaceSection>
      )}
      <div className="details-bottom">
        <ShieldCheck size={16} />
        <p>已接受的任务在连接中断后继续执行；重连后补回已保存的输出。</p>
      </div>
    </aside>
  );
}

export function App({controllerFactory=createUiController,createController,onRestart}:{controllerFactory?:typeof createChatController;createController?:()=>ChatController;onRestart?:()=>void}={}) {
  const [generation, setGeneration] = useState(0);
  return <AccountWorkspace controllerFactory={createController??controllerFactory} key={generation} restart={onRestart??(() => setGeneration(current => current + 1))} />;
}

function AccountWorkspace({ restart,controllerFactory }: { restart: () => void;controllerFactory:typeof createChatController }) {
  const [controller] = useState(controllerFactory);
  const snapshot = useSyncExternalStore(
    controller.subscribe,
    controller.getSnapshot,
  );
  useEffect(() => controller.attach(), [controller]);
  useEffect(()=>{if(snapshot.account && !snapshot.accountLocked && new URLSearchParams(location.search).get("after_login")==="mail")location.replace("/settings/mail");},[snapshot.account,snapshot.accountLocked]);
  useEffect(() => {
    // pagehide fences the old writer. A BFCache restoration needs a fresh
    // controller and authenticated store; never revive the stopped writer.
    const restored = (event: PageTransitionEvent) => { if (event.persisted) restart(); };
    window.addEventListener("pageshow", restored);
    return () => window.removeEventListener("pageshow", restored);
  }, [restart]);
  useEffect(() => {
    if (!snapshot.accountLoggedOut) return;
    let current = true;
    controller.logoutAccount({broadcast:false}).then(() => {
      if (current) restart();
    }).catch(ignoreReportedError);
    return () => { current = false; };
  }, [controller, snapshot.accountLoggedOut]);
  const drafts = useRef(new Map<string, string>());
  const [recoveryKey,setRecoveryKey]=useState(0);
  useEffect(()=>{
    const id=new URLSearchParams(location.search).get("recoveryGap");
    if(!id||!snapshot.account||snapshot.switching||!snapshot.sessionId)return;
    let active=true;
    void controller.accountGapRecovery(id).then(async gap=>{
      if(!active)return;
      const session=gap.sessionId||snapshot.sessionId!;
      if(gap.requirementText&&!drafts.current.get(session))drafts.current.set(session,gap.requirementText);
      if(gap.sessionId&&gap.sessionId!==snapshot.sessionId)await controller.switchConversation(gap.sessionId);
      if(active){setRecoveryKey(key=>key+1);history.replaceState(null,"",location.pathname);}
    }).catch(()=>{if(active)history.replaceState(null,"",location.pathname);});
    return ()=>{active=false;};
  },[controller,snapshot.accountEpoch,snapshot.sessionId,snapshot.switching]);

  const draftAccount = useRef<string | undefined>(undefined);
  const accountKey = snapshot.account?.accountKey || (snapshot.authRequired ? "locked" : "anonymous");
  if (draftAccount.current !== accountKey) {
    drafts.current.clear();
    draftAccount.current = accountKey;
  }
  return (
    <ControllerContext.Provider value={controller}>
      {snapshot.accountLocked ? <AccountGate snapshot={snapshot} restart={restart} /> : <ConversationWorkspace key={`${snapshot.accountEpoch}:${snapshot.sessionId || "initial"}:${recoveryKey}`} controller={controller} snapshot={snapshot} drafts={drafts.current} />}
    </ControllerContext.Provider>
  );
}

function AccountGate({ snapshot, restart }: { snapshot: ChatSnapshot; restart: () => void }) {
  const controller=useController();
  const [restoring,setRestoring]=useState(Boolean(snapshot.config.user_login?.enabled));
  const checking=restoring && !snapshot.stopped && !snapshot.logoutError && !snapshot.logoutPending;
  return <main id="account-gate" className="account-gate workspace-auth-layout" aria-label={checking ? "恢复工作空间" : "账户登录"}>
    <WorkspaceBrand/>
    <div className="workspace-auth-slot">
    {checking && <div className="account-restore" role="status"><LoaderCircle size={18} className="spin" /><span>正在恢复工作空间…</span></div>}
    <section className="workspace-auth-content" hidden={checking} aria-label="登录工作空间">
      <Login visible={snapshot.authPrompt} cancellable={false} creating={false} accountGate onRestoringChange={setRestoring} />
      {snapshot.logoutPending && <WorkspaceState role="status" kind="loading">正在退出服务器登录会话…</WorkspaceState>}
      {snapshot.logoutError && <WorkspaceState role="alert"><p>{snapshot.logoutError}</p><UiButton intent="secondary" id="retry-server-logout" disabled={snapshot.logoutPending} onClick={()=>controller.retryLogout().then(restart).catch(ignoreReportedError)}>重试服务器退出</UiButton></WorkspaceState>}
      {!snapshot.authPrompt && !snapshot.stopped && <WorkspaceState id="status" className="account-gate-status" role="status"><LoaderCircle size={15} className="spin" />{snapshot.status}</WorkspaceState>}
      <ClientAlerts snapshot={snapshot} />
      <details className="workspace-auth-help"><summary>登录与会话说明</summary><p>验证成功前不会打开本地会话历史。退出登录不会删除已保存的对话。{snapshot.config.user_login?.enabled ? '账号登录退出后会撤销该登录会话，并取消由它接受的活动任务。' : '已接受的任务继续执行。'}</p></details>
    </section>
    </div>
    <a className="workspace-auth-footer" href="/admin/" target="_blank" rel="noopener noreferrer">管理后台<ArrowRight size={13} /></a>
  </main>;
}

// A runtime owns a message repository; remount it when selecting another session.
function ConversationWorkspace({ controller, snapshot, drafts }: {
  controller: ChatController;
  snapshot: ChatSnapshot;
  drafts: Map<string, string>;
}) {
  const [workspace,setWorkspace]=useState(()=>new URLSearchParams(location.search).get("workspace")==="tasks"?"tasks":"conversation");
  useEffect(()=>{const restore=()=>setWorkspace(new URLSearchParams(location.search).get("workspace")==="tasks"?"tasks":"conversation");window.addEventListener("popstate",restore);return()=>window.removeEventListener("popstate",restore);},[]);
  function navigateWorkspace(id:string){const url=new URL(location.href);if(id==="tasks")url.searchParams.set("workspace","tasks");else url.searchParams.delete("workspace");history.pushState(null,"",url);setWorkspace(id);}
  const draftKey = snapshot.sessionId || "initial";
  const [draft, updateDraft] = useState(() => drafts.get(draftKey) || snapshot.routingDraft || "");
  const setDraft = (value: string | ((current: string) => string)) => {
    const next = typeof value === "function" ? value(drafts.get(draftKey) || "") : value;
    drafts.set(draftKey, next);
    updateDraft(next);
  };
  const activeSubmit=useRef(false), transferred=useRef<string|null>(null);
  useEffect(()=>{
    if(snapshot.routingDraft!=null){transferred.current=snapshot.routingDraft;setDraft(snapshot.routingDraft);}
    else if(transferred.current!=null){const accepted=transferred.current;transferred.current=null;setDraft(current=>current===accepted?"":current);}
  },[snapshot.routingDraft]);
  const [submitting, setSubmitting] = useState(false);
  const [sidebarOpen, setSidebarOpen] = useState(false);
  const [sidebarCollapsed,setSidebarCollapsed]=useState(false);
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
    const navigation = document.getElementById("conversation-history-panel");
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
    await controller.submitRoutedText(text);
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
  useEffect(()=>{runtime.thread.composer.setText(draft);},[runtime,draft]);
  const selectedRun = runs.find((run) => run.id === selected) || runs.at(-1);
  const choose = (text: string) => {
    setDraft(text);
    inputRef.current?.focus();
  };
  const submit = async () => {
    if (activeSubmit.current || snapshot.routingSubmitting || submitting || snapshot.switching || snapshot.stopped || !snapshot.sessionId || (snapshot.config.account_channels && !snapshot.ready && snapshot.connectionEpoch==null)) return;
    activeSubmit.current=true;
    const text = draft;
    setSubmitting(true);
    try {
      await sendText(text);
      setDraft((current) => (current === text ? "" : current));
    } catch {
      /* The controller publishes the actionable error. Keep the draft. */
    } finally {
      activeSubmit.current=false;setSubmitting(false);
      inputRef.current?.focus();
    }
  };
  return (
      <AssistantRuntimeProvider runtime={runtime}>
        <ConversationPage active={workspace} onNavigate={navigateWorkspace}
          navigation={<Sidebar
            snapshot={snapshot}
            workspace={workspace}
            navigateWorkspace={navigateWorkspace}
            open={sidebarOpen}
            close={closeSidebar}
            selectedRunId={selectedRun?.id}
            narrow={narrow}
            collapsed={sidebarCollapsed}
            selectRun={(run) => {
              setSelected(run.id);
              setDetailsOpen(true);
              requestAnimationFrame(() =>
                document
                  .getElementById(`run-${run.id}`)
                  ?.scrollIntoView({ behavior: "smooth", block: "center" }),
              );
            }}
          />}
          header={<header className="topbar">
            <div className="conversation-header-left"><UiButton intent="ghost" className="icon-button mobile-menu" aria-label={narrow?"打开对话列表":sidebarCollapsed?"展开对话列表":"收起对话列表"} aria-controls="conversation-history-panel" aria-expanded={narrow?sidebarOpen:!sidebarCollapsed} onClick={()=>narrow?setSidebarOpen(true):setSidebarCollapsed(value=>!value)}><PanelLeft size={18}/></UiButton></div>
            <div className="conversation-title-block"><strong title={snapshot.conversations.find(item=>item.active)?.title}>{workspace==="tasks"?"我的任务":snapshot.conversations.find(item=>item.active)?.title||"新对话"}</strong><span>{snapshot.agents.find(agent=>agent.id===snapshot.agentId)?.name||"Stream Agent"}</span></div>
            <div className="topbar-actions"><span className="chat-header-status" data-ready={snapshot.ready}><span className={`connection-dot${snapshot.ready?" online":""}`}/><span id="status" role="status">{snapshot.status}</span></span><UiButton intent="secondary" className={`icon-button${detailsOpen?" selected":""}`} aria-label="切换任务概览" aria-expanded={detailsOpen} onClick={()=>setDetailsOpen(value=>!value)}><PanelRight size={18}/></UiButton></div>
          </header>}
          content={workspace==="tasks"?<div className="workspace-task-content">{snapshot.historyEnabled?<PersonalTasks controller={controller} mode="page" onExit={()=>navigateWorkspace("conversation")}/>:<WorkspaceSection className="personal-tasks personal-tasks-page" title={<> 我的任务 </>}><p>当前部署未启用账号任务历史。当前对话的执行记录仍可从侧栏查看。</p></WorkspaceSection>}</div>:undefined}
          sidebarCollapsed={sidebarCollapsed}
          hasMessages={runs.length>0}
          empty={<ConversationWelcome/>}
          blocked={narrow && sidebarOpen}
          historyLoader={snapshot.historyEnabled && snapshot.hasMoreMessages ? <UiButton intent="secondary" type="button" disabled={snapshot.switching} onClick={()=>controller.loadOlderMessages().catch(ignoreReportedError)}>加载更早消息</UiButton>:null}
          notifications={<ClientAlerts snapshot={snapshot}/>}
          composer={<><ConversationTaskActivity runs={runs} onSelect={run=>{setSelected(run.id);setDetailsOpen(true);}}/>                <Login visible={snapshot.authPrompt} cancellable={snapshot.authCancellable} creating={snapshot.switching} />
                {!snapshot.ready && !snapshot.authPrompt && !snapshot.switching && Boolean(snapshot.state?.pending.length) && (
                  <div className="recovery-button" role="status">
                    消息尚未确认送达，正在等待连接恢复。不会重复创建任务。
                    <UiButton intent="secondary" type="button" onClick={() => controller.connect().catch(ignoreReportedError)}>重试连接</UiButton>
                  </div>
                )}
                <RejectedCommand snapshot={snapshot} />
                {snapshot.connectionBlocked && (
                  <UiButton
                    id="reconnect-session"
                    intent="secondary" className="recovery-button"
                    onClick={() =>
                      controller.connect().catch(ignoreReportedError)
                    }
                  >
                    <RotateCcw size={14} />
                    {snapshot.config.account_channels ? "重试连接" : snapshot.historyEnabled ? "在此设备继续" : "重新连接或登录"}
                  </UiButton>
                )}
                <UiButton
                  id="retry-pending"
                  intent="secondary" className="recovery-button"
                  hidden={!(snapshot.state?.pending.length && snapshot.halted)}
                  onClick={() =>
                    controller.retryPending().catch(ignoreReportedError)
                  }
                >
                  <RotateCcw size={14} />
                  重试未确认命令
                </UiButton>
                
                <ComposerPrimitive.Root
                  compact
                  id="chat"
                  className="composer"
                  onSubmit={(event) => {
                    event.preventDefault();
                    void submit();
                  }}
                >
                  <ComposerPrimitive.Input asChild
                    submitMode="none"
                    autoFocus={false}
                    minRows={1}
                    maxRows={6}
                    ref={inputRef}
                    id="text"
                    aria-label="输入消息"
                    maxLength={4000}
                    placeholder="发消息，或描述你想完成的任务"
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
                  ><UiTextarea rows={2}/></ComposerPrimitive.Input>
                  <div className="composer-bottom"><div className="composer-tools composer-utilities">
                  <details className="voice-options" open={snapshot.recording || undefined}>
                    <summary><Mic size={14} />{snapshot.recording ? "正在录音" : "语音"}</summary>
                    <div className="voice-options-content">
                    <UiButton intent="secondary" type="button"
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
                    </UiButton>
                    <UiButton intent="ghost" type="button"
                      id="enable-audio"
                      className="text-action"
                      aria-label="启用语音播放"
                      onClick={() =>
                        controller.enablePlayback().catch(ignoreReportedError)
                      }
                    >
                      <AudioLines size={14} />
                      {snapshot.playbackEnabled ? "语音已启用" : "语音播放"}
                    </UiButton>

                      {!snapshot.canRecord && <p className="recording-support">录音需要 HTTPS 或本机地址。</p>}
                    </div>
                  </details>
                  {(runs.some(active) || snapshot.recording || snapshot.playbackEnabled || Boolean(snapshot.state?.audio_pending.length)) && (
                    <UiButton intent="ghost" type="button"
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
                    </UiButton>
                  )}
                  <details className="connection-details">
                    <summary>连接详情</summary>
                    <div className="connection-details-content">
                <p id="pending" className={`delivery-status${!snapshot.state?.pending.length && !snapshot.state?.audio_pending.length ? " is-idle" : ""}`}>
                  <span>
                    本地未确认命令 {snapshot.state?.pending.length || 0}
                  </span>
                  <span>已恢复事件 {snapshot.state?.cursor || 0}</span>
                  <span>
                    待播放片段 {snapshot.state?.audio_pending.length || 0}
                  </span>
                </p>
                      <a href="/third-party-notices.txt" target="_blank" rel="noopener noreferrer">开源许可</a>
                    </div>
                  </details>
                </div>
                    <div>
                      <span className="character-count">
                        {draft.length ? `${draft.length} / 4000` : "Enter 发送"}
                      </span>
                      <UiButton
                        id="send"
                        intent="primary"
                        className="send-button"
                        type="submit"
                        disabled={snapshot.routingSubmitting || submitting || snapshot.switching || snapshot.stopped || !snapshot.sessionId || (Boolean(snapshot.config.account_channels) && !snapshot.ready && snapshot.connectionEpoch==null)}
                        aria-label="发送消息"
                      >
                        <ArrowUp size={20} />
                      </UiButton>
                    </div>
                  </div>
                </ComposerPrimitive.Root>
                </>}
          details={detailsOpen ? <Details snapshot={snapshot} run={selectedRun} onSelect={run=>setSelected(run.id)} navigationBlocked={narrow&&sidebarOpen} close={()=>setDetailsOpen(false)}/>:null}
        ><ThreadPrimitive.Messages>
                    {({ message }) =>
                      message.role === "user" ? (
                        <UserMessage />
                      ) : (
                        <AssistantMessage />
                      )
                    }
                  </ThreadPrimitive.Messages></ConversationPage>
      </AssistantRuntimeProvider>
  );
}
