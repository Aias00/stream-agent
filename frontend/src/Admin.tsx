import {PlatformAccessAdmin} from './PlatformAccessAdmin';
import {logoutUnified,accountLoginHref} from './unified-session';
import {confirmAction} from './confirm-actions';
import {WorkspaceFieldGroup, WorkspaceRecord} from './WorkspaceContent';
import {WorkspaceForm, WorkspaceList, WorkspacePage, WorkspaceSection, WorkspaceState, WorkspaceToolbar} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {WorkspaceBrand,WorkspaceNavigation,WorkspaceShell} from "./WorkspaceShell";
import {adminSection} from "./workspace-modules";
import {AdminTenantScope,useAdminTenant} from "./AdminTenantScope";
import {UiButton,UiInput,UiTextarea} from "./ui";
import { AgentPresetCatalog } from "./AgentPresetCatalog";
import { AgentProviderBinding } from "./AgentProviderBinding";
import {
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
  type FormEvent,
  type ReactNode,
} from "react";
import {
  MessageSquare,
  Moon,
  Settings,
  Sun,
  UserRoundCog,
  UserRoundKey,
  ArrowLeft,
  ArrowRight,
  Bot,
  Check,
  ChevronLeft,
  ChevronRight,
  CircleHelp,
  Gauge,
  KeyRound,
  LoaderCircle,
  LogOut,
  Plus,
  RefreshCw,
  Save,
  ScrollText,
  ShieldCheck,
  SlidersHorizontal,
  Users,
  Waves,
} from "./icons";
import {
  agentTools,
  modelToolNames,
  AdminApiError,
  adminError,
  createAdminApi,
  loginAdmin,
  tenantPath,
  userPath,
  type AdminApi,
  type AdminSession,
  type AgentConfiguration,
  type AgentValidation,
  type ProcessorCatalog,
  type AuditEntry,
  type Overview,
  type Page,
  type Quota,
  type Tenant,
  type TenantUser,
  type TenantResources,
  type UserPolicy,
} from "./admin-api";
import {Alert,Button,Result,Spin} from "@arco-design/web-react";
import {platformAllowed,useBrowserSession,refreshBrowserSession,clearBrowserSession} from "./browser-session";
import "./admin.css";

import { AgentAclEditor } from "./AgentAclEditor";
import { AgentToolsEditor } from "./AgentToolsEditor";
import { useResource } from "./admin-resource";
import { OrganizationAdmin } from "./OrganizationAdmin";
import { AccountAdmin } from "./AccountAdmin";
import type {GapConfiguration} from "./CapabilityGapProcessing";
import { CapabilityGapRecords } from "./CapabilityGapRecords";
import { AlertRecords } from "./AlertRecords";
import { ExecutionMonitor } from "./WorkBench";
import { IncidentBoard } from "./IncidentBoard";
import { SchedulesBoard } from "./SchedulesBoard";
import { ChatRoutingSettings } from "./ChatRoutingSettings";
import { IntegrationsAdmin } from "./IntegrationsAdmin";
import { ProcessorPlanEditor } from "./ProcessorPlanEditor";
import { onlyDisablesAgent, processorAvailable, processorKey } from "./processor-plan";
import { canonicalWorkspaceUrl } from "./workspace-modules";

type Tab = "monitor" | "incidents" | "schedules" | "capability-gaps" | "alerts" | "integrations" | "agent" | "organization" | "accounts" | "users" | "quota" | "audit";
const navigation = [
  {id:"monitor" as const,label:"执行监控",subtitle:"持续事项与执行追踪"},
  {id:"incidents" as const,label:"问题处理",subtitle:"问题记录与人工处理"},
  {id:"schedules" as const,label:"周期任务",subtitle:"周期配置与运行记录"},
  {id:"agent" as const,label:"Agent 定义",subtitle:"指令、工具、模型与角色路由"},
  {id:"capability-gaps" as const,label:"能力需求",subtitle:"需求记录与待处理数"},
  {id:"alerts" as const,label:"告警与自愈记录",subtitle:"人工关注与自动处理留痕"},
  {id:"integrations" as const,label:"应用接入",subtitle:"API Key 与能力授权"},
  { id: "organization" as const, label: "组织与权限组", subtitle: "成员与角色授权" },
  { id: "accounts" as const, label: "登录账号", subtitle: "内置账号与凭据" },
  {
    id: "users" as const,
    label: "用户权限",
    subtitle: "租户与访问策略",
  },
  {
    id: "quota" as const,
    label: "资源与配额",
    subtitle: "并发与 Token 预算",
  },
  {
    id: "audit" as const,
    label: "操作审计",
    subtitle: "配置变更记录",
  },
];

function date(value: string | number | undefined) {
  if (!value) return "尚无记录";
  const result = new Date(value);
  return Number.isNaN(result.getTime())
    ? "—"
    : result.toLocaleString("zh-CN", { hour12: false });
}

function Notice({
  children,
  tone = "info",
}: {
  children: ReactNode;
  tone?: "info" | "error" | "success";
}) {
  return <Alert className="admin-notice" type={tone} role={tone==='error'?'alert':'status'} content={children}/>;
}

function Busy({ children = "正在加载…" }: { children?: ReactNode }) {
  return <div className="admin-loading" role="status"><Spin/>{children}</div>;
}

function Field({
  label,
  hint,
  children,
}: {
  label: string;
  hint?: string;
  children: ReactNode;
}) {
  return (
    <label className="admin-field">
      <span className="admin-field-label">{label}</span>
      {children}
      {hint && <span className="admin-field-hint">{hint}</span>}
    </label>
  );
}

function Card({
  title,
  eyebrow,
  description,
  children,
  className = "",
}: {
  title: string;
  eyebrow?: string;
  description?: string;
  children: ReactNode;
  className?: string;
}) {
  return (
    <WorkspaceSection className={className} title={title} description={description}>
      {children}
    </WorkspaceSection>
  );
}

function Pager({
  offset,
  hasMore,
  busy,
  onChange,
}: {
  offset: number;
  hasMore: boolean;
  busy: boolean;
  onChange: (n: number) => void;
}) {
  return (
    <div className="admin-pager">
      <span>第 {Math.floor(offset / 50) + 1} 页</span>
      <UiButton intent="secondary"
        className="admin-button subtle"
        disabled={busy || offset === 0}
        onClick={() => onChange(Math.max(0, offset - 50))}
      >
        <ChevronLeft size={15} />
        上一页
      </UiButton>
      <UiButton intent="secondary"
        className="admin-button subtle"
        disabled={busy || !hasMore}
        onClick={() => onChange(offset + 50)}
      >
        下一页
        <ChevronRight size={15} />
      </UiButton>
    </div>
  );
}

function AuthenticationNote({ enabled }: { enabled: boolean }) {
  return !enabled ? (
    <Notice>
      当前部署未启用用户身份认证。用户权限、禁用和配额暂不可修改；请先配置 JWT
      身份认证并重启服务。Agent 配置仍可正常使用。
    </Notice>
  ) : null;
}

function ResourceError({
  error,
  reload,
}: {
  error: unknown;
  reload: () => void;
}) {
  return (
    <div className="admin-resource-error">
      <Notice tone="error">{adminError(error)}</Notice>
      <UiButton intent="secondary" className="admin-button secondary" onClick={reload}>
        <RefreshCw size={15} />
        重新加载
      </UiButton>
    </div>
  );
}

