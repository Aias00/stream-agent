import { uuid } from './browser/uuid.js';
import {WorkspaceSection, WorkspaceState, WorkspaceTable, WorkspaceToolbar} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {UiButton,UiInput,UiTextarea} from "./ui";
import { useEffect, useRef, useState } from "react";
import { AdminApiError, adminError, type AdminApi } from "./admin-api";
import { useCatalog } from "./admin-catalog";
import { useResource } from "./admin-resource";

type Draft = { id:string; revision:number; status:string; publication:Record<string,unknown>; publishedDefinitionHash?:string|null; createdAt:number; updatedAt:number };
type Summary = Pick<Draft,"id"|"revision"|"status"|"updatedAt">;
type Check = {draftId:string;revision:number;definitionHash:string;capabilityId:string;version:string;mode:string};
type Diff = {draftId:string;revision:number;baseVersion:string;changes:{path:string;kind:string;beforeHash:string|null;afterHash:string|null}[];truncated:boolean};
const root="/integrations/execution-drafts";
const format=(value:unknown)=>JSON.stringify(value,null,2);
const message=(reason:unknown)=>adminError(reason)+(reason instanceof AdminApiError?` (${reason.code})`:"");
const unknownResult=(reason:unknown)=>!(reason instanceof AdminApiError)||reason.status>=500||reason.status===408;

export function ExecutionDraftsAdmin({api,initial,onPublished}:{api:AdminApi;initial:Record<string,unknown>;onPublished:()=>void}) {
  const catalog=useCatalog<Summary>(api,root,item=>item.id);
  const [selection,setSelection]=useState<{id:string|null;seed:Record<string,unknown>;generation:number}>({id:null,seed:initial,generation:0});
  const choose=(id:string|null,seed=initial)=>setSelection(old=>({id,seed,generation:old.generation+1}));
  return <WorkspaceSection aria-label="执行定义草稿"><WorkspacePageHeader compact level={3} title={<> 持久执行草稿 </>}/>
    <p className="admin-footnote">允许暂存未完成的 JSON 对象。保存后预检，再发布不可变版本；复制已发布定义时必须填写新版本。</p>
    <WorkspaceToolbar className="admin-row-actions"><UiButton intent="secondary" className="admin-button secondary" onClick={()=>choose(null)}>新建执行草稿</UiButton><UiButton intent="secondary" className="admin-button secondary" disabled={catalog.busy} onClick={catalog.reload}>刷新执行草稿</UiButton></WorkspaceToolbar>
    {catalog.error!=null&&<WorkspaceState role="alert">{message(catalog.error)}</WorkspaceState>}
    {catalog.data?.items.map(item=><WorkspaceToolbar className="admin-row-actions" key={item.id}><UiButton intent="secondary" className="admin-button secondary" onClick={()=>choose(item.id)}>打开草稿 {item.id}</UiButton><span>{item.status} · 修订 {item.revision} · 更新于 {new Date(item.updatedAt).toLocaleString()}</span></WorkspaceToolbar>)}
    {catalog.data?.nextCursor&&<UiButton intent="secondary" className="admin-button secondary" disabled={catalog.busy} onClick={()=>void catalog.loadMore()}>加载更多执行草稿</UiButton>}
    <SelectedDraft key={selection.generation} api={api} id={selection.id} seed={selection.seed} changed={catalog.reload} published={onPublished} copy={publication=>choose(null,{...publication,version:""})}/>
  </WorkspaceSection>;
}

function SelectedDraft({api,id,...props}:{api:AdminApi;id:string|null;seed:Record<string,unknown>;changed:()=>void;published:()=>void;copy:(publication:Record<string,unknown>)=>void}) {
  const detail=useResource<Draft>(api,id?`${root}/${encodeURIComponent(id)}`:null);
  if(id&&detail.busy)return <WorkspaceState role="status" kind="loading">正在读取草稿…</WorkspaceState>;
  if(id&&detail.error!=null)return <div><WorkspaceState role="alert">{message(detail.error)}</WorkspaceState><UiButton intent="secondary" className="admin-button secondary" onClick={detail.reload}>重试读取草稿</UiButton></div>;
  return <DraftEditor api={api} initial={id?detail.data:null} {...props}/>;
}

