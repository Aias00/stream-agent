import { uuid } from './browser/uuid.js';
import {WorkspaceForm, WorkspaceSection, WorkspaceState, WorkspaceToolbar} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {UiSelect,UiButton,UiTextarea} from "./ui";
import {useEffect,useRef,useState,type FormEvent} from "react";
import {AdminApiError,adminError,type AdminApi} from "./admin-api";
import {TrialLiveProgress} from "./ExecutionProgress";
import {useCatalog} from "./admin-catalog";

type Client={id:string;name:string;revision:number;enabled:boolean;scopes:string[]};
type KeyInfo={id:string;clientId:string;scopes:string[];expiresAt:number;revoked:boolean};
type Capability={id:string;version:string;mode:string;inputSchema:unknown;resultSchema:unknown;limits:unknown};
type TaskNode={id:string;status:string;kind:string;round:number;task_id:string|null;source_path?:string;skip_reason?:string;interaction_id?:string;interaction_expires_at?:number};
type Task={id:string;status:string;revision:number;mode:string;capability_id:string;capability_version:string;error?:string|null;nodes?:TaskNode[]};
type Interaction={id:string;task_id:string;node_id:string;state:"PENDING"|"ANSWERED"|"CANCELLED"|"EXPIRED";revision:number;title:string;request:unknown;request_hash:string;response_schema:unknown;expires_at:number;response?:unknown};
type InteractionReceipt={command_id:string;accepted_revision:number;interaction:Interaction;task:Task};
type Recent=Pick<Task,"id"|"status"|"revision"|"mode">&{created_at:number;finished_at:number};
type Result={task_id:string;mode:string;data:unknown};
type Page<T>={items:T[];nextCursor?:string|null};
type Operation={key:string;body:string};
const terminal=(task:Task)=>["COMPLETED","FAILED","CANCELLED","EXPIRED"].includes(task.status);
const format=(value:unknown)=>JSON.stringify(value,null,2);
const query=(path:string,key:string)=>`${path}?key_id=${encodeURIComponent(key)}`;
function trialError(reason:unknown):string {
  if(reason instanceof AdminApiError){
    const messages:Record<string,string>={TRIAL_KEY_UNAVAILABLE:"所选凭证已撤销、过期或不可用，请刷新后选择其他有效凭证。",TRIAL_CLIENT_DISABLED:"当前应用已停用，无法试运行。",SCOPE_DENIED:"所选凭证或应用缺少此操作所需的 scope。",RATE_LIMITED:"应用请求频率已达上限，请稍后重试。",EXECUTION_DENIED:"应用没有该统一能力或其全部基础能力的当前授权。",CAPABILITY_DENIED:"请检查应用的基础能力版本授权，以及能力和 Agent 的当前启停状态。",REVISION_CONFLICT:"任务状态已变化，请刷新任务后再次明确取消。",IDEMPOTENCY_CONFLICT:"此操作 ID 已用于不同请求，请核对近期试运行记录。",INPUT_SCHEMA_INVALID:"输入不符合该能力的 JSON Schema，请修改后重试。",TRIAL_NOT_FOUND:"当前应用下未找到这次后台试运行。",EXECUTION_QUEUE_LIMITED:"应用的活动任务额度已满，请等待已有任务完成。"};
    if(messages[reason.code])return messages[reason.code];
    if(reason.status===409)return `试运行状态冲突（${reason.code}），请刷新任务后核对。`;
    if(reason.status===422||reason.status===400)return `试运行请求不符合要求（${reason.code}）。`;
    if(reason.status===429)return "应用请求或配额已达上限，请稍后重试。";
    if(reason.status===404)return "试运行接口尚未启用，或任务已不可访问。";
  }
  return adminError(reason);
}
const unknownOutcome=(reason:unknown)=>!(reason instanceof AdminApiError)||reason.status>=500||reason.status===408;
const denied=(reason:unknown)=>reason instanceof AdminApiError&&[401,403,404].includes(reason.status);