export function AgentEditor({
  api,
  overview,
  agentId,
  creation,
  onSaved,
}: {
  api: AdminApi;
  overview: Overview;
  agentId: string;
  creation?: AgentConfiguration;
  onSaved: (configuration: AgentConfiguration) => void;
}) {
  const resource = useResource<AgentConfiguration>(
    api,
    creation ? null : `/agents/${encodeURIComponent(agentId)}`,
  );
  const [form, setForm] = useState<AgentConfiguration | null>(creation || null);
  const [baseline, setBaseline] = useState<AgentConfiguration | null>(null);
  const processors = useResource<ProcessorCatalog>(api, "/execution-processors");
  const [processorError, setProcessorError] = useState<string | null>(null);
  const [editorVersion, setEditorVersion] = useState(0);
  const [saving, setSaving] = useState(false);
  const [savePhase, setSavePhase] = useState("正在保存…");
  const [saveDetail, setSaveDetail] = useState("");
  const [blocked, setBlocked] = useState<"conflict" | "unknown" | null>(null);
  const submitLock = useRef(false);
  const active = useRef(true);
  const attempted = useRef<AgentConfiguration | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [saved, setSaved] = useState(false);
  const limits = useResource<Record<string, number>>(api, "/agents/limits");
  const [requirements, setRequirements] = useState("");
  const [assisting, setAssisting] = useState(false);
  const [suggestion, setSuggestion] = useState<{configuration: AgentConfiguration; summary: string; source: string} | null>(null);
  const formRef = useRef(form); formRef.current = form;
  async function suggest() {
    if (!form || assisting || saving || blocked) return;
    const source = JSON.stringify(form); setAssisting(true); setError(null); setSuggestion(null);
    try {
      const draft = await api<{configuration: AgentConfiguration; summary: string}>("/agents/assist", {method:"POST",body:JSON.stringify({requirements,configuration:form,creation:Boolean(creation)})});
      if (!active.current || source !== JSON.stringify(formRef.current)) return;
      if ((!creation && draft.configuration.id !== form.id) || draft.configuration.revision !== form.revision) throw new Error("AI 草稿版本不匹配");
      setForm(draft.configuration);setSaved(false);setProcessorError(null);setEditorVersion(v=>v+1);setSaveDetail("");setSuggestion({...draft,source:JSON.stringify(draft.configuration)});
    } catch (failure) { if(active.current){setError(null);setSaveDetail(failure instanceof AdminApiError && failure.status===503?"AI 配置助手未启用或未配置真实模型，请联系部署管理员；仍可手动编辑。":failure instanceof AdminApiError && failure.status===502?"AI 未返回有效配置，请调整描述后重试；当前配置未改变。":adminError(failure));} }
    finally { if(active.current)setAssisting(false); }
  }
  useEffect(() => { active.current = true; return () => { active.current = false; }; }, []);
  useEffect(() => {
    if (resource.data) {
      setForm(resource.data);
      setBaseline(resource.data);
      setError(null);
      setSaveDetail("");
      setBlocked(null);
      setProcessorError(null);
      setEditorVersion(value => value + 1);
      setSaved(false);
    }
  }, [resource.data]);
  const update = <K extends keyof AgentConfiguration>(
    key: K,
    value: AgentConfiguration[K],
  ) => {
    setForm((current) => (current ? { ...current, [key]: value } : current));
    setSaved(false);
  };
  async function save(event: FormEvent) {
    event.preventDefault();
    if (!form || submitLock.current || blocked) return;
    submitLock.current = true;
    setSaving(true);
    setSavePhase("正在保存…");
    setError(null);
    setSaveDetail("");
    setSaved(false);
    const draft = {...form, tools: agentTools(form), allowedTools: undefined};
    const needsPreflight = true;
    let mutationStarted = false;
    try {
      if (processorError) { setSaveDetail(processorError); return; }
      if (draft.processors && !onlyDisablesAgent(draft, creation ? null : baseline)) {
        if (processors.busy || processors.error || !processors.data) {
          setSaveDetail("请先成功读取处理器目录再保存。原配置与草稿仍保留；也可仅停用 Agent。"); return;
        }
        const missing = draft.processors.bindings.filter(binding => !processorAvailable(binding, processors.data?.items ?? []));
        if (missing.length) {
          setSaveDetail(`以下处理器版本不可用：${missing.map(processorKey).join("、")}。请显式删除，或仅关闭“接收新任务”；其他修改暂不能保存。`); return;
        }
      }
      if (needsPreflight) {
        setSavePhase("正在预检处理器…");
        const checked = await api<AgentValidation>("/agents/validate", { method: "POST", body: JSON.stringify(draft) });
        if (!active.current) return;
        const count = draft.processors?.bindings.length ?? 0;
        if (checked.agentId !== draft.id || checked.revision !== draft.revision || checked.processorCount !== count
          || (count ? !/^[a-f0-9]{64}$/.test(checked.processorPlanSha256 ?? "") : checked.processorPlanSha256 !== null)) {
          setSaveDetail("服务端预检结果与当前草稿不一致，未提交保存。请核对服务状态后重试。"); return;
        }
      }
      setSavePhase("正在保存…");
      mutationStarted = true; attempted.current = draft;
      const updated = await api<AgentConfiguration>(
        creation ? "/agents" : `/agents/${encodeURIComponent(agentId)}`,
        {
          method: creation ? "POST" : "PUT",
          body: JSON.stringify(draft),
        },
      );
      if (!active.current) return;
      if (updated.id !== draft.id || !Number.isSafeInteger(updated.revision) || updated.revision <= draft.revision)
        throw new Error("unconfirmed agent mutation");
      setForm(updated);
      setBaseline(updated);
      setProcessorError(null);
      setEditorVersion(value => value + 1);
      setSaved(true);
      onSaved(updated);
    } catch (reason) {
      if (!active.current) return;
      setError(reason);
      if (reason instanceof AdminApiError && reason.status === 409 && !creation) setBlocked("conflict");
      else if (mutationStarted && (!(reason instanceof AdminApiError) || reason.status >= 500 || reason.status === 408)) {
        setBlocked("unknown");
        setSaveDetail("保存结果尚未确认。草稿已保留；请读取服务端配置并核对，避免重复提交。");
      } else if (!mutationStarted && needsPreflight) setSaveDetail(`处理器预检未通过，草稿已保留。${adminError(reason)}`);
    } finally {
      submitLock.current = false;
      if (active.current) setSaving(false);
    }
  }
  async function checkCreation() {
    if (!attempted.current || submitLock.current) return;
    if (!await confirmAction("核对创建结果会读取服务端配置；如已创建，将打开已保存配置。当前草稿可能被替换，确定继续？")) return;
    submitLock.current = true; setSaving(true);
    try {
      const result = await api<AgentConfiguration>(`/agents/${encodeURIComponent(attempted.current.id)}`);
      if (!active.current) return;
      setForm(result); setBaseline(result); setBlocked(null); setError(null); setSaveDetail(""); onSaved(result);
    } catch (reason) {
      if (!active.current) return;
      setError(reason); setSaveDetail("尚未确认创建结果，草稿仍保留。请稍后再次核对；当前不会重复提交创建请求。");
    } finally { submitLock.current = false; if (active.current) setSaving(false); }
  }
  if (resource.busy) return <Busy />;
  if (resource.error)
    return <ResourceError error={resource.error} reload={resource.reload} />;
  if (!form) return null;
  const numeric = (
    key: keyof AgentConfiguration,
    label: string,
    min: number,
    max: number,
    hint?: string,
  ) => (
    <Field label={label} hint={hint}>
      <UiInput
        name={key}
        type="number"
        min={min}
        max={max}
        step={1}
        required
        value={form[key] as number}
        onChange={(event) => update(key, event.target.valueAsNumber)}
      />
    </Field>
  );
  return (
    <WorkspaceForm onSubmit={save} className="admin-form" aria-label="Agent 配置">
      <WorkspaceFieldGroup className="admin-agent-fields" disabled={saving}>
      <Card title="AI 辅助配置" description="描述业务目标，AI 自动填写名称、ID、指令、工具与预算；填写完成后检查并保存。不会自动创建或发布。">
        <Field label="你希望助手做什么？" hint="例如：只查询订单，回答简短，不执行退款。请勿输入密钥或用户隐私。">
          <UiTextarea aria-label="你希望助手做什么？" value={requirements} maxLength={4000} rows={3} onChange={event=>setRequirements(event.target.value)} />
        </Field>
        <UiButton intent="secondary" type="button" className="admin-button secondary" disabled={!requirements.trim() || assisting || Boolean(blocked)} onClick={suggest}>{assisting?"正在生成草稿…":"AI 填写表单"}</UiButton>
        {suggestion && <Notice tone="success">{suggestion.summary} 你可以继续手动修改，点击“保存配置”才会创建或更新。</Notice>}
      </Card>
      <Card
        title={creation ? "创建新的 Agent" : form.name}
        eyebrow="AGENT PROFILE"
        description="定义助手的身份、指令和执行边界。保存后，新开始执行的任务使用新配置。"
      >
        <div className="admin-agent-id-field">
          <Field
            label="Agent ID"
            hint={
              creation
                ? "创建后不可修改。使用英文字母、数字、下划线或短横线。"
                : "会话创建时绑定此 ID，已有会话不会因切换 Agent 而改变。"
            }
          >
            <UiInput
              name="id"
              required
              maxLength={64}
              pattern="[A-Za-z0-9_-]{1,64}"
              value={form.id}
              disabled={!creation || saving}
              placeholder="例如 research-assistant"
              onChange={(event) => update("id", event.target.value)}
            />
          </Field>
        </div>
        <div className="admin-profile-fields">
          <Field label="Agent 名称（选填）" hint="留空时使用 Agent ID，可随时修改展示名称。">
            <UiInput
              name="name"
              maxLength={100}
              placeholder={form.id || "默认使用 Agent ID"}
              value={form.name}
              onChange={(event) => update("name", event.target.value)}
            />
          </Field>
          <label className="admin-toggle-row">
            <span>
              <strong>接收新任务</strong>
              <small>关闭后暂停接受新的执行请求</small>
            </span>
            <UiInput
              type="checkbox"
              role="switch"
              name="enabled"
              checked={form.enabled}
              onChange={(event) => update("enabled", event.target.checked)}
            />
          </label>
        </div>
        <Field
          label="系统指令"
          hint="作为全局指令加入上下文。避免在此填入密钥或其他部署凭据。"
        >
          <UiTextarea
            name="systemPrompt"
            rows={7}
            maxLength={8000}
            value={form.systemPrompt}
            placeholder="例如：你是团队的技术助手，回答前先核实相关资料…"
            onChange={(event) => update("systemPrompt", event.target.value)}
          />
        </Field>
        <div className="admin-inline-meta">
          <span>版本 {form.revision}</span>
          <span>上次更新：{date(form.updatedAt)}</span>
        </div>
      </Card>

      <Card title="模型配置" description="选择助手使用的 Provider 和模型。保存后用于新执行；已有会话或能力的冻结绑定可能优先。">
        <AgentProviderBinding api={api} value={form.providerBindingId??form.modelBindingId} onChange={value=>{update("providerBindingId",value);update("modelBindingId",null);}} />
        {!(form.providerBindingId??form.modelBindingId)&&<section aria-label="继承的平台默认模型"><p className="admin-footnote">当前助手继承以下平台默认配置。这里只反映配置状态，不代表实时连通性检测结果。</p>        <dl className="admin-definition">
          <div>
            <dt>运行模式</dt>
            <dd>
              {overview.provider.mode === "fake"
                ? "模拟模式 · fake"
                : overview.provider.mode}
            </dd>
          </div>
          <div>
            <dt>对话模型</dt>
            <dd>{overview.provider.chatModel || "未配置"}</dd>
          </div>
          <div>
            <dt>API Key</dt>
            <dd>{overview.provider.apiKeyConfigured ? "已配置" : "未配置"}</dd>
          </div>
          <div>
            <dt>语音输出</dt>
            <dd>{overview.provider.ttsEnabled ? "已启用" : "已关闭"}</dd>
          </div>
        </dl>
</section>}
      </Card>
      <Card
        title="工具选择"
        description="选择助手可调用的工具，随底部“保存配置”提交；不自动授予资源访问权限。"
      >
        {!overview.deploymentTools.enabled && (
          <Notice>
            当前部署已关闭模型工具执行；这不影响单独授权的适配器工具。
          </Notice>
        )}
        <AgentToolsEditor api={api} value={agentTools(form)} fallback={overview.deploymentTools.allowed} onChange={tools=>{setForm(previous=>previous?{...previous,tools,allowedTools:undefined}:previous);setSaved(false);}} />
        <p className="admin-footnote">
          模型写入型工具：
          {overview.deploymentTools.allowWrites
            ? "部署已允许，仍受用户权限限制"
            : "部署已禁止"}
          。工具结果校验和用户权限检查始终生效。
        </p>
      </Card>


      {!creation&&<Card title="访问授权" description="独立读取和保存，不随底部“保存配置”提交。空授权列表表示拒绝访问。"><AgentAclEditor key={agentId} api={api} agentId={agentId}/></Card>}
      <section className="admin-advanced-static" aria-label="高级设置"><h3>高级设置</h3>

      <Card title="助手与平台限制" description="统一编辑上下文、Token 和工具预算。参考上限仅取助手配置与已读取部署上限的较小值，不包含租户配额、用户权限和执行处理器的进一步约束。">
        {Boolean(limits.error)&&<Notice>平台上限读取失败，参考上限暂不可确认。<UiButton intent="secondary" type="button" onClick={limits.reload}>重新读取</UiButton></Notice>}
        <div className="agent-limit-scroll"><table className="agent-limit-table"><thead><tr><th scope="col">配置项</th><th scope="col">助手配置</th><th scope="col">平台上限</th><th scope="col">参考上限</th></tr></thead><tbody>{([
          ["contextMaxCharacters","上下文字符上限",4000,64000],
          ["historyTurns","保留历史轮数",0,10],
          ["ragTopK","RAG 召回条数",1,10],
          ["maxInputTokens","单次输入 Token",64,1000000],
          ["maxOutputTokens","单次输出 Token",1,Math.min(128000,form.maxRunTokens)],
          ["maxRunTokens","任务总 Token",form.maxOutputTokens,10000000],
          ["maxToolCalls","模型循环工具调用次数",1,256],
          ["maxToolRetries","模型工具重试次数",0,5],
        ] as const).map(([key,label,min,max])=>{const cap=limits.data?.[key];const known=typeof cap==="number"&&Number.isFinite(cap);return <tr key={key}><th scope="row">{label}</th><td>{numeric(key,label,min,max)}</td><td>{known?cap: key==="historyTurns"?"未提供":"暂未读取"}</td><td>{known?Math.min(Number(form[key]),cap):"—"}</td></tr>;})}</tbody></table></div>
        <p className="admin-footnote">历史轮数 0 表示不带历史；RAG 条数控制每次检索数量，检索资料与历史仍受上下文总量限制。表中修改随底部“保存配置”提交。</p>
        <UiButton intent="secondary" type="button" disabled={!limits.data} onClick={async()=>{if(limits.data&&await confirmAction("将预算恢复为部署默认值，保留名称、指令、模型、工具和权限？")){const defaults=limits.data;setForm(previous=>{if(!previous)return previous;const next={...previous};for(const key of ["contextMaxCharacters","ragTopK","maxInputTokens","maxOutputTokens","maxRunTokens","maxToolCalls","maxToolRetries"] as const){if(typeof defaults[key]==="number"&&Number.isFinite(defaults[key]))next[key]=defaults[key];}return next;});setSaved(false);}}}>使用部署默认预算</UiButton>
      </Card>
      <Card title="执行处理器" description="选择部署中已启用的规则。这些规则可能进一步限制上方预算、模型输出和工具调用；保存前会预检配置。">
        <ProcessorPlanEditor key={editorVersion} value={form.processors} catalog={processors.data?.items ?? []}
          loading={processors.busy} catalogError={Boolean(processors.error)} disabled={saving}
          onChange={plan => update("processors", plan)} onInvalid={setProcessorError} reload={processors.reload} />
      </Card>
      
      </section>
      </WorkspaceFieldGroup>
      <div className="admin-save-bar">
        {error || saveDetail ? (
          <Notice tone="error">
            {saveDetail || (creation && error instanceof AdminApiError && error.status === 409
              ? "这个 Agent ID 已存在，请更换 ID 后创建。你的配置仍保留。"
              : adminError(error))}
          </Notice>
        ) : saved ? (
          <div><Notice tone="success">Agent 配置已保存。</Notice><p className="admin-footnote">已有能力版本保持冻结；需要更新业务接入时，请在“应用接入”发布新的能力版本。</p></div>
        ) : (
          <span className="admin-muted">
            此处保存基本信息、模型、工具选择、预算和处理器；不包含上方独立保存的访问授权。
          </span>
        )}
        <div className="admin-save-actions">
          {!creation && blocked && (
              <UiButton intent="secondary"
                type="button"
                className="admin-button secondary"
                disabled={saving}
                onClick={async () => {
                  if (
                    await confirmAction("重新加载会替换尚未保存的修改，确定继续？")
                  )
                    resource.reload();
                }}
              >
                重新加载配置
              </UiButton>
            )}
          {creation && blocked === "unknown" && <UiButton intent="secondary" type="button" className="admin-button secondary" disabled={saving} onClick={checkCreation}>核对创建结果</UiButton>}
          <UiButton intent="primary"
            id="admin-agent-save"
            className="admin-button primary"
            disabled={saving || Boolean(blocked)}
          >
            {saving ? (
              <LoaderCircle size={16} className="spin" />
            ) : (
              <Save size={16} />
            )}
            {saving ? savePhase : "保存配置"}
          </UiButton>
        </div>
      </div>
    </WorkspaceForm>
  );
}

