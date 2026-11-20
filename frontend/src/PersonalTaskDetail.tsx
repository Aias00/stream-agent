import {confirmAction} from './confirm-actions';
import {WorkspaceDetail, WorkspaceList, WorkspaceSection, WorkspaceState} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {useEffect,useState} from "react";
import {UiTextarea,ChatButton as Button} from "./ui";
import type {ChatController} from "/chat-controller.js";
type Detail=Awaited<ReturnType<ChatController["accountTaskDetails"]>>;
const labels:Record<string,string>={CREATED:"排队中",RUNNING:"执行中",COMPLETED:"已完成",FAILED:"失败",CANCELLED:"已取消",RECOVERY_REQUIRED:"待恢复",SELECTED:"预检通过",UNAVAILABLE:"能力不可用",NEEDS_INPUT:"需补充输入",AMBIGUOUS:"分派有歧义"};
export function PersonalTaskDetail({controller,sessionId,runId,onClose,onAction}:{controller:ChatController;sessionId:string;runId:string;onClose:()=>void;onAction:()=>void}){
 const [data,setData]=useState<Detail|null>(null),[busy,setBusy]=useState(false),[error,setError]=useState(""),[text,setText]=useState(""),[version,setVersion]=useState(0);
 useEffect(()=>{const abort=new AbortController();setData(null);setError("");setText("");let timer:ReturnType<typeof setTimeout>|undefined;
 const load=async()=>{try{const result=await controller.accountTaskDetails(sessionId,runId,{signal:abort.signal});if(!abort.signal.aborted){setData(result);if(['CREATED','RUNNING'].includes(result.task?.data?.status))timer=setTimeout(load,5000);}}catch(e){if(!abort.signal.aborted)setError((e as Error).message);}};void load();return()=>{abort.abort();clearTimeout(timer);};},[controller,sessionId,runId,version]);
 const task=data?.task?.data,steps=data?.steps?.data,usage=data?.context?.data?.model_usage,tools=data?.tools?.data;
 async function act(action:'stop'|'retry'|'supplement'){
  if(busy)return;if(action!=='supplement'&&!await confirmAction(action==='stop'?'停止这一次执行？已发生的业务操作不会撤销。':'重新执行会创建新任务，可能再次调用模型或工具并产生费用。继续？'))return;
  setBusy(true);setError("");try{await controller.accountTaskAction(sessionId,runId,action,text);setText("");onAction();}catch(e){setError((e as Error).message);}finally{setBusy(false);}
 }
 const actual=Array.isArray(usage)?usage.filter(x=>typeof x.actual_input_tokens==='number'&&typeof x.actual_output_tokens==='number'):[];
 return <WorkspaceDetail className="personal-task-detail" aria-label="个人任务详情"><WorkspacePageHeader compact title="任务详情" actions={<Button intent="ghost" type="button" onClick={onClose}>返回任务列表</Button>}/>
 {!data&&!error&&<WorkspaceState role="status" kind="loading">正在读取执行证据…</WorkspaceState>}{error&&<WorkspaceState role="alert">{error}</WorkspaceState>}{data?.task?.error&&<WorkspaceState role="alert">{data.task.error}</WorkspaceState>}
 {task&&<><p>{labels[task.status]??task.status} · {new Date(task.created_at).toLocaleString()}</p><details><summary>执行标识</summary><code>{runId}</code></details><WorkspacePageHeader compact level={3} title={<> 任务输入 </>}/><p className="personal-task-text">{task.input||"语音输入"}</p>
 <WorkspacePageHeader compact level={3} title={<> 执行结果 </>}/><pre className="personal-task-text">{task.output||"尚无已保存的结果正文"}</pre>{task.output_truncated&&<p>详情正文为预览，请打开原对话查看完整内容。</p>}
 <WorkspacePageHeader compact level={3} title={<> 执行阶段 </>}/>{Array.isArray(steps)&&steps.length?<WorkspaceList ordered>{steps.map((s:any)=><li key={s.step_key}>{s.step_key} · {labels[s.status]??s.status}{s.finished_at>0&&s.started_at>0?` · ${Math.max(0,s.finished_at-s.started_at)} ms`:''}</li>)}</WorkspaceList>:<p>{data?.steps?.error||"尚无阶段记录"}</p>}
 <WorkspacePageHeader compact level={3} title={<> 模型用量 </>}/>{Array.isArray(usage)?<p>{usage.length} 次调用 · 已知 {actual.reduce((sum:number,x:any)=>sum+x.actual_input_tokens+x.actual_output_tokens,0).toLocaleString()} Token{actual.length<usage.length?` · ${usage.length-actual.length} 次未完整上报用量（不是零消耗）`:''}</p>:<p>{data?.context?.error||"暂无用量记录"}</p>}
 {Array.isArray(tools)&&tools.length>0&&<><WorkspacePageHeader compact level={3} title={<> 工具执行 </>}/><WorkspaceList ordered>{tools.map((t:any,i:number)=><li key={t.call_id??i}>{t.tool_name??t.name} · {labels[t.status]??t.status}</li>)}</WorkspaceList></>}
 {data?.preflight?.data?.recorded&&<WorkspaceSection><WorkspacePageHeader compact level={3} title={<> 分派与预检 </>}/><p>{labels[data.preflight.data.decision.outcome]??data.preflight.data.decision.outcome} · {data.preflight.data.decision.source}</p>{data.preflight.data.decision.reasons?.map((r:string)=><p key={r}>{r}</p>)}</WorkspaceSection>}
 <details><summary>调用路径与执行历史</summary>{['routing','history','recovery'].map(key=><WorkspaceSection key={key}><WorkspacePageHeader compact level={3} title={<> {key==='routing'?'模型路由':key==='history'?'状态历史':'恢复评估'} </>}/><pre className="personal-task-json">{data?.[key]?.error??JSON.stringify(data?.[key]?.data??{},null,2)}</pre></WorkspaceSection>)}</details>
 <WorkspaceSection className="personal-task-operations"><WorkspacePageHeader compact level={3} title={<> 推进任务 </>}/>{task.actions?.includes('supplement')&&<><label>补充要求<UiTextarea rows={3} maxLength={4000} value={text} disabled={busy} onChange={e=>setText(e.target.value)}/></label><Button intent="ghost" type="button" disabled={busy||!text.trim()} onClick={()=>void act('supplement')}>提交补充，开始新一轮</Button><p>沿用原对话和 Agent；补充会创建新一轮，不中断已有执行。</p></>}{task.actions?.includes('retry')&&<Button intent="ghost" type="button" disabled={busy} onClick={()=>void act('retry')}>重新执行（新任务）</Button>}{task.actions?.includes('stop')&&<Button intent="ghost" type="button" disabled={busy} onClick={()=>void act('stop')}>停止本次执行</Button>}</WorkspaceSection><Button intent="ghost" type="button" disabled={busy} onClick={()=>setVersion(v=>v+1)}>刷新详情</Button></>}
 </WorkspaceDetail>;
}
