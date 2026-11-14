import {UiButton,UiStatusBadge} from "./ui";
import {useState} from "react";
import {RefreshCw} from "lucide-react";
import {adminError,type AdminApi} from "./admin-api";
import {useResource} from "./admin-resource";
import "./alert-records.css";
import "./capability-gap-records.css";
type Gap={gapId:string;accountHash:string;source:string;occurrences:number;status:string;requirementText:string|null;createdAt:number};
type Page={items:Gap[];nextCursor:string|null};
export function CapabilityGapRecords({api}:{api:AdminApi}) {
  const [cursors,setCursors]=useState([""]);
  const records=useResource<Page>(api,`/capability-gaps?limit=20&cursor=${encodeURIComponent(cursors.at(-1)!)}`);
  const summary=useResource<{pendingCount:number}>(api,"/capability-gaps/summary");
  return <section className="alert-records capability-gap-records" aria-label="能力需求记录">
    <header className="alert-page-heading"><div><h2>能力需求</h2><p>查看账号提交的需求，等待管理员配置。</p></div><UiButton type="button" onClick={()=>{setCursors([""]);records.reload();summary.reload();}}><RefreshCw size={16}/>刷新能力需求</UiButton></header>
    <section className="alert-stats" aria-label="需求概况"><div><span>待处理数</span><strong>{summary.data?.pendingCount??"—"}</strong></div></section>
    {summary.error!=null&&<p role="alert">无法读取待处理数：{adminError(summary.error)}</p>}
    {records.error!=null?<div role="alert">无法读取能力需求：{adminError(records.error)} <UiButton type="button" onClick={records.reload}>重试</UiButton></div>:records.busy?<p role="status">正在读取能力需求…</p>:records.data?.items.length?<div className="alert-record-list">{records.data.items.map(gap=><article className="alert-record" key={gap.gapId}><div className="alert-record-body">
      <div className="alert-record-heading"><h3>账号 {gap.accountHash.slice(0,8)}</h3><UiStatusBadge status={gap.status} tone={gap.status==="OPEN"?"waiting":"neutral"}>{gap.status==="OPEN"?"待处理":"已过期"}</UiStatusBadge></div>
      <dl><div><dt>时间</dt><dd><time dateTime={new Date(gap.createdAt).toISOString()}>{new Date(gap.createdAt).toLocaleString("zh-CN")}</time></dd></div><div><dt>来源</dt><dd>{({NONE:"无可用能力",RULE:"规则",MODEL:"模型"} as Record<string,string>)[gap.source]??gap.source}</dd></div><div><dt>次数</dt><dd>{gap.occurrences}</dd></div></dl>
      <p className="capability-gap-text">{gap.requirementText??"原文已清除"}</p>
    </div></article>)}</div>:<p className="admin-empty">暂无能力需求，功能需由管理员开启。</p>}
    <nav className="alert-pagination" aria-label="能力需求分页"><span>第 {cursors.length} 页</span><UiButton type="button" disabled={records.busy||cursors.length===1} onClick={()=>setCursors(cursors.slice(0,-1))}>上一页</UiButton><UiButton type="button" disabled={records.busy||!records.data?.nextCursor} onClick={()=>{if(records.data?.nextCursor)setCursors([...cursors,records.data.nextCursor]);}}>下一页</UiButton></nav>
  </section>;
}