export function AgentSettings({
  api,
  overview,
  gap,
  onGapConfigured,
}: {
  api: AdminApi;
  overview: Overview;
  gap?:GapConfiguration;
  onGapConfigured?:(agent:AgentConfiguration)=>void;
}) {
  const resource = useResource<{ items: AgentConfiguration[] }>(api, "/agents");
  const presets = useResource<{items:import("./AgentPresetCatalog").Preset[]}>(api,"/agent-presets");
  const [selected, setSelected] = useState(gap?.agentId||"default");
  const [creation, setCreation] = useState<AgentConfiguration>();
  const [message, setMessage] = useState("");
  const gapInitialized=useRef(false);
  useEffect(()=>{
    const seed=resource.data?.items.find(a=>a.id==="default")||resource.data?.items[0];
    if(!gap||gap.agentId||!seed||gapInitialized.current)return;
    gapInitialized.current=true;
    setCreation({...seed,id:"",name:gap.capability.slice(0,60),systemPrompt:gap.capability,revision:0,updatedAt:0,
      enabled:true,tools:gap.tools.map(name=>({ref:`${name}@1`})),allowedTools:undefined,
      modelBindingId:null,providerBindingId:gap.modelBindingId==="@deployment"?null:gap.modelBindingId});
  },[resource.data,gap]);
  if (resource.busy) return <Busy>正在读取 Agent 目录…</Busy>;
  if (resource.error)
    return <ResourceError error={resource.error} reload={resource.reload} />;
  const items = resource.data?.items || [];
  const seed = items.find((agent) => agent.id === "default") || items[0];
  function startCreation() {
    if (!seed) return;
    setCreation({
      ...seed,
      id: "",
      name: "",
      systemPrompt: "",
      revision: 0,
      updatedAt: 0,
      enabled: true,
      tools: [],
      allowedTools: undefined,
    });
    setMessage("");
  }
  function saved(configuration: AgentConfiguration) {
    onGapConfigured?.(configuration);
    resource.setData((current) => ({
      items: [
        ...(current?.items || []).filter(
          (agent) => agent.id !== configuration.id,
        ),
        configuration,
      ],
    }));
    if (creation) {
      setCreation(undefined);
      setSelected(configuration.id);
      setMessage(`Agent「${configuration.name}」已创建。`);
    }
  }
  return (
    <div className="admin-form">


      <div className="admin-agent-master-detail">
      <aside className="admin-agent-master" aria-label="Agent 列表">
      <Card
        title="助手列表"
        eyebrow="AGENT DIRECTORY"
        description="已创建的助手与未创建的模板统一展示。模板需保存配置后才能使用。"
      >
        <div className="admin-agent-directory">
          {items.map((agent) => (
            <UiButton intent="secondary"
              type="button"
              key={agent.id}
              data-admin-agent-id={agent.id}
              aria-pressed={!creation && selected === agent.id}
              className={`admin-agent-card${!creation && selected === agent.id ? " selected" : ""}`}
              onClick={async () => {
                if (
                  creation &&
                  !await confirmAction("离开将丢弃尚未创建的 Agent 配置，确定继续？")
                )
                  return;
                setCreation(undefined);
                setSelected(agent.id);
                setMessage("");
              }}
            >
              <span className="admin-agent-symbol">
                <Bot size={21} />
              </span>
              <span className="admin-agent-card-text">
                <strong>{agent.name}</strong>
                <code>{agent.id}</code>
                <small>
                  {agentTools(agent).length} 个工具
                </small>
              </span>
              <span
                className={`admin-status-pill${agent.enabled ? "" : " danger"}`}
              >
                {agent.enabled ? "已启用" : "已暂停"}
              </span>
            </UiButton>
          ))}
          {presets.data?.items.filter(preset=>!items.some(agent=>agent.id===preset.id)).map(preset=><UiButton intent="secondary" type="button" key={preset.id} data-agent-template-id={preset.id} aria-pressed={creation?.id===preset.id} className={`admin-agent-card${creation?.id===preset.id?" selected":""}`} onClick={async()=>{if(creation&&!await confirmAction("放弃尚未保存的助手配置？"))return;setCreation({...preset.configuration});setMessage("模板尚未创建。检查右侧配置并保存后才会成为可用助手。");}}><span className="admin-agent-symbol"><Bot size={21}/></span><span className="admin-agent-card-text"><strong>{preset.name}</strong><code>{preset.id}</code><small>从模板创建 · 尚未启用</small></span><span className="admin-status-pill">模板</span></UiButton>)}
        </div>
        {presets.error!=null&&<Notice>助手模板暂时无法读取，已创建的助手仍可使用。</Notice>}
        <WorkspaceToolbar className="admin-row-actions">
          <UiButton intent="secondary"
            type="button"
            id="admin-new-agent"
            className="admin-button secondary"
            disabled={!seed || !!creation}
            onClick={startCreation}
          >
            <Plus size={16} />
            新建 Agent
          </UiButton>
          {creation && (
            <UiButton intent="secondary"
              type="button"
              className="admin-button subtle"
              onClick={async () => {
                if (await confirmAction("放弃尚未保存的新 Agent？"))
                  setCreation(undefined);
              }}
            >
              取消新建
            </UiButton>
          )}
        </WorkspaceToolbar>
      </Card>
      </aside>
      <section className="admin-agent-detail-pane" aria-label="Agent 详情">
      {message && <Notice tone="success">{message}</Notice>}
      {(creation || items.some((agent) => agent.id === selected)) && (
        <AgentEditor
          key={creation ? "new-agent-"+creation.id : selected}
          api={api}
          overview={overview}
          agentId={selected}
          creation={creation}
          onSaved={saved}
        />
      )}
      </section>
      </div>
    </div>
  );
}

