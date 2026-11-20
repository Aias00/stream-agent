import {WorkspaceRecord} from './WorkspaceContent';
import {WorkspaceSection, WorkspaceState} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {CapabilityGapProcessing,type GapConfiguration} from "./CapabilityGapProcessing";
import {UiButton,UiStatusBadge} from "./ui";
import {useState} from "react";
import {RefreshCw} from "./icons";
import {adminError,type AdminApi} from "./admin-api";
import {useResource} from "./admin-resource";
import "./alert-records.css";
import "./capability-gap-records.css";
type Gap={gapId:string;accountHash:string;source:string;occurrences:number;status:string;requirementText:string|null;createdAt:number};
type Page={items:Gap[];nextCursor:string|null};
export function CapabilityGapRecords({api,onConfigure,initialGap,initialDraft}:{api:AdminApi;onConfigure?:(draft:GapConfiguration)=>void;initialGap?:string;initialDraft?:GapConfiguration}) {
  const [selected,setSelected]=useState(initialGap||"");
  const [cursors,setCursors]=useState([""]);
  const records=useResource<Page>(api,`/capability-gaps?limit=20&cursor=${encodeURIComponent(cursors.at(-1)!)}`);
  const summary=useResource<{pendingCount:number}>(api,"/capability-gaps/summary");
  return <WorkspaceSection className="alert-records capability-gap-records" aria-label="能力需求记录">
    <WorkspacePageHeader title="能力需求" description="关联实际 Agent 配置并校验请求人的可用权限。" actions={<><UiButton intent="secondary" type="button" onClick={()=>{setCursors([""]);records.reload();summary.reload();}}><RefreshCw size={16}/>刷新能力需求</UiButton></>}/>
    <section className="alert-stats" aria-label="需求概况"><div><span>待处理数</span><strong>{summary.data?.pendingCount??"—"}</strong></div></section>
    {summary.error!=null&&<WorkspaceState role="alert">无法读取待处理数：{adminError(summary.error)}</WorkspaceState>}
    {records.error!=null?<WorkspaceState role="alert">无法读取能力需求：{adminError(records.error)} <UiButton intent="secondary" type="button" onClick={records.reload}>重试</UiButton></WorkspaceState>:records.busy?<p role="status">正在读取能力需求…</p>:records.data?.items.length?<div className="alert-record-list">{records.data.items.map(gap=><WorkspaceRecord className="alert-record" key={gap.gapId}><div className="alert-record-body">
      <div className="alert-record-heading"><h3>账号 {gap.accountHash.slice(0,8)}</h3><UiStatusBadge status={gap.status} tone={gap.status==="OPEN"?"waiting":"neutral"}>{({OPEN:"待处理",CONFIGURING:"配置中",RESOLVED:"已解决",EXPIRED:"已过期"} as Record<string,string>)[gap.status]??gap.status}</UiStatusBadge></div>
      <dl><div><dt>时间</dt><dd><time dateTime={new Date(gap.createdAt).toISOString()}>{new Date(gap.createdAt).toLocaleString("zh-CN")}</time></dd></div><div><dt>来源</dt><dd>{({NONE:"无可用能力",RULE:"规则",MODEL:"模型"} as Record<string,string>)[gap.source]??gap.source}</dd></div><div><dt>次数</dt><dd>{gap.occurrences}</dd></div></dl>
      <p className="capability-gap-text">{gap.requirementText??"原文已清除"}</p>
      <UiButton intent="secondary" type="button" onClick={()=>setSelected(selected===gap.gapId?"":gap.gapId)} aria-expanded={selected===gap.gapId}>处理此需求</UiButton>
      {selected===gap.gapId&&<CapabilityGapProcessing api={api} id={gap.gapId} initialDraft={initialDraft?.gapId===gap.gapId?initialDraft:undefined} onConfigure={onConfigure} onChanged={()=>{records.reload();summary.reload();}}/>}
    </div></WorkspaceRecord>)}</div>:<p className="admin-empty">暂无能力需求，功能需由管理员开启。</p>}
    <nav className="alert-pagination" aria-label="能力需求分页"><span>第 {cursors.length} 页</span><UiButton intent="secondary" type="button" disabled={records.busy||cursors.length===1} onClick={()=>setCursors(cursors.slice(0,-1))}>上一页</UiButton><UiButton intent="secondary" type="button" disabled={records.busy||!records.data?.nextCursor} onClick={()=>{if(records.data?.nextCursor)setCursors([...cursors,records.data.nextCursor]);}}>下一页</UiButton></nav>
  </WorkspaceSection>;
}
