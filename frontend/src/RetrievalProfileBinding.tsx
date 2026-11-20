import {WorkspaceState, WorkspaceToolbar} from './WorkspaceContent';
import {UiSelect,UiButton,UiInput} from "./ui";
import {useState} from "react";
import {adminError,type AdminApi} from "./admin-api";
import {useCatalog} from "./admin-catalog";
import {useResource} from "./admin-resource";
export type RetrievalProfileRef = { clientId:string; id:string; revision:number };

export function retrievalReference(value:RetrievalProfileRef):RetrievalProfileRef|undefined {
  const clientId=value.clientId.trim(),id=value.id.trim();
  if(!clientId&&!id)return undefined;
  if(!/^[a-zA-Z0-9_-]{1,64}$/.test(clientId)||!/^[a-z][a-z0-9_-]{0,63}$/.test(id)||!Number.isSafeInteger(value.revision)||value.revision<1)
    throw new Error("请填写检索策略所属应用、策略 ID 和有效版本号。");
  return {clientId,id,revision:value.revision};
}

export function RetrievalProfileBinding({api,value,onChange,prefix=""}:{api:AdminApi;value:RetrievalProfileRef;onChange:(value:RetrievalProfileRef)=>void;prefix?:string}) {
  const [choosing,setChoosing]=useState(false);
  const required=!!(value.clientId.trim()||value.id.trim());
  return <>
    <WorkspaceToolbar className="admin-row-actions"><UiButton intent="secondary" type="button" className="admin-button secondary" onClick={()=>setChoosing(v=>!v)}>{choosing?"收起策略目录":"选择已发布检索策略"}</UiButton><UiButton intent="secondary" type="button" className="admin-button secondary" onClick={()=>onChange({clientId:"",id:"",revision:1})}>清除检索绑定</UiButton></WorkspaceToolbar>
    {choosing&&<PublishedRetrievalSelector api={api} value={value} onChange={onChange} prefix={prefix}/>}
    <label className="admin-field"><span>{prefix}检索策略所属应用（可留空）</span><UiInput aria-label={`${prefix}检索策略所属应用`} maxLength={64} required={required} value={value.clientId} onChange={event=>onChange({...value,clientId:event.target.value})}/></label>
    <label className="admin-field"><span>{prefix}检索策略 ID</span><UiInput aria-label={`${prefix}检索策略 ID`} maxLength={64} required={required} pattern="[a-z][a-z0-9_-]*" value={value.id} onChange={event=>onChange({...value,id:event.target.value})}/></label>
    <label className="admin-field"><span>{prefix}检索策略版本</span><UiInput aria-label={`${prefix}检索策略版本`} type="number" min={1} step={1} required={required} disabled={!required} value={value.revision} onChange={event=>onChange({...value,revision:Number(event.target.value)})}/></label>
    <p className="admin-muted">可绑定已发布的应用检索策略。该能力仅供所属应用调用，资料按任务的业务租户和用户隔离；留空沿用无绑定行为。</p>
  </>;
}

type Client={id:string;name:string;enabled:boolean};
type Entry={profile:{id:string;revision:number;clientId:string;libraries:string[];topK:number};enabled:boolean};
function PublishedRetrievalSelector({api,value,onChange,prefix}:{api:AdminApi;value:RetrievalProfileRef;onChange:(value:RetrievalProfileRef)=>void;prefix:string}) {
 const clients=useCatalog<Client>(api,"/integrations/clients",item=>item.id);
 const profiles=useResource<{items:Entry[]}>(api,value.clientId?`/integrations/clients/${encodeURIComponent(value.clientId)}/retrieval-profiles`:null);
 const current=clients.data?.items.find(item=>item.id===value.clientId&&item.enabled);
 const entries=current&&!profiles.busy&&!profiles.error?profiles.data?.items.filter(entry=>entry.enabled&&entry.profile.clientId===current.id)||[]:[];
 return <div>
 <label className="admin-field">{prefix}选择应用<UiSelect aria-label={`${prefix}选择应用`} value={current?.id||""} onChange={e=>onChange({clientId:e.target.value,id:"",revision:1})}><option value="">请选择应用</option>{clients.data?.items.filter(item=>item.enabled).map(item=><option key={item.id} value={item.id}>{item.name} · {item.id}</option>)}</UiSelect></label>
 {clients.error!=null&&<WorkspaceState role="alert">{adminError(clients.error)}</WorkspaceState>}
 <UiButton intent="secondary" type="button" className="admin-button secondary" disabled={clients.busy} onClick={clients.reload}>刷新应用目录</UiButton>
 {clients.data?.nextCursor&&<UiButton intent="secondary" type="button" className="admin-button secondary" disabled={clients.busy} onClick={()=>void clients.loadMore()}>加载更多检索应用</UiButton>}
 {value.clientId&&<><label className="admin-field">{prefix}选择策略版本<UiSelect aria-label={`${prefix}选择策略版本`} disabled={!current||profiles.busy||profiles.error!=null} value={entries.some(e=>e.profile.id===value.id&&e.profile.revision===value.revision)?`${value.id}@${value.revision}`:""} onChange={e=>{const item=entries.find(item=>`${item.profile.id}@${item.profile.revision}`===e.target.value);onChange(item?{clientId:item.profile.clientId,id:item.profile.id,revision:item.profile.revision}:{clientId:value.clientId,id:"",revision:1});}}><option value="">请选择已启用策略</option>{entries.map(entry=><option key={`${entry.profile.id}@${entry.profile.revision}`} value={`${entry.profile.id}@${entry.profile.revision}`}>{entry.profile.id}@{entry.profile.revision} · {entry.profile.libraries.join(", ")} · Top {entry.profile.topK}</option>)}</UiSelect></label>
 {profiles.error!=null&&<WorkspaceState role="alert">{adminError(profiles.error)}</WorkspaceState>}
 {!profiles.busy&&current&&!profiles.error&&entries.length===0&&<WorkspaceState role="status">该应用暂无已启用检索策略，请先在应用知识管理中发布。</WorkspaceState>}
 <UiButton intent="secondary" type="button" className="admin-button secondary" disabled={profiles.busy} onClick={profiles.reload}>刷新策略版本</UiButton></>}
 </div>;
}