function TenantChooser({
  api,
  value,
  onChange,
}: {
  api: AdminApi;
  value: string;
  onChange: (value: string) => void;
}) {
  const [offset, setOffset] = useState(0);
  const [includeService,setIncludeService]=useState(false);
  const resource = useResource<Page<Tenant>>(
    api,
    `/tenants?limit=50&offset=${offset}&scope=${includeService?"all":"interactive"}`,
  );
  const [input, setInput] = useState(value);
  const [advanced,setAdvanced]=useState(false);
  const only=offset===0 && !resource.busy && !resource.error && resource.data?.hasMore===false && resource.data.items.length===1?resource.data.items[0]:null;
  useEffect(()=>{if(only && !value)onChange(only.tenantId);},[only?.tenantId,value,onChange]);
  useEffect(() => setInput(value), [value]);
  if(only && (!value || value===only.tenantId) && !advanced)return <div className="admin-tenant-current"><span>当前空间：{only.tenantId==="local"?"个人空间":only.tenantId}</span><UiButton type="button" intent="ghost" onClick={()=>setAdvanced(true)}>管理其他空间</UiButton></div>;

  return (
    <div className="admin-tenant-chooser">
      <label className="admin-check"><UiInput type="checkbox" checked={includeService} onChange={e=>{setIncludeService(e.target.checked);setOffset(0);}}/>显示应用与系统资源租户</label>
      <WorkspaceForm
        onSubmit={(event) => {
          event.preventDefault();
          if (input.trim()) onChange(input.trim());
        }}
        className="admin-id-form"
      >
        <Field label="租户 ID">
          <UiInput
            name="tenantId"
            aria-label="租户 ID"
            value={input}
            maxLength={120}
            required
            placeholder="选择租户，或输入 ID"
            onChange={(event) => setInput(event.target.value)}
          />
        </Field>
        <UiButton intent="secondary" className="admin-button secondary">
          打开
          <ArrowRight size={15} />
        </UiButton>
      </WorkspaceForm>
      {resource.busy ? (
        <Busy>正在读取租户…</Busy>
      ) : resource.error ? (
        <ResourceError error={resource.error} reload={resource.reload} />
      ) : (
        <>
          <div className="admin-tenant-chips">
            {resource.data?.items.length ? (
              resource.data.items.map((tenant) => (
                <UiButton intent="secondary"
                  key={tenant.tenantId}
                  type="button"
                  aria-pressed={value === tenant.tenantId}
                  className={`admin-tenant-chip${value === tenant.tenantId ? " selected" : ""}`}
                  onClick={() => onChange(tenant.tenantId)}
                >
                  <span>{tenant.tenantId}</span>
                  <small>
                    {tenant.userCount} 位用户 · {tenant.activeRuns} 个活跃任务
                  </small>
                </UiButton>
              ))
            ) : (
              <p className="admin-muted">
                还没有已记录的租户，可输入租户 ID 进行配置。
              </p>
            )}
          </div>
          <Pager
            offset={offset}
            busy={resource.busy}
            hasMore={resource.data?.hasMore || false}
            onChange={setOffset}
          />
        </>
      )}
    </div>
  );
}

