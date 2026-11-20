import {WorkspaceFieldGroup} from './WorkspaceContent';
import {WorkspaceForm, WorkspaceSection, WorkspaceState, WorkspaceToolbar} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {UiButton,UiInput} from "./ui";
import { useEffect, useRef, useState, type FormEvent } from "react";
import { AdminApiError, adminError, type AdminApi } from "./admin-api";
import { useCatalog } from "./admin-catalog";
import { useResource } from "./admin-resource";

type Binding={clientId:string;name:string;revision:number;capabilityId:string;capabilityVersion:string;enabled:boolean;createdAt:number;updatedAt:number};
type History=Omit<Binding,"updatedAt">;
const message=(reason:unknown)=>adminError(reason)+(reason instanceof AdminApiError?` (${reason.code})`:"");

export function ExecutionBindingsAdmin({api,clientId}:{api:AdminApi;clientId:string}) {
  const root=`/integrations/clients/${encodeURIComponent(clientId)}/execution-bindings`;
  const catalog=useCatalog<Binding>(api,root,item=>item.name);
  const [selection,setSelection]=useState<{name:string|null;generation:number}>({name:null,generation:0});
  const choose=(name:string|null)=>setSelection(old=>({name,generation:old.generation+1}));
  return <WorkspaceSection className="admin-card" aria-label="应用活动绑定" title={<> 活动执行绑定 · {clientId} </>}>
    <p className="admin-footnote">应用使用 capability_binding 引用稳定名称。切换或回滚只影响新任务，不修改授权与已接受任务；服务端复核目标版本及当前应用授权。撤权后仍可停用绑定。</p>
    <WorkspaceToolbar className="admin-row-actions"><UiButton intent="secondary" className="admin-button secondary" onClick={()=>choose(null)}>新建活动绑定</UiButton><UiButton intent="secondary" className="admin-button secondary" disabled={catalog.busy} onClick={catalog.reload}>刷新活动绑定</UiButton></WorkspaceToolbar>
    {catalog.error!=null&&<WorkspaceState role="alert">{message(catalog.error)}</WorkspaceState>}
    {catalog.data?.items.map(item=><WorkspaceToolbar className="admin-row-actions" key={item.name}><UiButton intent="secondary" className="admin-button secondary" onClick={()=>choose(item.name)}>编辑绑定 {item.name}</UiButton><span>{item.capabilityId}@{item.capabilityVersion} · {item.enabled?"启用":"停用"} · 修订 {item.revision}</span></WorkspaceToolbar>)}
    {catalog.data?.nextCursor&&<UiButton intent="secondary" className="admin-button secondary" disabled={catalog.busy} onClick={()=>void catalog.loadMore()}>加载更多活动绑定</UiButton>}
    <SelectedBinding key={`${clientId}:${selection.generation}`} api={api} root={root} clientId={clientId} name={selection.name} changed={catalog.reload}/>
  </WorkspaceSection>;
}

function SelectedBinding({api,root,clientId,name,changed}:{api:AdminApi;root:string;clientId:string;name:string|null;changed:()=>void}) {
  const resource=useResource<Binding>(api,name?`${root}/${encodeURIComponent(name)}`:null);
  if(name&&resource.busy)return <WorkspaceState role="status" kind="loading">正在读取绑定…</WorkspaceState>;
  if(name&&resource.error!=null)return <div><WorkspaceState role="alert">{message(resource.error)}</WorkspaceState><UiButton intent="secondary" className="admin-button secondary" onClick={resource.reload}>重试读取绑定</UiButton></div>;
  return <BindingEditor api={api} root={root} clientId={clientId} initial={name?resource.data:null} changed={changed}/>;
}

