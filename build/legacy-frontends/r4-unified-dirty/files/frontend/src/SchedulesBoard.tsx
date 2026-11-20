import {WorkspacePageHeader} from './WorkspacePageHeader';
import {WorkspaceSection} from './WorkspaceContent';
import {Banner, Button, Card, Empty, Input, Select, Space, Spin, Table, Tag, Typography} from "@douyinfe/semi-ui";
import {IconRefresh} from "@douyinfe/semi-icons";
import {useEffect, useId, useState} from "react";
import {useCatalog} from "./admin-catalog";
import {useResource} from "./admin-resource";
import {adminError,type AdminApi,type ApplicationSchedule as Schedule,type ApplicationScheduleRun as Run,type ApplicationScheduleConfiguration,type ScheduleUnknownPolicy} from "./admin-api";
import "./operations-ui.css";
const {Title,Text,Paragraph}=Typography;
const date=(n:number)=>n?new Date(n).toLocaleString("zh-CN",{hour12:false}):"—";
const runLabels:Record<string,string>={CREATED:"排队中",RUNNING:"执行中",COMPLETED:"已完成",FAILED:"失败",UNKNOWN:"结果未知",RECONCILED:"已对账"};
export function SchedulesBoard({api}:{api:AdminApi}){
 const clients=useCatalog<{id:string;name:string}>(api,"/integrations/clients",x=>x.id);const [client,setClient]=useState("");
 const clientLabel=useId();
 const selected=client||(clients.data?.items[0]?.id||"");
 return <WorkspaceSection className="semi-operations" aria-label="周期任务">
  <WorkspacePageHeader title="周期任务" description="执行周期、运行记录与未知结果对账" actions={<>
   <div className="operations-field"><label id={clientLabel}>调度所属应用</label><Select aria-labelledby={clientLabel} value={selected||undefined} placeholder="选择应用" loading={clients.busy} onChange={v=>setClient(String(v))} optionList={clients.data?.items.map(x=>({value:x.id,label:x.name}))}/></div>
   {clients.data?.nextCursor&&<Button onClick={()=>void clients.loadMore()} disabled={clients.busy}>更多应用</Button>}
  </>}/>
  {clients.error!=null&&<Banner type="danger" closeIcon={null} description={<Space>{adminError(clients.error)}<Button onClick={clients.reload}>重试</Button></Space>}/>}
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
 const current=detail.data?.schedule_id===selected?detail.data:null;
 // Clear operator text when switching records; never carry an explanation into another reconciliation.
 useEffect(()=>{setNote("");setError("");},[selected]);
 async function update(s:Schedule,enabled:boolean,interval:number,onUnknown:ScheduleUnknownPolicy){
  if(busy||!Number.isInteger(interval)||interval<30||interval>2592000)return;
  setBusy(true);setError("");try{await api(root+"/"+encodeURIComponent(s.schedule_id),{method:"PUT",body:JSON.stringify({revision:s.revision,jobKey:s.job_key,businessTenant:s.business_tenant,businessSubject:s.business_subject,enabled,intervalSeconds:interval,nextRunAt:s.next_run_at,onUnknown} satisfies ApplicationScheduleConfiguration)});list.reload();detail.reload();}catch(e){setError(adminError(e));}finally{setBusy(false);}
 }
 async function reconcile(run:string){if(!current||busy||!note.trim())return;setBusy(true);setError("");try{await api(root+"/"+encodeURIComponent(current.schedule_id)+"/reconcile",{method:"POST",body:JSON.stringify({run_id:run,note:note.trim()})});setNote("");list.reload();detail.reload();}catch(e){setError(adminError(e));}finally{setBusy(false);}}
 const schedules=list.data?.items??[];
 return <>
  <div className="operations-toolbar"><Text type="secondary">未知结果不等于失败，需先核对外部操作回执。</Text><Button icon={<IconRefresh/>} disabled={busy||list.busy} onClick={()=>{list.reload();detail.reload();}}>刷新</Button></div>
  {error&&<Banner type="danger" closeIcon={null} description={<span>{error}</span>}/>}
  {list.error!=null&&<Banner type="danger" closeIcon={null} description={<Space><span>{adminError(list.error)}</span><Button onClick={list.reload}>重试</Button></Space>}/>}
  {list.busy&&!list.data&&<div className="operations-state" role="status"><Spin tip="正在读取周期任务…"/></div>}
  {list.data&&<div className="operations-summary" aria-label="周期任务统计">{[["已登记",schedules.length],["已启用",schedules.filter(s=>s.enabled).length],["活动或待对账",schedules.filter(s=>s.active_run).length]].map(([label,value])=><Card key={label}><Text type="secondary">{label}</Text><strong>{value}</strong></Card>)}</div>}
  {!list.busy&&list.error==null&&list.data?.items.length===0&&<Empty description="该应用尚未登记周期任务。"/>}
  <div className="operations-grid">{schedules.map(s=><ScheduleCard key={s.schedule_id+":"+s.revision} schedule={s} busy={busy} onSave={update} onView={()=>{setSelected(s.schedule_id);setNote("");}}/>)}</div>
  {selected&&detail.busy&&<div className="operations-state" role="status"><Spin tip="正在读取调度执行记录…"/></div>}
  {detail.error!=null&&<Banner type="danger" closeIcon={null} description={<Space><span>{adminError(detail.error)}</span><Button onClick={detail.reload}>重试</Button></Space>}/>}
  {current&&!detail.busy&&<WorkspaceSection className="operations-history" aria-label="调度执行记录"><Card title={<Title heading={4}>{current.job_key}</Title>} headerExtraContent={<Button theme="borderless" onClick={()=>setSelected("")}>收起执行记录</Button>}>
   <Table<Run> rowKey="run_id" dataSource={current.runs} pagination={false} size="small" scroll={{x:720}} empty={<Empty description="尚无执行记录。"/>} columns={[
    {title:"创建时间",dataIndex:"created_at",width:190,render:value=>date(value)},
    {title:"状态",dataIndex:"status",width:110,render:value=><Tag color={value==="COMPLETED"||value==="RECONCILED"?"green":value==="FAILED"?"red":value==="UNKNOWN"?"orange":"grey"}>{runLabels[value]||value}</Tag>},
    {title:"结果",dataIndex:"code",width:220,render:(_value,r)=><Space vertical align="start"><Text code>{r.code||"—"}</Text>{r.completed_late_at>0&&<Tag color="green">延迟回执已接受</Tag>}</Space>},
    {title:"执行标识",dataIndex:"run_id",width:280,render:value=><Text code>{value}</Text>},
   ]}/>
   {(current.active_run||current.runs.some(r=>r.status==="UNKNOWN"))&&<details className="operations-reconcile"><summary>核对未知结果并恢复周期</summary><Paragraph type="secondary">先确认业务侧没有仍在执行的进程，并核对外部操作回执。系统会拒绝释放仍有效的执行租约。</Paragraph><Input aria-label="调度对账说明" value={note} maxLength={2000} onChange={setNote}/><div className="operations-actions">{current.runs.filter(r=>r.status==="UNKNOWN"||r.run_id===current.active_run).map(r=><Button key={r.run_id} disabled={busy||!note.trim()} onClick={()=>void reconcile(r.run_id)}>已完成对账，恢复周期 · {r.run_id}</Button>)}</div></details>}
  </Card></WorkspaceSection>}
 </>;
}
function ScheduleCard({schedule:s,busy,onSave,onView}:{schedule:Schedule;busy:boolean;onSave:(s:Schedule,e:boolean,n:number,p:ScheduleUnknownPolicy)=>Promise<void>;onView:()=>void}){
 const intervalId=useId(),policyId=useId();
 const [interval,setInterval]=useState(String(s.interval_seconds));const [policy,setPolicy]=useState<ScheduleUnknownPolicy>(s.on_unknown);
 const n=Number(interval),valid=interval.trim()!==""&&Number.isInteger(n)&&n>=30&&n<=2592000;
 return <Card className="operations-card">
  <div className="operations-card-heading"><Title heading={4}>{s.job_key}</Title><Tag color={s.enabled?"green":"grey"}>{s.enabled?"已启用":"已暂停"}</Tag></div>
  <div className="operations-meta"><span>下次到期：{date(s.next_run_at)}</span><span>连续失败：{s.failures}</span><span>{s.active_run?"存在活动或待对账执行":"空闲"}</span></div>
  <div className="operations-field"><label htmlFor={intervalId}>执行间隔（秒）</label><Input id={intervalId} type="number" min={30} max={2592000} value={interval} disabled={busy} onChange={setInterval} validateStatus={valid?"default":"error"} aria-invalid={!valid}/>{!valid&&<Text type="danger">请输入 30–2592000 之间的整数。</Text>}</div>
  <div className="operations-field"><label id={policyId}>未知结果策略</label><Select aria-labelledby={policyId} value={policy} disabled={busy} onChange={v=>setPolicy(v as ScheduleUnknownPolicy)} optionList={[{value:"BLOCK",label:"BLOCK：等待对账或延迟回执"},{value:"ADVANCE",label:"ADVANCE：继续下个周期"}]}/></div>
  {policy==="ADVANCE"&&<Banner type="warning" closeIcon={null} description={<span role="note">ADVANCE 仅适用于幂等任务：未知执行可能仍在运行，后续周期可能重复产生外部操作。未知记录仍须对账。</span>}/>}
  <div className="operations-actions"><Button theme="solid" disabled={busy||!valid} onClick={()=>void onSave(s,s.enabled,n,policy)}>保存周期</Button><Button disabled={busy} onClick={()=>void onSave(s,!s.enabled,s.interval_seconds,s.on_unknown)}>{s.enabled?"暂停":"启用"}</Button><Button theme="borderless" onClick={onView}>执行记录</Button></div>
 </Card>;
}
