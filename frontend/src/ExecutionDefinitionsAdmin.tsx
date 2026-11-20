import {WorkspaceFieldGroup} from './WorkspaceContent';
import {WorkspaceForm, WorkspaceSection, WorkspaceState, WorkspaceToolbar} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {UiSelect,UiButton,UiInput,UiTextarea} from "./ui";
import { useEffect, useRef, useState, type FormEvent } from "react";
import { AdminApiError, adminError, type AdminApi } from "./admin-api";
import { useCatalog } from "./admin-catalog";
import { useResource } from "./admin-resource";
import { ExecutionDraftsAdmin } from "./ExecutionDraftsAdmin";
import { ExecutionBindingsAdmin } from "./ExecutionBindingsAdmin";

type Mode="SINGLE_AGENT"|"WORKFLOW"|"MULTI_AGENT";
type Publication={id:string;version:string;mode:Mode;inputSchema:unknown;resultSchema:unknown;limits:unknown;single?:unknown;workflow?:unknown;multiAgent?:unknown};
type Entry={definition:{publication:Publication;definitionHash:string};enabled:boolean};
type Grants={clientId:string;revision:number;grants:string[]};
const path="/integrations/execution-definitions";
const schema={type:"object",properties:{text:{type:"string",minLength:1,maxLength:2000}},required:["text"],additionalProperties:false};
const format=(value:unknown)=>JSON.stringify(value,null,2);
const configuration=(mode:Mode):unknown=>mode==="SINGLE_AGENT"?{capability:{id:"text.generate",version:"1"}}:mode==="WORKFLOW"?{
  template:{nodes:[{id:"draft",capabilityId:"text.generate",capabilityVersion:"1",input:{}},{id:"review",capabilityId:"text.review",capabilityVersion:"1",input:{},bindings:[{inputKey:"text",fromNode:"draft",resultPointer:"/text"}]}],resultNode:"review",maxParallel:2,maxTokens:128000,deadlineSeconds:120},
  inputBindings:[{nodeId:"draft",inputKey:"text",inputPointer:"/text"}],
}:{planner:{id:"workflow.plan",version:"1"},members:[{name:"writer",description:"生成文本",capability:{id:"text.generate",version:"1"},resultPointer:""},{name:"reviewer",description:"检查文本",capability:{id:"text.review",version:"1"},resultPointer:""}],maxRounds:2};
const unavailable=(error:unknown)=>error instanceof AdminApiError&&error.status===404;

export function ExecutionDefinitionsAdmin({api}:{api:AdminApi}) {
  const catalog=useCatalog<Entry>(api,path,item=>`${item.definition.publication.id}@${item.definition.publication.version}`);
  const [source,setSource]=useState<Publication|null>(null),[generation,setGeneration]=useState(0);
  const current=useRef(0);
  function choose(value:Publication|null){current.current++;setGeneration(current.current);setSource(value);}
  return <WorkspaceSection id="integration-definitions" className="admin-card" title={<> 统一执行能力 </>}>
    <p className="admin-footnote">单 Agent、预配置工作流和动态协作使用同一 v3 调用接口。先发布基础能力，再发布不可变执行版本并授权应用。示例中的基础能力 ID 需替换为已发布版本。</p>
    {unavailable(catalog.error)?<WorkspaceState role="status">统一执行接口尚未启用，请联系部署管理员。</WorkspaceState>:catalog.error!=null&&<WorkspaceState role="alert">{adminError(catalog.error)}</WorkspaceState>}
    <WorkspaceToolbar className="admin-row-actions"><UiButton intent="secondary" className="admin-button secondary" onClick={()=>choose(null)}>新建统一执行能力</UiButton><UiButton intent="secondary" className="admin-button secondary" disabled={catalog.busy} onClick={catalog.reload}>刷新统一执行能力</UiButton></WorkspaceToolbar>
    {catalog.data?.items.map(entry=><DefinitionRow key={`${entry.definition.publication.id}@${entry.definition.publication.version}`} api={api} entry={entry} reload={catalog.reload} copy={()=>choose(entry.definition.publication)}/>)}
    {catalog.data?.nextCursor&&<UiButton intent="secondary" className="admin-button secondary" disabled={catalog.busy} onClick={()=>void catalog.loadMore()}>加载更多统一执行能力</UiButton>}
    <ExecutionDraftsAdmin key={generation} api={api} initial={source?{...source,version:""}:{id:"",version:"1",mode:"SINGLE_AGENT",inputSchema:schema,resultSchema:schema,limits:{maxTokens:64000,deadlineSeconds:120,maxParallel:1,maxSteps:1},single:configuration("SINGLE_AGENT")}} onPublished={catalog.reload}/>
    <details><summary>兼容入口：直接发布统一执行版本</summary><p className="admin-footnote">优先使用上方持久草稿进行保存、预检和发布。此入口保留原直接发布流程。</p><DefinitionEditor key={generation} api={api} initial={source} available={catalog.data!==null} done={()=>{catalog.reload();if(current.current===generation)choose(null);}}/></details>
  </WorkspaceSection>;
}

