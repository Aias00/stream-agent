import {WorkspaceFieldGroup} from './WorkspaceContent';
import {WorkspaceForm, WorkspaceSection, WorkspaceState, WorkspaceToolbar} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {UiSelect,UiButton,UiInput} from "./ui";
import { useEffect, useState, type FormEvent, type ReactNode } from "react";
import { adminError, tenantPath, type AdminApi, type AgentConfiguration, type MemberPage, type Organization, type OrganizationMember, type OrganizationRole, type Overview } from "./admin-api";
import { useResource } from "./admin-resource";
import { SharedKnowledgeAdmin } from "./SharedKnowledgeAdmin";
import { TenantAdministratorGrant } from "./TenantAdministratorGrant";

function Panel({ title, children }: { title: string; children: ReactNode }) {
  return <WorkspaceSection title={title}>{children}</WorkspaceSection>;
}
function Field({ label, children }: { label: string; children: ReactNode }) {
  return <label className="admin-field"><span className="admin-field-label">{label}</span>{children}</label>;
}
function Failure({ error, reload }: { error: unknown; reload?: () => void }) {
  return <div className="admin-result"><WorkspaceState role="alert">{adminError(error)}</WorkspaceState>{reload && <UiButton intent="secondary" type="button" className="admin-button secondary" onClick={reload}>重新加载</UiButton>}</div>;
}
function useSave<T>(api: AdminApi, path: string) {
  const [busy, setBusy] = useState(false), [error, setError] = useState<unknown>(null), [success, setSuccess] = useState(false);
  async function save(value: T): Promise<T | null> {
    if (busy) return null;
    setBusy(true);setError(null);setSuccess(false);
    try { const result = await api<T>(path, { method: "PUT", body: JSON.stringify(value) });setSuccess(true);return result; }
    catch (reason) { setError(reason);return null; }
    finally { setBusy(false); }
  }
  return { save, busy, error, success, clear: () => { setSuccess(false);setError(null); } };
}
function Result({ state, message }: { state: { error: unknown; success: boolean }; message: string }) {
  return <>{state.error != null && <Failure error={state.error} />}{state.success && message && <WorkspaceState role="status">{message}</WorkspaceState>}</>;
}

export function OrganizationAdmin({ api, tenant, overview }: { api: AdminApi; tenant: string; overview: Overview }) {
  const resource = useResource<Organization>(api, `${tenantPath(tenant)}/organization`);
  const [draft, setDraft] = useState<Organization | null>(null);
  const mutation = useSave<Organization>(api, `${tenantPath(tenant)}/organization`);
  function edit(value: Organization) { setDraft(value);mutation.clear(); }
  useEffect(() => { if (resource.data) setDraft(resource.data); }, [resource.data]);
  async function save(event: FormEvent) { event.preventDefault();if (!draft) return;const saved = await mutation.save(draft);if (saved) { setDraft(saved);resource.setData(saved); } }
  if (resource.busy) return <WorkspaceState role="status" kind="loading">正在加载组织…</WorkspaceState>;
  if (resource.error) return <Failure error={resource.error} reload={resource.reload} />;
  return draft && <>
    <Panel title="组织策略">
      {overview.organizationRequired && <p className="admin-footnote">当前部署要求所有租户启用成员校验；未启用的组织不能登录。</p>}
      <WorkspaceForm onSubmit={save}>
        <WorkspaceFieldGroup className="admin-field-grid" disabled={!overview.authenticationEnabled || mutation.busy}>
          <legend className="admin-sr-only">组织策略</legend>
          <Field label="组织名称"><UiInput name="organizationName" required maxLength={128} value={draft.name} onChange={e => edit({ ...draft, name: e.target.value })} /></Field>
          <label><UiInput name="organizationEnabled" type="checkbox" checked={draft.enabled} onChange={e => edit({ ...draft, enabled: e.target.checked })} />组织可用</label>
          <label><UiInput name="organizationManaged" type="checkbox" checked={draft.managed} onChange={e => edit({ ...draft, managed: e.target.checked })} />校验组织成员与权限组</label>
        </WorkspaceFieldGroup>
        <p className="admin-footnote">未启用成员校验时沿用当前用户策略，便于先配置成员。启用后，未加入组织或未启用的成员将无法访问。切换校验模式或停用组织会取消受影响任务。停用组织还会撤销成员的应用登录；重新启用后需重新登录。</p>
        <WorkspaceToolbar className="admin-row-actions">
          <UiButton intent="primary" id="admin-organization-save" className="admin-button primary" disabled={!overview.authenticationEnabled || mutation.busy}>保存组织</UiButton>
          <UiButton intent="secondary" type="button" className="admin-button secondary" disabled={mutation.busy} onClick={resource.reload}>重新加载组织</UiButton>
        </WorkspaceToolbar>
        <Result state={mutation} message="组织策略已保存。" />
      </WorkspaceForm>
    </Panel>
    {resource.data && resource.data.revision > 0 ? <>
      <RoleCatalog api={api} tenant={tenant} overview={overview} />
      <MemberCatalog api={api} tenant={tenant} enabled={overview.authenticationEnabled} />
      <SharedKnowledgeAdmin api={api} tenant={tenant} enabled={overview.authenticationEnabled && resource.data.managed && resource.data.enabled} />
      <TenantAdministratorGrant api={api} tenant={tenant} overview={overview} />
    </> : <p className="admin-muted">保存组织后即可配置权限组和成员。</p>}
  </>;
}

