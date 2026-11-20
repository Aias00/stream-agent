import {WorkspaceFieldGroup} from './WorkspaceContent';
import {WorkspaceForm, WorkspaceSection, WorkspaceState} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {UiButton,UiInput} from "./ui";
import { useState, type FormEvent } from "react";
import { adminError, type AdminApi, type OrganizationRole, type UserAccount } from "./admin-api";
import { useResource } from "./admin-resource";
type Issued={account:UserAccount;token:string;expiresAt:number;publicOrigin:string};
type Info={eligible:boolean;pending:boolean;revocable:boolean;expiresAt:number;revision:number};
function Link({issued,done}:{issued:Issued;done:()=>void}) {
  const [copied,setCopied]=useState(false),[error,setError]=useState("");
  const url=`${issued.publicOrigin||location.origin}/invite.html#${issued.token}`;
  return <div><WorkspaceState role="status">邀请已生成，24 小时内仅可接受一次。通过可信渠道交付链接，用户将自行设置密码。</WorkspaceState><label>一次性邀请链接<UiInput name="invitationLink" readOnly autoComplete="off" value={url}/></label>
    <UiButton intent="secondary" type="button" onClick={()=>navigator.clipboard.writeText(url).then(()=>setCopied(true)).catch(()=>setError("自动复制失败，请手动复制链接。"))}>{copied?"已复制":"复制邀请链接"}</UiButton>{error&&<WorkspaceState role="alert">{error}</WorkspaceState>}<UiButton intent="secondary" type="button" onClick={done}>完成并刷新账号</UiButton></div>;
}
export function InviteAccount({api,root,done}:{api:AdminApi;root:string;done:()=>void}) {
  const [open,setOpen]=useState(false),[name,setName]=useState(""),[display,setDisplay]=useState(""),[selected,setSelected]=useState<string[]>([]),[busy,setBusy]=useState(false),[error,setError]=useState<unknown>(null),[issued,setIssued]=useState<Issued|null>(null);
  const roles=useResource<{items:OrganizationRole[]}>(api,root.replace(/\/accounts$/,"/roles"));
  async function submit(event:FormEvent){event.preventDefault();if(busy)return;setBusy(true);setError(null);try{setIssued(await api<Issued>(root+"/invitations",{method:"POST",body:JSON.stringify({loginName:name,displayName:display,roleIds:selected})}));}catch(reason){setError(reason);}finally{setBusy(false);}}
  return <WorkspaceSection aria-label="邀请开户"><UiButton intent="secondary" type="button" onClick={()=>setOpen(value=>!value)} disabled={busy}>邀请新账号</UiButton>{open&&(issued?<Link issued={issued} done={()=>{setIssued(null);setOpen(false);setName("");setDisplay("");setSelected([]);done();}}/>:<WorkspaceForm onSubmit={submit}><WorkspacePageHeader compact level={3} title={<> 邀请用户设置初始密码 </>}/><WorkspaceFieldGroup disabled={busy||roles.busy||!!roles.error}><legend>邀请账号资料</legend><label>邀请登录名<UiInput name="inviteLoginName" required minLength={3} maxLength={128} pattern="[A-Za-z0-9_.@-]{3,128}" value={name} onChange={event=>setName(event.target.value)}/></label><label>邀请显示名称<UiInput name="inviteDisplayName" required maxLength={128} value={display} onChange={event=>setDisplay(event.target.value)}/></label><WorkspaceFieldGroup><legend>邀请初始角色</legend>{roles.data?.items.filter(role=>role.enabled).map(role=><label key={role.id}><UiInput type="checkbox" aria-label={`邀请角色 ${role.id}`} checked={selected.includes(role.id)} onChange={event=>setSelected(event.target.checked?[...selected,role.id]:selected.filter(id=>id!==role.id))}/>{role.name}</label>)}</WorkspaceFieldGroup><UiButton intent="secondary" disabled={!selected.length}>生成一次性邀请</UiButton></WorkspaceFieldGroup>{Boolean(error||roles.error)&&<WorkspaceState role="alert">{adminError(error||roles.error)}</WorkspaceState>}</WorkspaceForm>)}</WorkspaceSection>;
}
export function AccountInvitationActions({api,path,done}:{api:AdminApi;path:string;done:()=>void}) {
  const info=useResource<Info>(api,path+"/invitation"),[busy,setBusy]=useState(false),[error,setError]=useState<unknown>(null),[issued,setIssued]=useState<Issued|null>(null);
  if(info.error)return <WorkspaceState role="alert">{adminError(info.error)}</WorkspaceState>;
  if(!info.data||!info.data.eligible&&!info.data.revocable)return null;
  async function change(revoke=false){if(busy||!info.data)return;setBusy(true);setError(null);try{if(revoke){await api(`${path}/invitation?revision=${info.data.revision}`,{method:"DELETE"});done();}else setIssued(await api<Issued>(path+"/invitation",{method:"POST",body:JSON.stringify({revision:info.data.revision})}));}catch(reason){setError(reason);}finally{setBusy(false);}}
  return <WorkspaceSection aria-label="账号邀请"><WorkspacePageHeader compact level={3} title={<> 账号邀请 </>}/>{issued?<Link issued={issued} done={done}/>:<><p>{info.data.pending?`邀请等待接受，到期 ${new Date(info.data.expiresAt).toLocaleString()}`:"没有当前可用邀请，请核对账号状态或撤销旧邀请。"}</p><p>重新生成会使旧链接失效；账号、成员或角色变更也会使旧邀请失效。</p><UiButton intent="secondary" type="button" disabled={busy||!info.data.eligible} onClick={()=>change()}>重新生成邀请</UiButton><UiButton intent="secondary" type="button" disabled={busy||!info.data.revocable} onClick={()=>change(true)}>撤销邀请</UiButton></>}{Boolean(error)&&<WorkspaceState role="alert">{adminError(error)}</WorkspaceState>}</WorkspaceSection>;
}