function DefinitionRow({api,entry,reload,copy}:{api:AdminApi;entry:Entry;reload:()=>void;copy:()=>void}) {
  const [busy,setBusy]=useState(false),[error,setError]=useState("");const value=entry.definition.publication;
  async function toggle(){if(busy)return;setBusy(true);setError("");try{await api(`${path}/${encodeURIComponent(value.id)}/versions/${encodeURIComponent(value.version)}`,{method:"PUT",body:JSON.stringify({enabled:!entry.enabled})});reload();}catch(reason){setError(adminError(reason));}finally{setBusy(false);}}
  return <div><WorkspaceToolbar className="admin-row-actions"><code>{value.id}@{value.version}</code><span>{value.mode} · {entry.enabled?"启用":"停用"}</span><UiButton intent="secondary" className="admin-button secondary" onClick={copy}>复制 {value.id}@{value.version} 为新版本</UiButton><UiButton intent="secondary" className="admin-button secondary" disabled={busy} onClick={()=>void toggle()}>{entry.enabled?"停用":"启用"} {value.id}@{value.version}</UiButton></WorkspaceToolbar>
    <details><summary>查看发布定义 {value.id}@{value.version}</summary><pre>{format(value)}</pre><p className="admin-footnote">定义摘要：{entry.definition.definitionHash}</p></details>{error&&<WorkspaceState role="alert">{error}</WorkspaceState>}
  </div>;
}

function jsonObject(raw:string,label:string):Record<string,unknown> {
  let value:unknown;try{value=JSON.parse(raw);}catch{throw new Error(`${label}不是有效 JSON。`);}
  if(value===null||typeof value!=="object"||Array.isArray(value))throw new Error(`${label}必须是 JSON 对象。`);
  return value as Record<string,unknown>;
}
function DefinitionEditor({api,initial,available,done}:{api:AdminApi;initial:Publication|null;available:boolean;done:()=>void}) {
  const [id,setId]=useState(initial?.id||""),[version,setVersion]=useState(initial?"":"1"),[mode,setMode]=useState<Mode>(initial?.mode||"SINGLE_AGENT");
  const [input,setInput]=useState(format(initial?.inputSchema||schema)),[result,setResult]=useState(format(initial?.resultSchema||schema));
  const [limits,setLimits]=useState(format(initial?.limits||{maxTokens:64000,deadlineSeconds:120,maxParallel:1,maxSteps:1}));
  const [config,setConfig]=useState(format(initial?(initial.single||initial.workflow||initial.multiAgent):configuration("SINGLE_AGENT")));
  const [busy,setBusy]=useState(false),[error,setError]=useState("");
  function changeMode(value:Mode){setMode(value);setConfig(format(configuration(value)));setLimits(format({maxTokens:value==="SINGLE_AGENT"?64000:value==="WORKFLOW"?128000:320000,deadlineSeconds:120,maxParallel:value==="SINGLE_AGENT"?1:2,maxSteps:value==="SINGLE_AGENT"?1:value==="WORKFLOW"?2:4}));setError("");}
  async function publish(event:FormEvent){event.preventDefault();if(busy)return;setError("");let body:string;
    try{
      const inputSchema=jsonObject(input,"输入 Schema"),resultSchema=jsonObject(result,"结果 Schema");
      if(inputSchema.type!=="object"||resultSchema.type!=="object")throw new Error("输入与结果 Schema 的 type 必须是 object。");
      const value:Publication={id:id.trim(),version:version.trim(),mode,inputSchema,resultSchema,limits:jsonObject(limits,"执行限制"),[mode==="SINGLE_AGENT"?"single":mode==="WORKFLOW"?"workflow":"multiAgent"]:jsonObject(config,"模式配置")};
      body=JSON.stringify(value);if(new TextEncoder().encode(body).length>131072)throw new Error("发布定义超过 128 KiB，请缩减 Schema 或配置。");
    }catch(reason){setError(reason instanceof Error?reason.message:"定义格式不正确。");return;}
    setBusy(true);try{await api(path,{method:"POST",body});done();}catch(reason){setError(adminError(reason));}finally{setBusy(false);}
  }
  return <WorkspaceForm onSubmit={publish}><WorkspacePageHeader compact level={3} title={<> {initial?`复制 ${initial.id}@${initial.version}`:"发布统一执行版本"} </>}/><WorkspaceFieldGroup className="admin-field-grid" disabled={busy||!available}>
    <label className="admin-field"><span>统一能力 ID</span><UiInput required maxLength={100} value={id} onChange={e=>setId(e.target.value)}/></label>
    <label className="admin-field"><span>统一能力版本</span><UiInput required maxLength={32} value={version} onChange={e=>setVersion(e.target.value)}/></label>
    <label className="admin-field"><span>执行模式</span><UiSelect aria-label="执行模式" value={mode} onChange={e=>changeMode(e.target.value as Mode)}><option value="SINGLE_AGENT">单 Agent</option><option value="WORKFLOW">预配置工作流</option><option value="MULTI_AGENT">动态协作</option></UiSelect></label>
    <label className="admin-field"><span>统一输入 JSON Schema</span><UiTextarea aria-label="统一输入 JSON Schema" rows={8} required maxLength={16000} value={input} onChange={e=>setInput(e.target.value)}/></label>
    <label className="admin-field"><span>统一结果 JSON Schema</span><UiTextarea aria-label="统一结果 JSON Schema" rows={8} required maxLength={16000} value={result} onChange={e=>setResult(e.target.value)}/></label>
    <label className="admin-field"><span>执行限制 JSON</span><UiTextarea aria-label="执行限制 JSON" rows={6} required maxLength={2000} value={limits} onChange={e=>setLimits(e.target.value)}/></label>
    <label className="admin-field"><span>模式配置 JSON</span><UiTextarea aria-label="模式配置 JSON" rows={14} required maxLength={100000} value={config} onChange={e=>setConfig(e.target.value)}/></label>
  </WorkspaceFieldGroup><p className="admin-footnote">发布后不可覆盖；修改请复制为新版本。动态协作仅能选择发布时固定的成员能力，仍受步骤、轮次、并发、Token 和期限限制。</p>
    {error&&<WorkspaceState role="alert">{error}</WorkspaceState>}<UiButton intent="secondary" className="admin-button" disabled={busy||!available}>{busy?"正在发布…":"发布统一执行能力"}</UiButton>
  </WorkspaceForm>;
}

