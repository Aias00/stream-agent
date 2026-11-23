export const REVIEW_STATES=['PENDING','DISPATCHING','RUNNING','RECOVERING','UNKNOWN','PREPARATION_HELD','SUPERSEDED','DONE','FAILED','ANSWERED','MERGED','STOPPED','WAITING','WAITING_INPUT','BLOCKED','COMPLETED','CANCELLED','PROCESSING','SUBMITTING','SUBMITTED','DELIVERED','IGNORED'] as const;
export const SUPERSESSION_CHOICES=[['NEWER_EVIDENCE','更新证据取代'],['SOURCE_CLOSED','来源已关闭'],['SOURCE_MERGED','来源已合并'],['OTHER','其他取代原因']] as const;
export const PREPARATION_CHOICES=[['RETRY','准备等待重试'],['HELD','准备需要关注'],['READY','准备已恢复 / 历史']] as const;
export const RECONCILIATION_CHOICES=[['PENDING','回执待核实'],['HELD','回执核实需关注'],['EXHAUSTED','回执核实已耗尽'],['RECONCILED','回执已核实']] as const;
export const CONTINUATION_CHOICES=[['OPEN','待续审']] as const;
export type ReviewFilters={state:string;supersession:string;preparation:string;reconciliation:string;continuation:string};
export const EMPTY_REVIEW_FILTERS:ReviewFilters={state:'ALL',supersession:'ALL',preparation:'ALL',reconciliation:'ALL',continuation:'ALL'};
export type PreparationStatus={status?:string;active?:boolean;code?:string;attempts?:number;next_retry_at?:number};
export type ReconciliationStatus={status?:string;attempts?:number;next_check_at?:number};
export type ContinuationStatus={status?:string;cause?:string;action?:string;same_head_attempts?:number;same_head_limit?:number;next_eligible_at?:number};
export type ReadOnlyStatus={supersession?:{code?:string};preparation?:PreparationStatus;reconciliation?:{states?:string[];operations?:(ReconciliationStatus&{delivery_id:string})[]};continuation?:ContinuationStatus};
export function reviewListPath(scope:string,repository:string,filters:ReviewFilters,before?:number):string {
 const query=new URLSearchParams({scope,repository});
 for(const key of ['state','supersession','preparation','reconciliation','continuation'] as const)if(filters[key]!=='ALL')query.set(key,filters[key]);
 if(before!==undefined)query.set('before',String(before));
 return '/reviews/events?'+query.toString();
}
export function supersessionLabel(code?:string):string {
 return code==='NEWER_EVIDENCE'?'已有更新的审阅证据，此事件已被取代。':code==='SOURCE_CLOSED'?'来源事项已关闭，此事件已被取代。':code==='SOURCE_MERGED'?'来源事项已合并，此事件已被取代。':'此事件已被取代。';
}
export function preparationLabel(p:PreparationStatus):string {
 if(!p.status)return '';
 if(!p.active)return p.status==='READY'?'准备已恢复；保留失败历史。':'准备失败历史记录；当前未处于准备失败等待。';
 return p.status==='RETRY'?'准备暂时失败，等待重试。':p.status==='HELD'?'准备需要人工关注。':'准备状态待核实。';
}
export function reconciliationLabel(status?:string):string {
 if(!status)return '暂无回执核实记录';
 return RECONCILIATION_CHOICES.find(([value])=>value===status)?.[1]||'回执核实状态待确认';
}
const CONTINUATION_STATES = [
 ['ACTION_REQUIRED', '待核对'],
 ['PAUSED', '已暂停'],
 ['COOLDOWN', '等待冷却结束'],
 ['EXHAUSTED', '续审次数已用尽'],
] as const;
const CONTINUATION_CAUSES = [
 ['CODE_RESOURCE_BLOCKED', '代码资源读取失败'],
 ['CODE_COVERAGE_INCOMPLETE', '代码差异覆盖不完整'],
 ['CI_EVIDENCE_PENDING', 'CI 证据待确认'],
 ['ANALYSIS_INCOMPLETE', '代码分析尚未得出结论'],
] as const;
const CONTINUATION_ACTIONS = [
 ['VERIFY_RUNTIME_SOURCE_READINESS', '核对执行角色能读取固定版本及完整差异'],
 ['VERIFY_COMPLETE_DIFF', '核对缺失的差异及固定版本'],
 ['VERIFY_UPDATED_CI', '核对当前提交的 CI 结果'],
 ['PROVIDE_NEW_EVIDENCE_OR_REVIEW_MANUALLY', '补充新证据或安排人工审阅'],
 ['RESOLVE_PAUSE', '核对暂停原因'],
 ['WAIT_FOR_COOLDOWN', '冷却结束后重新核对证据'],
 ['REVIEW_MANUALLY', '安排人工审阅'],
] as const;
export function continuationLabels(continuation:ContinuationStatus) {
 const label = (choices: readonly (readonly [string,string])[], value?:string) =>
  choices.find(([key])=>key===value)?.[1];
 return {
  state: label(CONTINUATION_STATES, continuation.status) ?? '状态待核实',
  cause: label(CONTINUATION_CAUSES, continuation.cause) ?? '原因待核实',
  action: label(CONTINUATION_ACTIONS, continuation.action) ?? '核对当前审阅证据',
 };
}
const PREPARATION_REASONS=[
 ['证据或上下文超过安全预算。',['REVIEW_EVIDENCE_BUDGET_EXCEEDED','REVIEW_CONTEXT_BUDGET_EXCEEDED','RESOURCE_OUTPUT_TOO_LARGE','RESOURCE_COMPARISON_TOO_LARGE','CONTEXT_STORAGE_LIMITED']],
 ['证据读取暂时不可用或受到限流。',['REVIEW_SOURCE_CACHE_BUSY','REVIEW_SOURCE_FETCH_TIMEOUT','REVIEW_SOURCE_FETCH_FAILED','REVIEW_GITHUB_HTTP_FAILURE','REVIEW_GITHUB_INTERRUPTED','RATE_LIMITED','REQUEST_LIMITED','RESOURCE_READ_TEMPORARILY_UNAVAILABLE']],
 ['资源来源或读取权限未通过安全校验。',['REVIEW_PINNED_RESOURCE_REQUIRED','REVIEW_SOURCE_SCOPE_DENIED','REVIEW_FROZEN_SOURCE_NOT_PREPARABLE','REVIEW_RESOURCE_TOOLS_NOT_AUTHORIZED','REVIEW_SOURCE_PATH_UNSAFE','REVIEW_SOURCE_NOT_BARE','REVIEW_SOURCE_CONFIG_UNSAFE','RESOURCE_SOURCE_MISMATCH','RESOURCE_INVALID_ARGUMENT','REVIEW_GITHUB_FORBIDDEN']],
 ['外部证据返回内容未通过格式或大小校验。',['REVIEW_GITHUB_RESPONSE_TOO_LARGE','REVIEW_GITHUB_INVALID_JSON']],
 ['准备所需的代码或资源不可用。',['REVIEW_ORIGINAL_RESOURCE_SOURCE_UNAVAILABLE','REVIEW_SOURCE_CACHE_UNAVAILABLE','REVIEW_SOURCE_CLEANUP_UNCONFIRMED','REVIEW_SOURCE_OBJECTS_INCOMPLETE','REVIEW_SOURCE_COMMAND_FAILED','RESOURCE_SOURCE_NOT_FOUND','RESOURCE_SOURCE_UNAVAILABLE','RESOURCE_COMMAND_FAILED']],
] as const;
export function preparationFailureLabel(code?:string):string {
 return PREPARATION_REASONS.find(([,codes])=>codes.some(value=>value===code))?.[0]||'暂无可公开的失败原因说明。';
}
/** Abort is an optimization; epoch checks also fence adapters that ignore AbortSignal. */
export function createReviewReadGate(){
 let epoch=0,abort:AbortController|null=null;
 return {begin(){abort?.abort();abort=new AbortController();return {epoch:++epoch,signal:abort.signal};},current(ticket:{epoch:number;signal:AbortSignal}){return ticket.epoch===epoch&&!ticket.signal.aborted;},cancel(){epoch++;abort?.abort();}};
}
