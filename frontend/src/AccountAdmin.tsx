import {WorkspaceFieldGroup} from './WorkspaceContent';
import {WorkspaceForm, WorkspaceSection, WorkspaceState, WorkspaceToolbar} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {UiButton,UiInput} from "./ui";
import { useEffect, useState, type FormEvent } from "react";
import { adminError, tenantPath, type AccountPage, type AdminApi, type Organization, type OrganizationRole, type UserAccount } from "./admin-api";
import { useResource } from "./admin-resource";
import { InviteAccount, AccountInvitationActions } from "./AccountInvitations";

export function AccountAdmin({ api, tenant, enabled, oidcConfigured, loginEnabled=false }: { api: AdminApi; tenant: string; enabled: boolean; oidcConfigured: boolean; loginEnabled?:boolean }) {
  const root = `${tenantPath(tenant)}/accounts`;
  const [after, setAfter] = useState(""), [history, setHistory] = useState<string[]>([]);
  const accounts = useResource<AccountPage>(api, `${root}?limit=50&after=${encodeURIComponent(after)}`);
  const organization = useResource<Organization>(api, `${tenantPath(tenant)}/organization`);
  const roles = useResource<{ items: OrganizationRole[] }>(api, `${tenantPath(tenant)}/roles`);
  const [selected, setSelected] = useState<UserAccount | null>(null), [version, setVersion] = useState(0), [notice, setNotice] = useState("");
  const failure = accounts.error || organization.error || roles.error;
  function reload() { accounts.reload();organization.reload();roles.reload();setSelected(null);setNotice("");setVersion(value => value + 1); }
  if (failure) return <WorkspaceSection className="admin-card"><WorkspaceState role="alert">{adminError(failure)}</WorkspaceState><UiButton intent="secondary" className="admin-button secondary" onClick={reload}>重新加载账号</UiButton></WorkspaceSection>;
  if (accounts.busy || organization.busy || roles.busy) return <WorkspaceState role="status" kind="loading">正在加载登录账号…</WorkspaceState>;
  if (!organization.data?.revision) return <p className="admin-muted">请先在组织与权限组页面保存该组织。</p>;
  return <WorkspaceSection className="admin-card">
    <div className="admin-card-heading"><WorkspacePageHeader compact level={2} title={<> 登录账号 </>}/></div>
    {enabled&&loginEnabled&&organization.data.managed&&organization.data.enabled&&<InviteAccount api={api} root={root} done={reload}/>}
    {!organization.data.managed && <p className="admin-footnote">该组织尚未启用成员校验；账号创建后，需在组织页面启用成员校验才能登录。</p>}
    <WorkspaceToolbar className="admin-row-actions"><UiButton intent="secondary" className="admin-button secondary" onClick={() => { setSelected(null);setVersion(value => value + 1); }}>新建登录账号</UiButton><UiButton intent="secondary" className="admin-button secondary" onClick={reload}>重新加载账号</UiButton></WorkspaceToolbar>
    <div className="admin-tenant-chips">{accounts.data?.items.map(account => <UiButton intent="secondary" className="admin-tenant-chip" key={account.userId} onClick={() => { setSelected(account);setVersion(value => value + 1); }}><span>{account.displayName} · {account.loginName}</span><small>{account.enabled ? account.hasPassword ? "密码已设置" : "未设置密码" : "账号已停用"}</small></UiButton>)}</div>
    {!accounts.data?.items.length && <p className="admin-muted">该租户尚无登录账号。</p>}
    <div className="admin-pager"><UiButton intent="secondary" className="admin-button secondary" disabled={!history.length} onClick={() => { setAfter(history[history.length - 1]);setHistory(history.slice(0,-1)); }}>上一页账号</UiButton><UiButton intent="secondary" className="admin-button secondary" disabled={!accounts.data?.hasMore} onClick={() => { setHistory([...history,after]);setAfter(accounts.data!.nextCursor); }}>下一页账号</UiButton></div>
    <AccountEditor key={version} api={api} root={root} initial={selected} roles={roles.data?.items || []} enabled={enabled} onSaved={(account, message) => { setSelected(account);setNotice(message);accounts.reload(); }} />
    {selected && oidcConfigured && <OidcBindingEditor key={`${selected.userId}:${selected.revision}`} api={api} root={root} account={selected} enabled={enabled} onSaved={revision => { setSelected({...selected,revision});if(accounts.data)accounts.setData({...accounts.data,items:accounts.data.items.map(item=>item.userId===selected.userId?{...item,revision}:item)});setNotice("企业身份绑定已保存，旧登录已撤销。"); }} />}
    {notice && <WorkspaceState role="status">{notice}</WorkspaceState>}
    {enabled&&loginEnabled&&selected&&<AccountInvitationActions key={`${selected.userId}:${selected.revision}`} api={api} path={`${root}/${encodeURIComponent(selected.userId)}`} done={reload}/>}
  </WorkspaceSection>;
}

