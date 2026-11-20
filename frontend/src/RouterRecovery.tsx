import {WorkspaceState} from './WorkspaceState';
import {CapabilityRequests} from "./CapabilityRequests";
import {useState} from "react";
import {UiSelect,ChatButton as Button,UiLink} from "./ui";
import type {ChatController,ChatSnapshot,ManualTarget} from "/chat-controller.js";
import "./router-recovery.css";

type Task={run_id:string;session_id:string;agent_id:string;title:string;status:string};
/** Selection only. Sending remains owned by the composer and the durable command queue. */
export function RouterRecovery({controller,snapshot,value,onChange}:{controller:ChatController;snapshot:ChatSnapshot;value:ManualTarget|null;onChange:(target:ManualTarget|null)=>void}) {
  const [tasks,setTasks]=useState<Task[]>([]),[error,setError]=useState(""),[busy,setBusy]=useState(false);
  if(!snapshot.account || !snapshot.config.account_channels)return null;
  const chosen=value?.action==="NEW_TASK"?`agent:${value.agentId}`:value?.action==="CURRENT"?"current":value?.runId?`task:${value.runId}`:"auto";
  async function refresh() {
    if(busy)return;setBusy(true);setError("");
    try {await controller.refreshAgents();const page=await controller.accountTasks();setTasks(page.items);}
    catch {setError("暂时无法读取已授权目标，请检查登录或连接后刷新。");}
    finally {setBusy(false);}
  }
  return <section className="router-recovery" aria-label="任务发送目标">
    <label htmlFor="routing-target">发送目标</label>
    <UiSelect id="routing-target" disabled={snapshot.routingSubmitting||busy} value={chosen} onChange={e=>{
      const choice=e.target.value;
      if(choice==="auto")onChange(null);
      else if(choice==="current")onChange({action:"CURRENT"});
      else if(choice.startsWith("agent:"))onChange({action:"NEW_TASK",agentId:choice.slice(6)});
      else {const task=tasks.find(t=>`task:${t.run_id}`===choice);if(task)onChange({action:"CONTINUE_TASK",sessionId:task.session_id,runId:task.run_id});}
    }}>
      <option value="auto">自动判断</option>
      {snapshot.sessionId&&<option value="current">继续当前对话（手动）</option>}
      {snapshot.agents.map(a=><option key={a.id} value={`agent:${a.id}`}>新任务 · {a.name}</option>)}
      {tasks.map(t=><option key={t.run_id} value={`task:${t.run_id}`}>已有任务 · {t.title||t.agent_id} · {t.status}</option>)}
    </UiSelect>
    <Button intent="ghost" type="button" disabled={busy||snapshot.routingSubmitting} onClick={()=>void refresh()}>{busy?"正在读取…":"刷新 Agent 与任务"}</Button>
    {value?.runId&&<label>任务操作<UiSelect aria-label="任务操作" value={value.action} onChange={e=>onChange({...value,action:e.target.value as "CONTINUE_TASK"|"STOP_TASK"})}><option value="CONTINUE_TASK">继续任务</option><option value="STOP_TASK">停止任务</option></UiSelect></label>}
    {!snapshot.agents.length&&<p role="status">当前没有已授权且启用的 Agent。请联系管理员配置；刷新目标不会授予权限。<UiLink intent="ghost" href="/admin/" target="_blank" rel="noopener noreferrer">打开管理后台</UiLink></p>}
    {value&&<p>已手动选择，发送时直接使用此目标。{value.action==="STOP_TASK"?"停止前会确认，输入保留。":"原输入在提交成功前保留。"}</p>}
    {snapshot.config.capability_gaps_enabled&&<CapabilityRequests controller={controller}/>}
    {error&&<WorkspaceState role="alert">{error}</WorkspaceState>}
  </section>;
}