function UserEditor({
  api,
  tenant,
  userId,
  user,
  overview,
  onSaved,
}: {
  api: AdminApi;
  tenant: string;
  userId: string;
  user?: TenantUser;
  overview: Overview;
  onSaved: () => void;
}) {
  const resource = useResource<UserPolicy>(
    api,
    `${userPath(tenant, userId)}/permissions`,
  );
  const agents = useResource<{ items: AgentConfiguration[] }>(api, "/agents");
  const [permissions, setPermissions] = useState<string[]>([]);
  const [allowedAgents, setAllowedAgents] = useState<string[] | null>(null);
  const [blocked, setBlocked] = useState(user?.blocked || false);
  const [policy, setPolicy] = useState<UserPolicy | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const [success, setSuccess] = useState("");
  const [confirmBlock, setConfirmBlock] = useState(false);
  useEffect(() => {
    if (resource.data) {
      setPolicy(resource.data);
      setPermissions(
        resource.data.permissions ?? user?.observedPermissions ?? [],
      );
      setAllowedAgents(resource.data.allowedAgents ?? null);
      setError(null);
      setSuccess("");
    }
  }, [resource.data]);
  useEffect(() => {
    if (user) setBlocked(user.blocked);
  }, [user?.blocked]);
  async function save(event: FormEvent) {
    event.preventDefault();
    if (!policy || busy) return;
    setBusy(true);
    setError(null);
    setSuccess("");
    try {
      const result = await api<UserPolicy>(
        `${userPath(tenant, userId)}/permissions`,
        {
          method: "PUT",
          body: JSON.stringify({
            revision: policy.revision,
            permissions,
            allowedAgents,
          }),
        },
      );
      setPolicy(result);
      setPermissions(result.permissions ?? []);
      setAllowedAgents(result.allowedAgents ?? null);
      setSuccess("用户权限已保存。后续请求按新策略校验。");
      onSaved();
    } catch (reason) {
      setError(reason);
    } finally {
      setBusy(false);
    }
  }
  async function block(blocked: boolean) {
    setBusy(true);
    setError(null);
    setSuccess("");
    try {
      await api(`${userPath(tenant, userId)}/blocked`, {
        method: "PUT",
        body: JSON.stringify({ blocked }),
      });
      setSuccess(blocked ? "用户已禁用。" : "用户已恢复。");
      setBlocked(blocked);
      setConfirmBlock(false);
      onSaved();
    } catch (reason) {
      setError(reason);
    } finally {
      setBusy(false);
    }
  }
  if (resource.busy) return <Busy>正在读取用户策略…</Busy>;
  if (resource.error)
    return <ResourceError error={resource.error} reload={resource.reload} />;
  return (
    <Card
      title={user?.displayName || userId}
      eyebrow="USER POLICY"
      description={`用户 ID：${userId}`}
    >
      <Notice>
        有效权限是身份令牌（JWT）权限与此处策略的交集。勾选权限不会扩大身份提供方授予的权限。
      </Notice>
      <WorkspaceForm onSubmit={save}>
        <div className="admin-policy-status">
          {policy?.permissions === null ? (
            <span className="admin-status-pill">继承 JWT 权限</span>
          ) : (
            <span className="admin-status-pill">自定义权限上限</span>
          )}
          <span className="admin-muted">版本 {policy?.revision ?? 0}</span>
          {blocked && <span className="admin-status-pill danger">已禁用</span>}
        </div>
        <WorkspaceFieldGroup
          className="admin-permissions"
          disabled={!overview.authenticationEnabled || busy}
        >
          <legend className="admin-sr-only">用户权限上限</legend>
          {overview.permissions.map((permission) => (
            <label className="admin-check" key={permission.id}>
              <UiInput
                type="checkbox"
                name="permissions"
                value={permission.id}
                checked={permissions.includes(permission.id)}
                onChange={(event) => {
                  setPermissions((current) =>
                    event.target.checked
                      ? [...current, permission.id]
                      : current.filter((value) => value !== permission.id),
                  );
                  setSuccess("");
                }}
              />
              <span>
                <strong>{permission.label}</strong>
                <small>{permission.description}</small>
                <code>{permission.id}</code>
              </span>
            </label>
          ))}
        </WorkspaceFieldGroup>
        {policy?.permissions === null && (
          <p className="admin-footnote">
            保存后会改为自定义上限。未勾选任何权限会拒绝该用户所有受管操作。当前版本不提供恢复继承入口。
          </p>
        )}
        <div className="admin-agent-access">
          <WorkspacePageHeader compact level={3} title={<> 允许访问的 Agent </>}/>
          <p className="admin-footnote">
            此处只限制可使用的 Agent，不改变 JWT
            授予的操作权限。已经创建的会话仍绑定原
            Agent，后续请求继续接受权限校验。
          </p>
          <label className="admin-check">
            <UiInput
              type="checkbox"
              name="allAgents"
              checked={allowedAgents === null}
              disabled={!overview.authenticationEnabled || busy}
              onChange={(event) => {
                setAllowedAgents(event.target.checked ? null : []);
                setSuccess("");
              }}
            />
            <span>
              <strong>全部 Agent</strong>
              <small>包括以后创建的 Agent</small>
            </span>
          </label>
          {agents.busy ? (
            <Busy>正在读取 Agent 目录…</Busy>
          ) : agents.error ? (
            <ResourceError error={agents.error} reload={agents.reload} />
          ) : (
            <WorkspaceFieldGroup
              className="admin-permissions"
              disabled={
                !overview.authenticationEnabled ||
                busy ||
                allowedAgents === null
              }
            >
              <legend className="admin-sr-only">允许的 Agent</legend>
              {agents.data?.items.map((agent) => (
                <label className="admin-check" key={agent.id}>
                  <UiInput
                    type="checkbox"
                    name="allowedAgents"
                    value={agent.id}
                    checked={
                      allowedAgents === null || allowedAgents.includes(agent.id)
                    }
                    onChange={(event) => {
                      setAllowedAgents((current) =>
                        event.target.checked
                          ? [...(current || []), agent.id]
                          : (current || []).filter((id) => id !== agent.id),
                      );
                      setSuccess("");
                    }}
                  />
                  <span>
                    <strong>{agent.name}</strong>
                    <small>
                      {agent.id}
                      {!agent.enabled && " · 已暂停"}
                    </small>
                  </span>
                </label>
              ))}
            </WorkspaceFieldGroup>
          )}
          {allowedAgents?.length === 0 && (
            <p className="admin-footnote">
              尚未选择 Agent，保存后该用户将无法使用任何 Agent。
            </p>
          )}
        </div>
        <WorkspaceToolbar className="admin-row-actions">
          <UiButton intent="primary"
            id="admin-user-save"
            className="admin-button primary"
            disabled={!overview.authenticationEnabled || busy}
          >
            {busy ? (
              <LoaderCircle size={15} className="spin" />
            ) : (
              <Save size={15} />
            )}
            保存权限
          </UiButton>
          <UiButton intent="secondary"
            type="button"
            className={`admin-button ${blocked ? "secondary" : "danger"}`}
            disabled={!overview.authenticationEnabled || busy}
            onClick={() =>
              blocked ? void block(false) : setConfirmBlock(true)
            }
          >
            {blocked ? "恢复用户" : "禁用用户"}
          </UiButton>
        </WorkspaceToolbar>
      </WorkspaceForm>
      {confirmBlock && (
        <div className="admin-confirm" role="group" aria-label="确认禁用用户">
          <p>确认禁用用户「{userId}」？该用户的后续请求将被拒绝。</p>
          <div>
            <UiButton intent="danger"
              className="admin-button danger"
              disabled={busy}
              onClick={() => void block(true)}
            >
              确认禁用
            </UiButton>
            <UiButton intent="secondary"
              className="admin-button secondary"
              disabled={busy}
              onClick={() => setConfirmBlock(false)}
            >
              取消
            </UiButton>
          </div>
        </div>
      )}
      {error != null && (
        <div className="admin-result">
          <Notice tone="error">{adminError(error)}</Notice>
          {error instanceof AdminApiError && error.status === 409 && (
            <UiButton intent="secondary"
              className="admin-button secondary"
              onClick={async () => {
                if (
                  await confirmAction("重新加载将替换尚未保存的权限选择，确定继续？")
                )
                  resource.reload();
              }}
            >
              重新加载策略
            </UiButton>
          )}
        </div>
      )}
      {success && (
        <div className="admin-result">
          <Notice tone="success">{success}</Notice>
        </div>
      )}
    </Card>
  );
}

