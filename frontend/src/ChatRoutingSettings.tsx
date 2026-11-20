import {WorkspaceState} from './WorkspaceContent';
import {UiSelect,UiButton,UiTextarea,UiInput} from "./ui";
import {useState} from "react";
import {useResource} from "./admin-resource";
import {adminError,type AdminApi} from "./admin-api";
export function ChatRoutingSettings({api}:{api:AdminApi}){
 const [open,setOpen]=useState(false),[draft,setDraft]=useState<string|null>(null),[busy,setBusy]=useState(false),[notice,setNotice]=useState("");
 const resource=useResource<object>(api,open?"/chat-routing":null);
 const bindings=useResource<{items:{id:string;name:string;route:string;model:string;enabled:boolean}[]}>(api,open?"/integrations/model-bindings?limit=100":null);
 let settings:Record<string,unknown>|null=null;try{settings=draft?JSON.parse(draft):resource.data as Record<string,unknown>|null;}catch{}
 const router=(settings?.router??{}) as {enabled?:boolean;modelBindingId?:string|null;minConfidence?:number;timeoutSeconds?:number};
 function changeRouter(patch:Record<string,unknown>){if(!settings){setNotice("请先修复配置 JSON。");return;}setDraft(JSON.stringify({...settings,router:{enabled:false,modelBindingId:null,minConfidence:0.8,timeoutSeconds:15,...router,...patch}},null,2));}

 async function save(){if(!resource.data)return;setBusy(true);setNotice("");try{const body=JSON.stringify(JSON.parse(draft??JSON.stringify(resource.data)));const saved=await api<object>("/chat-routing",{method:"PUT",body});resource.setData(saved);setDraft(null);setNotice("已保存，下一次提交将使用新的预检要求；已有对话不会自动换 Agent。");}catch(error){setNotice(adminError(error));}finally{setBusy(false);}}
 return <details className="admin-card" open={open} onToggle={e=>setOpen(e.currentTarget.open)}><summary>自动分派与执行预检</summary>{open&&<>
 <p className="admin-muted">首轮按规则选择已授权的 Agent；无匹配时使用默认目标。明确选择 Agent 的对话保持指定目标。requirements 按 Agent 声明必需工具、资源权限及输入 Schema；未声明的自然语言能力不作保证。</p>
 {resource.busy?<WorkspaceState role="status" kind="loading">正在读取配置…</WorkspaceState>:resource.error?<WorkspaceState role="alert">{adminError(resource.error)}</WorkspaceState>:resource.data&&<><label className="admin-check"><UiInput type="checkbox" checked={router.enabled??false} onChange={e=>changeRouter({enabled:e.target.checked})}/>在“我的任务”中启用模型意图匹配</label>
 <label className="admin-field">Router 专用 Provider／模型绑定<UiSelect value={router.modelBindingId??""} onChange={e=>changeRouter({modelBindingId:e.target.value||null})}><option value="">使用部署默认 Provider 和模型</option>{router.modelBindingId&&!bindings.data?.items.some(x=>x.id===router.modelBindingId)&&<option value={router.modelBindingId}>{router.modelBindingId}（未加载）</option>}{bindings.data?.items.map(x=><option key={x.id} value={x.id} disabled={!x.enabled}>{x.name} · {x.route} / {x.model}</option>)}</UiSelect></label><p className="admin-muted">先走匹配规则，未匹配时才调用 Router。它只提出新建、续办、停止或追问建议，操作前仍需用户确认；不会给模型开放任务控制工具。</p>
 <UiTextarea aria-label="对话路由与预检配置" rows={18} value={draft??JSON.stringify(resource.data,null,2)} onChange={e=>setDraft(e.target.value)} spellCheck={false}/><UiButton type="button" intent="primary" disabled={busy} onClick={()=>void save()}>{busy?"正在保存…":"保存路由与预检"}</UiButton><UiButton intent="secondary" type="button" disabled={busy} onClick={()=>{setDraft(null);resource.reload();}}>重新读取</UiButton></>}
 {notice&&<WorkspaceState role="status">{notice}</WorkspaceState>}
 </>}</details>;
}
