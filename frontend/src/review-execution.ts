export type ReviewExecution={task_id?:string;run_id?:string;run_status?:string;agent_id?:string;agent_name?:string;agent_revision?:number;capability_id?:string;capability_version?:string;task_created_at?:number;started_at?:number;finished_at?:number};
export function recordedTime(value:unknown):number|null {
 return typeof value==='number'&&Number.isFinite(value)&&value>0&&value<=8640000000000000?value:null;
}
export function executionDuration(execution:ReviewExecution,now:number):string {
 const start=recordedTime(execution.started_at),end=recordedTime(execution.finished_at);
 if(start===null)return '未开始';
 const running=execution.run_status==='RUNNING'&&end===null;
 if(end===null&&!running)return '未记录';
 const elapsed=(end??now)-start;if(!Number.isFinite(elapsed)||elapsed<0)return '时间待核实';
 const seconds=Math.floor(elapsed/1000),days=Math.floor(seconds/86400),hours=Math.floor(seconds%86400/3600),minutes=Math.floor(seconds%3600/60);
 const parts=[days?`${days}天`:'',hours?`${hours}小时`:'',minutes?`${minutes}分`:'',`${seconds%60}秒`].filter(Boolean).join('');
 return parts+(running?'（进行中）':'');
}

export function executionStatusLabel(status?:string):string {
 return ({CREATED:'排队中',QUEUED:'排队中',RUNNING:'执行中',COMPLETED:'已完成',FAILED:'失败',CANCELLED:'已取消',RECOVERY_REQUIRED:'待恢复'} as Record<string,string>)[status||'']||status||'尚无执行记录';
}
export function reviewStatusLabel(state:string,execution:ReviewExecution={}):string {
 if(['RUNNING','PENDING','RECOVERING'].includes(state)) {
  if(execution.run_status==='COMPLETED')return '待汇总审阅结果';
  if(execution.run_status==='FAILED')return '执行失败，业务待同步';
  if(execution.run_status==='CANCELLED')return '执行取消，业务待同步';
 }
 return ({PENDING:'待调度',RUNNING:'审阅处理中',PROCESSING:'处理中',WAITING:'等待补充',WAITING_INPUT:'等待补充',DONE:'审阅完成',COMPLETED:'已完成',FAILED:'审阅失败',BLOCKED:'已阻塞',UNKNOWN:'结果待核实',RECOVERING:'恢复中',SUBMITTING:'正在提交',SUBMITTED:'已提交',DELIVERED:'已交付',CANCELLED:'已取消',SUPERSEDED:'已被取代',PREPARATION_HELD:'准备需要关注'} as Record<string,string>)[state]||state||'状态未知';
}