type Binding = { revision: number; subject: string; issuer: string; clientId: string; configured: boolean };
function OidcBindingEditor({ api, root, account, enabled, onSaved }: { api: AdminApi; root: string; account: UserAccount; enabled: boolean; onSaved: (revision: number) => void }) {
  const path=`${root}/${encodeURIComponent(account.userId)}/oidc`;
  const resource=useResource<Binding>(api,path);
  const [draft,setDraft]=useState<string | null>(null),[busy,setBusy]=useState(false),[error,setError]=useState("");
  async function save(event:FormEvent) {
    event.preventDefault();if(busy || !resource.data)return;setBusy(true);setError("");
    try {const saved=await api<Binding>(path,{method:"PUT",body:JSON.stringify({revision:resource.data.revision,subject:draft??resource.data.subject})});onSaved(saved.revision);}
    catch(reason){setError(adminError(reason));}finally{setBusy(false);}
  }
  if(resource.busy)return <WorkspaceState role="status" kind="loading">正在加载企业身份绑定…</WorkspaceState>;
  return <WorkspaceForm onSubmit={save}>
    <WorkspacePageHeader compact level={3} title={<> 企业身份绑定 </>}/>
    {resource.data && <>
      <p className="admin-footnote">身份源：{resource.data.issuer}；客户端：{resource.data.clientId}</p>
      <WorkspaceFieldGroup className="admin-field-grid" disabled={!enabled || busy}><legend className="admin-sr-only">企业身份</legend>
        <label className="admin-field"><span>企业身份 subject</span><UiInput name="oidcSubject" maxLength={255} autoComplete="off" value={draft??resource.data.subject} onChange={e=>setDraft(e.target.value)} /></label>
      </WorkspaceFieldGroup>
      <p className="admin-footnote">填写身份源签发的精确 sub，区分大小写，不按邮箱自动关联。留空可解除绑定。保存会撤销该账号全部旧登录并取消活动任务。</p>
      <UiButton intent="primary" id="admin-oidc-binding-save" className="admin-button secondary" disabled={!enabled || busy}>保存企业身份绑定并撤销旧登录</UiButton>
    </>}
    <UiButton intent="secondary" type="button" className="admin-button secondary" disabled={busy} onClick={()=>{setDraft(null);setError("");resource.reload();}}>重新加载身份绑定</UiButton>
    {(error!=="" || resource.error!=null) && <WorkspaceState role="alert">{error || adminError(resource.error)}</WorkspaceState>}
  </WorkspaceForm>;
}

