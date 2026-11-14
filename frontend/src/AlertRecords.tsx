import {Banner, Button, Card, Empty, Input, Select, Space, Spin, Table, Tag, Typography} from "@douyinfe/semi-ui";
import {IconActivity, IconRefresh} from "@douyinfe/semi-icons";
import {useEffect, useState, useSyncExternalStore} from "react";
import {useAppearance} from "./AppProviders";
import {adminError, type AdminApi} from "./admin-api";
import {useResource} from "./admin-resource";
import "./alert-records.css";

const {Title, Text, Paragraph} = Typography;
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
const compactQuery = "(max-width: 768px)";
const subscribeCompact = (onChange:()=>void) => {
  const media = window.matchMedia(compactQuery);
  media.addEventListener("change",onChange);
  return ()=>media.removeEventListener("change",onChange);
};
const getCompact = () => window.matchMedia(compactQuery).matches;
const getServerCompact = () => false;
function AlertContent({event}:{event:AlertEvent}) {
  const name = event.summaryZh || event.summary || event.alertname;
  return <div className="alert-record-content">
    <Text className="alert-record-title" strong ellipsis={{rows:2,showTooltip:true}}>{name}</Text>
    <Text className="alert-rule-name" type="tertiary" code>{event.alertname}</Text>
    {event.summary && event.summary !== name && <Text type="secondary">{event.summary}</Text>}
    {event.description && <details><summary>查看说明</summary><Paragraph>{event.description}</Paragraph></details>}
  </div>;
}
function AlertTags({event}:{event:AlertEvent}) {
  return <Space spacing="tight" wrap>
    <Tag color={event.notify === "human" ? "orange" : event.notify === "record" ? "cyan" : "grey"}>{event.notify === "human" ? "需要处理" : event.notify === "record" ? "自动处理" : "仅记录"}</Tag>
    <Tag color={event.severity === "critical" ? "red" : event.severity === "warning" ? "amber" : "grey"}>{({critical:"严重",warning:"警告",info:"提示"} as Record<string,string>)[event.severity] || event.severity || "未分级"}</Tag>
    <Tag color={event.status === "firing" ? "orange" : "green"}>{event.status === "firing" ? "进行中" : "已恢复"}</Tag>
  </Space>;
}
function AlertTimes({event,now}:{event:AlertEvent;now:number}) {
  return <div className="alert-record-times">
    <Text>开始时间：<time dateTime={new Date(event.startsAt).toISOString()}>{date(event.startsAt)}</time></Text>
    <Text>恢复时间：{event.endsAt === null ? "等待恢复" : <time dateTime={new Date(event.endsAt).toISOString()}>{date(event.endsAt)}</time>}</Text>
    <Text>持续时长：{alertDuration(event.startsAt,event.endsAt,now)}</Text>
  </div>;
}
function Records({resource, now, empty}:{resource:ReturnType<typeof useResource<AlertPage>>;now:number;empty:string}) {
  const compact = useSyncExternalStore(subscribeCompact,getCompact,getServerCompact);
  if (resource.busy) return <div role="status"><Spin tip="正在读取告警记录…"/></div>;
  if (resource.error != null) return <Banner type="danger" closeIcon={null} description={<Space wrap>无法读取告警：{adminError(resource.error)}<Button onClick={resource.reload}>重试</Button></Space>}/>;
  const events = resource.data?.items ?? [];
  if (compact) return events.length ? <ul className="alert-card-list" aria-label="告警记录">{events.map(event=><li key={event.id}>
    <Card className="alert-record-card"><AlertContent event={event}/><dl>
      <div><dt>处理与状态</dt><dd><AlertTags event={event}/></dd></div>
      <div><dt>时间与时长</dt><dd><AlertTimes event={event} now={now}/></dd></div>
      <div><dt>应用</dt><dd><Text>{event.labels.client_id || "平台"}</Text></dd></div>
    </dl></Card>
  </li>)}</ul> : <Empty description={empty}/>;
  return <Table<AlertEvent> className="alert-record-table" rowKey="id" dataSource={events} pagination={false} size="small" tableLayout="fixed"
    empty={<Empty description={empty}/>}
    columns={[
      {title:"告警", dataIndex:"alertname", width:"40%", render:(_value,event)=><AlertContent event={event}/>},
      {title:"处理与状态", dataIndex:"status", width:"20%", render:(_value,event)=><AlertTags event={event}/>},
      {title:"时间与时长", dataIndex:"startsAt", width:"26%", render:(_value,event)=><AlertTimes event={event} now={now}/>},
      {title:"应用", dataIndex:"labels", width:"14%", render:(_value,event)=><Text>{event.labels.client_id || "平台"}</Text>},
    ]}/>;
}
// The API exposes cursors, not totals. Only adjacent pages can be requested.
function Pagination({cursors, setCursors, resource}:{cursors:string[];setCursors:(value:string[])=>void;resource:ReturnType<typeof useResource<AlertPage>>}) {
  return <nav className="alert-pagination" aria-label="游标分页"><Text type="secondary">第 {cursors.length} 页</Text><Button disabled={resource.busy || cursors.length === 1} onClick={()=>setCursors(cursors.slice(0,-1))}>上一页</Button><Button disabled={resource.busy || !resource.data?.nextCursor} onClick={()=>{if(resource.data?.nextCursor)setCursors([...cursors,resource.data.nextCursor]);}}>下一页</Button></nav>;
}
export function AlertRecords({api}:{api:AdminApi}) {
  const {appearance,setAppearance} = useAppearance();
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
  return <section className="alert-records alert-records-page" aria-label="告警与自愈记录">
    <header className="alert-page-heading"><div><Text type="tertiary">运行观测</Text><Title heading={2}>告警与自愈记录</Title><Paragraph type="secondary">需要人工关注的告警与系统自动处理的信号，都在这里留痕。恢复表示监控条件已消退。</Paragraph></div><Space wrap><Button aria-label={appearance === "light" ? "切换暗色模式" : "切换亮色模式"} onClick={()=>setAppearance(appearance === "light" ? "dark" : "light")}>{appearance === "light" ? "暗色" : "亮色"}</Button><Button onClick={()=>{reset();active.reload();history.reload();counts.reload();setNow(Date.now());}} aria-label="刷新告警记录" icon={<IconRefresh/>}>刷新</Button></Space></header>
    {counts.error != null && <Banner type="danger" closeIcon={null} description={`无法读取告警概况：${adminError(counts.error)}`}/>}
    <section className="alert-stats" aria-label="告警概况"><Card><Text type="secondary">当前进行中</Text><strong>{totals?.firing ?? "—"}</strong></Card><Card><Text type="secondary">近 24 小时发生</Text><strong>{totals?.day ?? "—"}</strong></Card><Card><Text type="secondary">近 7 天发生</Text><strong>{totals?.week ?? "—"}</strong></Card></section>
    <form className="alert-filters" onSubmit={e=>{e.preventDefault();reset();setName(input.trim());}}>
      <div className="alert-filter"><label id="alert-notify-label">告警处理方式</label><Select aria-labelledby="alert-notify-label" value={notify} onChange={value=>{reset();setNotify(String(value));}} optionList={[{value:"all",label:"全部"},{value:"human",label:"需要处理"},{value:"record",label:"自动处理"}]}/></div>
      <div className="alert-filter"><label id="alert-status-label">告警状态</label><Select aria-labelledby="alert-status-label" value={status} onChange={value=>{reset();setStatus(String(value));}} optionList={[{value:"all",label:"全部状态"},{value:"firing",label:"进行中"},{value:"resolved",label:"已恢复"}]}/></div>
      <div className="alert-filter"><label htmlFor="alert-name">告警规则</label><Input id="alert-name" aria-label="告警规则名称" value={input} maxLength={256} placeholder="输入完整规则名称" onChange={setInput}/></div>
      <div className="alert-filter"><label id="alert-since-label">告警发生时间</label><Select aria-labelledby="alert-since-label" value={since} onChange={value=>{reset();setSince(String(value));}} optionList={[{value:"",label:"保留期内全部"},{value:new Date(filterTime-86400000).toISOString(),label:"近 24 小时"},{value:new Date(filterTime-7*86400000).toISOString(),label:"近 7 天"}]}/></div>
      <Button htmlType="submit" theme="solid">查询</Button>
    </form>
    <section className="alert-table-section" aria-label="当前进行中的告警"><div className="alert-section-heading"><Title heading={3} className="alert-section-title"><IconActivity/>当前进行中</Title><span>按处理方式、规则与时间筛选</span></div><Records resource={active} now={now} empty="当前没有进行中的告警。"/>{(active.data?.nextCursor || activeCursors.length>1) && <Pagination cursors={activeCursors} setCursors={setActiveCursors} resource={active}/>}</section>
    <section className="alert-table-section" aria-label="告警时间线"><div className="alert-section-heading"><Title heading={3}>告警时间线</Title><span>按首次收录时间倒序 · 每个周期保留一条记录</span></div><Records resource={history} now={now} empty="尚无符合条件的告警记录。"/><Pagination cursors={cursors} setCursors={setCursors} resource={history}/></section>
    {counts.data && counts.data.items.length>0 && <details className="alert-counts"><summary>按规则查看近 24 小时 / 7 天统计（全部告警）</summary>{counts.data.items.map(x=><p key={x.alertname}>{x.alertname}：{x.last24h} / {x.last7d} 次，进行中 {x.currentlyFiring} 次</p>)}</details>}
  </section>;
}
