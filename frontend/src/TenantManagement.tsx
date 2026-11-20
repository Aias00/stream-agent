import type {WorkspaceDialogHandle} from './WorkspaceContent';
import {WorkspaceSectionNav, WorkspaceFieldGroup, WorkspaceRecord} from './WorkspaceContent';
import {WorkspaceDialog, WorkspaceForm, WorkspaceSection, WorkspaceState} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {UiSelect,UiButton,UiInput} from "./ui";
import { useEffect, useMemo, useRef, useState, type FormEvent } from "react";
import { createPortal } from "react-dom";
import type { ChatController } from "/chat-controller.js";
import { AdminApiError, adminError, type AdminApi, type AuditEntry, type MemberPage, type OrganizationMember, type OrganizationRole, type Page } from "./admin-api";
import { useResource } from "./admin-resource";
import type { TenantGrant } from "./TenantAdministratorGrant";
import "./tenant-management.css";
import { SharedKnowledgeAdmin } from "./SharedKnowledgeAdmin";
import { TenantAccountManagement } from "./TenantAccountManagement";

interface Identity { tenant:string; user:string; organizationName:string; userLoginEnabled:boolean; grant:TenantGrant; agents:{id:string;name:string}[] }
export function TenantManagement({controller}:{controller:ChatController}) {
  const [open,setOpen]=useState(false);
  return <><UiButton type="button" intent="ghost" id="open-tenant-admin" onClick={()=>setOpen(true)}>组织协作</UiButton>{open&&createPortal(<ManagementDialog controller={controller} close={()=>setOpen(false)}/>,document.body)}</>;
}
function ManagementDialog({controller,close}:{controller:ChatController;close:()=>void}) {
  const ref=useRef<WorkspaceDialogHandle>(null),[denied,setDenied]=useState(false),[tab,setTab]=useState("members");
  const api:AdminApi=useMemo(()=>async<T,>(path:string,options:RequestInit={})=>{try{return await controller.tenantAdminRequest<T>(path,options);}catch(error){const status=(error as {status?:number}).status;if(status===401||status===403)setDenied(true);throw status?new AdminApiError(status,"tenant_admin_request_failed"):error;}},[controller]);
  const identity=useResource<Identity>(api,"/me");
  useEffect(()=>{ref.current?.showModal();},[]);
  const profile=denied?null:identity.data,capabilities=profile?.grant.capabilities||[];
  const tabs=[{id:"members",name:"成员"},{id:"roles",name:"权限组"},{id:"audit",name:"审计"},{id:"accounts",name:"账号"},{id:"knowledge",name:"知识库"}].filter(item=>item.id==="accounts"?profile?.userLoginEnabled&&(capabilities.includes("accounts")||capabilities.includes("credentials")):capabilities.includes(item.id));
  const selected=tabs.some(item=>item.id===tab)?tab:tabs[0]?.id;
  return <WorkspaceDialog ref={ref} className="tenant-admin-dialog" onCancel={e=>{e.preventDefault();close();}} aria-label="组织协作">
    <WorkspacePageHeader compact level={1} title="组织协作" description={profile?`${profile.organizationName} · ${profile.tenant} / ${profile.user}`:undefined} actions={<UiButton intent="secondary" type="button" onClick={close} aria-label="关闭组织协作">关闭</UiButton>}/>
    <div className="tenant-admin-content">
      {(denied||Boolean(identity.error))&&<WorkspaceState role="alert">{denied?"当前登录未获组织协作授权，或授权已变更。请联系平台管理员。":adminError(identity.error)}</WorkspaceState>}
      <UiButton intent="secondary" type="button" disabled={identity.busy} onClick={()=>{setDenied(false);identity.reload();}}>重新验证管理权限</UiButton>
      {identity.busy&&<WorkspaceState role="status" kind="loading">正在验证组织协作权限…</WorkspaceState>}
      {profile&&<><WorkspaceSectionNav label="组织协作功能" value={selected} items={tabs} onChange={setTab}/>
        <WorkspaceSection key={`${profile.tenant}:${profile.user}:${profile.grant.revision}:${selected}`}>{selected==="members"&&<Members api={api}/>} {selected==="roles"&&<Roles api={api} identity={profile}/>} {selected==="audit"&&<Audit api={api}/>} {selected==="accounts"&&<TenantAccountManagement api={api} capabilities={capabilities}/>} {selected==="knowledge"&&<SharedKnowledgeAdmin api={api} tenant={profile.tenant} enabled delegated/>}</WorkspaceSection></>}
    </div></WorkspaceDialog>;
}
function Failure({error}:{error:unknown}){return error!=null?<WorkspaceState role="alert">{adminError(error)}</WorkspaceState>:null;}
function Members({api}:{api:AdminApi}) {
  const [after,setAfter]=useState(""),[user,setUser]=useState(""),[input,setInput]=useState("");
  const members=useResource<MemberPage>(api,`/members?limit=50&after=${encodeURIComponent(after)}`);
  return <><WorkspacePageHeader compact level={2} title={<> 组织成员 </>}/><p>维护普通成员的权限组与可用状态。管理员及超出委派范围的成员由全局后台维护。</p>
    <Failure error={members.error}/><div className="tenant-admin-list">{members.data?.items.map(member=><UiButton intent="secondary" key={member.userId} type="button" onClick={()=>setUser(member.userId)}>{member.displayName} · {member.userId}{!member.enabled&&"（已停用）"}</UiButton>)}</div>
    <div className="tenant-admin-actions"><UiButton intent="secondary" type="button" onClick={()=>setAfter("")}>首页</UiButton>{members.data?.hasMore&&<UiButton intent="secondary" type="button" onClick={()=>setAfter(members.data!.nextCursor)}>下一页</UiButton>}</div>
    <WorkspaceForm onSubmit={e=>{e.preventDefault();setUser(input);}}><label>成员用户 ID<UiInput name="tenantMemberUser" required maxLength={128} pattern="[A-Za-z0-9_.:@-]{1,128}" value={input} onChange={e=>setInput(e.target.value)}/></label><UiButton intent="secondary">读取或新建成员</UiButton></WorkspaceForm>
    {user&&<MemberEditor key={user} api={api} user={user} saved={members.reload}/>}</>;
}
function MemberEditor({api,user,saved}:{api:AdminApi;user:string;saved:()=>void}) {
  const path=`/members/${encodeURIComponent(user)}`,resource=useResource<{member:OrganizationMember;editable:boolean}>(api,path),roles=useResource<{items:OrganizationRole[]}>(api,"/roles");
  const [draft,setDraft]=useState<OrganizationMember|null>(null),[busy,setBusy]=useState(false),[error,setError]=useState<unknown>(null),[success,setSuccess]=useState(false);
  useEffect(()=>{if(resource.data){setDraft(resource.data.member);setSuccess(false);setError(null);}},[resource.data]);
  function edit(next:OrganizationMember){setDraft(next);setSuccess(false);setError(null);}
  async function save(e:FormEvent){e.preventDefault();if(!draft||busy)return;setBusy(true);setError(null);setSuccess(false);try{setDraft(await api<OrganizationMember>(path,{method:"PUT",body:JSON.stringify(draft)}));setSuccess(true);saved();}catch(reason){setError(reason);}finally{setBusy(false);}}
  if(resource.busy||roles.busy)return <WorkspaceState role="status" kind="loading">正在读取成员…</WorkspaceState>;
  if(resource.error||roles.error)return <Failure error={resource.error||roles.error}/>;
  return draft&&<WorkspaceForm onSubmit={save}><WorkspacePageHeader compact level={3} title={<> 成员：{user} </>}/>{!resource.data?.editable&&<WorkspaceState role="status">此成员受保护或超出委派范围，仅平台管理员可修改。</WorkspaceState>}
    <WorkspaceFieldGroup disabled={busy||!resource.data?.editable}><legend>成员策略</legend><label>显示名称<UiInput name="tenantMemberName" required maxLength={128} value={draft.displayName} onChange={e=>edit({...draft,displayName:e.target.value})}/></label><label><UiInput type="checkbox" aria-label="租户成员可用" checked={draft.enabled} onChange={e=>edit({...draft,enabled:e.target.checked})}/>成员可用</label>
      <div className="tenant-admin-checks">{roles.data?.items.map(role=><label key={role.id}><UiInput type="checkbox" aria-label={`分配权限组 ${role.id}`} checked={draft.roleIds.includes(role.id)} onChange={e=>edit({...draft,roleIds:e.target.checked?[...draft.roleIds,role.id]:draft.roleIds.filter(id=>id!==role.id)})}/>{role.name}{!role.enabled&&"（已停用）"}</label>)}</div><p>停用成员会撤销其应用登录及关联活动任务；重新启用后需重新登录。</p><UiButton intent="secondary" id="tenant-member-save">保存成员</UiButton></WorkspaceFieldGroup>
    <UiButton intent="secondary" type="button" disabled={busy} onClick={resource.reload}>重新加载成员</UiButton><Failure error={error}/>{success&&<WorkspaceState role="status">成员已保存。</WorkspaceState>}</WorkspaceForm>;
}
function Roles({api,identity}:{api:AdminApi;identity:Identity}) {
  const resource=useResource<{items:OrganizationRole[]}>(api,"/roles"),[selected,setSelected]=useState("");
  const empty:OrganizationRole={id:"",revision:0,name:"",enabled:true,permissions:[],allowedAgents:[],updatedAt:0};
  const [draft,setDraft]=useState(empty),[busy,setBusy]=useState(false),[error,setError]=useState<unknown>(null),[success,setSuccess]=useState(false);
  function edit(next:OrganizationRole){setDraft(next);setError(null);setSuccess(false);}
  async function save(e:FormEvent){e.preventDefault();if(busy)return;setBusy(true);setError(null);setSuccess(false);try{const saved=await api<OrganizationRole>(`/roles/${encodeURIComponent(draft.id)}`,{method:"PUT",body:JSON.stringify(draft)});setDraft(saved);setSelected(saved.id);resource.setData({items:[...(resource.data?.items||[]).filter(role=>role.id!==saved.id),saved]});setSuccess(true);}catch(reason){setError(reason);}finally{setBusy(false);}}
  return <><WorkspacePageHeader compact level={2} title={<> 组织权限组 </>}/><p>只显示可管理的权限组。权限组权限和 Agent 不能超出委派上限。</p><Failure error={resource.error}/>
    <label>选择权限组<UiSelect aria-label="租户权限组" disabled={busy} value={selected} onChange={e=>{setSelected(e.target.value);edit(resource.data?.items.find(role=>role.id===e.target.value)||empty);}}><option value="">新建权限组</option>{resource.data?.items.map(role=><option key={role.id} value={role.id}>{role.name} · {role.id}</option>)}</UiSelect></label>
    <WorkspaceForm onSubmit={save}><WorkspaceFieldGroup disabled={busy||resource.busy||!!resource.error}><legend>权限组策略</legend><label>权限组 ID<UiInput name="tenantRoleId" required maxLength={64} pattern="[A-Za-z0-9_-]{1,64}" readOnly={draft.revision>0} value={draft.id} onChange={e=>edit({...draft,id:e.target.value})}/></label><label>权限组名称<UiInput name="tenantRoleName" required maxLength={128} value={draft.name} onChange={e=>edit({...draft,name:e.target.value})}/></label><label><UiInput type="checkbox" aria-label="租户权限组可用" checked={draft.enabled} onChange={e=>edit({...draft,enabled:e.target.checked})}/>权限组可用</label>
      <WorkspaceFieldGroup><legend>业务权限</legend><div className="tenant-admin-checks">{identity.grant.permissions.map(permission=><label key={permission}><UiInput type="checkbox" aria-label={`租户权限组权限 ${permission}`} checked={draft.permissions.includes(permission)} onChange={e=>edit({...draft,permissions:e.target.checked?[...draft.permissions,permission]:draft.permissions.filter(p=>p!==permission)})}/>{permission}</label>)}</div></WorkspaceFieldGroup>
      <WorkspaceFieldGroup><legend>Agent 范围</legend><div className="tenant-admin-checks">{identity.agents.map(agent=><label key={agent.id}><UiInput type="checkbox" aria-label={`租户权限组 Agent ${agent.id}`} checked={draft.allowedAgents?.includes(agent.id)||false} onChange={e=>edit({...draft,allowedAgents:e.target.checked?[...(draft.allowedAgents||[]),agent.id]:(draft.allowedAgents||[]).filter(id=>id!==agent.id)})}/>{agent.name}</label>)}</div></WorkspaceFieldGroup><UiButton intent="primary" id="tenant-role-save">保存权限组</UiButton></WorkspaceFieldGroup>
      <UiButton intent="secondary" type="button" disabled={busy} onClick={()=>{resource.reload();setSelected("");edit(empty);}}>重新加载权限组</UiButton><Failure error={error}/>{success&&<WorkspaceState role="status">权限组已保存。</WorkspaceState>}</WorkspaceForm></>;
}
function Audit({api}:{api:AdminApi}) {
  const [cursors,setCursors]=useState([""]),resource=useResource<Page<AuditEntry>>(api,`/audit?limit=50&cursor=${encodeURIComponent(cursors[cursors.length-1])}`);
  return <><WorkspacePageHeader compact level={2} title={<> 组织管理审计 </>}/><UiButton intent="secondary" type="button" disabled={resource.busy} onClick={()=>{setCursors([""]);resource.reload();}}>刷新审计记录</UiButton><Failure error={resource.error}/><div className="tenant-admin-list">{resource.data?.items.map(entry=><WorkspaceRecord key={entry.auditId}><strong>{entry.action}</strong><p>{new Date(entry.createdAt).toLocaleString()} · {entry.userId}</p><pre>{JSON.stringify(entry.details,null,2)}</pre></WorkspaceRecord>)}</div><div className="tenant-admin-actions"><UiButton intent="secondary" type="button" disabled={resource.busy||cursors.length===1} onClick={()=>setCursors(old=>old.slice(0,-1))}>上一页</UiButton><UiButton intent="secondary" type="button" disabled={resource.busy||!resource.data?.hasMore||!resource.data.nextCursor} onClick={()=>{if(resource.data?.nextCursor)setCursors(old=>[...old,resource.data!.nextCursor!]);}}>下一页</UiButton></div></>;
}