function TenantUsers({
  api,
  tenant,
  overview,
}: {
  api: AdminApi;
  tenant: string;
  overview: Overview;
}) {
  const [offset, setOffset] = useState(0);
  const resource = useResource<Page<TenantUser>>(
    api,
    `${tenantPath(tenant)}/users?limit=50&offset=${offset}`,
  );
  const [selected, setSelected] = useState("");
  const [input, setInput] = useState("");
  return (
    <>
      <Card
        title="租户用户"
        description="选择已有用户，或通过用户 ID 预先设置访问策略。"
      >
        <WorkspaceForm
          className="admin-id-form"
          onSubmit={(event) => {
            event.preventDefault();
            if (input.trim()) setSelected(input.trim());
          }}
        >
          <Field label="用户 ID">
            <UiInput
              name="userId"
              aria-label="用户 ID"
              value={input}
              maxLength={120}
              required
              placeholder="输入用户 ID"
              onChange={(event) => setInput(event.target.value)}
            />
          </Field>
          <UiButton intent="secondary" className="admin-button secondary">
            查看权限
            <ArrowRight size={15} />
          </UiButton>
        </WorkspaceForm>
        {resource.busy ? (
          <Busy />
        ) : resource.error ? (
          <ResourceError error={resource.error} reload={resource.reload} />
        ) : (
          <>
            <div className="admin-user-list">
              {resource.data?.items.length ? (
                resource.data.items.map((user) => (
                  <UiButton intent="secondary"
                    type="button"
                    key={user.userId}
                    aria-pressed={selected === user.userId}
                    className={`admin-user-row${selected === user.userId ? " selected" : ""}`}
                    onClick={async () => {
                      setSelected(user.userId);
                      setInput(user.userId);
                    }}
                  >
                    <span className="admin-avatar">
                      <Users size={17} />
                    </span>
                    <span className="admin-user-identity">
                      <strong>{user.displayName || user.userId}</strong>
                      <small>{user.userId}</small>
                    </span>
                    <span className="admin-user-stats">
                      {user.sessionCount} 个会话 · {user.activeRuns} 个活跃任务
                    </span>
                    {user.blocked ? (
                      <span className="admin-status-pill danger">已禁用</span>
                    ) : (
                      <ChevronRight size={16} />
                    )}
                  </UiButton>
                ))
              ) : (
                <WorkspaceState className="admin-empty">该租户还没有用户记录。</WorkspaceState>
              )}
            </div>
            <Pager
              offset={offset}
              hasMore={resource.data?.hasMore || false}
              busy={resource.busy}
              onChange={setOffset}
            />
          </>
        )}
      </Card>
      {selected && (
        <UserEditor
          key={`${tenant}:${selected}`}
          api={api}
          tenant={tenant}
          userId={selected}
          user={resource.data?.items.find((user) => user.userId === selected)}
          overview={overview}
          onSaved={resource.reload}
        />
      )}
    </>
  );
}

function UsersPage({ api, overview }: { api: AdminApi; overview: Overview }) {
  const [tenant, setTenant] = useAdminTenant();
  return (
    <div className="admin-form">
      <AuthenticationNote enabled={overview.authenticationEnabled} />
      <Card
        title="权限设置"
        eyebrow="ACCESS CONTROL"
        description="租户之间的用户与权限策略相互隔离。"
      >
        <TenantChooser api={api} value={tenant} onChange={setTenant} />
      </Card>
      {tenant && (
        <TenantUsers
          key={tenant}
          api={api}
          tenant={tenant}
          overview={overview}
        />
      )}
    </div>
  );
}

function OrganizationPage({ api, overview }: { api: AdminApi; overview: Overview }) {
  const [tenant, setTenant] = useAdminTenant();
  return <div className="admin-form">
    <AuthenticationNote enabled={overview.authenticationEnabled} />
    <Card title="空间与组织" description="默认沿用当前空间；需要成员与角色分工时，再配置组织管理。">
      <TenantChooser api={api} value={tenant} onChange={setTenant} />
    </Card>
    {tenant && <OrganizationAdmin key={tenant} api={api} tenant={tenant} overview={overview} />}
  </div>;
}

function AccountsPage({ api, overview }: { api: AdminApi; overview: Overview }) {
  const [tenant, setTenant] = useAdminTenant();
  return <div className="admin-form">
    <AuthenticationNote enabled={overview.authenticationEnabled} />
    <Card title="登录账号" description="账号归属当前空间，创建时无需重复填写租户。">
      <TenantChooser api={api} value={tenant} onChange={setTenant} />
    </Card>
    {!overview.userLoginEnabled && <p className="admin-footnote">当前部署未开放账号密码登录；可以先配置账号，启用登录后生效。</p>}
    {tenant && <PlatformAccessAdmin api={api} tenant={tenant}/>}
    {tenant && <AccountAdmin key={tenant} api={api} tenant={tenant} enabled={overview.authenticationEnabled} oidcConfigured={Boolean(overview.oidcConfigured)} loginEnabled={Boolean(overview.userLoginEnabled)} />}
  </div>;
}