/** Read the private request only after an explicit action; every answer keeps its own immutable command. */
function TrialInteraction({api,base,credential,task,node,canRespond,onTask}:{api:AdminApi;base:string;credential:KeyInfo;task:Task;node:TaskNode;canRespond:boolean;onTask:(task:Task)=>void}){
  const path=`${base}/${encodeURIComponent(task.id)}/interactions/${encodeURIComponent(node.interaction_id!)}`;
  const [interaction,setInteraction]=useState<Interaction|null>(null),[answer,setAnswer]=useState("{}"),[error,setError]=useState(""),[notice,setNotice]=useState("");
  const [reading,setReading]=useState(false),[busy,setBusy]=useState(false),[uncertain,setUncertain]=useState(false),[conflict,setConflict]=useState(false);
  const active=useRef(true),read=useRef<AbortController|null>(null),write=useRef<AbortController|null>(null),mutation=useRef(false),operation=useRef<Operation|null>(null);
  useEffect(()=>{active.current=true;return()=>{active.current=false;read.current?.abort();write.current?.abort();};},[]);
  const apply=(value:Interaction)=>setInteraction(old=>old&&old.id===value.id&&old.revision>value.revision?old:value);
  async function refresh(){read.current?.abort();const request=new AbortController();read.current=request;setReading(true);setError("");
    try{const value=await api<Interaction>(query(path,credential.id),{signal:request.signal});if(!active.current||request.signal.aborted)return;apply(value);setConflict(false);}
    catch(reason){if(active.current&&!request.signal.aborted)setError(trialError(reason));}
    finally{if(active.current&&read.current===request){read.current=null;setReading(false);}}
  }
  async function respond(event:FormEvent){event.preventDefault();if(mutation.current||!canRespond||!interaction||(!operation.current&&(terminal(task)||interaction.state!=="PENDING"||conflict)))return;
    setError("");let command=operation.current;
    if(!command){try{const value:unknown=JSON.parse(answer);if(value===null||typeof value!=="object"||Array.isArray(value))throw new Error("人工回答必须是 JSON 对象。");const encoded=JSON.stringify(value);if(encoded.length>4000||new TextEncoder().encode(encoded).length>16000)throw new Error("人工回答超过 4000 字符或 16000 UTF-8 字节。");command={key:uuid(),body:JSON.stringify({expected_revision:interaction.revision,request_hash:interaction.request_hash,response:value})};operation.current=command;}catch(reason){setError(reason instanceof SyntaxError?"人工回答不是有效 JSON。":reason instanceof Error?reason.message:"回答格式不正确。");return;}}
    read.current?.abort();const request=new AbortController();write.current=request;mutation.current=true;setBusy(true);setReading(false);
    try{const receipt=await api<InteractionReceipt>(query(`${path}/responses`,credential.id),{method:"POST",body:command.body,headers:{"Idempotency-Key":command.key},signal:request.signal});if(!active.current||request.signal.aborted)return;operation.current=null;setUncertain(false);setConflict(false);apply(receipt.interaction);onTask(receipt.task);setNotice("人工回答已确认，任务将按已发布流程继续。");}
    catch(reason){if(active.current&&!request.signal.aborted){const unknown=unknownOutcome(reason);setUncertain(unknown);if(!unknown){operation.current=null;setConflict(reason instanceof AdminApiError&&reason.status===409);}setError(unknown?"回答结果未知。重试会复用原回答、修订、请求摘要和操作 ID；请勿另建回答来核对结果。":reason instanceof AdminApiError&&reason.status===409?"交互状态或请求版本已变化。请刷新人工输入后核对，再明确提交。":trialError(reason));}}
    finally{if(active.current&&write.current===request){write.current=null;mutation.current=false;setBusy(false);}}
  }
  return <WorkspaceSection aria-label={`人工输入 ${node.id}`}>
    <p>{node.status==="AWAITING_INPUT"?"等待人工输入":"人工输入记录"}{node.interaction_expires_at?` · 截止 ${new Date(node.interaction_expires_at).toLocaleString()}`:""}</p>
    <UiButton intent="secondary" className="admin-button secondary" disabled={reading||busy} onClick={()=>void refresh()}>{interaction?"刷新人工输入":`查看人工输入 ${node.id}`}</UiButton>
    {interaction&&<><h4>{interaction.title}</h4><p>交互状态：{interaction.state} · revision {interaction.revision}</p><details><summary>人工输入请求</summary><pre>{format(interaction.request)}</pre></details><details><summary>人工回答 Schema</summary><pre>{format(interaction.response_schema)}</pre></details>
      {interaction.response!==undefined&&<details><summary>已确认的人工回答</summary><pre>{format(interaction.response)}</pre></details>}
      {!canRespond&&<p className="admin-footnote">所选应用或凭证没有 tasks:respond，只能查看交互。</p>}
      <WorkspaceForm onSubmit={respond}><label className="admin-field"><span>人工回答 JSON · {node.id}</span><UiTextarea aria-label={`人工回答 JSON · ${node.id}`} rows={6} value={answer} maxLength={16000} disabled={!canRespond||busy||uncertain||conflict||terminal(task)||interaction.state!=="PENDING"} onChange={event=>setAnswer(event.target.value)}/></label><UiButton intent="secondary" className="admin-button" disabled={!canRespond||busy||!uncertain&&(conflict||terminal(task)||interaction.state!=="PENDING")}>{busy?"正在提交回答…":uncertain?"重试原人工回答":"提交人工回答"}</UiButton></WorkspaceForm>
      <p className="admin-footnote">以当前应用权限提交此回答。最终用户身份与业务审批权限须由接入方验证；回答不会直接执行外部业务写入。</p>
    </>}
    {error&&<WorkspaceState role="alert">{error}</WorkspaceState>}{notice&&<WorkspaceState role="status">{notice}</WorkspaceState>}
  </WorkspaceSection>;
}

