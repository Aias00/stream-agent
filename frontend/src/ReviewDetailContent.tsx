import {ReviewReadOnlySummary,ReviewDeliveryReconciliation} from './ReviewReadOnlySummary';
import type {ReadOnlyStatus,ReconciliationStatus} from './review-readonly-status';
import {ReviewExecutionSummary} from './ReviewExecutionSummary';
import {reviewStatusLabel,type ReviewExecution} from './review-execution';
import './review-detail.css';
type RecordValue=Record<string,unknown>;
function parse(value:unknown):RecordValue {try{const v=typeof value==='string'?JSON.parse(value):value;return v&&typeof v==='object'&&!Array.isArray(v)?v:{};}catch{return {};}}
function text(value:unknown):string {return typeof value==='string'?value:typeof value==='number'?String(value):'';}
function readable(value:unknown):string {if(typeof value==='string')return value;if(Array.isArray(value))return value.map(readable).filter(Boolean).join('\n');return value&&typeof value==='object'?JSON.stringify(value,null,2):'';}
const states:Record<string,string>={PENDING:'等待调度',RUNNING:'执行中',PROCESSING:'处理中',COMPLETED:'已完成',DONE:'已完成',FAILED:'执行失败',RECOVERING:'恢复中',BLOCKED:'已阻塞',UNKNOWN:'结果待核实',SUBMITTING:'正在提交',SUBMITTED:'已提交',DELIVERED:'已交付',CANCELLED:'已取消',SUCCESS:'成功'};
const actions:Record<string,string>={COMMENT:'评论',APPROVE:'批准',REQUEST_CHANGES:'请求修改'};
const verdicts:Record<string,string>={PASS:'通过',NEEDS_CHANGES:'需要修改',INCONCLUSIVE:'暂无法下结论'};
export function ReviewDetailContent({detail,repository}:{detail:RecordValue;repository:string}){
 const result=parse(detail.result_json),snapshot=parse(detail.snapshot_json);
 const deliveries=Array.isArray(detail.deliveries)?detail.deliveries as RecordValue[]:[];
 const state=text(detail.state),summary=text(result.summary),head=text(detail.head_sha);
 const title=text(snapshot.title)||text(parse(snapshot.pull_request).title)||text(parse(snapshot.issue).title);
 const formatted=(v:unknown)=>{const n=typeof v==='number'?v:Number(v);return Number.isFinite(n)&&n>0?new Date(n).toLocaleString():'未记录';};
 return <div className="review-detail-content">
 <section className="review-detail-overview"><div className="review-detail-heading"><h3>{text(detail.kind)||'事项'} #{text(detail.item_number)||'—'}</h3><span className="review-state">{reviewStatusLabel(state,(detail.execution??{}) as ReviewExecution)}</span></div>{title&&<p>{title}</p>}<dl><div><dt>仓库</dt><dd>{repository||text(detail.repository)||'—'}</dd></div><div><dt>事件编号</dt><dd>{text(detail.legacy_id)||text(detail.event_id)||'—'}</dd></div><div><dt>提交版本</dt><dd><code title={head}>{head?head.slice(0,12):'未记录'}</code></dd></div><div><dt>创建时间</dt><dd>{formatted(detail.created_at)}</dd></div><div><dt>更新时间</dt><dd>{formatted(detail.updated_at)}</dd></div></dl></section>
 <ReviewReadOnlySummary status={detail.read_only_status as ReadOnlyStatus|undefined}/>
 <ReviewExecutionSummary execution={(detail.execution??{}) as ReviewExecution} taskId={text(detail.task_id)} now={Date.now()}/>
 {['RUNNING','PENDING','RECOVERING'].includes(state)&&(detail.execution as ReviewExecution)?.run_status==='COMPLETED'&&<p className="review-detail-notice" role="status">任务执行已完成，审阅业务尚未汇总结果。这不代表已经发布；原始业务状态仍保留，打开详情不会重新执行或发布。</p>}
 {state==='PENDING'&&!(detail.execution as ReviewExecution)?.run_status&&<p className="review-detail-notice" role="status">等待调度；Pending 不代表执行失败。暂无结果时，可刷新详情查看后续进展。</p>}
 {['FAILED','BLOCKED','UNKNOWN','RECOVERING'].includes(state)&&<p className="review-detail-notice">{states[state]}。请结合执行记录核实原因；不会通过打开详情自动重试或发布。</p>}
 <section><h3>审阅结果</h3>{Boolean(result.review_verdict)&&<p>审阅结论：{verdicts[text(result.review_verdict)]||text(result.review_verdict)}</p>}{summary?<p className="review-result-text">{summary}</p>:<p className="review-empty">尚无已保存的审阅结果。</p>}{[['blocking_findings','阻断问题'],['evidence','判断依据'],['next_steps','建议下一步'],['reply_draft','回复草稿']].map(([key,label])=>readable(result[key])?<div key={key}><h4>{label}</h4><pre className="review-result-text">{readable(result[key])}</pre></div>:null)}</section>
 <section><h3>发布回执</h3>{deliveries.length?deliveries.map((d,i)=>{const url=text(d.url);const safe=/^https:\/\/github\.com\//i.test(url);return <article className="review-delivery" key={text(d.delivery_id)||i}><strong>{actions[text(d.action)]||text(d.action)||'审阅发布'}</strong><span>{states[text(d.state)]||text(d.state)||'状态未知'}</span><ReviewDeliveryReconciliation status={d.reconciliation as ReconciliationStatus|undefined}/>{d.quarantined===true&&<p className="review-detail-notice">隔离保留，禁止发布或重放。</p>}{safe&&<a href={url} target="_blank" rel="noopener noreferrer">查看 GitHub 回执{text(d.review_id)?` #${text(d.review_id)}`:''}</a>}</article>}):<p className="review-empty">暂无发布回执；这不代表已经发布。</p>}</section>
 <details className="review-technical"><summary>技术记录与原始数据</summary><dl>{[['event_id','事件 ID'],['work_id','工作 ID'],['input_id','输入 ID'],['task_id','任务 ID']].map(([key,label])=><div key={key}><dt>{label}</dt><dd><code>{text(detail[key])||'未关联'}</code></dd></div>)}</dl><h4>事件快照</h4><pre>{JSON.stringify(snapshot,null,2)}</pre><h4>原始结果</h4><pre>{JSON.stringify(result,null,2)}</pre><h4>执行、历史与审计</h4><pre>{JSON.stringify({work:detail.work??[],history:detail.historical_rows??[],audit:detail.audit??[]},null,2)}</pre></details>
 </div>;
}