function AccountEditor({ api, root, initial, roles, enabled, onSaved }: { api: AdminApi; root: string; initial: UserAccount | null; roles: OrganizationRole[]; enabled: boolean; onSaved: (account: UserAccount, message: string) => void }) {
  const [account, setAccount] = useState(initial), [name, setName] = useState(""), [displayName, setDisplayName] = useState(initial?.displayName || "");
  const [active, setActive] = useState(initial?.enabled ?? true), [password, setPassword] = useState(""), [confirm, setConfirm] = useState("");
  const [roleIds, setRoleIds] = useState<string[]>([]), [busy, setBusy] = useState(false), [error, setError] = useState("");
  useEffect(()=>{if(initial)setAccount(old=>old?.userId===initial.userId?{...old,revision:initial.revision}:old);},[initial?.revision]);
  function validPassword(required: boolean) {
    if (!required && !password && !confirm) return true;
    if (password !== confirm || Array.from(password).length < 10 || Array.from(password).length > 128) { setError("请确认两次密码一致，长度为 10–128 个字符。");return false; }
    return true;
  }
  async function save(event: FormEvent, reset = false) {
    event.preventDefault();if (busy || !enabled) return;
    if ((!account || reset) && !validPassword(reset)) return;
    const secret = password;setPassword("");setConfirm("");setBusy(true);setError("");
    try {
      const path = account ? `${root}/${encodeURIComponent(account.userId)}${reset ? "/password" : ""}` : root;
      const body = account ? reset ? { password: secret, mustChangePassword: true, revision: account.revision } : { displayName, enabled: active, revision: account.revision } : { loginName: name, displayName, password: secret || null, mustChangePassword: true, roleIds };
      const saved = await api<UserAccount>(path, { method: account ? "PUT" : "POST", body: JSON.stringify(body) });
      setAccount(saved);setDisplayName(saved.displayName);setActive(saved.enabled);onSaved(saved, reset ? "密码已重置，旧登录已撤销；用户下次登录须修改密码。" : "登录账号已保存。");
    } catch (reason) { setError(adminError(reason)); }
    finally { setBusy(false); }
  }
  return <div className="admin-form">
    <WorkspaceForm onSubmit={save}>
      <WorkspacePageHeader compact level={3} title={<> {account ? `账号：${account.loginName}` : "创建登录账号"} </>}/>
      {account && <p className="admin-footnote">用户 ID：<span className="admin-account-user-id">{account.userId}</span>。权限组与 Agent 授权请在组织成员页面调整。</p>}
      <WorkspaceFieldGroup className="admin-field-grid" disabled={!enabled || busy}>
        <legend className="admin-sr-only">账号信息</legend>
        {!account && <label className="admin-field"><span>登录名</span><UiInput name="accountLoginName" required pattern="[A-Za-z0-9_.@-]{3,128}" maxLength={128} autoComplete="off" value={name} onChange={e => setName(e.target.value)} /></label>}
        <label className="admin-field"><span>账号显示名称</span><UiInput name="accountDisplayName" required maxLength={128} value={displayName} onChange={e => setDisplayName(e.target.value)} /></label>
        {account && <label><UiInput name="accountEnabled" type="checkbox" checked={active} onChange={e => setActive(e.target.checked)} />允许账号登录</label>}
      </WorkspaceFieldGroup>
      {!account && <>
        <WorkspaceFieldGroup disabled={!enabled || busy}><legend>初始成员权限组</legend><div className="admin-field-grid">{roles.map(role => <label key={role.id}><UiInput type="checkbox" aria-label={`账号权限组 ${role.id}`} checked={roleIds.includes(role.id)} onChange={e => setRoleIds(e.target.checked ? [...roleIds,role.id] : roleIds.filter(id => id !== role.id))} />{role.name}{!role.enabled && "（已停用）"}</label>)}</div></WorkspaceFieldGroup>
        <PasswordFields password={password} confirm={confirm} setPassword={setPassword} setConfirm={setConfirm} disabled={!enabled || busy} required={false} />
        <p className="admin-footnote">登录名在租户内不区分大小写。初始密码可暂不设置；设置后用户首次登录须改密。密码不会再次显示。</p>
      </>}
      {account && <p className="admin-footnote">停用或重新启用账号都会撤销其旧登录，并取消相关活动任务。成员停用和权限组限制仍然生效。</p>}
      <UiButton intent="primary" id="admin-account-save" className="admin-button primary" disabled={!enabled || busy}>{account ? "保存账号" : "创建账号"}</UiButton>
    </WorkspaceForm>
    {account && <WorkspaceForm onSubmit={e => save(e,true)}>
      <WorkspacePageHeader compact level={3} title={<> 重置密码 </>}/>
      <PasswordFields password={password} confirm={confirm} setPassword={setPassword} setConfirm={setConfirm} disabled={!enabled || busy} required />
      <p className="admin-footnote">重置将撤销该用户全部登录并取消相关活动任务；用户下次登录须修改密码。</p>
      <UiButton intent="secondary" id="admin-account-reset" className="admin-button secondary" disabled={!enabled || busy}>重置密码并撤销旧登录</UiButton>
    </WorkspaceForm>}
    {error && <WorkspaceState role="alert">{error}</WorkspaceState>}
  </div>;
}

function PasswordFields({ password, confirm, setPassword, setConfirm, disabled, required }: { password: string; confirm: string; setPassword: (value: string) => void; setConfirm: (value: string) => void; disabled: boolean; required: boolean }) {
  return <WorkspaceFieldGroup className="admin-field-grid" disabled={disabled}><legend>密码（10–128 个字符）</legend>
    <label className="admin-field"><span>设置密码</span><UiInput name="accountPassword" type="password" required={required} autoComplete="new-password" maxLength={256} value={password} onChange={e => setPassword(e.target.value)} /></label>
    <label className="admin-field"><span>确认设置密码</span><UiInput name="accountPasswordConfirm" type="password" required={required} autoComplete="new-password" maxLength={256} value={confirm} onChange={e => setConfirm(e.target.value)} /></label>
  </WorkspaceFieldGroup>;
}