/** Query-aware pages scoped to one selected key; abandoned requests cannot append to a new page. */
function useTrialPage<T>(api:AdminApi,path:string|null,identify:(item:T)=>string){
  const [data,setData]=useState<Page<T>|null>(null),[error,setError]=useState<unknown>(null),[busy,setBusy]=useState(false),[version,setVersion]=useState(0);
  const current=useRef<AbortController|null>(null),pending=useRef(false),key=useRef(identify);key.current=identify;
  useEffect(()=>{const controller=new AbortController();current.current=controller;pending.current=!!path;setData(null);setError(null);setBusy(!!path);
    if(path)api<Page<T>>(path,{signal:controller.signal}).then(value=>{if(!controller.signal.aborted)setData(value);}).catch(reason=>{if(!controller.signal.aborted)setError(reason);}).finally(()=>{if(!controller.signal.aborted){pending.current=false;setBusy(false);}});
    return()=>controller.abort();
  },[api,path,version]);
  function reload(){current.current?.abort();pending.current=true;setBusy(true);setVersion(value=>value+1);}
  async function more(){const controller=current.current;if(!path||pending.current||!controller||controller.signal.aborted||!data?.nextCursor)return;pending.current=true;setBusy(true);setError(null);
    try{const value=await api<Page<T>>(`${path}&cursor=${encodeURIComponent(data.nextCursor)}`,{signal:controller.signal});if(!controller.signal.aborted)setData(old=>({items:[...new Map([...(old?.items||[]),...value.items].map(item=>[key.current(item),item])).values()],nextCursor:value.nextCursor}));}
    catch(reason){if(!controller.signal.aborted)setError(reason);}finally{if(!controller.signal.aborted){pending.current=false;setBusy(false);}}
  }
  return{data,error,busy,reload,more};
}