function QuotaEditor({
  api,
  tenant,
  enabled,
}: {
  api: AdminApi;
  tenant: string;
  enabled: boolean;
}) {
  const resource = useResource<Quota>(api, `${tenantPath(tenant)}/quota`);
  const [form, setForm] = useState<Quota | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const [success, setSuccess] = useState(false);
  useEffect(() => {
    if (resource.data) setForm(resource.data);
  }, [resource.data]);
  async function save(event: FormEvent) {
    event.preventDefault();
    if (!form || busy) return;
    setBusy(true);
    setError(null);
    setSuccess(false);
    try {
      const result = await api<Quota>(`${tenantPath(tenant)}/quota`, {
        method: "PUT",
        body: JSON.stringify(form),
      });
      setForm(result);
      setSuccess(true);
    } catch (reason) {
      setError(reason);
    } finally {
      setBusy(false);
    }
  }
  if (resource.busy) return <Busy />;
  if (resource.error)
    return <ResourceError error={resource.error} reload={resource.reload} />;
  return (
    form && (
      <Card title="执行与用量上限" description={`租户：${tenant}`}>
        <WorkspaceForm onSubmit={save}>
          <WorkspaceFieldGroup className="admin-field-grid" disabled={!enabled || busy}>
            <legend className="admin-sr-only">租户配额</legend>
            <Field label="最大活动任务数（含排队）">
              <UiInput
                name="maxActiveRuns"
                type="number"
                min={1}
                max={10000}
                step={1}
                required
                value={form.maxActiveRuns}
                onChange={(event) => {
                  setForm({
                    ...form,
                    maxActiveRuns: event.target.valueAsNumber,
                  });
                  setSuccess(false);
                }}
              />
            </Field>
            <Field label="每日 Token 预算">
              <UiInput
                name="dailyTokens"
                type="number"
                min={1}
                max={Number.MAX_SAFE_INTEGER}
                step={1}
                required
                value={form.dailyTokens}
                onChange={(event) => {
                  setForm({ ...form, dailyTokens: event.target.valueAsNumber });
                  setSuccess(false);
                }}
              />
            </Field>
            <Field label="每月 Token 预算">
              <UiInput
                name="monthlyTokens"
                type="number"
                min={form.dailyTokens}
                max={Number.MAX_SAFE_INTEGER}
                step={1}
                required
                value={form.monthlyTokens}
                onChange={(event) => {
                  setForm({
                    ...form,
                    monthlyTokens: event.target.valueAsNumber,
                  });
                  setSuccess(false);
                }}
              />
            </Field>
          </WorkspaceFieldGroup>
          <p className="admin-footnote">
            达到活动任务总量或 Token 预算上限时会拒绝新任务；仅执行名额用满时，已接受的任务继续排队。
          </p>
          <WorkspaceToolbar className="admin-row-actions">
            <UiButton intent="primary"
              id="admin-quota-save"
              className="admin-button primary"
              disabled={!enabled || busy}
            >
              {busy ? (
                <LoaderCircle size={15} className="spin" />
              ) : (
                <Save size={15} />
              )}
              保存配额
            </UiButton>
          </WorkspaceToolbar>
          {error != null && (
            <div className="admin-result">
              <Notice tone="error">{adminError(error)}</Notice>
            </div>
          )}
          {success && (
            <div className="admin-result">
              <Notice tone="success">租户配额已保存。</Notice>
            </div>
          )}
        </WorkspaceForm>
      </Card>
    )
  );
}

function QuotaPage({ api, overview }: { api: AdminApi; overview: Overview }) {
  const [tenant, setTenant] = useAdminTenant();
  return (
    <div className="admin-form">
      <AuthenticationNote enabled={overview.authenticationEnabled} />
      <Card
        title="资源设置"
        eyebrow="RESOURCE LIMITS"
        description="分别限制在线连接、执行并发、排队任务与 Token 消耗。"
      >
        <TenantChooser api={api} value={tenant} onChange={setTenant} />
      </Card>
      {tenant && (
        <ResourceLimitsEditor
          key={`resources-${tenant}`}
          api={api}
          tenant={tenant}
          enabled={overview.authenticationEnabled}
        />
      )}
      {tenant && <QuotaEditor key={tenant} api={api} tenant={tenant} enabled={overview.authenticationEnabled} />}
    </div>
  );
}

function ResourceLimitsEditor({ api, tenant, enabled }: { api: AdminApi; tenant: string; enabled: boolean }) {
  const resource = useResource<TenantResources>(api, `${tenantPath(tenant)}/resources`);
  const [form, setForm] = useState<TenantResources | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const [success, setSuccess] = useState(false);
  useEffect(() => { if (resource.data) setForm(resource.data); }, [resource.data]);
  async function save(event: FormEvent) {
    event.preventDefault();
    if (!form || busy) return;
    setBusy(true);setError(null);setSuccess(false);
    try {
      setForm(await api<TenantResources>(`${tenantPath(tenant)}/resources`, { method: "PUT", body: JSON.stringify(form) }));
      setSuccess(true);
    } catch (reason) { setError(reason); }
    finally { setBusy(false); }
  }
  if (resource.busy) return <Busy />;
  if (resource.error) return <ResourceError error={resource.error} reload={resource.reload} />;
  return form && (
    <Card title="在线连接与执行并发" description={`租户：${tenant}`}>
      <WorkspaceForm onSubmit={save}>
        <WorkspaceFieldGroup className="admin-field-grid" disabled={!enabled || busy}>
          <legend className="admin-sr-only">租户资源上限</legend>
          <Field label="最大在线连接数">
            <UiInput name="maxConnections" type="number" min={1} max={100000} step={1} required value={form.maxConnections}
              onChange={event => { setForm({ ...form, maxConnections: event.target.valueAsNumber });setSuccess(false); }} />
          </Field>
          <Field label="最大执行中任务数">
            <UiInput name="maxRunningRuns" type="number" min={1} max={10000} step={1} required value={form.maxRunningRuns}
              onChange={event => { setForm({ ...form, maxRunningRuns: event.target.valueAsNumber });setSuccess(false); }} />
          </Field>
        </WorkspaceFieldGroup>
        <p className="admin-footnote">上限在所有实例间共享。执行名额用满时任务继续排队；降低上限不会中断已有连接或任务，新名额会等待占用降到上限以内。</p>
        <WorkspaceToolbar className="admin-row-actions">
          <UiButton intent="primary" id="admin-resources-save" className="admin-button primary" disabled={!enabled || busy}>
            {busy ? <LoaderCircle size={15} className="spin" /> : <Save size={15} />}保存资源上限
          </UiButton>
        </WorkspaceToolbar>
        {error != null && <div className="admin-result"><Notice tone="error">{adminError(error)}</Notice></div>}
        {success && <div className="admin-result"><Notice tone="success">租户资源上限已保存。</Notice></div>}
      </WorkspaceForm>
    </Card>
  );
}

const auditLabels: Record<string, string> = {
  organization_updated: "更新组织策略",
  organization_role_updated: "更新组织角色",
  organization_member_updated: "更新组织成员",
  account_created: "创建登录账号",
  account_updated: "更新登录账号",
  account_password_reset: "重置账号密码",
  account_password_changed: "用户修改密码",
  account_oidc_binding_updated: "更新企业身份绑定",
  user_login: "用户登录",
  user_logout: "用户退出",
  resources_updated: "更新租户资源上限",
  agent_config_updated: "更新 Agent 配置",
  user_permissions_updated: "更新用户权限",
  user_blocked: "禁用用户",
  user_unblocked: "恢复用户",
  tenant_quota_updated: "更新租户配额",
  admin_login: "管理员登录",
  admin_logout: "管理员退出",
};
function AuditPage({ api }: { api: AdminApi }) {
  const [cursors, setCursors] = useState([""]);
  const offset=(cursors.length-1)*50;
  const [tenant, setTenant] = useState("");
  const [input, setInput] = useState("");
  const resource = useResource<Page<AuditEntry>>(
    api,
    `/audit?limit=50&cursor=${encodeURIComponent(cursors[cursors.length-1])}${tenant ? `&tenant=${encodeURIComponent(tenant)}` : ""}`,
  );
  return (
    <Card
      title="每次变更，有迹可循"
      eyebrow="AUDIT LOG"
      description="查看配置与权限操作记录，帮助排查谁在何时做了什么。"
    >
      <WorkspaceForm
        className="admin-id-form"
        onSubmit={(event) => {
          event.preventDefault();
          setCursors([""]);
          setTenant(input.trim());
        }}
      >
        <Field label="按租户筛选">
          <UiInput
            name="auditTenant"
            value={input}
            maxLength={120}
            placeholder="留空查看全部记录"
            onChange={(event) => setInput(event.target.value)}
          />
        </Field>
        <UiButton intent="secondary" className="admin-button secondary">筛选</UiButton>
        <UiButton intent="secondary"
          type="button"
          className="admin-button subtle"
          aria-label="刷新审计记录"
          onClick={async ()=>{setCursors([""]);resource.reload();}}
        >
          <RefreshCw size={16} />
        </UiButton>
      </WorkspaceForm>
      {resource.busy ? (
        <Busy />
      ) : resource.error ? (
        <ResourceError error={resource.error} reload={resource.reload} />
      ) : (
        <>
          <div className="admin-audit-list">
            {resource.data?.items.length ? (
              resource.data.items.map((entry) => (
                <WorkspaceRecord className="admin-audit-entry" key={entry.auditId}>
                  <span className="admin-audit-icon">
                    <ScrollText size={16} />
                  </span>
                  <div className="admin-audit-body">
                    <div className="admin-audit-title">
                      <WorkspacePageHeader compact level={3} title={<> {auditLabels[entry.action] || entry.action} </>}/>
                      <time dateTime={new Date(entry.createdAt).toISOString()}>
                        {date(entry.createdAt)}
                      </time>
                    </div>
                    <p>
                      {entry.actorId || "管理员"}
                      {entry.tenantId && <> · 租户 {entry.tenantId}</>}
                      {entry.userId && <> · 用户 {entry.userId}</>}
                    </p>
                    <details>
                      <summary>查看变更详情</summary>
                      <pre>{JSON.stringify(entry.details, null, 2)}</pre>
                    </details>
                  </div>
                </WorkspaceRecord>
              ))
            ) : (
              <WorkspaceState className="admin-empty">尚无符合条件的操作记录。</WorkspaceState>
            )}
          </div>
          <Pager
            offset={offset}
            hasMore={Boolean(resource.data?.hasMore && resource.data.nextCursor)}
            busy={resource.busy}
            onChange={next=>setCursors(old=>next<offset?old.slice(0,-1):resource.data?.nextCursor?[...old,resource.data.nextCursor]:old)}
          />
        </>
      )}
    </Card>
  );
}

