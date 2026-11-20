import {WorkspaceSection, WorkspaceState} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {UiButton,UiInput,UiTextarea} from "./ui";
import {useRef,useState} from "react";
import {AdminApiError,adminError,type AdminApi} from "./admin-api";
type Permission={resource:string;actions:string[]};
type Policy={agentId:string;clientId:string;businessTenant:string;revision:number;permissions:Permission[]};
export function AgentAclEditor({api,agentId}:{api:AdminApi;agentId:string}){
 const [clientId,setClient]=useState(""),[tenant,setTenant]=useState(""),[policy,setPolicy]=useState<Policy|null>(null);
 const [text,setText]=useState("[]"),[busy,setBusy]=useState(false),[error,setError]=useState(""),[blocked,setBlocked]=useState(false),[message,setMessage]=useState("");
 const epoch=useRef(0);
 const path=`/agents/${encodeURIComponent(agentId)}/permissions`;
 function changeScope(change:()=>void){epoch.current++;change();setPolicy(null);setBusy(false);setBlocked(false);setMessage("");setError("");}
 async function load(){const token=++epoch.current;setBusy(true);setError("");setMessage("");
  try{const value=await api<Policy>(`${path}?${new URLSearchParams({clientId,businessTenant:tenant})}`);if(token!==epoch.current)return;
   if(value.agentId!==agentId||value.clientId!==clientId||value.businessTenant!==tenant)throw new Error("授权归属不匹配");
   setPolicy(value);setText(JSON.stringify(value.permissions,null,2));setBlocked(false);
  }catch(e){if(token===epoch.current)setError(adminError(e));}finally{if(token===epoch.current)setBusy(false);}
 }
 async function save(){if(!policy||busy||blocked)return;let mutationStarted=false;const token=epoch.current;setBusy(true);setError("");setMessage("");
  try{const permissions=JSON.parse(text);if(!Array.isArray(permissions))throw new Error("权限必须是 JSON 数组");
   mutationStarted=true;const value=await api<Policy>(path,{method:"PUT",body:JSON.stringify({...policy,permissions})});if(token!==epoch.current)return;
   if(value.agentId!==agentId||value.clientId!==clientId||value.businessTenant!==tenant||value.revision<=policy.revision)throw new Error("无法确认授权保存结果，请重新读取");
   setPolicy(value);setText(JSON.stringify(value.permissions,null,2));setMessage("Agent 权限已保存。");
  }catch(e){if(token===epoch.current){setError(e instanceof Error?e.message:adminError(e));if(mutationStarted&&(!(e instanceof AdminApiError)||![400,403].includes(e.status)))setBlocked(true);}}finally{if(token===epoch.current)setBusy(false);}
 }
 return <WorkspaceSection aria-label="Agent 资源授权">
  <WorkspacePageHeader compact level={3} title={<> 资源授权（ACL） </>}/><p>权限授予 Agent，按应用和租户隔离。独立保存，不随上方 Agent 配置提交；空权限列表表示拒绝全部资源访问。</p>
  <label className="admin-field">授权应用 ID<UiInput value={clientId} placeholder="应用 ID；原生会话留空" onChange={e=>changeScope(()=>setClient(e.target.value))}/></label>
  <label className="admin-field">授权租户<UiInput value={tenant} placeholder="应用业务租户或原生会话租户；空值仅匹配空租户" onChange={e=>changeScope(()=>setTenant(e.target.value))}/></label>
  <UiButton intent="secondary" type="button" disabled={busy} onClick={load}>读取 Agent 权限</UiButton>
  {policy&&<><p>权限版本 {policy.revision}</p><label className="admin-field">资源与动作授权 JSON<UiTextarea rows={10} value={text} disabled={busy} onChange={e=>{setText(e.target.value);setMessage("");}}/></label><UiButton intent="secondary" type="button" disabled={busy||blocked} onClick={save}>保存 Agent 权限</UiButton></>}
  {error&&<WorkspaceState role="alert">{error}{blocked?"；请先重新读取权限。":""}</WorkspaceState>}{message&&<WorkspaceState role="status">{message}</WorkspaceState>}
 </WorkspaceSection>;
}