function RoleCatalog({ api, tenant, overview }: { api: AdminApi; tenant: string; overview: Overview }) {
  const resource = useResource<{ items: OrganizationRole[] }>(api, `${tenantPath(tenant)}/roles`);
  const agents = useResource<{ items: AgentConfiguration[] }>(api, "/agents");
  const [selected, setSelected] = useState("");
  const [notice, setNotice] = useState(false);
  const [saving, setSaving] = useState(false);
  const [empty] = useState<OrganizationRole>({ id: "", revision: 0, name: "", enabled: true, permissions: [], allowedAgents: [], updatedAt: 0 });
  if (resource.error) return <Failure error={resource.error} reload={resource.reload} />;
  if (agents.error) return <Failure error={agents.error} reload={agents.reload} />;
  if (resource.busy || agents.busy) return <WorkspaceState role="status" kind="loading">正在加载权限组…</WorkspaceState>;
  const role = resource.data?.items.find(item => item.id === selected) || empty;
  return <Panel title="组织权限组">
    <WorkspaceToolbar className="admin-row-actions">
      <label>选择权限组 <UiSelect aria-label="选择权限组" disabled={saving} value={selected} onChange={e => { setSelected(e.target.value);setNotice(false); }}><option value="">新建权限组</option>{resource.data?.items.map(item => <option key={item.id} value={item.id}>{item.name} · {item.id}</option>)}</UiSelect></label>
      <UiButton intent="secondary" type="button" className="admin-button secondary" disabled={saving} onClick={resource.reload}>重新加载权限组</UiButton>
    </WorkspaceToolbar>
    <RoleEditor key={selected || "new"} api={api} tenant={tenant} initial={role} agents={agents.data?.items || []} overview={overview} onEdited={() => setNotice(false)} onSaving={setSaving} onSaved={saved => { resource.setData({ items: [...(resource.data?.items || []).filter(item => item.id !== saved.id), saved].sort((a,b) => a.id.localeCompare(b.id)) });setSelected(saved.id);setNotice(true); }} />
    {notice && <WorkspaceState role="status">组织权限组已保存。</WorkspaceState>}
  </Panel>;
}

