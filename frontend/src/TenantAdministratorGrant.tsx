import {WorkspaceFieldGroup} from './WorkspaceContent';
import {WorkspaceForm, WorkspaceSection, WorkspaceState, WorkspaceToolbar} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {UiButton,UiInput} from "./ui";
import { useEffect, useState, type FormEvent } from "react";
import { adminError, tenantPath, type AdminApi, type AgentConfiguration, type Overview } from "./admin-api";
import { useResource } from "./admin-resource";

export interface TenantGrant {
  userId: string; revision: number; enabled: boolean; capabilities: string[];
  permissions: string[]; allowedAgents: string[]; updatedAt: number;
}
const capabilities = [{ id: "members", name: "维护普通成员" }, { id: "roles", name: "维护普通权限组" }, { id: "audit", name: "查看组织管理审计" }, { id: "accounts", name: "维护普通登录账号" }, { id: "credentials", name: "重置普通账号的已有密码" }, { id: "knowledge", name: "维护范围内共享知识库" }];
export function TenantAdministratorGrant({ api, tenant, overview }: { api: AdminApi; tenant: string; overview: Overview }) {
  const [input, setInput] = useState(""), [user, setUser] = useState("");
  return <WorkspaceSection className="admin-card" title={<> 组织协作权限 </>}>
    <p className="admin-footnote">将管理能力委派给已启用的组织成员，并明确可授予的业务权限和 Agent。成员使用自己的密码、企业登录或身份凭据进入聊天页的“租户管理”。</p>
    <WorkspaceForm className="admin-row-actions" onSubmit={e => { e.preventDefault();setUser(input); }}>
      <label className="admin-field"><span>成员用户 ID</span><UiInput name="administratorUser" required pattern="[A-Za-z0-9_.:@-]{1,128}" maxLength={128} value={input} onChange={e => setInput(e.target.value)} /></label>
      <UiButton intent="secondary" className="admin-button secondary">读取协作权限</UiButton>
    </WorkspaceForm>
    {user && <GrantEditor key={user} api={api} tenant={tenant} user={user} overview={overview} />}
  </WorkspaceSection>;
}
function GrantEditor({ api, tenant, user, overview }: { api: AdminApi; tenant: string; user: string; overview: Overview }) {
  const path = `${tenantPath(tenant)}/administrators/${encodeURIComponent(user)}`;
  const resource = useResource<TenantGrant>(api, path), agents = useResource<{items: AgentConfiguration[]}>(api, "/agents");
  const [draft, setDraft] = useState<TenantGrant | null>(null), [busy, setBusy] = useState(false), [error, setError] = useState<unknown>(null), [saved, setSaved] = useState(false);
  useEffect(() => { if (resource.data) { setDraft(resource.data);setError(null);setSaved(false); } }, [resource.data]);
  function edit(next: TenantGrant) { setDraft(next);setError(null);setSaved(false); }
  function toggle(items: string[], value: string, checked: boolean) { return checked ? [...new Set([...items, value])] : items.filter(item => item !== value); }
  async function save(event: FormEvent) { event.preventDefault();if (!draft || busy) return;setBusy(true);setError(null);setSaved(false);try { setDraft(await api<TenantGrant>(path, { method: "PUT", body: JSON.stringify(draft) }));setSaved(true); } catch (reason) { setError(reason); } finally { setBusy(false); } }
  if (resource.busy || agents.busy) return <WorkspaceState role="status" kind="loading">正在读取委派…</WorkspaceState>;
  if (resource.error || agents.error) return <WorkspaceState role="alert">{adminError(resource.error || agents.error)}<UiButton intent="secondary" type="button" onClick={() => { resource.reload();agents.reload(); }}>重新加载委派</UiButton></WorkspaceState>;
  return draft && <WorkspaceForm onSubmit={save}>
    <WorkspacePageHeader compact level={3} title={<> 协作成员：{user} </>}/>
    <WorkspaceFieldGroup disabled={busy || !overview.authenticationEnabled}>
      <legend>委派能力</legend><label><UiInput aria-label="启用协作权限" type="checkbox" checked={draft.enabled} onChange={e => edit({...draft, enabled:e.target.checked})} />启用协作权限</label>
      <div className="admin-field-grid">{capabilities.map(item => <label key={item.id}><UiInput aria-label={item.name} type="checkbox" checked={draft.capabilities.includes(item.id)} onChange={e => edit({...draft, capabilities:toggle(draft.capabilities,item.id,e.target.checked)})} />{item.name}</label>)}</div>
    </WorkspaceFieldGroup>
    <WorkspaceFieldGroup disabled={busy || !overview.authenticationEnabled}><legend>可授予的业务权限上限</legend><div className="admin-field-grid">{[...new Set([...overview.permissions.map(p => p.id),...draft.permissions])].map(id => <label key={id}><UiInput aria-label={`委派权限 ${id}`} type="checkbox" checked={draft.permissions.includes(id)} onChange={e => edit({...draft,permissions:toggle(draft.permissions,id,e.target.checked)})} />{id}</label>)}</div></WorkspaceFieldGroup>
    <WorkspaceFieldGroup disabled={busy || !overview.authenticationEnabled}><legend>可分配的 Agent</legend><div className="admin-field-grid">{agents.data?.items.map(agent => <label key={agent.id}><UiInput aria-label={`委派 Agent ${agent.id}`} type="checkbox" checked={draft.allowedAgents.includes(agent.id)} onChange={e => edit({...draft,allowedAgents:toggle(draft.allowedAgents,agent.id,e.target.checked)})} />{agent.name}</label>)}</div></WorkspaceFieldGroup>
    <p className="admin-footnote">共享知识管理允许维护 Agent 范围内的库内容及读者，不会授予普通聊天检索权限。账号维护与密码重置须分别委派。重置只能作用于已有本地密码的普通账号，不能为仅企业登录的账号新增密码。受保护成员、其他受委派成员及关联权限组仍受保护；组织开关、租户配额、企业绑定和再次委派仅由平台管理员管理。</p>
    <WorkspaceToolbar className="admin-row-actions"><UiButton intent="primary" id="admin-delegation-save" className="admin-button primary" disabled={busy || !overview.authenticationEnabled}>保存协作权限</UiButton><UiButton intent="secondary" type="button" className="admin-button secondary" disabled={busy} onClick={resource.reload}>重新加载委派</UiButton></WorkspaceToolbar>
    {error != null && <WorkspaceState role="alert">{adminError(error)}</WorkspaceState>}{saved && <WorkspaceState role="status">协作权限已保存。</WorkspaceState>}
  </WorkspaceForm>;
}