function BindingEditor({api,root,clientId,initial,changed}:{api:AdminApi;root:string;clientId:string;initial:Binding|null;changed:()=>void}) {
  const [saved,setSaved]=useState<Binding|null>(initial),[name,setName]=useState(initial?.name||""),[capabilityId,setCapabilityId]=useState(initial?.capabilityId||""),[version,setVersion]=useState(initial?.capabilityVersion||""),[enabled,setEnabled]=useState(initial?.enabled??true);
  const [busy,setBusy]=useState(false),[uncertain,setUncertain]=useState(false),[error,setError]=useState(""),[notice,setNotice]=useState(""),[history,setHistory]=useState(false),[historyGeneration,setHistoryGeneration]=useState(0);
  const active=useRef(true),pending=useRef(false),attemptedName=useRef("");
  useEffect(()=>{active.current=true;return()=>{active.current=false;};},[]);
  async function save(event?:FormEvent,target?:History){
    event?.preventDefault();if(pending.current||uncertain)return;
    if(!/^[a-z0-9][a-z0-9_.-]{0,63}$/.test(name)){setError("绑定名称需为 1–64 位小写字母、数字、点、下划线或短横线，并以字母或数字开头。");return;}
    pending.current=true;setBusy(true);setError("");setNotice("");attemptedName.current=name;
    try{
      const result=await api<Binding>(`${root}/${encodeURIComponent(name)}`,{method:"PUT",body:JSON.stringify({expectedRevision:saved?.revision||0,capabilityId:target?.capabilityId||capabilityId.trim(),capabilityVersion:target?.capabilityVersion||version.trim(),enabled:target?target.enabled:enabled})});
      if(!active.current)return;
      setSaved(result);setCapabilityId(result.capabilityId);setVersion(result.capabilityVersion);setEnabled(result.enabled);setHistoryGeneration(old=>old+1);changed();setNotice(target?`已将绑定指回历史修订 ${target.revision} 的版本；当前修订 ${result.revision}。`:`绑定已保存，当前修订 ${result.revision}。`);
    }catch(reason){if(active.current){
      if(!(reason instanceof AdminApiError)||reason.status>=500||reason.status===408){setUncertain(true);setError("保存结果未知，请读取同一绑定确认后再操作。");}
      else setError(message(reason));
    }}finally{pending.current=false;if(active.current)setBusy(false);}
  }
  async function confirm(){
    if(pending.current)return;pending.current=true;setBusy(true);setError("");
    try{
      const result=await api<Binding>(`${root}/${encodeURIComponent(uncertain?attemptedName.current:saved!.name)}`);
      if(!active.current)return;
      setSaved(result);setUncertain(false);setHistoryGeneration(old=>old+1);changed();setNotice(`已读取服务器修订 ${result.revision}：${result.capabilityId}@${result.capabilityVersion} · ${result.enabled?"启用":"停用"}。本地字段已保留，请核对后保存。`);
    }catch(reason){if(active.current){
      if(uncertain&&!saved&&reason instanceof AdminApiError&&reason.status===404){setUncertain(false);setNotice("已确认该绑定尚不存在，本地字段保留，可手动重试。");}
      else setError(message(reason));
    }}finally{pending.current=false;if(active.current)setBusy(false);}
  }
  return <div><WorkspaceForm onSubmit={event=>void save(event)}><WorkspaceFieldGroup className="admin-field-grid" disabled={busy||uncertain}>
    <label className="admin-field"><span>活动绑定名称</span><UiInput required maxLength={64} pattern="[a-z0-9][a-z0-9_.\-]{0,63}" readOnly={saved!==null} value={name} onChange={e=>setName(e.target.value)}/></label>
    <label className="admin-field"><span>绑定目标能力 ID</span><UiInput required maxLength={100} value={capabilityId} onChange={e=>setCapabilityId(e.target.value)}/></label>
    <label className="admin-field"><span>绑定目标能力版本</span><UiInput required maxLength={32} value={version} onChange={e=>setVersion(e.target.value)}/></label>
    <label className="admin-field"><span>启用活动绑定</span><UiInput type="checkbox" checked={enabled} onChange={e=>setEnabled(e.target.checked)}/></label>
  </WorkspaceFieldGroup><p>当前修订：{saved?.revision||0}{saved?` · 服务器目标 ${saved.capabilityId}@${saved.capabilityVersion} · ${saved.enabled?"启用":"停用"}`:" · 尚未创建"}</p>
    {error&&<WorkspaceState role="alert">{error}</WorkspaceState>}{notice&&<WorkspaceState role="status">{notice}</WorkspaceState>}
    <WorkspaceToolbar className="admin-row-actions"><UiButton intent="secondary" className="admin-button" disabled={busy||uncertain}>保存活动绑定</UiButton><UiButton intent="secondary" type="button" className="admin-button secondary" disabled={busy||!saved&&!uncertain} onClick={()=>void confirm()}>{uncertain?"读取同一绑定确认结果":"读取绑定状态并保留本地编辑"}</UiButton><UiButton intent="secondary" type="button" className="admin-button secondary" disabled={busy||uncertain||!saved} onClick={()=>setHistory(value=>!value)}>{history?"收起绑定历史":"查看绑定历史"}</UiButton></WorkspaceToolbar>
  </WorkspaceForm>{history&&saved&&<BindingHistory key={historyGeneration} api={api} path={`${root}/${encodeURIComponent(saved.name)}/history`} busy={busy||uncertain} current={saved.revision} rollback={entry=>void save(undefined,entry)}/>}</div>;
}

function BindingHistory({api,path,busy,current,rollback}:{api:AdminApi;path:string;busy:boolean;current:number;rollback:(value:History)=>void}) {
  const catalog=useCatalog<History>(api,path,item=>String(item.revision));
  return <div><WorkspacePageHeader compact level={3} title={<> 绑定变更历史 </>}/><p className="admin-footnote">点击历史版本将立即以当前修订号写入新修订，恢复该记录的目标版本和启停状态。</p><UiButton intent="secondary" className="admin-button secondary" disabled={busy||catalog.busy} onClick={catalog.reload}>刷新绑定历史</UiButton>
    {catalog.error!=null&&<WorkspaceState role="alert">{message(catalog.error)}</WorkspaceState>}
    {catalog.data?.items.map(item=><WorkspaceToolbar className="admin-row-actions" key={item.revision}><span>修订 {item.revision} · {item.capabilityId}@{item.capabilityVersion} · {item.enabled?"启用":"停用"}</span><UiButton intent="secondary" className="admin-button secondary" disabled={busy||item.revision===current} onClick={()=>rollback(item)}>指回历史修订 {item.revision}</UiButton></WorkspaceToolbar>)}
    {catalog.data?.nextCursor&&<UiButton intent="secondary" className="admin-button secondary" disabled={busy||catalog.busy} onClick={()=>void catalog.loadMore()}>加载更多绑定历史</UiButton>}
  </div>;
}