function RoleEditor({ api, tenant, initial, agents, overview, onSaved, onEdited, onSaving }: { api: AdminApi; tenant: string; initial: OrganizationRole; agents: AgentConfiguration[]; overview: Overview; onSaved: (role: OrganizationRole) => void; onEdited: () => void; onSaving: (busy: boolean) => void }) {
  const [draft, setDraft] = useState(initial);
  useEffect(() => { setDraft(initial); }, [initial]);
  const mutation = useSave<OrganizationRole>(api, `${tenantPath(tenant)}/roles/${encodeURIComponent(draft.id)}`);
  function edit(value: OrganizationRole) { setDraft(value);mutation.clear();onEdited(); }
  const permissions = [...new Set([...overview.permissions.map(item => item.id), ...draft.permissions])];
  function toggle(values: string[], id: string, checked: boolean) { return checked ? [...new Set([...values, id])] : values.filter(value => value !== id); }
  async function save(event: FormEvent) { event.preventDefault();onSaving(true);try { const saved = await mutation.save(draft);if (saved) { setDraft(saved);onSaved(saved); } } finally { onSaving(false); } }
  return <WorkspaceForm onSubmit={save}>
    <WorkspaceFieldGroup className="admin-field-grid" disabled={!overview.authenticationEnabled || mutation.busy}>
      <legend className="admin-sr-only">权限组策略</legend>
      <Field label="权限组 ID"><UiInput name="roleId" required pattern="[A-Za-z0-9_-]{1,64}" maxLength={64} readOnly={draft.revision > 0} value={draft.id} onChange={e => edit({ ...draft, id: e.target.value })} /></Field>
      <Field label="权限组名称"><UiInput name="roleName" required maxLength={128} value={draft.name} onChange={e => edit({ ...draft, name: e.target.value })} /></Field>
      <label><UiInput name="roleEnabled" type="checkbox" checked={draft.enabled} onChange={e => edit({ ...draft, enabled: e.target.checked })} />权限组可用</label>
    </WorkspaceFieldGroup>
    <WorkspaceFieldGroup disabled={!overview.authenticationEnabled || mutation.busy}><legend>权限组权限</legend><div className="admin-field-grid">{permissions.map(id => <label key={id}><UiInput type="checkbox" aria-label={`权限组权限 ${id}`} checked={draft.permissions.includes(id)} onChange={e => edit({ ...draft, permissions: toggle(draft.permissions, id, e.target.checked) })} />{overview.permissions.find(item => item.id === id)?.label || id}</label>)}</div></WorkspaceFieldGroup>
    <WorkspaceFieldGroup disabled={!overview.authenticationEnabled || mutation.busy}><legend>允许访问的 Agent</legend>
      <label><UiInput type="checkbox" aria-label="权限组允许全部 Agent" checked={draft.allowedAgents === null} onChange={e => edit({ ...draft, allowedAgents: e.target.checked ? null : [] })} />全部 Agent</label>
      <div className="admin-field-grid">{agents.map(agent => <label key={agent.id}><UiInput type="checkbox" aria-label={`权限组 Agent ${agent.id}`} disabled={draft.allowedAgents === null} checked={draft.allowedAgents === null || draft.allowedAgents.includes(agent.id)} onChange={e => edit({ ...draft, allowedAgents: toggle(draft.allowedAgents || [], agent.id, e.target.checked) })} />{agent.name}</label>)}</div>
    </WorkspaceFieldGroup>
    <p className="admin-footnote">权限组权限与登录凭证、逐用户权限上限共同生效。多个权限组合并授权；未选择任何 Agent 时，该权限组不授予 Agent 访问。成员校验生效时，更改权限组授权会取消该权限组成员的活动任务。</p>
    <UiButton intent="primary" id="admin-role-save" className="admin-button primary" disabled={!overview.authenticationEnabled || mutation.busy}>保存权限组</UiButton>
    <Result state={mutation} message="" />
  </WorkspaceForm>;
}

function MemberCatalog({ api, tenant, enabled }: { api: AdminApi; tenant: string; enabled: boolean }) {
  const [after, setAfter] = useState(""), [history, setHistory] = useState<string[]>([]), [input, setInput] = useState(""), [selected, setSelected] = useState("");
  const resource = useResource<MemberPage>(api, `${tenantPath(tenant)}/members?limit=50&after=${encodeURIComponent(after)}`);
  const roles = useResource<{ items: OrganizationRole[] }>(api, `${tenantPath(tenant)}/roles`);
  return <Panel title="组织成员">
    <WorkspaceForm className="admin-row-actions" onSubmit={e => { e.preventDefault();setSelected(input.trim());roles.reload(); }}>
      <Field label="成员用户 ID"><UiInput name="memberLookup" required maxLength={128} pattern="[A-Za-z0-9_.:@-]{1,128}" value={input} onChange={e => setInput(e.target.value)} /></Field>
      <UiButton intent="secondary" className="admin-button secondary">加载或新增成员</UiButton>
    </WorkspaceForm>
    {resource.busy ? <WorkspaceState role="status" kind="loading">正在加载成员…</WorkspaceState> : resource.error ? <Failure error={resource.error} reload={resource.reload} /> : <>
      <div className="admin-tenant-chips">{resource.data?.items.map(member => <UiButton intent="secondary" type="button" className="admin-tenant-chip" key={member.userId} onClick={() => { setInput(member.userId);setSelected(member.userId);roles.reload(); }}><span>{member.displayName} · {member.userId}</span><small>{member.enabled ? "成员可用" : "成员已停用"}</small></UiButton>)}</div>
      {!resource.data?.items.length && <p className="admin-muted">尚无组织成员，可按登录凭证中的用户 ID 添加。</p>}
      <div className="admin-pager"><UiButton intent="secondary" className="admin-button secondary" disabled={!history.length} onClick={() => { setAfter(history[history.length-1]);setHistory(history.slice(0,-1)); }}>上一页成员</UiButton><UiButton intent="secondary" className="admin-button secondary" disabled={!resource.data?.hasMore} onClick={() => { setHistory([...history,after]);setAfter(resource.data!.nextCursor); }}>下一页成员</UiButton></div>
    </>}
    {roles.error != null && <Failure error={roles.error} reload={roles.reload} />}
    {selected && roles.data && <MemberEditor key={selected} api={api} tenant={tenant} user={selected} enabled={enabled} roles={roles.data.items} onSaved={() => resource.reload()} />}
  </Panel>;
}

