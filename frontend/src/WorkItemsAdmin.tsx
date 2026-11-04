import {useState} from "react";
import {AdminApiError,adminError,type AdminApi} from "./admin-api";
import {useCatalog} from "./admin-catalog";
import {useResource} from "./admin-resource";

type Summary={work_id:string;goal:string;business_tenant:string;business_subject:string;status:string;revision:number;deadline:number};
type History={event_id:string;action:string;reason:string;target_work_id:string|null};
type Wakeup={wakeup_id:string;wakeup_key:string;about:string;due_at:number;status:string;last_error:string|null};
const phases:Record<string,string>={IDLE:"待处理",WORKING:"执行中",WAITING_INPUT:"等待人工",WAITING_EVENT:"等待预约复查",RECOVERING:"技术恢复中",BLOCKED:"技术执行受阻",ROUTING:"等待转交",EXPIRED:"已过期",ENDED:"已结束",STOPPED:"已停止"};
const wakeupStates:Record<string,string>={SCHEDULED:"已预约",FIRED:"已唤醒",CANCELLED:"已取消",SUPERSEDED:"已被新预约替换",BLOCKED:"续办受阻"};
type Detail={recovery?:{status:string;error_code:string;retry_at:number;attempt_count:number}|null;wakeups?:Wakeup[];history?:History[];id:string;goal:string;status:string;stage:string;revision:number;deadline:number;inputs:{input_id:string;state:string;task_id:string|null}[];executions:{attempt_id:string;attempt_no:number;task_id:string;run_status:string;error_code:string|null}[];reports:{report_id:string;kind:string;summary:string}[];attention:{attention_id:string;question:string;state:string}[]};
export function WorkItemsAdmin({api,clientId}:{api:AdminApi;clientId:string}){
 const [open,setOpen]=useState(false);
 return <section className="admin-card"><h2>持续工作与人工待办</h2><p className="admin-footnote">查看应用工作项、执行尝试、输入归属和待办。任务完成不代表业务目标已验收；回答、路由和执行由受信业务后端通过工作项 API 提交。</p><button type="button" className="admin-button secondary" aria-expanded={open} onClick={()=>setOpen(v=>!v)}>{open?"收起持续工作":"查看持续工作"}</button>{open&&<Catalog key={clientId} api={api} clientId={clientId}/>}</section>;
}
function Catalog({api,clientId}:{api:AdminApi;clientId:string}){
 const root=`/integrations/clients/${encodeURIComponent(clientId)}/work-items`;
 const catalog=useCatalog<Summary>(api,root,item=>item.work_id);
 const [selected,setSelected]=useState("");
 const detail=useResource<Detail>(api,selected?`${root}/${encodeURIComponent(selected)}`:null);
 const current=detail.data?.id===selected?detail.data:null;
 if(catalog.error instanceof AdminApiError&&catalog.error.status===404)return <p role="status">持续工作接口未启用。请先统一升级并配置工作项开关。</p>;
 return <><button type="button" className="admin-button secondary" disabled={catalog.busy} onClick={()=>{catalog.reload();detail.reload();}}>刷新持续工作</button>
 {catalog.error!=null&&<p role="alert">{adminError(catalog.error)}</p>}
 {catalog.data?.items.map(item=><div key={item.work_id}><button type="button" className="admin-button secondary" onClick={()=>setSelected(item.work_id)}>{item.goal} · {item.status}</button><p className="admin-muted">{item.business_tenant||"原无头作用域"} / {item.business_subject||"service"} · 版本 {item.revision}</p></div>)}
 {!catalog.busy&&catalog.data?.items.length===0&&<p role="status">当前应用还没有工作项。</p>}
 {catalog.data?.nextCursor&&<button type="button" className="admin-button secondary" disabled={catalog.busy} onClick={()=>void catalog.loadMore()}>加载更多工作项</button>}
 {selected&&detail.busy&&<p role="status">正在读取工作项…</p>}{detail.error!=null&&<p role="alert">{adminError(detail.error)}</p>}
 {current&&<div><h3>{current.goal}</h3><p>状态：{current.status} · 阶段：{phases[current.stage]||current.stage} · 版本：{current.revision} · 截止：{new Date(current.deadline).toLocaleString()}</p>
 {current.recovery&&current.recovery.status!=="RESOLVED"&&<section><h4>技术恢复</h4><p>{current.recovery.error_code} · 已尝试 {current.recovery.attempt_count} 次{current.recovery.retry_at>0?` · 下次重试：${new Date(current.recovery.retry_at).toLocaleString()}`:" · 请运维修复后恢复执行"}</p><p className="admin-muted">技术异常不需要业务回答；已完成部分和原执行记录保留。</p></section>}
 <h4>人工待办</h4>{current.attention.map(item=><p key={item.attention_id}>{item.state} · {item.question}</p>)}{current.attention.length===0&&<p className="admin-muted">暂无人工待办。</p>}
 {current.wakeups&&<><h4>预约复查</h4>{current.wakeups.map(item=><p key={item.wakeup_id}>{wakeupStates[item.status]||item.status} · {new Date(item.due_at).toLocaleString()} · {item.about}{item.last_error?" · 暂未唤醒，请核对工作期限、身份策略和续办上限。":""}</p>)}{current.wakeups.length===0&&<p className="admin-muted">暂无预约复查。</p>}</>}
 <h4>执行尝试</h4>{current.executions.map(item=><p key={item.attempt_id}>第 {item.attempt_no} 次 · {item.run_status} · <code>{item.task_id}</code>{item.error_code?` · ${item.error_code}`:""}</p>)}
 <h4>输入归属</h4>{current.inputs.map(item=><p key={item.input_id}><code>{item.input_id}</code> · {item.state}</p>)}
 <h4>归属与状态记录</h4>{current.history?.map(item=><p key={item.event_id}>{item.action} · {item.reason}{item.target_work_id?` → ${item.target_work_id}`:""}</p>)}
 <h4>结构化报告</h4>{current.reports.map(item=><p key={item.report_id}>{item.kind} · {item.summary}</p>)}
 </div>}</>;
}
