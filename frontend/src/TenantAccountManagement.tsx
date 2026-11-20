import {WorkspaceFieldGroup} from './WorkspaceContent';
import {WorkspaceForm, WorkspaceState} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {UiButton,UiInput} from "./ui";
import { useState, type FormEvent } from "react";
import { adminError, type AccountPage, type AdminApi, type OrganizationRole, type UserAccount } from "./admin-api";
import { useResource } from "./admin-resource";
import { InviteAccount, AccountInvitationActions } from "./AccountInvitations";

interface Detail { account:UserAccount; editable:boolean; canResetPassword:boolean; memberEnabled:boolean }
function Failure({error}:{error:unknown}){return error!=null?<WorkspaceState role="alert">{adminError(error)}</WorkspaceState>:null;}
export function TenantAccountManagement({api,capabilities}:{api:AdminApi;capabilities:string[]}) {
  const [after,setAfter]=useState(""),[user,setUser]=useState<string|null>(null),[creating,setCreating]=useState(false),[version,setVersion]=useState(0);
  const resource=useResource<AccountPage>(api,`/accounts?limit=50&after=${encodeURIComponent(after)}`);
  const canCreate=capabilities.includes("accounts");
  return <><WorkspacePageHeader compact level={2} title={<> 登录账号 </>}/><p>维护委派范围内的普通账号。管理员、超出范围的账号和仅企业登录账号的密码入口由全局后台管理。</p>
    {canCreate&&<InviteAccount api={api} root="/accounts" done={resource.reload}/>}
    <div className="tenant-admin-actions">{canCreate&&<UiButton intent="secondary" type="button" onClick={()=>{setUser(null);setCreating(true);setVersion(v=>v+1);}}>新建账号</UiButton>}<UiButton intent="secondary" type="button" onClick={resource.reload}>刷新账号列表</UiButton></div>
    <Failure error={resource.error}/>{resource.busy&&<WorkspaceState role="status" kind="loading">正在读取账号列表…</WorkspaceState>}
    <div className="tenant-admin-list">{resource.data?.items.map(account=><UiButton intent="secondary" key={account.userId} type="button" onClick={()=>{setUser(account.userId);setCreating(false);}}>{account.displayName} · {account.loginName}{!account.enabled&&"（已停用）"}</UiButton>)}</div>
    <div className="tenant-admin-actions"><UiButton intent="secondary" type="button" onClick={()=>setAfter("")}>账号首页</UiButton>{resource.data?.hasMore&&<UiButton intent="secondary" type="button" onClick={()=>setAfter(resource.data!.nextCursor)}>下一页账号</UiButton>}</div>
    {creating&&canCreate&&<CreateAccount key={version} api={api} saved={account=>{setCreating(false);setUser(account.userId);resource.reload();}}/>}
    {user&&<AccountDetail key={user} api={api} user={user} saved={resource.reload}/>}</>;
}
function PasswordFields({value,confirm,change,confirmChange,disabled}:{value:string;confirm:string;change:(value:string)=>void;confirmChange:(value:string)=>void;disabled:boolean}) {
  return <WorkspaceFieldGroup disabled={disabled}><legend>临时密码（10–128 个字符）</legend><label>临时密码<UiInput name="tenantAccountPassword" type="password" required maxLength={256} autoComplete="new-password" value={value} onChange={e=>change(e.target.value)}/></label><label>确认临时密码<UiInput name="tenantAccountPasswordConfirm" type="password" required maxLength={256} autoComplete="new-password" value={confirm} onChange={e=>confirmChange(e.target.value)}/></label></WorkspaceFieldGroup>;
}
function validPassword(value:string,confirm:string){return value===confirm&&Array.from(value).length>=10&&Array.from(value).length<=128;}
function CreateAccount({api,saved}:{api:AdminApi;saved:(account:UserAccount)=>void}) {
  const roles=useResource<{items:OrganizationRole[]}>(api,"/roles");
  const [name,setName]=useState(""),[display,setDisplay]=useState(""),[selected,setSelected]=useState<string[]>([]),[password,setPassword]=useState(""),[confirm,setConfirm]=useState(""),[busy,setBusy]=useState(false),[error,setError]=useState<unknown>(null),[validation,setValidation]=useState("");
  async function submit(event:FormEvent){event.preventDefault();if(busy)return;setError(null);setValidation("");if(!selected.length){setValidation("请选择至少一个可分配权限组。");return;}if(!validPassword(password,confirm)){setValidation("两次密码须一致，长度为 10–128 个字符。");return;}const secret=password;setPassword("");setConfirm("");setBusy(true);try{saved(await api<UserAccount>("/accounts",{method:"POST",body:JSON.stringify({loginName:name,displayName:display,password:secret,mustChangePassword:true,roleIds:selected})}));}catch(reason){setError(reason);}finally{setBusy(false);}}
  return <WorkspaceForm onSubmit={submit}><WorkspacePageHeader compact level={3} title={<> 新建普通账号 </>}/><WorkspaceFieldGroup disabled={busy||roles.busy||!!roles.error}><legend>账号资料</legend><label>登录名<UiInput name="tenantAccountLogin" required minLength={3} maxLength={128} pattern="[A-Za-z0-9_.@-]{3,128}" autoComplete="off" value={name} onChange={e=>setName(e.target.value)}/></label><label>显示名称<UiInput name="tenantAccountDisplayName" required maxLength={128} value={display} onChange={e=>setDisplay(e.target.value)}/></label>
    <WorkspaceFieldGroup><legend>初始权限组</legend><div className="tenant-admin-checks">{roles.data?.items.map(role=><label key={role.id}><UiInput type="checkbox" aria-label={`账号初始权限组 ${role.id}`} checked={selected.includes(role.id)} onChange={e=>setSelected(e.target.checked?[...selected,role.id]:selected.filter(id=>id!==role.id))}/>{role.name}{!role.enabled&&"（已停用）"}</label>)}</div></WorkspaceFieldGroup>
    <PasswordFields value={password} confirm={confirm} change={setPassword} confirmChange={setConfirm} disabled={busy}/><p>首次登录必须修改临时密码。创建不会授予租户管理权限。</p><UiButton intent="primary" id="tenant-account-create">创建普通账号</UiButton></WorkspaceFieldGroup><Failure error={roles.error||error}/>{validation&&<WorkspaceState role="alert">{validation}</WorkspaceState>}</WorkspaceForm>;
}
function AccountDetail({api,user,saved}:{api:AdminApi;user:string;saved:()=>void}) {
  const resource=useResource<Detail>(api,`/accounts/${encodeURIComponent(user)}`);
  if(resource.busy)return <WorkspaceState role="status" kind="loading">正在读取账号…</WorkspaceState>;
  if(resource.error)return <Failure error={resource.error}/>;
  return resource.data&&<AccountEditor api={api} detail={resource.data} saved={saved} reload={resource.reload}/>;
}
function AccountEditor({api,detail,saved,reload}:{api:AdminApi;detail:Detail;saved:()=>void;reload:()=>void}) {
  const [account,setAccount]=useState(detail.account),[display,setDisplay]=useState(detail.account.displayName),[enabled,setEnabled]=useState(detail.account.enabled),[password,setPassword]=useState(""),[confirm,setConfirm]=useState(""),[busy,setBusy]=useState(false),[error,setError]=useState<unknown>(null),[notice,setNotice]=useState("");
  const root=`/accounts/${encodeURIComponent(account.userId)}`;
  async function update(event:FormEvent,reset=false){event.preventDefault();if(busy)return;setError(null);setNotice("");if(reset&&!validPassword(password,confirm)){setNotice("两次密码须一致，长度为 10–128 个字符。");return;}const secret=password;if(reset){setPassword("");setConfirm("");}setBusy(true);try{const result=await api<UserAccount>(root+(reset?"/password":""),{method:"PUT",body:JSON.stringify(reset?{password:secret,mustChangePassword:true,revision:account.revision}:{displayName:display,enabled,revision:account.revision})});setAccount(result);setNotice(reset?"密码已重置，旧登录已撤销，下次密码登录必须改密。":"账号资料已保存。");saved();}catch(reason){setError(reason);}finally{setBusy(false);}}
  return <><WorkspacePageHeader compact level={3} title={<> 账号：{account.loginName} </>}/><p>{account.userId}</p>{!detail.editable&&!detail.canResetPassword&&<WorkspaceState role="status">此账号受保护或超出委派范围，仅全局管理员可修改。</WorkspaceState>}{!detail.memberEnabled&&<p>成员当前停用；仅启用账号不会重新启用成员。</p>}
    <WorkspaceForm onSubmit={e=>update(e)}><WorkspaceFieldGroup disabled={busy||!detail.editable}><legend>账号资料</legend><label>账号显示名称<UiInput name="tenantAccountDisplayName" required maxLength={128} value={display} onChange={e=>{setDisplay(e.target.value);setNotice("");}}/></label><label><UiInput type="checkbox" aria-label="普通账号可用" checked={enabled} onChange={e=>{setEnabled(e.target.checked);setNotice("");}}/>账号可用</label><p>停用将撤销该账号全部登录并取消活动任务；重新启用不会恢复旧登录。</p><UiButton intent="secondary" id="tenant-account-save">保存账号资料</UiButton></WorkspaceFieldGroup></WorkspaceForm>
    {detail.canResetPassword&&<WorkspaceForm onSubmit={e=>update(e,true)}><PasswordFields value={password} confirm={confirm} change={v=>{setPassword(v);setNotice("");}} confirmChange={v=>{setConfirm(v);setNotice("");}} disabled={busy}/><p>重置会撤销全部旧登录并取消活动任务，用户下次密码登录必须改密。账号资料中未保存的修改不会随重置提交。</p><UiButton intent="secondary" id="tenant-account-password" disabled={busy}>重置密码并撤销旧登录</UiButton></WorkspaceForm>}
    {!account.hasPassword&&<p>此账号没有本地密码；普通重置不可用。邀请开户账号可通过邀请初始化密码。</p>}
    {detail.editable&&<AccountInvitationActions key={`${account.userId}:${account.revision}`} api={api} path={root} done={()=>{saved();reload();}}/>}
    <UiButton intent="secondary" type="button" disabled={busy} onClick={reload}>重新加载账号</UiButton><Failure error={error}/>{notice&&<WorkspaceState role="status">{notice}</WorkspaceState>}</>;
}
