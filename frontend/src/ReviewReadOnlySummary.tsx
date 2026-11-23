import {preparationLabel,preparationFailureLabel,reconciliationLabel,supersessionLabel,type ReadOnlyStatus,type ReconciliationStatus} from './review-readonly-status';
import {ReviewTime} from './ReviewExecutionSummary';
import {Select} from '@arco-design/web-react';
/** Short filter labels stay plain: a selected-value tooltip must not cover popup options. */
export function ReviewFilterSelect({label,value,choices,onChange}:{label:string;value:string;choices:readonly (readonly [string,string])[];onChange:(value:string)=>void}){
 return <label>{label}<span className="ui-select-field" onClick={event=>event.preventDefault()}><Select className="ui-select" aria-label={label} value={value} onChange={next=>onChange(String(next))} renderFormat={option=><span className="record-ellipsis">{option?.children}</span>}>{choices.map(([key,title])=><Select.Option key={key} value={key} data-value={key}>{title}</Select.Option>)}</Select></span></label>;
}
export function ReviewReadOnlySummary({status}:{status?:ReadOnlyStatus}){
 const p=status?.preparation,r=status?.reconciliation;
 return <div className="review-readonly-summary">
 {status?.supersession?.code&&<p>{supersessionLabel(status.supersession.code)}</p>}
 {p?.status&&<p>{preparationLabel(p)} {preparationFailureLabel(p.code)} {typeof p.attempts==='number'&&`尝试 ${p.attempts} 次`}{p.active&&p.status==='RETRY'&&Boolean(p.next_retry_at)&&<> · 下次重试：<ReviewTime value={p.next_retry_at}/></>}</p>}
 {r?.states?.length?<p>{r.states.map(reconciliationLabel).join(' · ')}</p>:<small>暂无回执核实记录</small>}
 </div>;
}
export function ReviewDeliveryReconciliation({status}:{status?:ReconciliationStatus}){
 return <p>{reconciliationLabel(status?.status)}{status?.status&&typeof status.attempts==='number'&&` · 尝试 ${status.attempts} 次`}{status?.status==='PENDING'&&Boolean(status.next_check_at)&&<> · 下次核实：<ReviewTime value={status.next_check_at}/></>}</p>;
}
