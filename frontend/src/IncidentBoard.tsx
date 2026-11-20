import {WorkspaceRecord} from './WorkspaceContent';
import {WorkspaceDetail, WorkspaceList, WorkspaceSection, WorkspaceState} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {UiSelect,UiButton,UiInput,UiTextarea,UiStatusBadge} from "./ui";
import "./incident-board.css";
import {useEffect,useState} from "react";
import {adminError,AdminApiError,type AdminApi} from "./admin-api";
import {useCatalog} from "./admin-catalog";
import {useResource} from "./admin-resource";

type Incident={incident_id:string;status:string;reason:string|null;source_task:string|null;task_id:string|null;decision_id:string|null;created_at:number;updated_at:number;attempt_no:number;source:{task_type:string;code:string;evidence_ref:string};manual:{revision:number;assignee?:string;note?:string;evidence_ref?:string};autonomy?:{next_task_type:string;hops:number;root_task_type:string}[];handler_attempts?:{attempt_no:number;decision_id:string|null;task_id:string|null;status:string|null;error_code:string|null}[];history:{revision:number;actor:string;action:string;note:string;evidence_ref:string;created_at:number}[];routing?:unknown;handler?:{status:string;error_code?:string;result?:unknown};source_execution?:unknown;agent_drafts?:{task_type:string;manifest:unknown}[]};
const labels:Record<string,string>={PENDING:"待分派",RETRY:"等待重试",DISPATCHED:"处理中",BLOCKED:"处理受阻",AWAITING_VERIFICATION:"等待验证",WAITING_EXTERNAL:"等待外部结果",RESOLVED:"已恢复",DISMISSED:"已结束跟进"};
export function nextStep(value:Pick<Incident,"status"|"reason">){
 if(value.status==="AWAITING_VERIFICATION")return "诊断已完成，等待来源或授权验证通道确认恢复。";
 if(value.reason==="NO_AUTHORIZED_HANDLER"||value.reason==="NO_EXPLICIT_HANDLER_RULE"||value.reason==="ROUTE_BINDING_NOT_FOUND")return "配置匹配的处理规则及已授权通道后重试，或认领后人工处理。";
 if(value.reason==="INCIDENT_EFFECTS_REQUIRE_RECONCILIATION")return "先核对外部操作是否已成功，完成对账后再决定后续动作。";
 if(value.reason==="CAPABILITY_UNAVAILABLE_AFTER_ROUTING")return "Agent 已提出下一步能力需求，但 Router 未找到已授权通道。补齐能力或授权后可继续，详见自主执行记录。";
 if(value.reason==="AUTONOMOUS_PROGRESS_LIMIT"||value.reason==="AUTONOMOUS_NO_PROGRESS")return "自主处理已多次尝试但无法推进，需要人工判断下一步。";
 if(value.reason==="AGENT_REQUIRES_HUMAN")return "Agent 判断需要人工授权、仅用户掌握的信息或外部结果对账，处理后可继续。";
 if(value.status==="WAITING_EXTERNAL")return "Agent 正在等待外部结果，来源观测到恢复后会更新问题。";
 if(value.reason==="HANDLER_NEEDS_EVIDENCE")return "诊断缺少证据，将由 Agent 请求补证据能力继续处理。";
 if(value.reason==="INCIDENT_EVIDENCE_TOO_LARGE")return "补充证据超出执行输入容量。请改用已授权的证据引用后重试。";
 if(value.status==="BLOCKED")return "检查诊断结果、授权或执行错误。可认领、记录处理进展，再重试或人工验证恢复。";
 return value.status==="DISPATCHED"?"处理通道正在执行；可以记录说明，结束后再确认结果。":value.status==="RESOLVED"?"已记录恢复证据与来源。":"问题和历史记录会保留，处理中无需重复提交。";
}
const time=(n:number)=>new Date(n).toLocaleString();
function readFailure(subject:string,error:unknown){
 if(error instanceof AdminApiError&&error.status===403)return `当前账号没有读取${subject}的权限，或应用访问范围不包含此资源（HTTP 403）。请核对现有管理授权后重试。`;
 if(error instanceof AdminApiError&&error.status===401&&["admin_session_expired","admin_session_required"].includes(error.code))return `管理员会话已失效，读取${subject}需要重新登录（HTTP 401）。`;
 if(error instanceof AdminApiError&&error.status===401)return `读取${subject}的请求未通过身份验证（HTTP 401）。请重试或重新验证身份。`;
 if(error instanceof AdminApiError)return `读取${subject}失败（HTTP ${error.status}）：${adminError(error)}`;
 return `无法读取${subject}：${adminError(error)}`;
}
export function IncidentBoard({api}:{api:AdminApi}){
 const clients=useCatalog<{id:string;name:string}>(api,"/integrations/clients",x=>x.id);const [client,setClient]=useState("");
 useEffect(()=>{if(!client&&clients.data?.items.length)setClient(clients.data.items.find(x=>x.id==="repo-triage-development")?.id||clients.data.items[0].id);},[client,clients.data]);
 const clientIsKnown=Boolean(client&&clients.data?.items.some(item=>item.id===client));
 return <WorkspaceSection className="incident-board" aria-label="问题处理">
  <WorkspacePageHeader title="问题处理" description="Agent 自主决策 → 能力路由 → 执行 → 验证。确需人工时再接手。" actions={clients.data?.items.length?<label>应用<UiSelect aria-label="问题所属应用" value={client} onChange={e=>setClient(e.target.value)}><option value="">选择应用</option>{clients.data.items.map(x=><option key={x.id} value={x.id}>{x.name}</option>)}</UiSelect></label>:undefined}/>
  {clients.busy&&!clients.data&&<WorkspaceState role="status" kind="loading">正在读取可访问的应用…</WorkspaceState>}
  {clients.error!=null&&<WorkspaceState role="alert">{readFailure("应用列表",clients.error)} <UiButton intent="secondary" type="button" onClick={clients.reload}>重试</UiButton>{clients.data&&<span> 显示上次成功读取的应用列表。</span>}</WorkspaceState>}
  {!clients.busy&&clients.error==null&&clients.data?.items.length===0&&<WorkspaceState kind="empty">当前账号没有可查看问题记录的应用。</WorkspaceState>}
  {clientIsKnown&&<ScopedIncidents key={client} api={api} client={client}/>}
 </WorkspaceSection>;
}
function ScopedIncidents({api,client}:{api:AdminApi;client:string}){
 const root=`/integrations/clients/${encodeURIComponent(client)}/incidents`;const list=useResource<{items:Incident[];limit:number}>(api,root);const [selected,setSelected]=useState("");const [filter,setFilter]=useState("OPEN");
 const detail=useResource<Incident>(api,selected?`${root}/${encodeURIComponent(selected)}`:null);
 const [action,setAction]=useState("CLAIM"),[note,setNote]=useState(""),[evidence,setEvidence]=useState(""),[busy,setBusy]=useState(false),[error,setError]=useState("");
 useEffect(()=>{setNote("");setEvidence("");setError("");setAction("CLAIM");},[selected]);
 useEffect(()=>{const timer=setInterval(()=>{if(!document.hidden&&!busy){list.reload();if(selected)detail.reload();}},10000);return()=>clearInterval(timer);},[selected,busy]);
 const items=list.data?.items||[];const current=detail.data?.incident_id===selected?detail.data:null;const active=current?.status==="DISPATCHED";
 async function submit(){if(!current||!note.trim())return;setBusy(true);setError("");const id=current.incident_id;try{await api(`${root}/${encodeURIComponent(id)}/actions`,{method:"POST",body:JSON.stringify({revision:current.manual.revision,action,note:note.trim(),evidence_ref:evidence.trim()})});setNote("");setEvidence("");list.reload();detail.reload();}catch(e){const hints:Record<string,string>={INCIDENT_EFFECTS_REQUIRE_RECONCILIATION:"存在结果未知或已完成的外部写操作，请先核对业务回执，不能直接重试。",INCIDENT_HANDLER_ACTIVE:"处理任务仍在执行，请等待结果后再关闭或重试。",INCIDENT_VERIFICATION_REQUIRED:"请填写实际验证结果与证据引用。",INCIDENT_TRANSITION_REJECTED:"当前状态或重试次数不允许此操作，请刷新后查看最新状态。"};setError(e instanceof AdminApiError&&hints[e.code]?hints[e.code]:adminError(e));}finally{setBusy(false);}}
 return <><div className="wb-controls"><UiSelect aria-label="问题筛选" value={filter} onChange={e=>setFilter(e.target.value)}><option value="OPEN">未结束</option><option value="HUMAN">受阻／待验证</option><option value="ALL">全部</option></UiSelect><UiButton intent="secondary" type="button" onClick={()=>{list.reload();detail.reload();}} disabled={busy}>刷新</UiButton><span>最近 {list.data?.limit||100} 条 · 每 10 秒更新</span></div>{list.error!=null&&<WorkspaceState role="alert">{readFailure("问题记录",list.error)} <UiButton intent="secondary" type="button" onClick={list.reload}>重试</UiButton></WorkspaceState>}{list.error!=null&&list.data&&<WorkspaceState role="status">以下为上次成功读取的问题记录；最新状态尚未确认。</WorkspaceState>}{list.busy&&!list.data&&<WorkspaceState role="status" kind="loading">正在读取问题…</WorkspaceState>}{!list.busy&&list.error==null&&list.data&&items.length===0&&<WorkspaceState kind="empty">当前应用没有问题记录。</WorkspaceState>}<div className="wb-recent-grid">{items.filter(x=>filter==="ALL"||(filter==="HUMAN"?["BLOCKED","AWAITING_VERIFICATION"].includes(x.status):!["RESOLVED","DISMISSED"].includes(x.status))).map(x=><WorkspaceRecord key={x.incident_id}><strong>{x.source.code}</strong><p><UiStatusBadge status={labels[x.status]||x.status}>{labels[x.status]||x.status}</UiStatusBadge>{x.manual.assignee?` · ${x.manual.assignee}`:""}</p><p>{nextStep(x)}</p><time>{time(x.updated_at)}</time><UiButton intent="secondary" type="button" onClick={()=>setSelected(x.incident_id)}>查看处理链路</UiButton></WorkspaceRecord>)}</div>
 {detail.error!=null&&<WorkspaceState role="alert">{readFailure("问题详情",detail.error)} <UiButton intent="secondary" type="button" onClick={detail.reload}>重试</UiButton></WorkspaceState>}{detail.error!=null&&current&&<WorkspaceState role="status">详情显示上次成功读取的数据；最新状态尚未确认。你未保存的说明仍保留。</WorkspaceState>}{current&&detail.busy&&<WorkspaceState role="status">正在刷新问题详情…未保存的说明仍保留。</WorkspaceState>}{current&&<WorkspaceDetail className="admin-card incident-detail" aria-label="问题处理详情"><WorkspacePageHeader compact level={3} title={<> {current.source.code} · {labels[current.status]||current.status} </>}/><p>{nextStep(current)}</p><WorkspaceList ordered><li>发现：{current.source.task_type} · {time(current.created_at)}<pre>{current.source.evidence_ref}</pre>{current.source_task&&<code>来源任务：{current.source_task}</code>}</li><li>分派：{current.decision_id||"尚无路由决策"}{current.routing!=null&&<details><summary>路由记录</summary><pre>{JSON.stringify(current.routing,null,2)}</pre></details>}</li><li>处理：{current.task_id||"尚未创建处理任务"}{current.handler&&<><p>状态：{current.handler.status}</p><pre>{JSON.stringify(current.handler.result||current.handler.error_code||"结果尚未返回",null,2)}</pre></>}</li><li>验证：{current.reason||"等待执行结果"}{current.manual.evidence_ref&&<pre>{current.manual.evidence_ref}</pre>}</li></WorkspaceList>
 {current.source_execution!=null&&<details><summary>来源执行状态</summary><pre>{JSON.stringify(current.source_execution,null,2)}</pre></details>}
 {current.handler_attempts&&current.handler_attempts.length>0&&<details><summary>历次路由与处理任务</summary><WorkspaceList ordered>{current.handler_attempts.map(x=><li key={x.attempt_no}>第 {x.attempt_no+1} 次 · {x.status||"未派发"}<pre>路由：{x.decision_id||"—"}{"\n"}任务：{x.task_id||"—"}{"\n"}{x.error_code||""}</pre></li>)}</WorkspaceList></details>}
 {current.autonomy&&current.autonomy.length>0&&<WorkspaceSection><h4>Agent 自主执行</h4>{current.autonomy.map(x=><p key={x.root_task_type}>下一步能力：{x.next_task_type} · 已执行 {x.hops} 次自主转交</p>)}</WorkspaceSection>}
 {current.agent_drafts?.map(d=><details key={d.task_type}><summary>候选 Agent · {d.task_type}</summary><p>草稿尚未发布。通过现有配置预检后，可发布并绑定路由。</p><pre>{JSON.stringify(d.manifest,null,2)}</pre></details>)}
 <details><summary>人工兜底处理</summary><h4>人工处理</h4><p>认领不会中断自动执行；人工确认恢复必须填写验证证据。无法解决时可记录原因并结束跟进，不会伪装成已恢复。</p><label>操作<UiSelect aria-label="人工处理操作" value={action} onChange={e=>setAction(e.target.value)} disabled={busy}><option value="CLAIM">由我接手</option><option value="NOTE">补充处理说明</option><option value="RETRY" disabled={active||current.status!=="BLOCKED"||current.attempt_no>=3}>修正配置后重试</option><option value="RESOLVE" disabled={active||["RESOLVED","DISMISSED"].includes(current.status)}>已验证恢复</option><option value="DISMISS" disabled={active||["RESOLVED","DISMISSED"].includes(current.status)}>结束跟进（未恢复）</option></UiSelect></label><label>处理说明<UiTextarea aria-label="处理说明" value={note} maxLength={2000} onChange={e=>setNote(e.target.value)} disabled={busy}/></label><label>验证证据或引用<UiInput aria-label="验证证据或引用" value={evidence} maxLength={512} onChange={e=>setEvidence(e.target.value)} disabled={busy}/></label>{error&&<WorkspaceState role="alert">{error}</WorkspaceState>}<UiButton type="button" intent="primary" onClick={()=>void submit()} disabled={busy||!note.trim()||action==="RESOLVE"&&!evidence.trim()}>{busy?"正在保存…":"记录处理"}</UiButton>
 </details><h4>接手与处理记录</h4>{current.history.length===0?<WorkspaceState kind="empty">尚无人工处理记录。</WorkspaceState>:<WorkspaceList ordered>{current.history.map(x=><li key={x.revision}><strong>{x.action} · {x.actor}</strong><p>{x.note}</p>{x.evidence_ref&&<pre>{x.evidence_ref}</pre>}<time>{time(x.created_at)}</time></li>)}</WorkspaceList>}</WorkspaceDetail>}</>;
}
