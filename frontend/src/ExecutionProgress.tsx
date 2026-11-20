import {WorkspaceList, WorkspaceSection, WorkspaceState} from './WorkspaceContent';
import {useEffect,useState} from "react";

export type Processing={type:"PROCESSING";component_type:"ToolCall"|"SubAgentCall"|"Agent"|"Plan";component_id:string;parent_id:string|null;name:string;status:"PENDING"|"EXECUTING"|"FINISHED";state:string;completed?:number;total?:number;tasks?:{id:string;name:string;state:string}[]};
const labels:Record<string,string>={PENDING:"等待",EXECUTING:"执行中",FINISHED:"已结束",COMPLETED:"已完成",FAILED:"失败",CANCELLED:"已取消",EXPIRED:"已超时",SKIPPED:"已放弃",UNKNOWN:"结果未知",DISPATCHED:"执行中",WAITING:"等待",AWAITING_INPUT:"等待人工输入"};
export function ProcessingTimeline({messages}:{messages:Processing[]}){
 const children=(parent:string)=>messages.filter(item=>item.parent_id===parent&&item.component_type==="ToolCall");
 return <WorkspaceSection aria-label="实时执行过程">{messages.filter(item=>item.component_type!=="ToolCall"||!messages.some(parent=>parent.component_id===item.parent_id)).map(item=><div key={item.component_id}>
 {item.component_type==="Plan"?<><h4>执行计划（{item.completed??0}/{item.total??0} 已完成）</h4><WorkspaceList>{item.tasks?.map(task=><li key={task.id}>{task.name} · {labels[task.state]||task.state}</li>)}</WorkspaceList></>:<><p>{item.component_type==="SubAgentCall"?"子 Agent：":item.component_type==="ToolCall"?"工具：":"Agent："}{item.name} · {labels[item.status]} · {labels[item.state]||item.state}</p>{children(item.component_id).map(tool=><p key={tool.component_id} className="admin-muted">工具：{tool.name} · {labels[tool.status]} · {labels[tool.state]||tool.state}</p>)}</>}
 </div>)}</WorkspaceSection>;
}
export function TrialLiveProgress({base,taskId,keyId}:{base:string;taskId:string;keyId:string}){
 const [messages,setMessages]=useState<Processing[]>([]),[notice,setNotice]=useState(""),[previews,setPreviews]=useState<Record<string,string>>({});
 useEffect(()=>{
  setMessages([]);setNotice("");setPreviews({});let stopped=false;
  const sources=new Map<string,EventSource>(),queue:{id:string;task:string}[]=[],seen=new Set<string>();let active=0;
  const path=`/api/admin/console${base}/${encodeURIComponent(taskId)}`;
  function add(value:unknown,parent?:string){if(!value||typeof value!=="object")return;const p=value as Processing;if(p.type!=="PROCESSING"||!p.component_id)return;
   const next=parent&&p.component_type==="ToolCall"?{...p,parent_id:parent}:p;
   // Child root Agent duplicates its parent's node component; tools attach to the node instead.
   if(parent&&p.component_type==="Agent")return;
   setMessages(old=>{const rest=old.filter(v=>v.component_id!==next.component_id);return [...rest,next].slice(-2048);});
  }
  function drain(){while(!stopped&&active<3&&queue.length){const node=queue.shift()!;active++;open(`${path}/nodes/${encodeURIComponent(node.id)}/events`,node.id,`${taskId}:${node.id}`);}}
  function node(value:Record<string,unknown>){if(typeof value.id!=="string"||typeof value.task_id!=="string"||seen.has(value.id))return;seen.add(value.id);queue.push({id:value.id,task:value.task_id});drain();}
  function open(url:string,id:string,parent?:string){const source=new EventSource(`${url}?key_id=${encodeURIComponent(keyId)}`);sources.set(id,source);
   const finish=()=>{if(!sources.has(id))return;source.close();sources.delete(id);if(parent){active--;drain();}};
   const receive=(event:MessageEvent)=>{if(stopped)return;try{const raw=JSON.parse(event.data),data=raw.data??raw;add(data.processing,parent);add(data.plan);if(event.type==="task.preview"&&typeof data.delta==="string")setPreviews(old=>({...old,[id]:((old[id]??"")+data.delta).slice(-16000)}));if(!parent){if(Array.isArray(data.nodes))data.nodes.forEach((value:Record<string,unknown>)=>{add(value.processing);node(value);});else if(event.type.startsWith("node."))node(data);}
    if(["task.completed","task.failed","task.cancelled","task.expired"].includes(event.type))finish();
    if(event.type==="task.snapshot"&&["COMPLETED","FAILED","CANCELLED","EXPIRED"].includes(data.status))finish();
   }catch{setNotice("无法解析过程事件，请刷新核对任务状态。");finish();}};
   for(const event of ["task.preview","task.snapshot","task.accepted","task.running","task.queued","task.completed","task.failed","task.cancelled","task.expired","tool.started","tool.completed","tool.failed","node.waiting","node.dispatched","node.completed","node.failed","node.cancelled","node.expired","node.skipped","node.awaiting_input"])source.addEventListener(event,receive as EventListener);
   source.addEventListener("stream.error",((event:MessageEvent)=>{try{const value=JSON.parse(event.data);setNotice(`过程流暂不可用（${value.code}），任务状态查询仍可使用。`);}finally{finish();}}) as EventListener);
   source.onerror=()=>{if(source.readyState===EventSource.CLOSED)finish();};
  }
  open(`${path}/events`,"parent");return()=>{stopped=true;sources.forEach(source=>source.close());sources.clear();};
 },[base,taskId,keyId]);
 return <><ProcessingTimeline messages={messages}/>{Object.entries(previews).map(([id,text])=><details key={id} open><summary>实时文本 · {id}（未校验）</summary><pre>{text}</pre></details>)}{notice&&<WorkspaceState role="status">{notice}</WorkspaceState>}</>;
}