export function ExecutionGrantsEditor({api,clientId}:{api:AdminApi;clientId:string}) {
  const endpoint=`/integrations/clients/${encodeURIComponent(clientId)}/execution-grants`;
  const resource=useResource<Grants>(api,endpoint);const [draft,setDraft]=useState(""),[revision,setRevision]=useState(0),[busy,setBusy]=useState(false),[error,setError]=useState("");
  const active=useRef(true);useEffect(()=>{active.current=true;return()=>{active.current=false;};},[]);
  useEffect(()=>{if(resource.data){setDraft(resource.data.grants.join(","));setRevision(resource.data.revision);}},[resource.data]);
  async function save(event:FormEvent){event.preventDefault();if(busy||!resource.data)return;setBusy(true);setError("");try{
    const saved=await api<Grants>(endpoint,{method:"PUT",body:JSON.stringify({expectedRevision:revision,grants:[...new Set(draft.split(",").map(value=>value.trim()).filter(Boolean))]})});
    if(active.current){setRevision(saved.revision);setDraft(saved.grants.join(","));}
  }catch(reason){if(active.current)setError(adminError(reason));}finally{if(active.current)setBusy(false);}}
  return <><WorkspaceSection className="admin-card" title={<> 统一执行授权 · {clientId} </>}><p className="admin-footnote">单独授权统一能力 id@version；同时必须具备其全部基础能力授权。发布或授权统一能力不会扩大工具、模型或基础能力权限。</p>
    {unavailable(resource.error)?<WorkspaceState role="status">统一执行接口尚未启用。</WorkspaceState>:resource.error!=null&&<WorkspaceState role="alert">{adminError(resource.error)}</WorkspaceState>}
    <WorkspaceForm onSubmit={save}><WorkspaceFieldGroup disabled={busy||resource.busy||!resource.data}><label className="admin-field"><span>统一能力授权（id@version，逗号分隔）</span><UiInput value={draft} onChange={e=>setDraft(e.target.value)}/></label></WorkspaceFieldGroup>{error&&<WorkspaceState role="alert">{error}</WorkspaceState>}
      <WorkspaceToolbar className="admin-row-actions"><UiButton intent="secondary" className="admin-button" disabled={busy||resource.busy||!resource.data}>保存统一执行授权</UiButton><UiButton intent="secondary" type="button" className="admin-button secondary" disabled={busy||resource.busy} onClick={()=>{setError("");resource.reload();}}>重新加载统一执行授权</UiButton></WorkspaceToolbar>
    </WorkspaceForm>
  </WorkspaceSection><ExecutionBindingsAdmin key={clientId} api={api} clientId={clientId}/></>;
}
