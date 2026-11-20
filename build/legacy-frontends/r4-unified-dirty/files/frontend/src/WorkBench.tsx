import {WorkspaceDetail, WorkspaceList, WorkspaceSection, WorkspaceState} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {Banner,Button,Card,Empty,Input,Space,Spin,Table,Typography} from "@douyinfe/semi-ui";
import {UiSelect,UiButton,UiInput,UiLink,UiTabs,UiStatusBadge} from "./ui";
import {useMobileDetail} from "./use-mobile-detail";
import {SchedulesBoard} from "./SchedulesBoard";
import {IncidentBoard} from "./IncidentBoard";
import {ChatRoutingSettings} from "./ChatRoutingSettings";
import {BusinessWorkspaces} from "./BusinessWorkspaces";
import {MulticaWorkTable} from "./MulticaWorkTable";
import {useEffect,useMemo,useState,type ReactNode} from "react";
import {adminError,type AdminApi} from "./admin-api";
import {useCatalog} from "./admin-catalog";
import {useResource} from "./admin-resource";
import "./workbench.css";
import "./linear-workspace.css";
import "./operations-ui.css";

type Client={id:string;name:string;enabled:boolean};
type Work={stage?:string;work_id:string;goal:string;business_tenant:string;business_subject:string;status:string;revision:number;created_at:number;deadline:number;attention_count:number;active_count:number;recovery_status:string|null};
type Detail={id:string;goal:string;stage:string;status:string;revision:number;deadline:number;created_at:number;recovery?:{status:string;error_code:string;retry_at:number;attempt_count:number};inputs:{input_id:string;state:string;task_id:string|null;created_at:number}[];executions:{attempt_id:string;attempt_no:number;task_id:string;run_status:string;error_code:string|null;created_at:number}[];reports:{report_id:string;kind:string;summary:string;created_at:number}[];attention:{attention_id:string;question:string;state:string;created_at:number}[];history:{event_id:string;action:string;reason:string;created_at:number}[];wakeups:{wakeup_id:string;about:string;status:string;due_at:number;last_error?:string}[]};
type Execution={execution:{task_id:string;status:string;run_status:string;error:string|null;result_status:string;timing:{server_total_ms:number|null;server_elapsed_ms:number|null;latest_claim_queue_ms:number|null};usage:{known_total_tokens:number;missing_usage_calls:number;model_calls:number;complete:boolean};steps:{step_key:string;status:string;duration_ms:number|null}[];steps_truncated:boolean};result?:unknown;result_available:boolean;result_omitted:boolean};
const labels:Record<string,string>={OPEN:"待处理",IDLE:"待处理",WORKING:"执行中",RUNNING:"执行中",QUEUED:"排队中",CREATED:"排队中",WAITING_INPUT:"等待人工",WAITING_EVENT:"等待事件",RECOVERING:"恢复中",BLOCKED:"受阻",ROUTING:"待转交",EXPIRED:"已过期",ENDED:"已结束",STOPPED:"已停止",COMPLETED:"已完成",FAILED:"失败",CANCELLED:"已取消",VALIDATED:"已校验",OPEN_ATTENTION:"等待回答"};
const label=(status:string)=>labels[status]||status;
const date=(time:number)=>time?new Date(time).toLocaleString():"—";
function phase(work:Work){if(work.stage)return work.stage;if(work.status!=="OPEN")return work.status;if(work.deadline<=Date.now())return "EXPIRED";if(work.attention_count>0)return "WAITING_INPUT";if(work.active_count>0)return "WORKING";if(work.recovery_status==="BLOCKED")return "BLOCKED";if(work.recovery_status==="RECOVERING")return "RECOVERING";return "OPEN";}
function Badge({status}:{status:string}){return <UiStatusBadge status={status} className={`wb-badge wb-${status.toLowerCase()}`}>{label(status)}</UiStatusBadge>;}
type WorkspaceView="business"|"monitor"|"roles"|"incidents"|"schedules";
const views:WorkspaceView[]=["business","monitor","incidents","schedules","roles"];
export function WorkBench({api,roles}:{api:AdminApi;roles?:ReactNode}){
 const [mode,setMode]=useState<WorkspaceView>(()=>{const value=new URLSearchParams(location.search).get("view");return views.includes(value as WorkspaceView)?value as WorkspaceView:"business";});
 function navigate(view:WorkspaceView){setMode(view);const url=new URL(location.href);url.searchParams.set("view",view);history.pushState(null,"",url);window.dispatchEvent(new PopStateEvent("popstate"));}
 useEffect(()=>{const restore=()=>{const value=new URLSearchParams(location.search).get("view");setMode(views.includes(value as WorkspaceView)?value as WorkspaceView:"business");};window.addEventListener("popstate",restore);return()=>window.removeEventListener("popstate",restore);},[]);
 return <div className="workbench"><WorkspacePageHeader title="工作台" description="业务任务与执行追踪" actions={<UiLink intent="secondary" href="/">发起对话任务</UiLink>}/>
 <UiTabs id="workbench-view" label="工作台视图" className="wb-mode" value={mode} options={views.map((value,i)=>({value,label:["业务任务","执行监控","问题处理","周期任务","角色设定"][i]}))} onChange={navigate}/>
 <div id="workbench-view-panel" role="tabpanel" aria-labelledby={`workbench-view-tab-${mode}`} tabIndex={0}>
 {mode==="business"?<BusinessWorkspaces/>:mode==="monitor"?<ExecutionMonitor api={api}/>:mode==="incidents"?<IncidentBoard api={api}/>:mode==="schedules"?<SchedulesBoard api={api}/>:<WorkspaceSection aria-label="Agent 角色设定"><ChatRoutingSettings api={api}/><p className="admin-muted">角色直接使用已有 Agent 定义：指令、工具授权与模型配置。修改角色后，已发布能力版本仍保持冻结。</p>{roles||<p>角色配置需在管理工作台登录后查看。</p>}</WorkspaceSection>}</div></div>;
}
function ExecutionMonitor({api}:{api:AdminApi}){
 const clients=useCatalog<Client>(api,"/integrations/clients",c=>c.id);const [client,setClient]=useState("");
 useEffect(()=>{if(!client&&clients.data?.items.length){let saved="";try{saved=sessionStorage.getItem("stream-agent.workbench.client")||"";}catch{}setClient(clients.data.items.some(c=>c.id===saved)?saved:clients.data.items[0].id);}},[clients.data,client]);
 return <div className="workbench semi-operations"><WorkspaceSection className="admin-card wb-toolbar"><div><WorkspacePageHeader compact level={2} title={<> 持续事项 </>}/><p className="admin-muted">查看进展、处理阻塞、追溯执行</p></div><label className="admin-field"><span>应用</span><UiSelect aria-label="工作台应用" value={client} onChange={e=>{setClient(e.target.value);try{sessionStorage.setItem("stream-agent.workbench.client",e.target.value);}catch{}}}><option value="">选择应用</option>{clients.data?.items.map(c=><option key={c.id} value={c.id}>{c.name}{c.enabled?"":"（已停用）"}</option>)}</UiSelect></label>{clients.data?.nextCursor&&<UiButton className="admin-button secondary" onClick={()=>void clients.loadMore()} disabled={clients.busy}>更多应用</UiButton>}{clients.error!=null&&<WorkspaceState role="alert">{adminError(clients.error)}</WorkspaceState>}</WorkspaceSection>
 {client?<WorkItemsBoard key={client} api={api} client={client}/>:<WorkspaceState role="status">{clients.busy?"正在读取应用…":"暂无可查看的应用。"}</WorkspaceState>}</div>;
}
export function WorkItemsBoard({api,client}:{api:AdminApi;client:string}){
 const root=`/integrations/clients/${encodeURIComponent(client)}/work-items`;const catalog=useCatalog<Work>(api,root,w=>w.work_id);
 const recent=useResource<{items:{id:string;status:string;capability_id:string;created_at:number;error:string|null}[]}>(api,`/integrations/clients/${encodeURIComponent(client)}/tasks`);
 const [selected,setSelected]=useState(""),[filter,setFilter]=useState("ALL"),[search,setSearch]=useState("");const detail=useResource<Detail>(api,selected?`${root}/${encodeURIComponent(selected)}`:null);
 const items=catalog.data?.items||[];const visible=items.filter(w=>(filter==="ALL"||filter==="ATTENTION"&&phase(w)==="WAITING_INPUT"||filter==="ACTIVE"&&["WORKING","RECOVERING"].includes(phase(w))||filter==="BLOCKED"&&["BLOCKED","EXPIRED"].includes(phase(w))||filter==="CLOSED"&&["ENDED","STOPPED"].includes(w.status))&&`${w.goal} ${w.work_id} ${w.business_tenant} ${w.business_subject}`.toLowerCase().includes(search.toLowerCase()));
 const current=detail.data?.id===selected?detail.data:null;
 const mobile=useMobileDetail();
 useEffect(()=>{if(current&&!detail.busy)mobile.revealReady();},[current,detail.busy]);
 function select(id:string){setSelected(id);mobile.reveal(id);}
 return <><RecentTasks resource={recent}/><div className="operations-summary operations-work-summary" aria-label="已加载事项统计">{[["已加载事项",items.length],["执行或恢复中",items.filter(w=>["WORKING","RECOVERING"].includes(phase(w))).length],["等待人工",items.filter(w=>phase(w)==="WAITING_INPUT").length],["受阻或过期",items.filter(w=>["BLOCKED","EXPIRED"].includes(phase(w))).length]].map(([name,count])=><Card key={name}><Typography.Text type="secondary">{name}</Typography.Text><strong>{catalog.data?count:"—"}</strong></Card>)}</div>
 <div className="wb-controls"><Input aria-label="搜索工作项" placeholder="搜索目标、标识或业务身份" value={search} onChange={setSearch} showClear/><UiSelect aria-label="筛选工作项" value={filter} onChange={e=>setFilter(e.target.value)}>{[["ALL","全部状态"],["ACTIVE","执行或恢复中"],["ATTENTION","等待人工"],["BLOCKED","受阻或过期"],["CLOSED","已结束或停止"]].map(([v,t])=><option key={v} value={v}>{t}</option>)}</UiSelect><UiButton type="button" className="admin-button secondary" disabled={catalog.busy||detail.busy} onClick={()=>{catalog.reload();detail.reload();recent.reload();}}>刷新</UiButton></div>
 {catalog.data&&<p className="admin-muted">统计与筛选仅覆盖已加载的 {items.length} 条事项{catalog.data?.nextCursor?"，还有更多未加载":""}。当前为管理员只读视图。</p>}
 {catalog.error!=null&&<div role="alert">无法读取工作项：{adminError(catalog.error)} <UiButton type="button" onClick={catalog.reload}>重试</UiButton></div>}
 <div className="wb-layout" ref={mobile.listRef}><aside className="wb-list" aria-label="工作项列表">{catalog.busy&&!items.length&&<WorkspaceState role="status">正在读取工作项…</WorkspaceState>}{catalog.data&&<MulticaWorkTable emptyMessage={items.length?"没有符合条件的工作项。":"当前应用暂无工作项。"} rows={visible.map(w=>({id:w.work_id,goal:w.goal,phase:phase(w),phaseLabel:label(phase(w)),tenant:w.business_tenant,subject:w.business_subject,createdAt:w.created_at}))} selected={selected} onSelect={select}/>}{catalog.data?.nextCursor&&<UiButton className="admin-button secondary" disabled={catalog.busy} onClick={()=>void catalog.loadMore()}>加载更多事项</UiButton>}</aside>
 <WorkspaceDetail className="wb-detail" aria-label="工作项详情" ref={mobile.detailRef} tabIndex={-1}>{selected&&<UiButton type="button" className="rw-close-detail" onClick={()=>{setSelected("");mobile.restore();}}>返回列表</UiButton>}{!selected&&<div className="wb-empty"><WorkspacePageHeader compact level={3} title={<> 选择一个工作项 </>}/><p>查看目标、执行过程、报告和下一步待办。</p></div>}{selected&&detail.busy&&<WorkspaceState role="status">正在读取详情…</WorkspaceState>}{detail.error!=null&&<WorkspaceState role="alert">{adminError(detail.error)}</WorkspaceState>}{current&&<WorkDetail key={current.id} api={api} root={root} work={current}/>}</WorkspaceDetail></div></>;
}
type RecentTask={id:string;status:string;capability_id:string;created_at:number;error:string|null};
function RecentTasks({resource}:{resource:ReturnType<typeof useResource<{items:RecentTask[]}>>}){
 return <WorkspaceSection className="operations-history" aria-label="近期任务"><Card title={<Typography.Title heading={4}>近期任务</Typography.Title>} headerExtraContent={<Typography.Text type="secondary">最近 50 条调用 · 包含未绑定持续事项的任务</Typography.Text>}>
  {resource.error!=null&&<Banner type="danger" closeIcon={null} description={<Space><span>{adminError(resource.error)}</span><Button onClick={resource.reload}>重试</Button></Space>}/>}
  {resource.busy&&!resource.data&&<div className="operations-state" role="status"><Spin tip="正在读取任务…"/></div>}
  {resource.data&&<Table<RecentTask> rowKey="id" size="small" pagination={false} dataSource={resource.data.items} loading={resource.busy} scroll={{x:660}} empty={<Empty description="当前应用暂无任务调用记录。"/>} columns={[
   {title:"能力与任务",dataIndex:"capability_id",width:240,render:(_value,task)=><Space vertical align="start"><Typography.Text strong>{task.capability_id}</Typography.Text><Typography.Text type="tertiary" code>{task.id}</Typography.Text></Space>},
   {title:"状态",dataIndex:"status",width:110,render:value=><Badge status={value}/>},
   {title:"创建时间",dataIndex:"created_at",width:190,render:value=>date(value)},
   {title:"执行提示",dataIndex:"error",width:240,render:value=>value?<Typography.Text type="danger" code>{value}</Typography.Text>:<Typography.Text type="tertiary">—</Typography.Text>},
  ]}/>}
 </Card></WorkspaceSection>;
}
function WorkDetail({api,root,work}:{api:AdminApi;root:string;work:Detail}){
 const [task,setTask]=useState("");const execution=useResource<Execution>(api,task?`${root}/${encodeURIComponent(work.id)}/executions/${encodeURIComponent(task)}`:null);
 const timeline=useMemo(()=>[
 ...work.history.map(h=>({id:h.event_id,time:h.created_at,title:h.action,body:h.reason})),
 ...work.reports.map(r=>({id:r.report_id,time:r.created_at,title:`报告 · ${r.kind}`,body:r.summary})),
 ...work.executions.map(e=>({id:e.attempt_id,time:e.created_at,title:`执行尝试 ${e.attempt_no}`,body:`${label(e.run_status)} · ${e.task_id}${e.error_code?" · "+e.error_code:""}`})),
 ].sort((a,b)=>a.time-b.time||a.id.localeCompare(b.id)),[work]);
 return <><div className="wb-detail-heading"><Badge status={work.stage}/><WorkspacePageHeader compact level={2} title={<> {work.goal.split(/[;\n]/)[0]} </>}/><details className="wb-goal"><summary>完整任务目标</summary><p>{work.goal}</p></details><code>{work.id}</code><p className="admin-muted">版本 {work.revision} · 创建 {date(work.created_at)} · 截止 {date(work.deadline)}</p></div>
 {work.recovery&&work.recovery.status!=="RESOLVED"&&<div className="wb-notice"><strong>技术恢复 · {work.recovery.error_code}</strong><p>已尝试 {work.recovery.attempt_count} 次{work.recovery.retry_at?` · 下次恢复 ${date(work.recovery.retry_at)}`:" · 等待运维处理"}</p></div>}
 <WorkspaceSection><WorkspacePageHeader compact level={3} title={<> 人工待办 </>}/>{work.attention.length?work.attention.map(a=><div className="wb-notice" key={a.attention_id}><Badge status={a.state==="OPEN"?"OPEN_ATTENTION":a.state}/><p>{a.question}</p></div>):<p className="admin-muted">暂无人工待办。</p>}<p className="admin-muted">回答与审批由所属业务入口提交，本页不会代替用户执行。</p></WorkspaceSection>
 <WorkspaceSection><WorkspacePageHeader compact level={3} title={<> 执行与结果 </>}/>{task&&<UiButton type="button" className="admin-button secondary" disabled={execution.busy} onClick={execution.reload}>刷新执行证据</UiButton>}<div className="wb-attempts">{work.executions.map(e=><UiButton type="button" className="admin-button secondary" key={e.attempt_id} aria-pressed={task===e.task_id} onClick={()=>setTask(e.task_id)}>尝试 {e.attempt_no} · {label(e.run_status)}</UiButton>)}</div>{!work.executions.length&&<p className="admin-muted">尚未派发执行。</p>}{task&&execution.busy&&<WorkspaceState role="status">正在读取执行证据…</WorkspaceState>}{execution.error!=null&&<WorkspaceState role="alert">{adminError(execution.error)}</WorkspaceState>}{execution.data&&execution.data.execution.task_id===task&&<ExecutionDetail data={execution.data}/>}</WorkspaceSection>
 <WorkspaceSection><WorkspacePageHeader compact level={3} title={<> 预约与事件等待 </>}/>{work.wakeups.map(w=><p key={w.wakeup_id}>{w.about} · {w.status} · {date(w.due_at)}{w.last_error?` · ${w.last_error}`:""}</p>)}{!work.wakeups.length&&<p className="admin-muted">暂无预约。</p>}</WorkspaceSection>
 <WorkspaceSection><WorkspacePageHeader compact level={3} title={<> 事项时间线 </>}/><WorkspaceList ordered className="wb-timeline">{timeline.map(e=><li key={e.id}><time>{date(e.time)}</time><strong>{e.title}</strong><p>{e.body}</p></li>)}</WorkspaceList>{!timeline.length&&<p className="admin-muted">暂无执行或状态记录。</p>}</WorkspaceSection>
 <details><summary>输入归属（{work.inputs.length}）</summary>{work.inputs.map(i=><p key={i.input_id}><code>{i.input_id}</code> · {i.state}</p>)}</details></>;
}
function ExecutionDetail({data}:{data:Execution}){
 const e=data.execution;const duration=e.timing.server_total_ms??e.timing.server_elapsed_ms;
 return <div className="wb-execution"><Badge status={e.status}/><p><code>{e.task_id}</code></p><p>Run：{label(e.run_status)} · 结果：{label(e.result_status)}{e.error?` · ${e.error}`:""}</p><dl className="wb-facts"><div><dt>服务端耗时</dt><dd>{duration==null?"—":`${(duration/1000).toFixed(1)} 秒`}</dd></div><div><dt>最近一次领取排队</dt><dd>{e.timing.latest_claim_queue_ms==null?"—":`${e.timing.latest_claim_queue_ms} 毫秒`}</dd></div><div><dt>已知 Token</dt><dd>{e.usage.known_total_tokens.toLocaleString()}{e.usage.complete?"":"（统计未完整）"}</dd></div><div><dt>模型调用</dt><dd>{e.usage.model_calls} 次 · 缺失用量 {e.usage.missing_usage_calls} 次</dd></div></dl>
 {e.steps.length>0&&<details><summary>执行阶段{e.steps_truncated?"（仅前 100 条）":""}</summary>{e.steps.map((s,i)=><p key={i}>{s.step_key} · {s.status} · {s.duration_ms==null?"未结束":`${s.duration_ms} 毫秒`}</p>)}</details>}
 {data.result!==undefined?<details open><summary>已校验结果</summary><pre className="wb-result">{JSON.stringify(data.result,null,2)}</pre></details>:<p className="admin-muted">{data.result_omitted?"结果超过页面展示上限，请通过所属业务的结果接口查看完整内容。":data.result_available?"结果已保存。":"尚无已校验结果。"}</p>}
 </div>;
}
