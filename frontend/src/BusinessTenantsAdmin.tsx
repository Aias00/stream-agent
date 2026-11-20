import {WorkspaceFieldGroup} from './WorkspaceContent';
import {WorkspaceForm, WorkspaceSection, WorkspaceState, WorkspaceToolbar} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {UiButton,UiInput} from "./ui";
import { useEffect, useRef, useState, type FormEvent } from "react";
import { AdminApiError, adminError, type AdminApi } from "./admin-api";
import { useResource } from "./admin-resource";

type Client = { id: string; name: string; enabled: boolean };
type Limits = { maxPending: number; maxRunning: number; requestsPerMinute: number; dailyTokens: number; monthlyTokens: number };
type Policy = { clientId: string; enabled: boolean; required: boolean; revision: number; tenant: Limits; subject: Limits; maxTenants: number; maxSubjectsPerTenant: number };
const fields = [
  ["maxPending", "最大未完成任务", 10000],
  ["maxRunning", "最大执行并发", 10000],
  ["requestsPerMinute", "每分钟请求", 10000],
  ["dailyTokens", "每日预留 Token", 1000000000],
  ["monthlyTokens", "每月预留 Token", 31000000000],
] as const;
function validInteger(value: number, maximum: number) { return Number.isSafeInteger(value) && value >= 1 && value <= maximum; }
function validLimits(value: Limits) {
  return fields.every(([key, , maximum]) => validInteger(value[key], maximum)) && value.maxRunning <= value.maxPending && value.monthlyTokens >= value.dailyTokens;
}
function uncertain(reason: unknown) { return !(reason instanceof AdminApiError) || reason.status >= 500 || reason.status === 408; }

export function BusinessTenantsAdmin({ api, client }: { api: AdminApi; client: Client }) {
  const [open, setOpen] = useState(false);
  return <WorkspaceSection className="admin-card">
    <WorkspacePageHeader compact level={2} title={<> 业务租户与用户配额 · {client.name} </>}/>
    <p className="admin-footnote">业务后端校验登录与组织权限后声明业务租户和用户。每个业务租户、每位用户分别受下方配额约束，所有任务仍共享应用总额度。这些是逻辑资源限制，不提供 CPU 或内存硬隔离。</p>
    <UiButton intent="secondary" type="button" className="admin-button secondary" aria-expanded={open} onClick={() => setOpen(value => !value)}>{open ? "收起业务租户配额" : "管理业务租户配额"}</UiButton>
    {open && <Configuration key={client.id} api={api} client={client} />}
  </WorkspaceSection>;
}

function Configuration({ api, client }: { api: AdminApi; client: Client }) {
  const path = `/integrations/clients/${encodeURIComponent(client.id)}/business-tenant-policy`;
  const policy = useResource<Policy>(api, path);
  const matches = policy.data?.clientId === client.id;
  return <>
    {policy.busy && <WorkspaceState role="status" kind="loading">正在加载业务租户配额…</WorkspaceState>}
    {policy.error != null && <WorkspaceState role="alert">{adminError(policy.error)}</WorkspaceState>}
    {policy.data && !matches && <WorkspaceState role="alert">返回的业务租户策略不属于当前应用，请重新加载。</WorkspaceState>}
    {policy.data && matches && <PolicyEditor key={`${client.id}-${policy.data.revision}`} api={api} path={path} initial={policy.data} reload={policy.reload} />}
    {!policy.busy && (!policy.data || !matches) && <UiButton intent="secondary" type="button" className="admin-button secondary" onClick={policy.reload}>重新加载业务租户配额</UiButton>}
  </>;
}