export function ExecutionPlayground({api,client}:{api:AdminApi;client:Client}){
  const keys=useCatalog<KeyInfo>(api,`/integrations/clients/${encodeURIComponent(client.id)}/keys`,value=>value.id);
  const [selected,setSelected]=useState(""),[notice,setNotice]=useState(""),[now,setNow]=useState(Date.now());
  useEffect(()=>{const timer=setInterval(()=>setNow(Date.now()),10000);return()=>clearInterval(timer);},[]);
  const valid=(key:KeyInfo)=>!key.revoked&&key.expiresAt>now;
  const key=keys.data?.items.find(value=>value.id===selected&&valid(value));
  return <WorkspaceSection className="admin-card" title={<> 后台试运行 · {client.name} </>}>
    <p className="admin-footnote">试运行会真实调用模型和已授权工具，计入应用请求、任务与 Token 配额。点击“提交试运行”后才执行；无需输入原始 API Key，也不会自动签发凭证。切换应用、凭证或能力不会取消已受理任务，可通过近期试运行找回。</p>
    {!client.enabled&&<WorkspaceState role="status">当前应用已停用。</WorkspaceState>}
    <label className="admin-field"><span>试运行凭证 Key ID</span><UiSelect aria-label="试运行凭证 Key ID" value={selected} disabled={!client.enabled||keys.busy} onChange={e=>{setSelected(e.target.value);if(selected)setNotice("已切换凭证。之前的请求可能已运行，请在该应用的近期试运行中核对。");}}><option value="">请选择现有有效凭证</option>{keys.data?.items.filter(valid).map(value=><option key={value.id} value={value.id}>{value.id}</option>)}</UiSelect></label>
    <WorkspaceToolbar className="admin-row-actions"><UiButton intent="secondary" className="admin-button secondary" disabled={keys.busy} onClick={keys.reload}>刷新试运行凭证</UiButton>{keys.data?.nextCursor&&<UiButton intent="secondary" className="admin-button secondary" disabled={keys.busy} onClick={()=>void keys.loadMore()}>加载更多试运行凭证</UiButton>}</WorkspaceToolbar>
    {keys.error!=null&&<WorkspaceState role="alert">{trialError(keys.error)}</WorkspaceState>}{notice&&<WorkspaceState role="status">{notice}</WorkspaceState>}
    {selected&&!key&&!keys.busy&&<WorkspaceState role="status">所选凭证已不可用，请重新选择。</WorkspaceState>}
    {key&&client.enabled&&<TrialSession key={`${key.id}:${key.expiresAt}:${key.scopes.join(",")}`} api={api} client={client} credential={key}/>}
  </WorkspaceSection>;
}

