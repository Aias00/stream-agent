import {UiSelect,UiButton,UiInput,UiStatusBadge} from "./ui";
import {useEffect, useState} from "react";
import {Activity, CheckCircle2, RefreshCw} from "lucide-react";
import {adminError, type AdminApi} from "./admin-api";
import {useResource} from "./admin-resource";
import "./alert-records.css";

type AlertEvent = {id:string;fingerprint:string;alertname:string;status:"firing"|"resolved";severity:string;notify:"human"|"record"|"none";summary:string;summaryZh:string;description:string;labels:Record<string,string>;startsAt:number;endsAt:number|null;receivedAt:number;groupKey:string};
type AlertPage = {items:AlertEvent[];nextCursor:string|null};
type AlertCount = {alertname:string;last24h:number;last7d:number;currentlyFiring:number};
const date = (value:number) => new Date(value).toLocaleString("zh-CN", {hour12:false});
export function alertDuration(start:number, end:number|null, now=Date.now()) {
  const seconds = Math.max(0, Math.floor(((end ?? now)-start)/1000));
  if (seconds < 60) return `${seconds} 秒`;
  const minutes = Math.floor(seconds/60);
  return minutes < 60 ? `${minutes} 分钟` : `${Math.floor(minutes/60)} 小时 ${minutes%60} 分钟`;
}
function AlertRow({event, now}:{event:AlertEvent;now:number}) {
  const name = event.summaryZh || event.summary || event.alertname;
  return <article className={`alert-record ${event.status}`}>
    <div className="alert-record-icon" aria-hidden="true">{event.status === "firing" ? <Activity size={18}/> : <CheckCircle2 size={18}/>}</div>
    <div className="alert-record-body">
      <div className="alert-record-heading"><h4>{name}</h4><div className="alert-record-badges">
        <UiStatusBadge status={event.notify} tone={event.notify==="human"?"waiting":event.notify==="record"?"running":"neutral"} className={`alert-badge ${event.notify}`}>{event.notify === "human" ? "需要处理" : event.notify === "record" ? "自动处理" : "仅记录"}</UiStatusBadge>
        <UiStatusBadge status={event.severity} tone={event.severity==="critical"?"blocked":event.severity==="warning"?"waiting":"neutral"} className="alert-badge">{({critical:"严重",warning:"警告",info:"提示"} as Record<string,string>)[event.severity] || event.severity || "未分级"}</UiStatusBadge>
        <UiStatusBadge status={event.status} tone={event.status==="firing"?"running":"success"} className={`alert-badge ${event.status}`}>{event.status === "firing" ? "进行中" : "已恢复"}</UiStatusBadge>
      </div></div>
      <p className="alert-record-code">{event.alertname}</p>
      {event.summary && event.summary !== name && <p className="alert-record-summary">{event.summary}</p>}
      <dl><div><dt>开始时间</dt><dd><time dateTime={new Date(event.startsAt).toISOString()}>{date(event.startsAt)}</time></dd></div>
        <div><dt>恢复时间</dt><dd>{event.endsAt === null ? "等待恢复" : <time dateTime={new Date(event.endsAt).toISOString()}>{date(event.endsAt)}</time>}</dd></div>
        <div><dt>持续时长</dt><dd>{alertDuration(event.startsAt,event.endsAt,now)}</dd></div>
        <div><dt>应用</dt><dd>{event.labels.client_id || "平台"}</dd></div></dl>
      {event.description && <details><summary>查看说明</summary><p>{event.description}</p></details>}
    </div>
  </article>;
}
function Records({resource, now, empty}:{resource:ReturnType<typeof useResource<AlertPage>>;now:number;empty:string}) {
  if (resource.busy) return <p className="admin-loading" role="status">正在读取告警记录…</p>;
  if (resource.error != null) return <div role="alert">无法读取告警：{adminError(resource.error)} <UiButton type="button" onClick={resource.reload}>重试</UiButton></div>;
  return resource.data?.items.length ? <div className="alert-record-list">{resource.data.items.map(event => <AlertRow key={event.id} event={event} now={now}/>)}</div> : <p className="admin-empty">{empty}</p>;
}
function Pagination({cursors, setCursors, resource}:{cursors:string[];setCursors:(value:string[])=>void;resource:ReturnType<typeof useResource<AlertPage>>}) {
  return <div className="alert-pagination"><span>第 {cursors.length} 页</span><UiButton disabled={resource.busy || cursors.length === 1} onClick={()=>setCursors(cursors.slice(0,-1))}>上一页</UiButton><UiButton disabled={resource.busy || !resource.data?.nextCursor} onClick={()=>{if(resource.data?.nextCursor)setCursors([...cursors,resource.data.nextCursor]);}}>下一页</UiButton></div>;
}
export function AlertRecords({api}:{api:AdminApi}) {
  const [notify,setNotify] = useState("all"), [status,setStatus] = useState("all");
  const [name,setName] = useState(""), [input,setInput] = useState(""), [since,setSince] = useState("");
  const [cursors,setCursors] = useState([""]), [activeCursors,setActiveCursors] = useState([""]);
  const [now,setNow] = useState(Date.now());
  const [filterTime] = useState(Date.now());
  const params = new URLSearchParams({notify,alertname:name,since});
  const history = useResource<AlertPage>(api,`/alerts?${params}&status=${status}&limit=20&cursor=${encodeURIComponent(cursors.at(-1)!)}`);
  const active = useResource<AlertPage>(api,`/alerts?${params}&status=firing&limit=5&cursor=${encodeURIComponent(activeCursors.at(-1)!)}`);
  const counts = useResource<{items:AlertCount[]}>(api,"/alerts/summary");
  useEffect(()=>{const timer=setInterval(()=>setNow(Date.now()),30000);return ()=>clearInterval(timer);},[]);
  function reset() { setCursors([""]);setActiveCursors([""]); }
  const totals = counts.data?.items.reduce((a,x)=>({day:a.day+x.last24h,week:a.week+x.last7d,firing:a.firing+x.currentlyFiring}),{day:0,week:0,firing:0});
  return <section className="alert-records" aria-label="告警与自愈记录">
    <header className="alert-page-heading"><div><p className="admin-eyebrow">运行观测</p><h2>告警与自愈记录</h2><p>需要人工关注的告警与系统自动处理的信号，都在这里留痕。恢复表示监控条件已消退。</p></div><UiButton onClick={()=>{reset();active.reload();history.reload();counts.reload();setNow(Date.now());}} aria-label="刷新告警记录"><RefreshCw size={16}/>刷新</UiButton></header>
    {counts.error != null && <p role="alert">无法读取告警概况：{adminError(counts.error)}</p>}
    <section className="alert-stats" aria-label="告警概况"><div><span>当前进行中</span><strong>{totals?.firing ?? "—"}</strong></div><div><span>近 24 小时发生</span><strong>{totals?.day ?? "—"}</strong></div><div><span>近 7 天发生</span><strong>{totals?.week ?? "—"}</strong></div></section>
    <form className="alert-filters" onSubmit={e=>{e.preventDefault();reset();setName(input.trim());}}>
      <label>处理方式<UiSelect aria-label="告警处理方式" value={notify} onChange={e=>{reset();setNotify(e.target.value);}}><option value="all">全部</option><option value="human">需要处理</option><option value="record">自动处理</option></UiSelect></label>
      <label>记录状态<UiSelect aria-label="告警状态" value={status} onChange={e=>{reset();setStatus(e.target.value);}}><option value="all">全部状态</option><option value="firing">进行中</option><option value="resolved">已恢复</option></UiSelect></label>
      <label>告警规则<UiInput aria-label="告警规则名称" value={input} maxLength={256} placeholder="输入完整规则名称" onChange={e=>setInput(e.target.value)}/></label>
      <label>发生时间<UiSelect aria-label="告警发生时间" value={since} onChange={e=>{reset();setSince(e.target.value);}}><option value="">保留期内全部</option><option value={new Date(filterTime-86400000).toISOString()}>近 24 小时</option><option value={new Date(filterTime-7*86400000).toISOString()}>近 7 天</option></UiSelect></label>
      <UiButton type="submit" intent="secondary">查询</UiButton>
    </form>
    <section className="admin-card alert-active" aria-label="当前进行中的告警"><div className="alert-section-heading"><h3><Activity size={18}/>当前进行中</h3><span>按处理方式、规则与时间筛选</span></div><Records resource={active} now={now} empty="当前没有进行中的告警。"/>{(active.data?.nextCursor || activeCursors.length>1) && <Pagination cursors={activeCursors} setCursors={setActiveCursors} resource={active}/>}</section>
    <section className="admin-card" aria-label="告警时间线"><div className="alert-section-heading"><h3>告警时间线</h3><span>按首次收录时间倒序 · 每个周期保留一条记录</span></div><Records resource={history} now={now} empty="尚无符合条件的告警记录。"/><Pagination cursors={cursors} setCursors={setCursors} resource={history}/></section>
    {counts.data && counts.data.items.length>0 && <details className="alert-counts"><summary>按规则查看近 24 小时 / 7 天统计（全部告警）</summary>{counts.data.items.map(x=><p key={x.alertname}>{x.alertname}：{x.last24h} / {x.last7d} 次，进行中 {x.currentlyFiring} 次</p>)}</details>}
  </section>;
}
