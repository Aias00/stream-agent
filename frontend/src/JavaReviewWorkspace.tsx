import {ReviewFilterSelect,ReviewReadOnlySummary} from './ReviewReadOnlySummary';
import {REVIEW_STATES,SUPERSESSION_CHOICES,PREPARATION_CHOICES,RECONCILIATION_CHOICES,CONTINUATION_CHOICES,EMPTY_REVIEW_FILTERS,reviewListPath,createReviewReadGate,type ReadOnlyStatus,type ReviewFilters} from './review-readonly-status';
import {ReviewAgent,ReviewTime} from './ReviewExecutionSummary';
import {executionDuration,executionStatusLabel,reviewStatusLabel,type ReviewExecution} from './review-execution';
import './review-task-metadata.css';
import {ReviewDetailContent} from './ReviewDetailContent';
import {Drawer,Empty,Tooltip} from '@arco-design/web-react';
import {WorkspaceTable} from './WorkspaceContent';
import {useEffect,useState,useRef} from 'react';
import {WorkspaceSection,WorkspaceState} from './WorkspaceContent';
import {UiButton,UiInput,UiSelect} from './ui';
import {adminError,type AdminApi} from './admin-api';
type Repository={scope_key:string;repository:string;client_id:string;business_tenant:string;business_subject:string;owner:string;epoch:number};
type Event={event_id:string;legacy_id:number;item_number:number;kind:string;head_sha:string;state:string;task_id:string;work_id:string;revision:number;paused:boolean;created_at?:number;updated_at?:number;execution?:ReviewExecution;read_only_status?:ReadOnlyStatus};
type Page={items:Event[];next_before:number};
type Execution={loading?:boolean;unavailable?:boolean;enabled:boolean;ready?:boolean;last_outcome?:string};
type Detail=Event & {snapshot_json:string;result_json:string;deliveries:{delivery_id:string;state:string;action:string;review_id:number;url:string;quarantined:boolean}[];runtime_policy:{revision:number;paused:boolean;note:string}[];historical_rows:unknown[];audit:unknown[];work:unknown[]};
export default function JavaReviewWorkspace({api}:{api:AdminApi}){
 const [execution,setExecution]=useState<Execution>({enabled:false,loading:true}),[number,setNumber]=useState(''),[kind,setKind]=useState('PR');
 const [repositories,setRepositories]=useState<Repository[]>([]),[selected,setSelected]=useState(''),[page,setPage]=useState<Page>({items:[],next_before:0}),[detail,setDetail]=useState<Detail|null>(null),[error,setError]=useState(''),[busy,setBusy]=useState(false),[reason,setReason]=useState(''),[generation,setGeneration]=useState(0);
 const retryOperation=useRef<{event:string;reason:string;key:string}|null>(null);
 const [now,setNow]=useState(Date.now);
 const running=page.items.some(e=>e.execution?.run_status==='RUNNING');
 useEffect(()=>{if(!running)return;const timer=setInterval(()=>setNow(Date.now()),1000);return()=>clearInterval(timer);},[running]);
 const [repositoriesLoaded,setRepositoriesLoaded]=useState(false);
 const [search,setSearch]=useState(''),[filters,setFilters]=useState<ReviewFilters>(EMPTY_REVIEW_FILTERS);
 const listGate=useRef(createReviewReadGate());
 function filter(key:keyof ReviewFilters,value:string){listGate.current.cancel();closeDetail();setFilters(f=>({...f,[key]:value}));}
 const [detailOpen,setDetailOpen]=useState(false),[detailLoading,setDetailLoading]=useState(false),[detailError,setDetailError]=useState('');
 const detailAbort=useRef<AbortController|null>(null);
 function closeDetail(){detailEpoch.current++;detailAbort.current?.abort();setDetailOpen(false);setDetailLoading(false);setDetail(null);setDetailError('');}
 const detailEpoch=useRef(0);useEffect(()=>{detailEpoch.current++;detailAbort.current?.abort();setDetailOpen(false);setDetailLoading(false);setDetail(null);return()=>{detailEpoch.current++;detailAbort.current?.abort();};},[api,selected,filters]);
 const visible=page.items.filter(item=>`${item.legacy_id??item.event_id} ${item.kind} ${item.item_number} ${item.task_id}`.toLowerCase().includes(search.toLowerCase()));
 const repo=repositories.find(r=>r.scope_key+'|'+r.repository===selected);
 useEffect(()=>{const abort=new AbortController();setExecution({enabled:false,loading:true});api<Execution>('/reviews/execution',{signal:abort.signal}).then(value=>{if(!abort.signal.aborted)setExecution(value);}).catch(()=>{if(!abort.signal.aborted)setExecution({enabled:false,unavailable:true});});return()=>abort.abort();},[api,generation]);
 useEffect(()=>{const abort=new AbortController();setRepositoriesLoaded(false);api<{repositories:Repository[]}>('/reviews',{signal:abort.signal}).then(v=>{if(abort.signal.aborted)return;setRepositories(v.repositories);setSelected(s=>v.repositories.some(r=>r.scope_key+'|'+r.repository===s)?s: (v.repositories[0]?v.repositories[0].scope_key+'|'+v.repositories[0].repository:''));}).catch(e=>{if(!abort.signal.aborted)setError(adminError(e));}).finally(()=>{if(!abort.signal.aborted)setRepositoriesLoaded(true);});return()=>abort.abort();},[api]);
 useEffect(()=>{const gate=listGate.current;gate.cancel();setDetail(null);setPage({items:[],next_before:0});if(!repo){setBusy(false);return;}const ticket=gate.begin();setBusy(true);setError('');api<Page>(reviewListPath(repo.scope_key,repo.repository,filters),{signal:ticket.signal}).then(v=>{if(gate.current(ticket))setPage(v);}).catch(e=>{if(gate.current(ticket))setError(adminError(e));}).finally(()=>{if(gate.current(ticket))setBusy(false);});return()=>gate.cancel();},[api,selected,generation,filters]);
 async function view(e:Event,keep=false){if(!repo)return;const epoch=++detailEpoch.current;detailAbort.current?.abort();const abort=new AbortController();detailAbort.current=abort;setDetailOpen(true);if(!keep)setDetail(null);setDetailLoading(true);setDetailError('');try{const v=await api<Detail>(`/reviews/events/${encodeURIComponent(e.event_id)}?scope=${encodeURIComponent(repo.scope_key)}`,{signal:abort.signal});if(epoch===detailEpoch.current){setDetail(v);setReason('');}}catch(error){if(epoch===detailEpoch.current&&!abort.signal.aborted)setDetailError(adminError(error));}finally{if(epoch===detailEpoch.current)setDetailLoading(false);}}

 async function more(){if(!repo||!page.next_before||busy)return;const gate=listGate.current,ticket=gate.begin();setBusy(true);setError('');try{const v=await api<Page>(reviewListPath(repo.scope_key,repo.repository,filters,page.next_before),{signal:ticket.signal});if(gate.current(ticket))setPage(p=>({items:[...new Map([...p.items,...v.items].map(e=>[e.event_id,e])).values()],next_before:v.next_before}));}catch(e){if(gate.current(ticket))setError(adminError(e));}finally{if(gate.current(ticket))setBusy(false);}}
 async function policy(){if(!repo||!detail||!reason.trim())return;setBusy(true);setError('');const p=detail.runtime_policy[0];try{await api(`/reviews/events/${detail.event_id}/policy?scope=${repo.scope_key}`,{method:'POST',body:JSON.stringify({expected_revision:p?.revision??0,paused:!p?.paused,reason})});setDetail(null);setGeneration(g=>g+1);}catch(e){setError(adminError(e)+'；请刷新核对状态后再操作。');}finally{setBusy(false);}}
 async function intake(){if(!repo||!Number.isInteger(Number(number))||Number(number)<1)return;setBusy(true);setError('');try{await api('/reviews/intake',{method:'POST',body:JSON.stringify({scope:repo.scope_key,repository:repo.repository,number:Number(number),kind})});setGeneration(g=>g+1);}catch(e){setError(adminError(e));}finally{setBusy(false);}}
 async function advance(){if(!repo||!detail)return;setBusy(true);setError('');try{await api(`/reviews/events/${detail.event_id}/advance?scope=${repo.scope_key}`,{method:'POST',body:'{}'});await view(detail);}catch(e){setError(adminError(e));}finally{setBusy(false);}}
 async function retry(){if(!repo||!detail||!reason.trim()||busy)return;setBusy(true);setError('');setDetailError('');
 const operation=retryOperation.current;
 const request=operation?.event===detail.event_id&&operation.reason===reason?operation:{event:detail.event_id,reason,key:crypto.randomUUID()};retryOperation.current=request;
 try{const result=await api<{event:Event}>(`/reviews/events/${encodeURIComponent(detail.event_id)}/retry?scope=${encodeURIComponent(repo.scope_key)}`,{method:'POST',headers:{'Idempotency-Key':request.key},body:JSON.stringify({reason:request.reason})});
 const event={...result.event,execution:result.event.execution??(result.event.task_id===detail.task_id?detail.execution:{})};
 setPage(p=>({...p,items:p.items.map(e=>e.event_id===event.event_id?{...e,...event}:e)}));setDetail(d=>d?.event_id===event.event_id?{...d,...event}:d);await view(event,true);
 }catch(e){setDetailError(adminError(e)+'；请刷新核对状态。再次提交相同原因会复用同一重试请求。');}finally{setBusy(false);}}
 return <WorkspaceSection aria-label="PR 与 Issue 审阅" data-review-implementation="java-platform">
 {execution.unavailable&&<WorkspaceState role="alert">暂时无法读取业务执行状态，写入保持禁用。可刷新后重试。<UiButton intent="secondary" type="button" onClick={()=>setGeneration(g=>g+1)}>重试执行状态</UiButton></WorkspaceState>}
 <p>{execution.loading?'正在读取业务执行状态…':execution.unavailable?'业务执行状态未知。':execution.enabled?(execution.ready?`业务执行已启用 · 最近调度：${execution.last_outcome||"待执行"}`:"当前执行准入检查未通过。"):"正常执行尚未激活。"} 历史记录只读，未知准入保持隔离。发布遵循仓库门控。</p>
 {!repositoriesLoaded&&!error&&<WorkspaceState role="status" kind="loading">正在读取已授权仓库…</WorkspaceState>}
 {repositoriesLoaded&&!repositories.length&&!error&&<WorkspaceState kind="empty">当前账号没有已授权的仓库。请联系管理员分配仓库范围。</WorkspaceState>}
 {error&&<WorkspaceState role="alert">{error}</WorkspaceState>}
 <label>仓库 <UiSelect aria-label="审阅仓库" value={selected} onChange={e=>{listGate.current.cancel();closeDetail();setSelected(e.target.value);}}>{repositories.map(r=><option key={r.scope_key+'|'+r.repository} value={r.scope_key+'|'+r.repository}>{r.repository} · {r.business_tenant}/{r.business_subject}</option>)}</UiSelect></label>
 {repo&&<p>应用 {repo.client_id} · 消费者 {repo.owner} · 版本 {repo.epoch}</p>}
 {execution.enabled&&repo&&<div><label>事项编号 <UiInput value={number} onChange={e=>setNumber(e.target.value)} inputMode="numeric"/></label><UiSelect aria-label="事项类型" value={kind} onChange={e=>setKind(e.target.value)}><option value="PR">PR</option><option value="ISSUE">Issue</option></UiSelect><UiButton intent="secondary" disabled={busy||!number} onClick={()=>void intake()}>采集事项</UiButton></div>}
 {repo&&<><div className="workspace-toolbar" aria-label="审阅筛选"><label>搜索事项<UiInput aria-label="搜索审阅事项" placeholder="编号、任务或状态" value={search} onChange={e=>setSearch(e.target.value)}/></label><ReviewFilterSelect label="审阅状态" value={filters.state} choices={[['ALL','全部状态'],...REVIEW_STATES.map(value=>[value,value] as const)]} onChange={value=>filter('state',value)}/>{([['supersession','取代原因',SUPERSESSION_CHOICES],['preparation','准备状态',PREPARATION_CHOICES],['reconciliation','回执核实',RECONCILIATION_CHOICES],['continuation','续审待办',CONTINUATION_CHOICES]] as const).map(([key,label,choices])=><ReviewFilterSelect key={key} label={label} value={filters[key]} choices={[['ALL','全部'],...choices]} onChange={value=>filter(key,value)}/>)}<UiButton intent="secondary" type="button" disabled={busy} onClick={()=>setGeneration(g=>g+1)}>刷新</UiButton></div>
 <p className="admin-muted">时间按浏览器本地时区显示；执行耗时不包含排队时间。角色名称来自该任务的冻结配置。</p>
 {busy&&!detail&&<WorkspaceState kind="loading" role="status">正在读取审阅记录…</WorkspaceState>}
 <div className="review-tasks-table"><WorkspaceTable actionColumn={6}><thead><tr><th>事项 / 任务</th><th>状态</th><th>处理 Agent / 角色</th><th>采集 / 创建时间</th><th>执行时间</th><th>执行耗时</th><th>查看</th></tr></thead><tbody>{visible.map(e=>{const execution=e.execution||{};return <tr key={e.event_id}><td><strong>{e.kind} #{e.item_number}</strong><small>事件 {e.legacy_id??e.event_id}</small><Tooltip content={e.task_id||'尚未创建任务'}><span className="record-ellipsis" tabIndex={0}>{e.task_id||'尚未创建任务'}</span></Tooltip></td><td>{reviewStatusLabel(e.state,execution)}{e.paused?' · 已暂停':''}{execution.run_status&&<small>任务执行：{executionStatusLabel(execution.run_status)}</small>}<ReviewReadOnlySummary status={e.read_only_status}/></td><td><ReviewAgent execution={execution} taskId={e.task_id}/></td><td className="review-task-times"><span>采集：<ReviewTime value={e.created_at}/></span><span>任务：<ReviewTime value={execution.task_created_at} empty={e.task_id?'未记录':'尚未创建'}/></span></td><td className="review-task-times"><span>开始：<ReviewTime value={execution.started_at} empty="未开始"/></span><span>结束：<ReviewTime value={execution.finished_at} empty={execution.run_status==='RUNNING'?'进行中':'未记录'}/></span></td><td>{executionDuration(execution,now)}</td><td><UiButton intent="secondary" disabled={busy} onClick={()=>void view(e)}>详情</UiButton></td></tr>;})}</tbody></WorkspaceTable></div>
 {page.next_before>0&&<UiButton intent="secondary" disabled={busy} onClick={()=>void more()}>更多历史</UiButton>}</>}
 <Drawer title="审阅任务详情" placement="right" width="min(720px,100vw)" visible={detailOpen} onCancel={closeDetail} footer={null} focusLock autoFocus escToExit><div role="dialog" aria-label="审阅任务详情">
 {detailLoading&&<WorkspaceState role="status" kind="loading">正在读取任务详情…</WorkspaceState>}
 {detailError&&<WorkspaceState role="alert">{detailError}</WorkspaceState>}
 {detail&&<section><ReviewDetailContent detail={detail} repository={repo?.repository||''}/>
 <UiButton intent="secondary" type="button" disabled={detailLoading} onClick={()=>void view(detail)}>刷新详情</UiButton>
 <section className="review-detail-operations"><h3>后续消费控制</h3><p>仅影响后续消费，不会撤销已发生的发布，也不会清除历史。</p>
 {detail.state==='PREPARATION_HELD'&&<p role="status">准备阶段已挂起，需要通过原恢复准备流程处理；推进执行不会解除挂起。</p>}
 {execution.enabled&&detail.legacy_id==null&&!detail.read_only_status?.continuation?.status&&!['RECOVERY_BLOCKED','RECOVERING','FAILED','PREPARATION_HELD'].includes(detail.state)&&<UiButton intent="secondary" disabled={busy} onClick={()=>void advance()}>推进执行</UiButton>}
 {execution.enabled&&detail.legacy_id==null&&['RECOVERY_BLOCKED','RECOVERING','FAILED'].includes(detail.state)&&<UiButton intent="secondary" disabled={busy||!reason.trim()||detail.deliveries.some(d=>d.quarantined)} onClick={()=>void retry()}>重试执行</UiButton>}
 <label>操作原因 <UiInput value={reason} maxLength={2000} onChange={e=>setReason(e.target.value)}/></label><UiButton intent="secondary" disabled={busy||execution.loading||execution.unavailable||!reason.trim()||detail.deliveries.some(d=>d.quarantined)} onClick={()=>void policy()}>{detail.runtime_policy[0]?.paused?'恢复后续消费':'暂停后续消费'}</UiButton>
 </section></section>}
 </div></Drawer>
 </WorkspaceSection>;
}