function MemberEditor({ api, tenant, user, enabled, roles, onSaved }: { api: AdminApi; tenant: string; user: string; enabled: boolean; roles: OrganizationRole[]; onSaved: () => void }) {
  const path = `${tenantPath(tenant)}/members/${encodeURIComponent(user)}`;
  const resource = useResource<OrganizationMember>(api, path);
  const [draft, setDraft] = useState<OrganizationMember | null>(null);
  const mutation = useSave<OrganizationMember>(api,path);
  function edit(value: OrganizationMember) { setDraft(value);mutation.clear(); }
  useEffect(() => { if (resource.data) setDraft(resource.data); }, [resource.data]);
  async function save(event: FormEvent) { event.preventDefault();if (!draft) return;const saved = await mutation.save(draft);if (saved) { setDraft(saved);onSaved(); } }
  if (resource.busy) return <WorkspaceState role="status" kind="loading">正在加载成员策略…</WorkspaceState>;
  if (resource.error) return <Failure error={resource.error} reload={resource.reload} />;
  return draft && <WorkspaceForm onSubmit={save}>
    <WorkspacePageHeader compact level={3} title={<> 成员：{user} </>}/>
    <WorkspaceFieldGroup className="admin-field-grid" disabled={!enabled || mutation.busy}>
      <legend className="admin-sr-only">成员策略</legend>
      <Field label="成员显示名称"><UiInput name="memberDisplayName" required maxLength={128} value={draft.displayName} onChange={e => edit({ ...draft, displayName: e.target.value })} /></Field>
      <label><UiInput name="memberEnabled" type="checkbox" checked={draft.enabled} onChange={e => edit({ ...draft, enabled: e.target.checked })} />成员可用</label>
    </WorkspaceFieldGroup>
    <WorkspaceFieldGroup disabled={!enabled || mutation.busy}><legend>成员权限组</legend><div className="admin-field-grid">{roles.map(role => <label key={role.id}><UiInput type="checkbox" aria-label={`成员权限组 ${role.id}`} checked={draft.roleIds.includes(role.id)} onChange={e => edit({ ...draft, roleIds: e.target.checked ? [...draft.roleIds,role.id] : draft.roleIds.filter(id => id !== role.id) })} />{role.name}{!role.enabled && "（已停用）"}</label>)}</div></WorkspaceFieldGroup>
    <p className="admin-footnote">最多分配 32 个权限组。成员校验生效时，更改权限组会取消其活动任务。停用成员会撤销其应用登录及关联活动任务；重新启用需重新登录，旧任务不会恢复。</p>
    <WorkspaceToolbar className="admin-row-actions"><UiButton intent="primary" id="admin-member-save" className="admin-button primary" disabled={!enabled || mutation.busy}>保存成员</UiButton><UiButton intent="secondary" type="button" className="admin-button secondary" disabled={mutation.busy} onClick={resource.reload}>重新加载成员</UiButton></WorkspaceToolbar>
    <Result state={mutation} message="组织成员已保存。" />
  </WorkspaceForm>;
}
