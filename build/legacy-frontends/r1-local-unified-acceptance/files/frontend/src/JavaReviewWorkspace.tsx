import {useEffect,useState} from 'react';
import {WorkspaceSection,WorkspaceState} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {UiButton,UiInput,UiSelect} from './ui';
import {adminError,type AdminApi} from './admin-api';
type Repository={scope_key:string;repository:string;client_id:string;business_tenant:string;business_subject:string;owner:string;epoch:number};
type Event={event_id:string;legacy_id:number;item_number:number;kind:string;head_sha:string;state:string;task_id:string;work_id:string;revision:number;paused:boolean};
type Page={items:Event[];next_before:number};
type Execution={enabled:boolean;ready?:boolean;last_outcome?:string};
type Detail=Event & {snapshot_json:string;result_json:string;deliveries:{delivery_id:string;state:string;action:string;review_id:number;url:string;quarantined:boolean}[];runtime_policy:{revision:number;paused:boolean;note:string}[];historical_rows:unknown[];audit:unknown[];work:unknown[]};
export default function JavaReviewWorkspace({api}:{api:AdminApi}){
 const [execution,setExecution]=useState<Execution>({enabled:false}),[number,setNumber]=useState(''),[kind,setKind]=useState('PR');
 const [repositories,setRepositories]=useState<Repository[]>([]),[selected,setSelected]=useState(''),[page,setPage]=useState<Page>({items:[],next_before:0}),[detail,setDetail]=useState<Detail|null>(null),[error,setError]=useState(''),[busy,setBusy]=useState(false),[reason,setReason]=useState(''),[generation,setGeneration]=useState(0);
 const repo=repositories.find(r=>r.scope_key+'|'+r.repository===selected);
 useEffect(()=>{api<Execution>('/reviews/execution').then(setExecution).catch(()=>setExecution({enabled:false}));},[api]);
 useEffect(()=>{const abort=new AbortController();api<{repositories:Repository[]}>('/reviews',{signal:abort.signal}).then(v=>{setRepositories(v.repositories);setSelected(s=>s|| (v.repositories[0]?v.repositories[0].scope_key+'|'+v.repositories[0].repository:''));}).catch(e=>{if(!abort.signal.aborted)setError(adminError(e));});return()=>abort.abort();},[api]);
 useEffect(()=>{setDetail(null);setPage({items:[],next_before:0});if(!repo)return;const abort=new AbortController();setBusy(true);setError('');api<Page>(`/reviews/events?scope=${encodeURIComponent(repo.scope_key)}&repository=${encodeURIComponent(repo.repository)}`,{signal:abort.signal}).then(setPage).catch(e=>{if(!abort.signal.aborted)setError(adminError(e));}).finally(()=>{if(!abort.signal.aborted)setBusy(false);});return()=>abort.abort();},[api,selected,generation]);
 async function view(e:Event){if(!repo)return;setBusy(true);setError('');try{const v=await api<Detail>(`/reviews/events/${encodeURIComponent(e.event_id)}?scope=${repo.scope_key}`);setDetail(v);setReason('');}catch(e){setError(adminError(e));}finally{setBusy(false);}}
 async function more(){if(!repo||!page.next_before)return;setBusy(true);try{const v=await api<Page>(`/reviews/events?scope=${repo.scope_key}&repository=${encodeURIComponent(repo.repository)}&before=${page.next_before}`);setPage(p=>({items:[...p.items,...v.items],next_before:v.next_before}));}catch(e){setError(adminError(e));}finally{setBusy(false);}}
 async function policy(){if(!repo||!detail||!reason.trim())return;setBusy(true);setError('');const p=detail.runtime_policy[0];try{await api(`/reviews/events/${detail.event_id}/policy?scope=${repo.scope_key}`,{method:'POST',body:JSON.stringify({expected_revision:p?.revision??0,paused:!p?.paused,reason})});setDetail(null);setGeneration(g=>g+1);}catch(e){setError(adminError(e)+'；请刷新核对状态后再操作。');}finally{setBusy(false);}}
 async function intake(){if(!repo||!Number.isInteger(Number(number))||Number(number)<1)return;setBusy(true);setError('');try{await api('/reviews/intake',{method:'POST',body:JSON.stringify({scope:repo.scope_key,repository:repo.repository,number:Number(number),kind})});setGeneration(g=>g+1);}catch(e){setError(adminError(e));}finally{setBusy(false);}}
 async function advance(){if(!repo||!detail)return;setBusy(true);setError('');try{await api(`/reviews/events/${detail.event_id}/advance?scope=${repo.scope_key}`,{method:'POST',body:'{}'});await view(detail);}catch(e){setError(adminError(e));}finally{setBusy(false);}}
 return <WorkspaceSection data-review-implementation="java-platform"><WorkspacePageHeader title="PR / Issue 业务" description="历史事件、审阅结果与原平台任务"/>
 <p>{execution.enabled?(execution.ready?`Java 正常执行已启用 · 最近调度：${execution.last_outcome||"待执行"}`:"Java 执行已接线，当前准入检查未通过。"):"正常执行尚未激活。"} 历史记录只读，未知准入保持隔离。发布遵循仓库门控。</p>
 {error&&<WorkspaceState role="alert">{error}</WorkspaceState>}
 <label>仓库 <UiSelect value={selected} onChange={e=>setSelected(e.target.value)}>{repositories.map(r=><option key={r.scope_key+'|'+r.repository} value={r.scope_key+'|'+r.repository}>{r.repository} · {r.business_tenant}/{r.business_subject}</option>)}</UiSelect></label>
 {repo&&<p>应用 {repo.client_id} · 消费者 {repo.owner} · 版本 {repo.epoch}</p>}
 {execution.enabled&&repo&&<div><label>事项编号 <UiInput value={number} onChange={e=>setNumber(e.target.value)} inputMode="numeric"/></label><UiSelect value={kind} onChange={e=>setKind(e.target.value)}><option value="PR">PR</option><option value="ISSUE">Issue</option></UiSelect><UiButton disabled={busy||!number} onClick={()=>void intake()}>采集事项</UiButton></div>}
 <UiButton disabled={busy} onClick={()=>setGeneration(g=>g+1)}>刷新</UiButton>
 {!repositories.length&&!error&&<WorkspaceState>暂无可查看的仓库。</WorkspaceState>}
 <table><thead><tr><th>事件</th><th>事项</th><th>状态</th><th>任务</th><th>查看</th></tr></thead><tbody>{page.items.map(e=><tr key={e.event_id}><td>{e.legacy_id??e.event_id}</td><td>{e.kind} #{e.item_number}</td><td>{e.state}{e.paused?' · 已暂停':''}</td><td>{e.task_id||'—'}</td><td><UiButton disabled={busy} onClick={()=>void view(e)}>详情</UiButton></td></tr>)}</tbody></table>
 {page.next_before>0&&<UiButton disabled={busy} onClick={()=>void more()}>更多历史</UiButton>}
 {detail&&<section><h3>事件 {detail.legacy_id??detail.event_id}</h3><p>工作 {detail.work_id||'—'} · 输入 {('input_id' in detail?String(detail.input_id):'—')} · 状态 {detail.state}</p>
 {detail.deliveries.map(d=><p key={d.delivery_id}>{d.action} · {d.state}{d.quarantined?' · 隔离保留，禁止发布或重放':''}{d.url&&<> · <a href={d.url} target="_blank" rel="noreferrer">审阅 #{d.review_id}</a></>}</p>)}
 <details><summary>事件快照与结果</summary><pre>{JSON.stringify({snapshot:detail.snapshot_json,result:detail.result_json},null,2)}</pre></details>
 <details><summary>原始历史、用量与审计</summary><pre>{JSON.stringify({work:detail.work,history:detail.historical_rows,audit:detail.audit},null,2)}</pre></details>
 {execution.enabled&&detail.legacy_id==null&&<UiButton disabled={busy} onClick={()=>void advance()}>推进执行</UiButton>}
 <label>操作原因 <UiInput value={reason} maxLength={2000} onChange={e=>setReason(e.target.value)}/></label><UiButton disabled={busy||!reason.trim()||detail.deliveries.some(d=>d.quarantined)} onClick={()=>void policy()}>{detail.runtime_policy[0]?.paused?'恢复后续消费':'暂停后续消费'}</UiButton>
 </section>}
 </WorkspaceSection>;
}
