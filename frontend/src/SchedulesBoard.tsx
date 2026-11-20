import {WorkspacePageHeader} from './WorkspacePageHeader';
import {WorkspaceSection} from './WorkspaceContent';
import {Alert, Button, Card, Empty, Input, Select, Space, Spin, Table, Tag, Typography} from "@arco-design/web-react";
import {IconRefresh} from "@arco-design/web-react/icon";
import {useEffect, useId, useRef, useState} from "react";
import {useCatalog} from "./admin-catalog";
import {useResource} from "./admin-resource";
import {adminError,type AdminApi,type ApplicationSchedule as Schedule,type ApplicationScheduleRun as Run,type ApplicationScheduleConfiguration,type ScheduleUnknownPolicy,type ApplicationScheduleJob} from "./admin-api";
import "./operations-ui.css";
import {scheduleJobKey,scheduleJobType,scheduleInput,storedScheduleInput} from './schedule-jobs';
const {Text,Paragraph}=Typography;
const date=(n:number,zone?:string)=>{if(!n)return "—";try{return new Date(n).toLocaleString("zh-CN",{hour12:false,...(zone?{timeZone:zone}:{})});}catch{return new Date(n).toISOString();}};
const runLabels:Record<string,string>={CREATED:"排队中",RUNNING:"执行中",COMPLETED:"已完成",FAILED:"失败",UNKNOWN:"结果未知",RECONCILED:"已对账"};
export function SchedulesBoard({api}:{api:AdminApi}){
 const clients=useCatalog<{id:string;name:string}>(api,"/integrations/clients",x=>x.id);const [client,setClient]=useState("");
 const clientLabel=useId();
 const selected=client||(clients.data?.items[0]?.id||"");
 return <WorkspaceSection className="arco-operations" aria-label="周期任务">
  <WorkspacePageHeader title="周期任务" description="执行周期、运行记录与未知结果对账" actions={<>
   <div className="operations-field"><label id={clientLabel}>调度所属应用</label><Select aria-labelledby={clientLabel} value={selected||undefined} placeholder="选择应用" loading={clients.busy} onChange={v=>setClient(String(v))} options={clients.data?.items.map(x=>({value:x.id,label:x.name}))}/></div>
   {clients.data?.nextCursor&&<Button onClick={()=>void clients.loadMore()} disabled={clients.busy}>更多应用</Button>}
  </>}/>
  {clients.error!=null&&<Alert type="error" closable={false} content={<Space>{adminError(clients.error)}<Button onClick={clients.reload}>重试</Button></Space>}/>}
  {clients.busy&&!selected&&<div className="operations-state" role="status"><Spin tip="正在读取应用…"/></div>}
  {!clients.busy&&clients.error==null&&!selected&&<Empty description="暂无可管理的应用。"/>}
  {selected&&<ScopedSchedules key={selected} api={api} client={selected}/>}
 </WorkspaceSection>;
}
function ScopedSchedules({api,client}:{api:AdminApi;client:string}){
 const root="/integrations/clients/"+encodeURIComponent(client)+"/schedules";
 const list=useResource<{items:Schedule[]}>(api,root);const [selected,setSelected]=useState("");
 const detail=useResource<Schedule&{runs:Run[]}>(api,selected?root+"/"+encodeURIComponent(selected):null);
 const [busy,setBusy]=useState(false),[error,setError]=useState(""),[note,setNote]=useState("");
 const [editing,setEditing]=useState<Schedule | "new" | null>(null);
 const current=detail.data?.schedule_id===selected?detail.data:null;
 // Clear operator text when switching records; never carry an explanation into another reconciliation.
 useEffect(()=>{setNote("");setError("");},[selected]);
 async function save(id:string,configuration:ApplicationScheduleConfiguration){
  setBusy(true);setError("");try{await api(root+"/"+encodeURIComponent(id),{method:"PUT",body:JSON.stringify(configuration)});setEditing(null);list.reload();detail.reload();}catch(e){setError(adminError(e));}finally{setBusy(false);}
 }
 async function toggle(s:Schedule){await save(s.schedule_id,configuration(s,!s.enabled));}
 async function reconcile(run:string){if(!current||busy||!note.trim())return;setBusy(true);setError("");try{await api(root+"/"+encodeURIComponent(current.schedule_id)+"/reconcile",{method:"POST",body:JSON.stringify({run_id:run,note:note.trim()})});setNote("");list.reload();detail.reload();}catch(e){setError(adminError(e));}finally{setBusy(false);}}
 const schedules=list.data?.items??[];
 return <>
  <div className="operations-toolbar"><Text type="secondary">未知结果不等于失败，需先核对外部操作回执。</Text><Button type="primary" onClick={()=>setEditing("new")}>新建周期任务</Button><Button icon={<IconRefresh/>} disabled={busy||list.busy} onClick={()=>{list.reload();detail.reload();}}>刷新</Button></div>
  {error&&<Alert type="error" closable={false} content={<span>{error}</span>}/>}
  {list.error!=null&&<Alert type="error" closable={false} content={<Space><span>{adminError(list.error)}</span><Button onClick={list.reload}>重试</Button></Space>}/>}
  {list.busy&&!list.data&&<div className="operations-state" role="status"><Spin tip="正在读取周期任务…"/></div>}
  {list.data&&<div className="operations-summary workspace-summary" aria-label="周期任务统计">{[["已登记",schedules.length],["已启用",schedules.filter(s=>s.enabled).length],["活动或待对账",schedules.filter(s=>s.active_run).length]].map(([label,value])=><Card key={label}><Text type="secondary">{label}</Text><strong>{value}</strong></Card>)}</div>}
  {!list.busy&&list.error==null&&list.data?.items.length===0&&<Empty description="该应用尚未登记周期任务。"/>}
  {editing&&<ScheduleEditor key={editing==="new"?"new":editing.schedule_id+":"+editing.revision} api={api} root={root} schedule={editing==="new"?null:editing} busy={busy} onSave={save} onCancel={()=>setEditing(null)}/>}
  <div className="operations-grid">{schedules.map(s=><ScheduleCard key={s.schedule_id+":"+s.revision} schedule={s} busy={busy} onEdit={()=>setEditing(s)} onToggle={()=>void toggle(s)} onView={()=>{setSelected(s.schedule_id);setNote("");}}/>)}</div>
  {selected&&detail.busy&&<div className="operations-state" role="status"><Spin tip="正在读取调度执行记录…"/></div>}
  {detail.error!=null&&<Alert type="error" closable={false} content={<Space><span>{adminError(detail.error)}</span><Button onClick={detail.reload}>重试</Button></Space>}/>}
  {current&&!detail.busy&&<WorkspaceSection className="operations-history" aria-label="调度执行记录"><WorkspacePageHeader compact level={3} title={current.job_key} actions={<Button type="text" onClick={()=>setSelected("")}>收起执行记录</Button>}/>
   <Table<Run> rowKey="run_id" data={current.runs} pagination={false} size="small" scroll={{x:720}} noDataElement={<Empty description="尚无执行记录。"/>} columns={[
    {title:"创建时间",dataIndex:"created_at",width:190,render:value=>date(value)},
    {title:"状态",dataIndex:"status",width:110,render:value=><Tag color={value==="COMPLETED"||value==="RECONCILED"?"green":value==="FAILED"?"red":value==="UNKNOWN"?"orange":"grey"}>{runLabels[value]||value}</Tag>},
    {title:"结果",dataIndex:"code",width:220,render:(_value,r)=><Space direction="vertical" align="start"><Text code>{r.code||"—"}</Text>{r.completed_late_at>0&&<Tag color="green">延迟回执已接受</Tag>}</Space>},
    {title:"执行标识",dataIndex:"run_id",width:280,render:value=><Text code>{value}</Text>},
   ]}/>
   {(current.active_run||current.runs.some(r=>r.status==="UNKNOWN"))&&<details className="operations-reconcile"><summary>核对未知结果并恢复周期</summary><Paragraph type="secondary">先确认业务侧没有仍在执行的进程，并核对外部操作回执。系统会拒绝释放仍有效的执行租约。</Paragraph><Input aria-label="调度对账说明" value={note} maxLength={2000} onChange={setNote}/><div className="operations-actions">{current.runs.filter(r=>r.status==="UNKNOWN"||r.run_id===current.active_run).map(r=><Button key={r.run_id} disabled={busy||!note.trim()} onClick={()=>void reconcile(r.run_id)}>已完成对账，恢复周期 · {r.run_id}</Button>)}</div></details>}
  </WorkspaceSection>}
 </>;
}
function configuration(s:Schedule,enabled=s.enabled):ApplicationScheduleConfiguration {
 return {revision:s.revision,jobKey:s.job_key,businessTenant:s.business_tenant,businessSubject:s.business_subject,enabled,scheduleType:s.schedule_type||"FIXED_INTERVAL",intervalSeconds:s.interval_seconds,cronExpression:s.cron_expression??null,timezone:s.timezone||"UTC",onUnknown:s.on_unknown,jobType:s.job_type,schemaVersion:s.job_schema_version,input:scheduleInput(storedScheduleInput(s))??{}};
}
function ScheduleEditor({api,root,schedule:s,busy,onSave,onCancel}:{api:AdminApi;root:string;schedule:Schedule|null;busy:boolean;onSave:(id:string,c:ApplicationScheduleConfiguration)=>Promise<void>;onCancel:()=>void}){
 const jobs=useResource<{items:ApplicationScheduleJob[]}>(api,s?null:root+"/supported-jobs");
 const [jobInput,setJobInput]=useState(s?storedScheduleInput(s):"{}");
 const [id,setId]=useState(s?.schedule_id||"");const [job,setJob]=useState("");
 const [type,setType]=useState<"FIXED_INTERVAL"|"CRON">(s?.schedule_type||"FIXED_INTERVAL");
 const [interval,setInterval]=useState(String(s?.interval_seconds||3600));const [cron,setCron]=useState(s?.cron_expression||"0 0 * * * *");
 const [zone,setZone]=useState(s?.timezone||"UTC");const [policy,setPolicy]=useState<ScheduleUnknownPolicy>(s?.on_unknown||"BLOCK");
 const [preview,setPreview]=useState<{timezone:string;next_runs:number[]}|null>(null),[previewError,setPreviewError]=useState(""),[previewBusy,setPreviewBusy]=useState(false);const previewVersion=useRef(0);
 const chosen=job===""?undefined:jobs.data?.items[Number(job)];const n=Number(interval);
 const jobType=s?.job_type||(chosen?scheduleJobType(chosen):undefined);const input=scheduleInput(jobInput);const capabilityCall=jobType==="capability.call";
 const validId=/^[A-Za-z0-9_.-]{1,64}$/.test(id);const validInterval=Number.isInteger(n)&&n>=30&&n<=2592000;
 const valid=validId&&(!!s||!!chosen)&&validInterval&&!!zone.trim()&&(type!=="CRON"||cron.trim().split(/\s+/).length===6)&&(!capabilityCall||input!==null);
 const config:ApplicationScheduleConfiguration={revision:s?.revision||0,jobKey:s?.job_key||(chosen?scheduleJobKey(chosen):""),businessTenant:s?.business_tenant??chosen?.business_tenant??"",businessSubject:s?.business_subject??chosen?.business_subject??"",enabled:s?.enabled||false,scheduleType:type,intervalSeconds:n,cronExpression:type==="CRON"?cron.trim():null,timezone:zone.trim(),onUnknown:policy,jobType,schemaVersion:s?.job_schema_version??chosen?.schema_version??1,input:capabilityCall?(input??{}):{}};
 useEffect(()=>{previewVersion.current++;setPreview(null);setPreviewError("");},[type,interval,cron,zone,job,jobInput]);
 async function getPreview(){const version=previewVersion.current;setPreviewBusy(true);setPreviewError("");setPreview(null);try{const result=await api<{timezone:string;next_runs:number[]}>(root+"/preview",{method:"POST",body:JSON.stringify(config)});if(version===previewVersion.current)setPreview(result);}catch(e){if(version===previewVersion.current)setPreviewError(adminError(e));}finally{setPreviewBusy(false);}}
 return <Card className="operations-card schedule-editor" title={s?"编辑周期任务":"新建周期任务"}>
  <div className="operations-field"><label htmlFor="schedule-id">任务标识</label><Input id="schedule-id" value={id} disabled={!!s||busy} onChange={setId} placeholder="例如 review-daily"/>{!validId&&<Text type="secondary">1–64 位字母、数字、点、下划线或连字符。</Text>}</div>
  {s?<div className="operations-meta">业务任务：{s.job_key} · {s.business_tenant||"默认租户"} / {s.business_subject||"默认主体"}</div>:<div className="operations-field"><label id="schedule-job-label">业务任务</label><Select aria-labelledby="schedule-job-label" placeholder="选择已授权的任务" value={job||undefined} onChange={v=>{setJob(String(v));setJobInput("{}");}} loading={jobs.busy} options={jobs.data?.items.map((j,i)=>({value:String(i),label:`${j.label||j.repository||j.job_key} · ${j.business_tenant||"默认租户"} / ${j.business_subject||"默认主体"}`}))}/>{jobs.error!=null&&<Alert type="error" content={adminError(jobs.error)}/>}</div>}
  {capabilityCall&&<div className="operations-field"><label htmlFor="schedule-input">能力输入（JSON）</label><Input.TextArea id="schedule-input" value={jobInput} onChange={setJobInput} autoSize={{minRows:4,maxRows:12}} status={input===null?"error":undefined}/>{input===null?<Text type="error">请输入不超过 4000 字节的 JSON 对象。</Text>:<Text type="secondary">输入将在保存时按所选能力定义验证，并随每次执行固定保存。修改或暂停配置会撤销尚未完成执行的旧授权。</Text>}</div>}
  <div className="operations-field"><label id="schedule-type-label">执行方式</label><Select aria-labelledby="schedule-type-label" value={type} onChange={v=>setType(v as typeof type)} options={[{value:"FIXED_INTERVAL",label:"固定间隔"},{value:"CRON",label:"Cron 表达式"}]}/></div>
  {type==="FIXED_INTERVAL"?<div className="operations-field"><label htmlFor="schedule-interval">执行间隔（秒）</label><Input id="schedule-interval" type="number" value={interval} onChange={setInterval} status={validInterval?undefined:"error"}/>{!validInterval&&<Text type="error">请输入 30–2592000 之间的整数。</Text>}</div>:<div className="operations-field"><label htmlFor="schedule-cron">Cron 表达式</label><Input id="schedule-cron" value={cron} onChange={setCron}/><Text type="secondary">Spring 六段：秒 分 时 日 月 星期；秒仅支持单个数字或 0,30。最终由服务器验证。</Text></div>}
  <div className="operations-field"><label htmlFor="schedule-zone">IANA 时区</label><Input id="schedule-zone" value={zone} onChange={setZone} placeholder="例如 Asia/Shanghai"/></div>
  <div className="operations-field"><label id="schedule-policy-label">未知结果策略</label><Select aria-labelledby="schedule-policy-label" value={policy} onChange={v=>setPolicy(v as ScheduleUnknownPolicy)} options={[{value:"BLOCK",label:"BLOCK：等待对账或延迟回执"},{value:"ADVANCE",label:"ADVANCE：继续下个周期"}]}/></div>
  {policy==="ADVANCE"&&<Alert type="warning" content={<span role="note">ADVANCE 仅适用于幂等任务，未知执行可能仍在运行。</span>}/>}
  {!s&&<Text type="secondary">新任务默认暂停；保存后须单独启用，服务器会检查现有业务权限。</Text>}
  <div className="operations-actions"><Button disabled={!valid||busy||previewBusy} onClick={()=>void getPreview()}>预览未来 5 次</Button><Button type="primary" disabled={!valid||busy} onClick={()=>void onSave(id,config)}>保存任务</Button><Button onClick={onCancel}>取消</Button></div>
  {previewError&&<Alert type="error" content={previewError}/>} {preview&&<div aria-label="服务器预览"><Text>服务器预览 · {preview.timezone}</Text><ol>{preview.next_runs.map((t,i)=><li key={i}>{new Date(t).toLocaleString("zh-CN",{timeZone:preview.timezone,hour12:false})} ({new Date(t).toISOString()})</li>)}</ol></div>}
 </Card>;
}
function ScheduleCard({schedule:s,busy,onEdit,onToggle,onView}:{schedule:Schedule;busy:boolean;onEdit:()=>void;onToggle:()=>void;onView:()=>void}){
 return <Card className="operations-card"><WorkspacePageHeader compact level={3} title={s.job_key} actions={<Tag color={s.enabled?"green":"grey"}>{s.enabled?"已启用":"已暂停"}</Tag>}/>
 <div className="operations-meta"><span>下次到期：{date(s.next_run_at,s.timezone||"UTC")}</span><span>时区：{s.timezone||"UTC"}</span><span>{s.schedule_type==="CRON"?`Cron：${s.cron_expression}`:`间隔：${s.interval_seconds} 秒`}</span><span>连续失败：{s.failures}</span><span>{s.active_run?"存在活动或待对账执行":"空闲"}</span></div>
 <div className="operations-actions"><Button disabled={busy} onClick={onEdit}>编辑</Button><Button disabled={busy} onClick={onToggle}>{s.enabled?"暂停":"启用"}</Button><Button type="text" onClick={onView}>执行记录</Button></div></Card>;
}
