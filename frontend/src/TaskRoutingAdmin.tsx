import {WorkspaceFieldGroup} from './WorkspaceContent';
import {WorkspaceSection, WorkspaceState, WorkspaceToolbar} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {UiSelect,UiButton,UiInput,UiTextarea} from "./ui";
import {useEffect,useRef,useState} from "react";
import {AdminApiError,adminError,type AdminApi} from "./admin-api";
import {useResource} from "./admin-resource";

type Binding={revision:number;policyId:string;policyVersion:string;mode:"ACTIVE"|"SHADOW"|"DISABLED"};
type PolicyRow={policy_id:string;policy_version:string;enabled:boolean;policy_hash:string};
type BindingHistory={revision:number;policy_id:string;policy_version:string;mode:Binding["mode"]};
type Publication={policy:{id:string;version:string;[key:string]:unknown};hash:string;enabled:boolean};
const example=JSON.stringify({id:"default",version:"1",rules:[{id:"explicit-command",priority:100,all:[{pointer:"/text",operator:"COMMAND",value:"/review"}],target:{id:"review",version:"1"}}],defaultTarget:null},null,2);

/** Console policy editing never handles raw application secrets or dispatches business work. */
export function TaskRoutingAdmin({api,clientId}:{api:AdminApi;clientId:string}){
 const root=`/integrations/clients/${encodeURIComponent(clientId)}/routing`;
 const policies=useResource<{items:PolicyRow[]}>(api,`${root}/policies`);
 const binding=useResource<Binding>(api,`${root}/binding`);
 const keys=useResource<{items:{id:string;revoked:boolean;expiresAt:number;scopes:string[]}[]}>(api,`/integrations/clients/${encodeURIComponent(clientId)}/keys`);
 const [editor,setEditor]=useState(example),[draft,setDraft]=useState<Binding>({revision:0,policyId:"default",policyVersion:"1",mode:"SHADOW"});
 const [busy,setBusy]=useState(false),[error,setError]=useState(""),[notice,setNotice]=useState(""),[uncertain,setUncertain]=useState(false);
 const [keyId,setKeyId]=useState(""),[sample,setSample]=useState(JSON.stringify({text:"/review",input:{text:"Review this request"}},null,2));
 const [preview,setPreview]=useState<unknown>(null),[history,setHistory]=useState<BindingHistory[]>([]);const active=useRef(true),operation=useRef(0);
 useEffect(()=>{active.current=true;return()=>{active.current=false;operation.current++;};},[]);
 useEffect(()=>{if(binding.data)setDraft(binding.data);},[binding.data]);
 const disabled=policies.error instanceof AdminApiError&&policies.error.status===404;
 const validKeys=(keys.data?.items||[]).filter(key=>!key.revoked&&key.expiresAt>Date.now()&&key.scopes.includes("tasks:create"));
 async function work(action:()=>Promise<void>,mutating=false){if(busy)return;const token=++operation.current;setBusy(true);setError("");setNotice("");try{await action();}catch(reason){if(active.current&&operation.current===token){setError(adminError(reason));if(mutating&&(!(reason instanceof AdminApiError)||reason.status>=500||reason.status===408))setUncertain(true);}}finally{if(active.current&&operation.current===token)setBusy(false);}}
 async function publish(){const value=JSON.parse(editor);const saved=await api<Publication>(`${root}/policies`,{method:"POST",body:JSON.stringify(value)});if(active.current){setNotice(`已发布 ${saved.policy.id}@${saved.policy.version}；尚未改变活动绑定。`);policies.reload();}}
 async function saveBinding(){const saved=await api<Binding>(`${root}/binding`,{method:"PUT",body:JSON.stringify(draft)});if(active.current){setDraft(saved);binding.setData(saved);setNotice(`已保存路由修订 ${saved.revision} · ${saved.mode}`);}}
 async function confirm(){policies.reload();const current=await api<Binding>(`${root}/binding`).catch(reason=>{if(reason instanceof AdminApiError&&reason.status===404)return null;throw reason;});if(active.current){if(current){setDraft(current);binding.setData(current);}setUncertain(false);setNotice("已刷新发布列表和绑定状态；请核对版本后继续。");}}
 async function readPolicy(row:PolicyRow){const published=await api<Publication>(`${root}/policies/${encodeURIComponent(row.policy_id)}/versions/${encodeURIComponent(row.policy_version)}`);if(active.current){setEditor(JSON.stringify(published.policy,null,2));setDraft(value=>({...value,policyId:published.policy.id,policyVersion:published.policy.version}));}}
 if(disabled)return <WorkspaceSection className="admin-card" title={<> 自动任务路由 </>}><p>当前部署未启用应用任务路由。</p></WorkspaceSection>;
 return <WorkspaceSection className="admin-card" title={<> 自动任务路由 · {clientId} </>}><p className="admin-footnote">显式目标优先，其次是有优先级的规则和默认目标。目标必须已经发布并授权。影子模式只评估建议，实际执行仍使用请求指定的目标；试跑不会创建任务或调用模型。</p>
 {policies.error!=null&&<WorkspaceState role="alert">{adminError(policies.error)}</WorkspaceState>}
 <details><summary>发布规则版本</summary><label className="admin-field"><span>规则策略 JSON</span><UiTextarea aria-label="路由策略 JSON" rows={16} value={editor} disabled={busy||uncertain} onChange={event=>setEditor(event.target.value)}/></label><UiButton intent="secondary" type="button" className="admin-button" disabled={busy||uncertain} onClick={()=>void work(publish,true)}>发布路由版本</UiButton><p className="admin-footnote">相同版本内容不可覆盖。修改规则请发布新版本；支持 EQUALS、EXISTS、COMMAND，不执行任意脚本或正则。</p></details>
 <WorkspaceToolbar className="admin-row-actions">{policies.data?.items.map(row=><UiButton intent="secondary" type="button" className="admin-button secondary" disabled={busy||uncertain} key={`${row.policy_id}@${row.policy_version}`} onClick={()=>void work(()=>readPolicy(row))}>{row.policy_id}@{row.policy_version} · {row.enabled?"启用":"停用"}</UiButton>)}</WorkspaceToolbar>
 <WorkspaceFieldGroup className="admin-field-grid" disabled={busy||uncertain||binding.busy}><label className="admin-field"><span>活动策略 ID</span><UiInput value={draft.policyId} onChange={event=>setDraft({...draft,policyId:event.target.value})}/></label><label className="admin-field"><span>活动版本</span><UiInput value={draft.policyVersion} onChange={event=>setDraft({...draft,policyVersion:event.target.value})}/></label><label className="admin-field"><span>路由模式</span><UiSelect value={draft.mode} onChange={event=>setDraft({...draft,mode:event.target.value as Binding["mode"]})}><option value="SHADOW">影子评估</option><option value="ACTIVE">自动派发</option><option value="DISABLED">停用</option></UiSelect></label></WorkspaceFieldGroup>
 <p className="admin-footnote">当前修订 {binding.data?.revision??0}。选择历史策略版本后保存，会创建新的绑定修订，不影响已接受任务。</p>
 {binding.error!=null&&!(binding.error instanceof AdminApiError&&binding.error.status===404)&&<WorkspaceState role="alert">{adminError(binding.error)}</WorkspaceState>}
 <WorkspaceToolbar className="admin-row-actions"><UiButton intent="secondary" type="button" className="admin-button" disabled={busy||uncertain||binding.busy} onClick={()=>void work(saveBinding,true)}>保存路由绑定</UiButton><UiButton intent="secondary" type="button" className="admin-button secondary" disabled={busy} onClick={()=>void work(confirm)}>读取状态并确认</UiButton><UiButton intent="secondary" type="button" className="admin-button secondary" disabled={busy} onClick={()=>void work(async()=>{const value=await api<{items:BindingHistory[]}>(`${root}/binding/history`);if(active.current)setHistory(value.items);})}>查看绑定历史</UiButton></WorkspaceToolbar>
 {history.map(row=><p key={row.revision}>修订 {row.revision} · {row.policy_id}@{row.policy_version} · {row.mode}</p>)}
 <WorkspacePageHeader compact level={3} title={<> 规则试跑 </>}/><label className="admin-field"><span>应用 Key ID（不需要密钥正文）</span><UiSelect value={keyId} onChange={event=>setKeyId(event.target.value)}><option value="">选择有效 Key</option>{validKeys.map(key=><option key={key.id}>{key.id}</option>)}</UiSelect></label>
 <label className="admin-field"><span>试跑请求 JSON</span><UiTextarea aria-label="路由试跑 JSON" rows={7} value={sample} onChange={event=>setSample(event.target.value)}/></label><UiButton intent="secondary" type="button" className="admin-button secondary" disabled={busy||!keyId||!binding.data} onClick={()=>void work(async()=>{const value=await api(`${root}/preview`,{method:"POST",body:JSON.stringify({keyId,request:JSON.parse(sample)})});if(active.current)setPreview(value);})}>只评估路由</UiButton>
 {preview!=null&&<pre aria-label="路由试跑结果">{JSON.stringify(preview,null,2)}</pre>}{error&&<WorkspaceState role="alert">{error}</WorkspaceState>}{notice&&<WorkspaceState role="status">{notice}</WorkspaceState>}{uncertain&&<WorkspaceState role="alert">请求结果尚未确认，请读取状态并核对版本，暂不继续修改。</WorkspaceState>}
 </WorkspaceSection>;
}
