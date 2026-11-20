import {WorkspaceState} from './WorkspaceState';
import {useState} from "react";
import {UiButton,UiInput,UiSelect,UiTextarea} from "./ui";
import {adminError,type AdminApi} from "./admin-api";
import {useResource} from "./admin-resource";
import type {GapRecovery} from "/chat-controller.js";
import "./router-recovery.css";
export type GapConfiguration={gapId:string;capability:string;modelBindingId:string;tools:string[];agentId?:string};
type View=Omit<GapRecovery,"choices">&{choices:{id:string;name:string;revision:number;modelBindingId:string;tools:string[];eligible:boolean}[]};
export function CapabilityGapProcessing({api,id,onConfigure,onChanged,initialDraft}:{api:AdminApi;id:string;onConfigure?:(draft:GapConfiguration)=>void;onChanged:()=>void;initialDraft?:GapConfiguration}) {
 const data=useResource<View>(api,`/capability-gaps/${id}/configuration`);
 const [chosen,setChosen]=useState(initialDraft?.agentId||""),[capability,setCapability]=useState<string|undefined>(initialDraft?.capability),[model,setModel]=useState<string|undefined>(initialDraft?.modelBindingId),[tools,setTools]=useState<string|undefined>(initialDraft?.tools.join(",")),[busy,setBusy]=useState(false),[error,setError]=useState("");
 const view=data.data,agentId=chosen||view?.resolution?.agentId||"";
 const agent=view?.choices.find(a=>a.id===agentId);
 const requirements={capability:capability??view?.resolution?.requirements.capability??view?.requirementText??"",modelBindingId:model??view?.resolution?.requirements.modelBindingId??agent?.modelBindingId??"@deployment",tools:(tools??view?.resolution?.requirements.tools.join(",")??agent?.tools.join(",")??"").split(",").map(s=>s.trim()).filter(Boolean)};
 async function mutate(action:"link"|"resolve") {
  if(!view||busy)return;setBusy(true);setError("");
  try {const updated=await api<View>(`/capability-gaps/${id}/${action}`,{method:"POST",body:JSON.stringify(action==="link"?{revision:view.revision,agentId,agentRevision:agent?.revision,requirements}:{revision:view.revision,agentRevision:view.resolution?.agentRevision})});data.setData(updated);onChanged();}
  catch(e){setError((e as {status?:number}).status===422?"配置尚不可用：请检查请求人权限、Agent 启用状态、模型与所需工具后重新关联。":adminError(e));}
  finally {setBusy(false);}
 }
 if(data.error)return <WorkspaceState role="alert">无法读取处理详情：{adminError(data.error)} <UiButton intent="secondary" onClick={data.reload}>刷新处理详情</UiButton></WorkspaceState>;
 if(!view)return <p role="status">正在读取处理详情…</p>;
 return <section className="gap-processing" aria-label="处理能力需求">
  <p>先关联实际配置，再验证解决。此流程不会授予权限或发送业务消息。</p>
  <p role="status">{view.status==="RESOLVED"?"已解决":view.status==="CONFIGURING"?"配置中":"待处理"} · {view.usable?"配置校验通过":view.reasonCode==="REQUESTER_REVALIDATION_REQUIRED"?"请请求人重新提交以更新身份验证":"等待配置与权限校验"}</p>
  <fieldset disabled={busy||view.status==="EXPIRED"}>
   <label>关联 Agent<UiSelect aria-label="关联 Agent" value={agentId} onChange={e=>{setChosen(e.target.value);setModel(undefined);setTools(undefined);}}><option value="">请选择实际 Agent</option>{view.choices.map(a=><option key={a.id} value={a.id}>{a.name} · v{a.revision}{a.eligible?"":" · 请求人当前不可用"}</option>)}</UiSelect></label>
   <label>所需能力<UiTextarea aria-label="所需能力" maxLength={4000} value={requirements.capability} onChange={e=>setCapability(e.target.value)}/></label>
   <label>所需模型绑定（@deployment 表示部署默认）<UiInput aria-label="所需模型绑定" maxLength={64} value={requirements.modelBindingId} onChange={e=>setModel(e.target.value)}/></label>
   <label>所需工具 ID（逗号分隔，可留空）<UiInput aria-label="所需工具" value={tools??view?.resolution?.requirements.tools.join(",")??agent?.tools.join(",")??""} onChange={e=>setTools(e.target.value)}/></label>
   <div className="admin-row-actions">
    <UiButton intent="secondary" type="button" disabled={!agent||!requirements.capability.trim()} onClick={()=>void mutate("link")}>关联此配置</UiButton>
    <UiButton intent="secondary" type="button" disabled={!view.resolution||view.status!=="CONFIGURING"} onClick={()=>void mutate("resolve")}>验证并解决</UiButton>
    {onConfigure&&<><UiButton intent="secondary" type="button" onClick={()=>onConfigure({gapId:id,...requirements,agentId:agentId||undefined})}>配置所选 Agent</UiButton><UiButton intent="secondary" type="button" onClick={()=>onConfigure({gapId:id,...requirements})}>按需求新建 Agent</UiButton></>}
   </div>
  </fieldset>
  <UiButton intent="secondary" type="button" disabled={busy} onClick={data.reload}>刷新处理详情</UiButton>
  {error&&<WorkspaceState role="alert">{error}</WorkspaceState>}
 </section>;
}