function DraftEditor({api,initial,seed,changed,published,copy}:{api:AdminApi;initial:Draft|null;seed:Record<string,unknown>;changed:()=>void;published:()=>void;copy:(publication:Record<string,unknown>)=>void}) {
  const [saved,setSaved]=useState<Draft>(()=>initial||{id:uuid(),revision:0,status:"DRAFT",publication:seed,createdAt:0,updatedAt:0});
  const [raw,setRaw]=useState(()=>format(initial?.publication||seed)),[check,setCheck]=useState<Check|null>(null),[diff,setDiff]=useState<Diff|null>(null),[baseVersion,setBaseVersion]=useState("1");
  const [busy,setBusy]=useState(false),[uncertain,setUncertain]=useState(false),[error,setError]=useState(""),[notice,setNotice]=useState("");
  const active=useRef(true),pending=useRef(false);
  useEffect(()=>{active.current=true;return()=>{active.current=false;};},[]);
  const endpoint=`${root}/${encodeURIComponent(saved.id)}`,dirty=saved.revision===0||raw!==format(saved.publication),editable=saved.status==="DRAFT";
  function edit(value:string){setRaw(value);setCheck(null);setDiff(null);setNotice("");}
  async function action(kind:"save"|"preflight"|"publish"|"archive"|"confirm"|"diff") {
    if(pending.current||uncertain&&kind!=="confirm")return;
    if((kind==="preflight"||kind==="publish"||kind==="diff")&&dirty)return;
    if(kind==="publish"&&(!check||check.revision!==saved.revision||check.draftId!==saved.id))return;
    let publication:Record<string,unknown>|undefined;
    if(kind==="save")try{
      const value:unknown=JSON.parse(raw);
      if(!value||typeof value!=="object"||Array.isArray(value))throw new Error("草稿必须是 JSON 对象。");
      if(new TextEncoder().encode(JSON.stringify(value)).length>131072)throw new Error("草稿超过 128 KiB。");
      publication=value as Record<string,unknown>;
    }catch(reason){setError(reason instanceof SyntaxError?"草稿不是有效 JSON。":reason instanceof Error?reason.message:"草稿格式不正确。");return;}
    pending.current=true;setBusy(true);setError("");setNotice("");
    try{
      if(kind==="preflight"){
        const result=await api<Check>(`${endpoint}/preflight`,{method:"POST",body:JSON.stringify({expectedRevision:saved.revision})});
        if(!active.current)return;
        if(result.draftId!==saved.id||result.revision!==saved.revision||!result.definitionHash)throw new Error("预检结果与当前草稿修订不一致。");
        setCheck(result);setNotice("预检通过，可以发布当前已保存修订。");
      }else if(kind==="diff"){
        const result=await api<Diff>(`${endpoint}/diff?baseVersion=${encodeURIComponent(baseVersion.trim())}`);
        if(!active.current)return;
        if(result.draftId!==saved.id||result.revision!==saved.revision)throw new Error("差异结果与当前草稿修订不一致。");
        setDiff(result);
      }else{
        const result=await api<Draft>(kind==="save"||kind==="confirm"?endpoint:`${endpoint}/${kind}`,kind==="confirm"?{}:{method:kind==="save"?"PUT":"POST",body:JSON.stringify({expectedRevision:saved.revision,...(kind==="save"?{publication}:kind==="publish"?{definitionHash:check!.definitionHash}:{})})});
        if(!active.current)return;
        setSaved(result);setCheck(null);setDiff(null);setUncertain(false);
        // A confirmation updates server revision/state, but never overwrites local edits.
        if(kind!=="confirm")setRaw(format(result.publication));
        setNotice(kind==="confirm"?`已读取同一草稿：${result.status}，修订 ${result.revision}。本地编辑已保留。`:kind==="save"?"草稿已保存，请预检当前修订。":kind==="publish"?"执行版本已发布。":"草稿已归档。");
        changed();if(result.status==="PUBLISHED")published();
      }
    }catch(reason){if(active.current){
      setCheck(null);
      if(kind==="confirm"&&uncertain&&saved.revision===0&&reason instanceof AdminApiError&&reason.status===404){setUncertain(false);setNotice("已确认同一草稿尚不存在；本地编辑与草稿 ID 保留，可再次手动保存。");}
      else if((kind==="save"||kind==="publish"||kind==="archive")&&unknownResult(reason)){setUncertain(true);setError("操作结果未知。请读取同一草稿确认结果，核对前不能重复提交或更换版本。");}
      else setError(message(reason));
    }}finally{pending.current=false;if(active.current)setBusy(false);}
  }
  return <div><p>草稿 ID：<code>{saved.id}</code> · {saved.status} · 修订 {saved.revision}{dirty?" · 有未保存修改":""}</p>
    <label className="admin-field"><span>执行草稿 JSON</span><UiTextarea aria-label="执行草稿 JSON" rows={20} maxLength={131072} value={raw} disabled={busy||uncertain||!editable} onChange={e=>edit(e.target.value)}/></label>
    {error&&<WorkspaceState role="alert">{error}</WorkspaceState>}{notice&&<WorkspaceState role="status">{notice}</WorkspaceState>}
    <WorkspaceToolbar className="admin-row-actions"><UiButton intent="secondary" className="admin-button" disabled={busy||uncertain||!editable||!dirty} onClick={()=>void action("save")}>保存执行草稿</UiButton><UiButton intent="secondary" className="admin-button secondary" disabled={busy||uncertain||!editable||dirty} onClick={()=>void action("preflight")}>预检已保存草稿</UiButton><UiButton intent="secondary" className="admin-button" disabled={busy||uncertain||!editable||dirty||!check} onClick={()=>void action("publish")}>发布已预检草稿</UiButton>
      <UiButton intent="secondary" className="admin-button secondary" disabled={busy||(!uncertain&&saved.revision===0)} onClick={()=>void action("confirm")}>{uncertain?"读取同一草稿确认结果":"读取服务器状态并保留本地编辑"}</UiButton>
      <UiButton intent="secondary" className="admin-button secondary" disabled={busy||uncertain||!editable||saved.revision===0||dirty} onClick={()=>void action("archive")}>归档执行草稿</UiButton>
      <UiButton intent="secondary" className="admin-button secondary" disabled={busy||uncertain||dirty} onClick={()=>copy(saved.publication)}>复制当前定义为新草稿</UiButton>
    </WorkspaceToolbar>
    {check&&<p className="admin-footnote">预检：{check.capabilityId}@{check.version} · {check.mode} · 修订 {check.revision} · 摘要 {check.definitionHash}</p>}
    {saved.publishedDefinitionHash&&<p className="admin-footnote">已发布摘要：{saved.publishedDefinitionHash}</p>}
    <details><summary>服务器保存的定义</summary><pre>{format(saved.publication)}</pre></details>
    <label className="admin-field"><span>对比已发布版本</span><UiInput maxLength={32} value={baseVersion} disabled={busy||uncertain} onChange={e=>{setBaseVersion(e.target.value);setDiff(null);}}/></label>
    <UiButton intent="secondary" className="admin-button secondary" disabled={busy||uncertain||dirty||!baseVersion.trim()} onClick={()=>void action("diff")}>比较已保存草稿</UiButton>
    {diff&&<div><p>与版本 {diff.baseVersion} 比较：{diff.changes.length} 处差异。{diff.truncated?"差异已截断，请同时核对完整定义。":""}</p><WorkspaceTable><thead><tr><th>路径</th><th>变更</th><th>原摘要</th><th>新摘要</th></tr></thead><tbody>{diff.changes.map((item,index)=><tr key={index}><td>{item.path}</td><td>{item.kind}</td><td>{item.beforeHash||"—"}</td><td>{item.afterHash||"—"}</td></tr>)}</tbody></WorkspaceTable></div>}
  </div>;
}
