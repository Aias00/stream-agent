import { uuid } from './browser/uuid.js';
import {notifyAuthorityChange} from './unified-session';
import {useEffect,useRef,useState} from 'react';
import {WorkspaceForm,WorkspaceSection,WorkspaceState} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {UiButton,UiInput,UiSelect} from './ui';
import {adminError,tenantPath,type AdminApi,type UserAccount,type AccountPage} from './admin-api';
type Binding={tenant_id:string;user_id:string;enabled:boolean;revision:number};
type Directory={revision:number;items:Binding[]};
type Repo={scope_key:string;repository:string;client_id:string;business_tenant:string;business_subject:string;enabled:boolean};
type Mapping=Binding&{scope_key:string;repository:string};
export function PlatformAccessAdmin({api,tenant}:{api:AdminApi;tenant:string}){
 const [accounts,setAccounts]=useState<UserAccount[]>([]),[directory,setDirectory]=useState<Directory>(),[repos,setRepos]=useState<Repo[]>([]),[grants,setGrants]=useState<Mapping[]>([]);
 const [user,setUser]=useState(''),[repo,setRepo]=useState(''),[enabled,setEnabled]=useState(true),[source,setSource]=useState(''),[plan,setPlan]=useState<{path:string;body:object}>(),[error,setError]=useState(''),[busy,setBusy]=useState(false),[generation,setGeneration]=useState(0);
 const epoch=useRef(0);function edited(){epoch.current++;setPlan(undefined);setError('');}
 const account=accounts.find(a=>a.userId===user);
 useEffect(()=>{const abort=new AbortController();epoch.current++;setPlan(undefined);setUser('');setRepo('');setAccounts([]);setDirectory(undefined);setRepos([]);setGrants([]);setError('');
  void Promise.all([api<AccountPage>(tenantPath(tenant)+'/accounts?limit=100',{signal:abort.signal}),api<Directory>('/platform-authority',{signal:abort.signal}),api<{repositories:Repo[];grants:Mapping[]}>('/repository-mappings',{signal:abort.signal})]).then(([a,d,r])=>{if(abort.signal.aborted)return;setAccounts(a.items);setDirectory(d);setRepos(r.repositories);setGrants(r.grants);}).catch(e=>{if(!abort.signal.aborted)setError(adminError(e));});return()=>{epoch.current++;abort.abort();};
 },[api,tenant,generation]);
 async function preview(kind:'role'|'repository'){
  if(!account||!directory||!source.trim()||busy)return;const requestEpoch=++epoch.current;setBusy(true);setError('');setPlan(undefined);
  const common={operationId:uuid(),tenant,user,accountRevision:account.revision,enabled,authoritySource:source};
  let path='/platform-authority',body:object={...common,expectedRevision:directory.revision};
  if(kind==='repository'){
   const r=repos.find(r=>r.scope_key+'|'+r.repository===repo);if(!r){setBusy(false);return;}
   path='/repository-mappings';const old=grants.find(g=>g.tenant_id===tenant&&g.user_id===user&&g.scope_key===r.scope_key&&g.repository===r.repository);
   body={...common,scope:r.scope_key,repository:r.repository,client:r.client_id,businessTenant:r.business_tenant,businessSubject:r.business_subject,expectedRevision:old?.revision??0};
  }
  try{await api(path+'/plan',{method:'POST',body:JSON.stringify(body)});if(requestEpoch===epoch.current)setPlan({path,body});}catch(e){if(requestEpoch===epoch.current)setError(adminError(e));}finally{setBusy(false);}
 }
 async function apply(){if(!plan)return;setBusy(true);setError('');try{await api(plan.path,{method:'POST',body:JSON.stringify(plan.body)});setPlan(undefined);setGeneration(g=>g+1);notifyAuthorityChange();}catch(e){setError(adminError(e));}finally{setBusy(false);}}
 return <WorkspaceSection><WorkspacePageHeader compact level={3} title="账号角色与仓库授权" description="人的角色只有管理员和普通用户。仓库权限独立设置；管理员也须获得仓库授权。"/>
 <p>平台管理员可管理所有组织的平台设置。组织协作权限仅在原组织内生效，不授予平台管理员角色。</p>
 <ul>{directory?.items.filter(b=>b.enabled).map(b=><li key={b.tenant_id+b.user_id}>管理员 · {b.tenant_id} / {b.user_id}</li>)}</ul>
 <WorkspaceForm onSubmit={e=>e.preventDefault()} onChange={edited}>
 <label>当前组织账号<UiSelect disabled={busy} value={user} onChange={e=>{edited();setUser(e.target.value);}}><option value="">选择已有账号</option>{accounts.map(a=><option key={a.userId} value={a.userId}>{a.displayName} · {a.userId}</option>)}</UiSelect></label>
 <label>变更<UiSelect disabled={busy} value={enabled?'grant':'revoke'} onChange={e=>{edited();setEnabled(e.target.value==='grant');}}><option value="grant">授予</option><option value="revoke">撤销</option></UiSelect></label>
 <label>授权依据<UiInput disabled={busy} value={source} maxLength={512} onChange={e=>{edited();setSource(e.target.value);}} placeholder="记录已确认的授权来源"/></label>
 <UiButton type="button" intent="secondary" disabled={busy||!account||!source.trim()} onClick={()=>void preview('role')}>预览管理员角色变更</UiButton>
 <label>已有仓库范围<UiSelect disabled={busy} value={repo} onChange={e=>{edited();setRepo(e.target.value);}}><option value="">选择已登记的仓库范围</option>{repos.map(r=><option key={r.scope_key+r.repository} value={r.scope_key+'|'+r.repository}>{r.repository} · {r.client_id} / {r.business_tenant} / {r.business_subject}</option>)}</UiSelect></label>
 <UiButton type="button" intent="secondary" disabled={busy||!account||!repo||!source.trim()} onClick={()=>void preview('repository')}>预览仓库授权变更</UiButton>
 </WorkspaceForm>
 {plan&&<section aria-label="授权变更预览"><WorkspacePageHeader compact level={3} title="授权变更预览"/><pre>{JSON.stringify(plan.body,null,2)}</pre><UiButton type="button" intent="primary" disabled={busy} onClick={()=>void apply()}>应用已预览的变更</UiButton></section>}
 {error&&<WorkspaceState role="alert">{error}</WorkspaceState>}
 </WorkspaceSection>;
}