function Dashboard({
  session,
  onExpired,identityError,
}: {
  session: AdminSession;
  identityError?:unknown;
  onExpired: () => void;
}) {
  const [tab, setTab] = useState<Tab>(()=>adminSection(new URL(location.href)));
  useEffect(()=>{const restore=()=>{const url=canonicalWorkspaceUrl(new URL(location.href));if(url.href!==location.href)history.replaceState(null,"",url);setTab(adminSection(url));};window.addEventListener("popstate",restore);return()=>window.removeEventListener("popstate",restore);},[]);
  const [gapDraft,setGapDraft]=useState<GapConfiguration>();
  const api = useMemo(
    () => createAdminApi(session.csrfToken, onExpired),
    [session.csrfToken, onExpired],
  );
  const overview = useResource<Overview>(api, "/overview");
  const [logoutBusy, setLogoutBusy] = useState(false);
  const [logoutError, setLogoutError] = useState<unknown>(null);
  const current = navigation.find((item) => item.id === tab)!;
  function selectTab(next: Tab) { const url=new URL(location.href);url.searchParams.set("section",next);url.searchParams.delete("view");url.hash="";history.pushState(null,"",url);setTab(next); }
  async function logout() {
    setLogoutBusy(true);
    setLogoutError(null);
    try {
      await logoutUnified();onExpired();location.assign('/');
    } catch (error) {
      setLogoutError(error);
    } finally {
      setLogoutBusy(false);
    }
  }
  return (
    <AdminTenantScope><WorkspaceShell title={current.label} active="admin" headerExtra={<Button id="admin-logout" type="text" loading={logoutBusy} onClick={()=>void logout()}>退出登录</Button>}><div className="admin-workspace">
          {identityError!=null&&<Notice tone="error">身份状态重新验证暂不可用，当前编辑仍保留。{adminError(identityError)}<UiButton type="button" intent="secondary" onClick={()=>void refreshBrowserSession()}>重新验证身份</UiButton></Notice>}
          {logoutError != null && (
            <Notice tone="error">{adminError(logoutError)}</Notice>
          )}
          {overview.busy ? (
            <Busy>正在载入管理概览…</Busy>
          ) : overview.error ? (
            <ResourceError error={overview.error} reload={overview.reload} />
          ) : (
            overview.data && (
              <>
                <WorkspacePage key={tab}>
                  {tab === "monitor" ? (
                    <ExecutionMonitor api={api}/>
                  ) : tab === "incidents" ? (
                    <IncidentBoard api={api}/>
                  ) : tab === "schedules" ? (
                    <SchedulesBoard api={api}/>
                  ) : tab === "capability-gaps" ? (
                    <CapabilityGapRecords api={api} initialDraft={gapDraft} initialGap={gapDraft?.gapId} onConfigure={draft=>{setGapDraft(draft);selectTab("agent");}}/>
                  ) : tab === "alerts" ? (
                    <AlertRecords api={api}/>
                  ) : tab === "integrations" ? (
                    <IntegrationsAdmin api={api}/>
                  ) : tab === "agent" ? (
                    <>{gapDraft&&<div className="admin-notice"><p>正在配置能力需求。所需模型：{gapDraft.modelBindingId}；工具：{gapDraft.tools.join(", ")||"无"}。保存配置后返回需求，重新关联并验证。</p><UiButton intent="secondary" type="button" onClick={()=>selectTab("capability-gaps")}>返回能力需求</UiButton></div>}<AgentSettings api={api} overview={overview.data} gap={gapDraft} onGapConfigured={agent=>setGapDraft(old=>old?{...old,agentId:agent.id}:old)}/><ChatRoutingSettings api={api}/></>
                  ) : tab === "organization" ? (
                    <OrganizationPage api={api} overview={overview.data} />
                  ) : tab === "accounts" ? (
                    <AccountsPage api={api} overview={overview.data} />
                  ) : tab === "users" ? (
                    <UsersPage api={api} overview={overview.data} />
                  ) : tab === "quota" ? (
                    <QuotaPage api={api} overview={overview.data} />
                  ) : (
                    <AuditPage api={api} />
                  )}
                </WorkspacePage>
              </>
            )
          )}
          <footer className="admin-footer">
            <span>
              <ShieldCheck size={13} />
              Agent 与权限变更均留有审计记录
            </span>
            <span>会话有效至 {date(session.expiresAt)}</span>
          </footer>
        </div></WorkspaceShell></AdminTenantScope>
  );
}

export default function Admin(){
 const {session:account,status}=useBrowserSession();
 const [session,setSession]=useState<{value:AdminSession;ownerKey:string|undefined}|null>(null),[error,setError]=useState<unknown>(null);
 const expired=useCallback(()=>{setSession(null);setError(new AdminApiError(401,"admin_session_expired"));},[]);
 useEffect(()=>{setSession(current=>current?.ownerKey===account?.accountKey&&platformAllowed(account)?current:null);setError(null);if(status!=='ready'||!platformAllowed(account))return;const action=new AbortController();createAdminApi()<AdminSession>('/session/status',{signal:action.signal}).then(value=>{if(action.signal.aborted)return;if(value.authenticated)setSession({value,ownerKey:account?.accountKey});else setError(new AdminApiError(401,"admin_session_required"));}).catch(e=>{if(!action.signal.aborted){setError(e);if(e instanceof AdminApiError&&(e.status===401||e.status===403)){setSession(null);}}});return()=>action.abort();},[account,status]);
 if(session&&session.ownerKey===account?.accountKey&&status==='ready'&&platformAllowed(account))return <Dashboard key={account?.accountKey} session={session.value} onExpired={expired} identityError={error}/>;
 const loginRequired=error instanceof AdminApiError&&error.status===401&&["admin_session_required","admin_session_expired"].includes(error.code);
 return <WorkspaceShell title="平台管理" active="admin">{status==='loading'?<Spin tip="正在验证账号权限…"/>:status==='error'?<Result status="error" title="身份服务暂不可用" extra={<Button onClick={()=>void refreshBrowserSession()}>重试</Button>}/>:!account?.authenticated?<Result status="403" title="请先登录 Stream Agent" extra={<Button type="primary" href={accountLoginHref()}>前往登录</Button>}/>:(!account?.uiRole||!account.capabilities)?<Result status="info" title="账号权限尚未就绪" subTitle="请刷新身份信息后重试。" extra={<Button onClick={()=>void refreshBrowserSession()}>重新验证</Button>}/>:!platformAllowed(account)?<Result status="403" title="暂无平台管理权限" subTitle="管理员使用同一个账号登录。权限由服务端核验。"/>:loginRequired?<Result status="error" title="管理员会话已失效" subTitle={adminError(error)} extra={<Button type="primary" href={accountLoginHref()}>重新登录 Stream Agent</Button>}/>:error?<Result status="error" title="无法读取管理会话" subTitle={adminError(error)} extra={<Button onClick={()=>void refreshBrowserSession()}>重新验证身份</Button>}/>:<Spin tip="正在验证管理权限…"/>}</WorkspaceShell>;
}