function TrialSession({api,client,credential}:{api:AdminApi;client:Client;credential:KeyInfo}){
  const base=`/integrations/clients/${encodeURIComponent(client.id)}/execution-trials`;
  const has=(scope:string)=>client.scopes.includes(scope)&&credential.scopes.includes(scope)&&!credential.revoked&&credential.expiresAt>Date.now();
  const canRead=has("tasks:read"),canDiscover=has("capabilities:read"),canCreate=canRead&&has("tasks:create")&&canDiscover;
  const capabilities=useTrialPage<Capability>(api,canDiscover?query(`${base}/capabilities`,credential.id)+"&limit=100":null,value=>`${value.id}@${value.version}`);
  const history=useTrialPage<Recent>(api,canRead?query(base,credential.id)+"&limit=20":null,value=>value.id);
  const [capability,setCapability]=useState<Capability|null>(null),[input,setInput]=useState("{}"),[task,setTask]=useState<Task|null>(null),[result,setResult]=useState<Result|null>(null);
  const [error,setError]=useState(""),[readError,setReadError]=useState(""),[notice,setNotice]=useState(""),[busy,setBusy]=useState(false),[reading,setReading]=useState(false),[uncertain,setUncertain]=useState(false),[cancelUncertain,setCancelUncertain]=useState(false),[viewEpoch,setViewEpoch]=useState(0);
  const active=useRef(true),generation=useRef(0),requests=useRef(new Set<AbortController>()),readRequest=useRef<AbortController|null>(null),mutation=useRef(false);
  const createOperation=useRef<Operation|null>(null),cancelOperation=useRef<(Operation&{taskId:string})|null>(null);
  useEffect(()=>{active.current=true;return()=>{active.current=false;generation.current++;requests.current.forEach(controller=>controller.abort());};},[]);
  const current=(token:number)=>active.current&&generation.current===token;
  function controller(){const value=new AbortController();requests.current.add(value);return value;}
  function reset(){generation.current++;setViewEpoch(value=>value+1);requests.current.forEach(value=>value.abort());requests.current.clear();readRequest.current=null;mutation.current=false;createOperation.current=null;cancelOperation.current=null;setBusy(false);setReading(false);setTask(null);setResult(null);setError("");setReadError("");setUncertain(false);setCancelUncertain(false);}
  function choose(value:Capability|null){const previous=task||createOperation.current;reset();setCapability(value);setInput("{}");setNotice(previous?"已切换能力。之前的任务可能已运行，请在近期试运行中核对。":"");}
  function apply(snapshot:Task){setTask(previous=>previous&&previous.id===snapshot.id&&previous.revision>snapshot.revision?previous:snapshot);}
  async function refresh(id:string,token=generation.current):Promise<"active"|"terminal"|"blocked"|"retry">{
    if(!canRead||!current(token))return "blocked";readRequest.current?.abort();const request=controller();readRequest.current=request;setReading(true);
    try{const snapshot=await api<Task>(query(`${base}/${encodeURIComponent(id)}`,credential.id),{signal:request.signal});if(!current(token)||request.signal.aborted)return "blocked";apply(snapshot);
      if(snapshot.status==="COMPLETED"){const value=await api<Result>(query(`${base}/${encodeURIComponent(id)}/result`,credential.id),{signal:request.signal});if(current(token)&&!request.signal.aborted)setResult(value);}
      if(current(token)&&!request.signal.aborted)setReadError("");return terminal(snapshot)?"terminal":"active";
    }catch(reason){if(current(token)&&!request.signal.aborted)setReadError(trialError(reason));return denied(reason)?"blocked":"retry";}
    finally{requests.current.delete(request);if(current(token)&&readRequest.current===request){readRequest.current=null;setReading(false);}}
  }
  // One sequential polling loop; hidden tabs abort only reads. Mutations retain their idempotency snapshot.
  const taskId=task?.id;
  useEffect(()=>{if(!taskId)return;let stopped=false,finished=false,pollSequence=0,failures=0,timer:ReturnType<typeof setTimeout>|undefined;const token=generation.current;
    async function poll(){if(stopped||finished||document.hidden)return;const sequence=++pollSequence;const outcome=await refresh(taskId!,token);if(stopped||sequence!==pollSequence)return;finished=outcome==="terminal"||outcome==="blocked";failures=outcome==="retry"?failures+1:0;if(!finished&&!document.hidden)timer=setTimeout(poll,Math.min(30000,2000*2**Math.min(failures,4)));}
    function visibility(){pollSequence++;if(timer)clearTimeout(timer);if(document.hidden){readRequest.current?.abort();}else void poll();}
    document.addEventListener("visibilitychange",visibility);void poll();return()=>{stopped=true;pollSequence++;if(timer)clearTimeout(timer);readRequest.current?.abort();document.removeEventListener("visibilitychange",visibility);};
  },[taskId,viewEpoch]);
  async function submit(event:FormEvent){event.preventDefault();if(mutation.current||!canCreate||!capability||task)return;setError("");let operation=createOperation.current;
    if(!operation){try{const parsed:unknown=JSON.parse(input);if(parsed===null||typeof parsed!=="object"||Array.isArray(parsed))throw new Error("试运行输入必须是 JSON 对象。");const encoded=JSON.stringify(parsed);if(encoded.length>4000||new TextEncoder().encode(encoded).length>16000)throw new Error("试运行输入超过 4000 字符或 16000 UTF-8 字节。");operation={key:uuid(),body:JSON.stringify({capability_id:capability.id,capability_version:capability.version,input:parsed})};createOperation.current=operation;}catch(reason){setError(reason instanceof SyntaxError?"试运行输入不是有效 JSON。":reason instanceof Error?reason.message:"输入格式不正确。");return;}}
    const token=generation.current,request=controller();mutation.current=true;setBusy(true);
    try{const snapshot=await api<Task>(query(base,credential.id),{method:"POST",body:operation.body,headers:{"Idempotency-Key":operation.key},signal:request.signal});if(!current(token))return;createOperation.current=null;setUncertain(false);setNotice("试运行已受理，执行和配额按所选应用计算。");apply(snapshot);history.reload();}
    catch(reason){if(current(token)){const unknown=unknownOutcome(reason);setUncertain(unknown);if(!unknown)createOperation.current=null;setError(unknown?"提交结果未知，任务可能已经运行。请重试原请求，复用原输入与操作 ID；也可刷新近期试运行核对。":trialError(reason));}}
    finally{requests.current.delete(request);if(current(token)){mutation.current=false;setBusy(false);}}
  }
  async function cancel(){if(mutation.current||!has("tasks:cancel")||!task||terminal(task)&&!cancelOperation.current)return;setError("");
    const operation=cancelOperation.current||{key:uuid(),body:JSON.stringify({expected_revision:task.revision}),taskId:task.id};cancelOperation.current=operation;
    const token=generation.current,request=controller();mutation.current=true;setBusy(true);
    try{const receipt=await api<{task:Task}>(query(`${base}/${encodeURIComponent(operation.taskId)}/cancel`,credential.id),{method:"POST",body:operation.body,headers:{"Idempotency-Key":operation.key},signal:request.signal});if(!current(token))return;cancelOperation.current=null;setCancelUncertain(false);apply(receipt.task);setNotice("取消命令已确认，以下状态以持久任务快照为准。");history.reload();}
    catch(reason){if(current(token)){const unknown=unknownOutcome(reason);setCancelUncertain(unknown);if(!unknown)cancelOperation.current=null;setError(unknown?"取消结果未知。重试将复用原 revision 和操作 ID，不会自动发起新取消命令。":trialError(reason));}}
    finally{requests.current.delete(request);if(current(token)){mutation.current=false;setBusy(false);}}
  }
  const selected=capability?`${capability.id}@${capability.version}`:"";
  return <>
    {!canCreate&&<WorkspaceState role="status">提交试运行需要应用与凭证同时具有 capabilities:read、tasks:create、tasks:read。查询需要 tasks:read，取消另需 tasks:cancel。</WorkspaceState>}
    <label className="admin-field"><span>试运行能力版本</span><UiSelect aria-label="试运行能力版本" value={selected} disabled={!canDiscover||capabilities.busy} onChange={e=>choose(capabilities.data?.items.find(value=>`${value.id}@${value.version}`===e.target.value)||null)}><option value="">请选择已授权能力</option>{capabilities.data?.items.map(value=><option key={`${value.id}@${value.version}`} value={`${value.id}@${value.version}`}>{value.id}@{value.version} · {value.mode}</option>)}</UiSelect></label>
    <WorkspaceToolbar className="admin-row-actions"><UiButton intent="secondary" className="admin-button secondary" disabled={!canDiscover||capabilities.busy} onClick={()=>{choose(null);capabilities.reload();}}>刷新可试运行能力</UiButton>{capabilities.data?.nextCursor&&<UiButton intent="secondary" className="admin-button secondary" disabled={capabilities.busy} onClick={()=>void capabilities.more()}>加载更多可试运行能力</UiButton>}</WorkspaceToolbar>
    {capabilities.error!=null&&<WorkspaceState role="alert">{trialError(capabilities.error)}</WorkspaceState>}
    {capability&&<><p>执行模式：{capability.mode}</p><details><summary>试运行输入 Schema</summary><pre>{format(capability.inputSchema)}</pre></details><details><summary>试运行结果 Schema</summary><pre>{format(capability.resultSchema)}</pre></details></>}
    <WorkspaceForm onSubmit={submit}><label className="admin-field"><span>试运行输入 JSON</span><UiTextarea aria-label="试运行输入 JSON" required rows={8} maxLength={20000} disabled={!capability||busy||uncertain||!!task} value={input} onChange={e=>setInput(e.target.value)}/></label><UiButton intent="secondary" className="admin-button" disabled={!canCreate||!capability||busy||!!task}>{busy&&!task?"正在提交…":uncertain?"重试原试运行":"提交试运行"}</UiButton></WorkspaceForm>
    {(task||uncertain)&&<UiButton intent="secondary" className="admin-button secondary" onClick={()=>{reset();setNotice("已准备新试运行；此前任务不会自动取消，可在近期记录中找回。");}}>准备新的试运行</UiButton>}
    {error&&<WorkspaceState role="alert">{error}</WorkspaceState>}{readError&&<WorkspaceState role="alert">{readError}</WorkspaceState>}{notice&&<WorkspaceState role="status">{notice}</WorkspaceState>}
    {task&&<div><WorkspacePageHeader compact level={3} title={<> 试运行任务 </>}/><p><code>{task.id}</code> · {task.capability_id}@{task.capability_version} · {task.mode} · <strong>{task.status}</strong> · revision {task.revision}</p>{task.error&&<WorkspaceState role="alert">任务错误：{task.error}</WorkspaceState>}
      <WorkspaceToolbar className="admin-row-actions"><UiButton intent="secondary" className="admin-button secondary" disabled={!canRead||reading} onClick={()=>void refresh(task.id)}>刷新试运行任务</UiButton><UiButton intent="secondary" className="admin-button secondary" disabled={busy||!has("tasks:cancel")||terminal(task)&&!cancelUncertain} onClick={()=>void cancel()}>{cancelUncertain?"重试原取消请求":"取消试运行"}</UiButton></WorkspaceToolbar>
      {!has("tasks:cancel")&&<p className="admin-footnote">所选凭证或应用没有 tasks:cancel，无法取消。</p>}
      {canRead&&<TrialLiveProgress key={`${task.id}:${credential.id}`} base={base} taskId={task.id} keyId={credential.id}/>}
      {task.nodes?.map(node=><div key={node.id}><p>{node.id} · {node.kind} · 第 {node.round} 轮 · {node.status}{node.task_id?` · ${node.task_id}`:""}{node.source_path&&<span> · 来源：{node.source_path}</span>}{node.skip_reason&&<span> · {node.skip_reason==="CONDITION_FALSE"?"条件未满足，已跳过":`跳过原因：${node.skip_reason}`}</span>}</p>{canRead&&node.kind==="HUMAN_INPUT"&&node.interaction_id&&<TrialInteraction key={`${task.id}:${node.interaction_id}:${viewEpoch}`} api={api} base={base} credential={credential} task={task} node={node} canRespond={has("tasks:respond")} onTask={snapshot=>{apply(snapshot);history.reload();}}/>}</div>)}
      {result&&<div><WorkspacePageHeader compact level={3} title={<> 试运行最终结果 </>}/><pre>{format(result.data)}</pre></div>}
    </div>}
    <WorkspacePageHeader compact level={3} title={<> 近期试运行 </>}/><p className="admin-footnote">仅展示该应用通过后台试运行创建的任务。这里只查询状态与最终结果，不订阅父 SSE，不自动访问子任务链接。</p>
    <UiButton intent="secondary" className="admin-button secondary" disabled={!canRead||history.busy} onClick={history.reload}>刷新近期试运行</UiButton>{history.error!=null&&<WorkspaceState role="alert">{trialError(history.error)}</WorkspaceState>}
    {history.data?.items.map(value=><WorkspaceToolbar className="admin-row-actions" key={value.id}><code>{value.id}</code><span>{value.mode} · {value.status} · {new Date(value.created_at).toLocaleString()}</span><UiButton intent="secondary" className="admin-button secondary" onClick={()=>{reset();setTask({...value,capability_id:"待查询",capability_version:""});setNotice("已打开历史试运行，仅查询，不会再次执行。");}}>查看试运行 {value.id}</UiButton></WorkspaceToolbar>)}
    {history.data?.nextCursor&&<UiButton intent="secondary" className="admin-button secondary" disabled={history.busy} onClick={()=>void history.more()}>加载更多近期试运行</UiButton>}
  </>;
}
