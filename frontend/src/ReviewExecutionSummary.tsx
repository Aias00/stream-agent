import {executionDuration,recordedTime,executionStatusLabel,type ReviewExecution} from './review-execution';
export function ReviewTime({value,empty='未记录'}:{value:unknown;empty?:string}){
 const time=recordedTime(value);return time===null?<span>{empty}</span>:<time dateTime={new Date(time).toISOString()}>{new Date(time).toLocaleString()}</time>;
}
export function ReviewAgent({execution,taskId}:{execution:ReviewExecution;taskId?:string}){
 return execution.agent_id?<><span className="review-agent-name">{execution.agent_name||execution.agent_id}</span><small>{execution.agent_id}{typeof execution.agent_revision==='number'?` · 版本 ${execution.agent_revision}`:''}</small>{execution.capability_id&&<small>{execution.capability_id}{execution.capability_version?` @${execution.capability_version}`:''}</small>}</>:<span>{taskId?'历史执行未记录':'尚未分派'}</span>;
}
export function ReviewExecutionSummary({execution,taskId,now}:{execution:ReviewExecution;taskId?:string;now:number}){
 return <section className="review-execution-summary"><h3>执行信息</h3><dl>
 <div><dt>处理 Agent / 角色</dt><dd><ReviewAgent execution={execution} taskId={taskId}/></dd></div>
 <div><dt>执行状态</dt><dd>{executionStatusLabel(execution.run_status)}</dd></div>
 <div><dt>任务创建时间</dt><dd><ReviewTime value={execution.task_created_at}/></dd></div>
 <div><dt>开始时间</dt><dd><ReviewTime value={execution.started_at} empty="未开始"/></dd></div>
 <div><dt>结束时间</dt><dd><ReviewTime value={execution.finished_at} empty={execution.run_status==='RUNNING'?'进行中':'未记录'}/></dd></div>
 <div><dt>执行耗时</dt><dd>{executionDuration(execution,now)}</dd></div>
 {execution.run_id&&<div><dt>执行 ID</dt><dd><code>{execution.run_id}</code></dd></div>}
 </dl></section>;
}