function PolicyEditor({ api, path, initial, reload }: { api: AdminApi; path: string; initial: Policy; reload: () => void }) {
  const [draft, setDraft] = useState(initial), [busy, setBusy] = useState(false), [blocked, setBlocked] = useState(false), [error, setError] = useState(""), [saved, setSaved] = useState(false);
  const active = useRef(true), pending = useRef(false);
  useEffect(() => { active.current = true; return () => { active.current = false; }; }, []);
  const valid = validLimits(draft.tenant) && validLimits(draft.subject) && validInteger(draft.maxTenants, 10000) && validInteger(draft.maxSubjectsPerTenant, 10000);
  function limit(scope: "tenant" | "subject", key: keyof Limits, value: number) { setDraft(old => ({ ...old, [scope]: { ...old[scope], [key]: value } })); }
  async function save(event: FormEvent) {
    event.preventDefault(); if (pending.current || busy || blocked || !valid) return;
    pending.current = true; setBusy(true); setSaved(false); setError("");
    try {
      const value = await api<Policy>(path, { method: "PUT", body: JSON.stringify(draft) });
      if (value.clientId !== initial.clientId || !Number.isSafeInteger(value.revision) || value.revision <= draft.revision) throw new Error("invalid policy response");
      if (active.current) { setDraft(value); setSaved(true); }
    } catch (reason) {
      if (active.current) {
        const conflict = reason instanceof AdminApiError && reason.status === 409;
        setBlocked(conflict || uncertain(reason));
        setError(conflict ? "配置已被其他管理员更新，当前草稿已保留。请重新加载后核对再保存。" : uncertain(reason) ? "保存结果未知，当前草稿已保留。请重新加载核对结果后再保存。" : adminError(reason));
      }
    } finally { pending.current = false; if (active.current) setBusy(false); }
  }
  return <WorkspaceForm aria-label="业务租户配额策略" onSubmit={event => void save(event)} onChange={() => setSaved(false)}>
    <p className="admin-footnote">业务租户 ID 和用户 ID 由受信应用后端传递。同应用不同业务租户分别计额，用户任务按业务租户与用户共同归属；缺失身份不能读取带身份的任务。</p>
    <WorkspaceFieldGroup className="admin-field-grid" disabled={busy || blocked}>
      <label className="admin-field"><span>允许创建带业务身份的新任务</span><UiInput type="checkbox" checked={draft.enabled} onChange={event => setDraft({ ...draft, enabled: event.target.checked })} /></label>
      <label className="admin-field"><span>新公开任务必须提供业务身份</span><UiInput type="checkbox" checked={draft.required} onChange={event => setDraft({ ...draft, required: event.target.checked })} /></label>
      <label className="admin-field"><span>应用最多业务租户数</span><UiInput type="number" required min={1} max={10000} step={1} value={draft.maxTenants} onChange={event => setDraft({ ...draft, maxTenants: Number(event.target.value) })} /></label>
      <label className="admin-field"><span>每个业务租户最多用户数</span><UiInput type="number" required min={1} max={10000} step={1} value={draft.maxSubjectsPerTenant} onChange={event => setDraft({ ...draft, maxSubjectsPerTenant: Number(event.target.value) })} /></label>
    </WorkspaceFieldGroup>
    <p className="admin-footnote">身份必填要求用于新公开任务。历史任务继续按原作用域访问，不能通过补传身份认领；升级接入方后再要求新任务必填。</p>
    {!draft.enabled && draft.required && <p className="admin-footnote">当前同时关闭带身份任务并要求新任务必填身份，将拒绝新的公开任务。</p>}
    {([['tenant', '每个业务租户'], ['subject', '每位用户']] as const).map(([scope, title]) => <WorkspaceFieldGroup key={scope} className="admin-field-grid" disabled={busy || blocked}>
      <legend>{title}的配额</legend>
      {fields.map(([key, label, maximum]) => <label className="admin-field" key={key}><span>{title} · {label}</span><UiInput type="number" required min={1} max={maximum} step={1} value={draft[scope][key]} onChange={event => limit(scope, key, Number(event.target.value))} /></label>)}
    </WorkspaceFieldGroup>)}
    <p className="admin-footnote">未完成任务包含排队与执行中任务；执行并发不能超过未完成任务数，每月 Token 预算不能低于每日预算。用户、业务租户和应用额度同时生效，实际可用量受每一层剩余额度限制。</p>
    {!valid && <WorkspaceState role="alert">请填写范围内的整数，并检查执行并发与任务数、每日与每月预算的关系。</WorkspaceState>}
    {error && <WorkspaceState role="alert">{error}</WorkspaceState>}{saved && <WorkspaceState role="status">业务租户配额已保存。</WorkspaceState>}
    <WorkspaceToolbar className="admin-row-actions"><UiButton intent="secondary" className="admin-button" disabled={busy || blocked || !valid}>{busy ? "保存中…" : "保存业务租户配额"}</UiButton><UiButton intent="secondary" type="button" className="admin-button secondary" disabled={busy} onClick={reload}>重新加载业务租户配额（丢弃草稿）</UiButton></WorkspaceToolbar>
  </WorkspaceForm>;
}
