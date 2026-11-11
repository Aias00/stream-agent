import {useState} from "react";
import {useCatalog} from "./admin-catalog";
import {useResource} from "./admin-resource";
import {adminError,type AdminApi} from "./admin-api";
import {UiButton,UiInput} from "./ui";
type Schedule={schedule_id:string;revision:number;job_key:string;business_tenant:string;business_subject:string;enabled:boolean;interval_seconds:number;next_run_at:number;active_run:string|null;failures:number};
type Run={run_id:string;status:string;code:string|null;created_at:number;finished_at:number};
const date=(n:number)=>n?new Date(n).toLocaleString():"—";
export function SchedulesBoard({api}:{api:AdminApi}){
 const clients=useCatalog<{id:string;name:string}>(api,"/integrations/clients",x=>x.id);const [client,setClient]=useState("");
 const selected=client||(clients.data?.items[0]?.id||"");
 return <section aria-label="周期任务"><header className="wb-heading"><h2>周期任务</h2><select aria-label="调度所属应用" value={selected} onChange={e=>setClient(e.target.value)}>{clients.data?.items.map(x=><option key={x.id} value={x.id}>{x.name}</option>)}</select></header><p>中台管理周期与执行租约；业务领取到期任务。超时或连接中断导致结果未知时，先核对实际结果再恢复调度。</p>{clients.error!=null&&<p role="alert">{adminError(clients.error)}</p>}{selected&&<ScopedSchedules key={selected} api={api} client={selected}/>}</section>;
}
function ScopedSchedules({api,client}:{api:AdminApi;client:string}){
 const root="/integrations/clients/"+encodeURIComponent(client)+"/schedules";
 const list=useResource<{items:Schedule[]}>(api,root);const [selected,setSelected]=useState("");
 const detail=useResource<Schedule&{runs:Run[]}>(api,selected?root+"/"+encodeURIComponent(selected):null);
 const [busy,setBusy]=useState(false),[error,setError]=useState(""),[note,setNote]=useState("");
 async function update(s:Schedule,enabled:boolean,interval:number){setBusy(true);setError("");try{await api(root+"/"+encodeURIComponent(s.schedule_id),{method:"PUT",body:JSON.stringify({revision:s.revision,jobKey:s.job_key,businessTenant:s.business_tenant,businessSubject:s.business_subject,enabled,intervalSeconds:interval,nextRunAt:s.next_run_at})});list.reload();detail.reload();}catch(e){setError(adminError(e));}finally{setBusy(false);}}
 async function reconcile(){if(!detail.data?.active_run||!note.trim())return;setBusy(true);setError("");try{await api(root+"/"+encodeURIComponent(selected)+"/reconcile",{method:"POST",body:JSON.stringify({run_id:detail.data.active_run,note:note.trim()})});setNote("");list.reload();detail.reload();}catch(e){setError(adminError(e));}finally{setBusy(false);}}
 return <><UiButton disabled={busy} onClick={()=>{list.reload();detail.reload();}}>刷新</UiButton>{error&&<p role="alert">{error}</p>}{list.error!=null&&<p role="alert">{adminError(list.error)}</p>}{!list.busy&&!list.data?.items.length&&<p>该应用尚未登记周期任务。</p>}<div className="wb-recent-grid">{list.data?.items.map(s=><ScheduleCard key={s.schedule_id} schedule={s} busy={busy} onSave={update} onView={()=>{setSelected(s.schedule_id);setNote("");}}/>)}</div>{detail.error!=null&&<p role="alert">{adminError(detail.error)}</p>}{detail.data?.schedule_id===selected&&<section aria-label="调度执行记录"><h3>{detail.data.job_key}</h3>{detail.data.runs.map(r=><p key={r.run_id}>{date(r.created_at)} · {r.status} · {r.code||"—"} · <code>{r.run_id}</code></p>)}{detail.data.active_run&&<details><summary>核对未知结果并恢复周期</summary><p>先确认业务侧没有仍在执行的进程，并核对外部操作回执。系统会拒绝释放仍有效的执行租约。</p><UiInput aria-label="调度对账说明" value={note} maxLength={2000} onChange={e=>setNote(e.target.value)}/><UiButton disabled={busy||!note.trim()} onClick={()=>void reconcile()}>已完成对账，恢复周期</UiButton></details>}</section>}</>;
}
function ScheduleCard({schedule:s,busy,onSave,onView}:{schedule:Schedule;busy:boolean;onSave:(s:Schedule,e:boolean,n:number)=>Promise<void>;onView:()=>void}){
 const [interval,setInterval]=useState(s.interval_seconds);
 return <article className="admin-card"><h3>{s.job_key}</h3><p>{s.enabled?"已启用":"已暂停"} · {s.active_run?"存在活动或待对账执行":"空闲"}</p><p>下次到期：{date(s.next_run_at)} · 连续失败：{s.failures}</p><label>执行间隔（秒）<UiInput type="number" min={30} max={2592000} value={interval} onChange={e=>setInterval(Number(e.target.value))}/></label><UiButton disabled={busy||interval<30||interval>2592000} onClick={()=>void onSave(s,s.enabled,interval)}>保存周期</UiButton><UiButton disabled={busy} onClick={()=>void onSave(s,!s.enabled,s.interval_seconds)}>{s.enabled?"暂停":"启用"}</UiButton><UiButton onClick={onView}>执行记录</UiButton></article>;
}
