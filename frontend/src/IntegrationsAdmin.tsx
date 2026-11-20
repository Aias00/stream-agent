import {WorkspaceFieldGroup} from './WorkspaceContent';
import {WorkspaceForm, WorkspaceOutline, WorkspaceSection, WorkspaceState, WorkspaceToolbar} from './WorkspaceContent';
import {UiSelect,UiButton,UiInput,UiTextarea} from "./ui";
import {ApplicationOnboarding} from "./ApplicationOnboarding";
import { TaskRoutingAdmin } from "./TaskRoutingAdmin";
import { WorkItemsAdmin } from "./WorkItemsAdmin";
import { ApplicationKnowledgeAdmin } from "./ApplicationKnowledgeAdmin";
import { useEffect, useRef, useState, type FormEvent } from "react";
import { AdminApiError, adminError, type AdminApi } from "./admin-api";
import { useResource } from "./admin-resource";
import { ExecutionCatalogAdmin } from "./ExecutionCatalogAdmin";
import { useCatalog } from "./admin-catalog";
import { ExecutionDefinitionsAdmin, ExecutionGrantsEditor } from "./ExecutionDefinitionsAdmin";
import { ExecutionPlayground } from "./ExecutionPlayground";
import { AgentCapabilitiesAdmin } from "./AgentCapabilitiesAdmin";
import { DelegationAdmin } from "./DelegationAdmin";
import { BusinessTenantsAdmin } from "./BusinessTenantsAdmin";
import { RetrievalProfileBinding, retrievalReference, type RetrievalProfileRef } from "./RetrievalProfileBinding";

type Client = { id:string; name:string; environment:string; enabled:boolean; revision:number; grants:string[]; scopes:string[]; maxPending:number; maxRunning:number; requestsPerMinute:number; dailyTokens:number; maxTaskSeconds:number };
type Key = { id:string; clientId:string; scopes:string[]; expiresAt:number; revoked:boolean; createdAt:number };
type KeyPage = { items:Key[]; nextCursor:string|null };
type Capability = { id:string; version:string; agentId:string; inputSchema:unknown; resultSchema:unknown; deadlineSeconds:number; retrievalProfile?:RetrievalProfileRef|null };
type Definition = { capability:Capability; schemaHash:string };
const base="/integrations";
const defaults:Client={id:"",name:"",environment:"development",enabled:true,revision:0,grants:[],scopes:["tasks:create","tasks:read","tasks:cancel","capabilities:read"],maxPending:16,maxRunning:4,requestsPerMinute:60,dailyTokens:1000000,maxTaskSeconds:120};
const schema=JSON.stringify({type:"object",properties:{text:{type:"string",minLength:1,maxLength:2000}},required:["text"],additionalProperties:false},null,2);
function ContextScopeOptions({value,onChange,allowed}:{value:string;onChange:(value:string)=>void;allowed?:string[]}) {
  const selected=value.split(",").map(scope=>scope.trim()).filter(Boolean);
  return <>{([['context:read','读取并引用上下文资源'],['context:write','上传与删除上下文资源']] as const).map(([scope,label])=><label className="admin-field" key={scope}><span>{label}（{scope}）</span><UiInput type="checkbox" checked={selected.includes(scope)} disabled={allowed!==undefined&&!allowed.includes(scope)} onChange={event=>onChange([...new Set(event.target.checked?[...selected,scope]:selected.filter(item=>item!==scope))].join(","))}/></label>)}</>;
}
export function IntegrationsAdmin({api}:{api:AdminApi}) {
  const clients=useCatalog<Client>(api,`${base}/clients`,client=>client.id);
  const capabilities=useCatalog<{definition:Definition;enabled:boolean}>(api,`${base}/capabilities`,entry=>`${entry.definition.capability.id}@${entry.definition.capability.version}`);
  const [selected,setSelected]=useState<Client|null>(null),[revision,setRevision]=useState(0);
  // Selecting the same application again starts a new draft too.
  const selectionRevision=useRef(0);
  function selectClient(client:Client|null){selectionRevision.current++;setSelected(client);setRevision(selectionRevision.current);}
  return <>
    <WorkspaceOutline label="应用接入配置" items={[{id:"integration-onboarding",label:"快速接入"},{id:"integration-clients",label:"应用与授权"},{id:"integration-definitions",label:"执行版本"},{id:"integration-catalog",label:"模型与执行配置"},{id:"integration-agent-capabilities",label:"工具能力"},{id:"integration-capabilities",label:"基础能力"}]}/>
    <ApplicationOnboarding api={api} onCreated={clients.reload}/>
    <WorkspaceSection id="integration-clients" className="admin-card" title={<> 接入应用 </>}><p className="admin-footnote">应用 Key 只授予已配置的能力。开发、测试、生产分别登记；业务后端负责自身用户与资源授权。</p>
      {clients.error!=null&&<div><WorkspaceState role="alert">{adminError(clients.error)}</WorkspaceState><UiButton intent="secondary" className="admin-button secondary" disabled={clients.busy} onClick={()=>clients.data?.nextCursor?void clients.loadMore():clients.reload()}>重试加载应用</UiButton></div>}
      <WorkspaceToolbar className="admin-row-actions"><UiButton intent="secondary" className="admin-button secondary" onClick={()=>selectClient(null)}>新建应用</UiButton>{clients.data?.items.map(c=><UiButton intent="secondary" className="admin-button secondary" key={c.id} onClick={()=>selectClient(c)}>{c.name} · {c.enabled?"启用":"停用"}</UiButton>)}</WorkspaceToolbar>
      {clients.data?.nextCursor&&<UiButton intent="secondary" className="admin-button secondary" disabled={clients.busy} onClick={()=>void clients.loadMore()}>加载更多应用</UiButton>}
      <ClientEditor key={revision} api={api} initial={selected} done={c=>{clients.reload();if(selectionRevision.current===revision)selectClient(c);}}/>
    </WorkspaceSection>
    {selected&&<><TaskRoutingAdmin key={`routing-${selected.id}`} api={api} clientId={selected.id}/><WorkItemsAdmin key={`work-${selected.id}`} api={api} clientId={selected.id}/><ApplicationKnowledgeAdmin key={`knowledge-${selected.id}`} api={api} clientId={selected.id}/><Keys key={selected.id} api={api} client={selected}/><BusinessTenantsAdmin key={`business-tenants-${selected.id}`} api={api} client={selected}/><ExecutionGrantsEditor key={`grants-${selected.id}`} api={api} clientId={selected.id}/><DelegationAdmin key={`delegation-${selected.id}`} api={api} client={selected}/><ExecutionPlayground key={`trial-${selected.id}-${selected.revision}`} api={api} client={selected}/><ClientActivity key={`activity-${selected.id}`} api={api} client={selected}/></>}
    <ExecutionDefinitionsAdmin api={api}/>
    <ExecutionCatalogAdmin api={api}/>
    <AgentCapabilitiesAdmin api={api} onPublished={capabilities.reload}/>
    <WorkspaceSection id="integration-capabilities" className="admin-card" title={<> 基础能力（v1/v2） </>}><p className="admin-footnote">此表单发布 v1 零历史、无工具的结构化生成；Sandbox 能力使用上方专用表单，其他 v2 只读工具能力通过管理 API 发布。统一执行版本引用这些已发布基础能力，变更需新版本。</p>
      {capabilities.error!=null&&<div><WorkspaceState role="alert">{adminError(capabilities.error)}</WorkspaceState><UiButton intent="secondary" className="admin-button secondary" disabled={capabilities.busy} onClick={()=>capabilities.data?.nextCursor?void capabilities.loadMore():capabilities.reload()}>重试加载能力版本</UiButton></div>}
      {capabilities.data?.items.map(entry=><CapabilityState key={`${entry.definition.capability.id}@${entry.definition.capability.version}`} api={api} entry={entry} reload={capabilities.reload}/>)}
      {capabilities.data?.nextCursor&&<UiButton intent="secondary" className="admin-button secondary" disabled={capabilities.busy} onClick={()=>void capabilities.loadMore()}>加载更多能力版本</UiButton>}
      <CapabilityEditor api={api} done={capabilities.reload}/>
    </WorkspaceSection>
  </>;
}
function ClientEditor({api,initial,done}:{api:AdminApi;initial:Client|null;done:(c:Client)=>void}) {
  const [draft,setDraft]=useState<Client>(initial||{...defaults}),[grants,setGrants]=useState(initial?.grants.join(",")||""),[scopes,setScopes]=useState((initial||defaults).scopes.join(",")),[busy,setBusy]=useState(false),[error,setError]=useState("");
  function change(key:keyof Client,value:unknown){setDraft(old=>({...old,[key]:value}));}
  async function save(e:FormEvent){e.preventDefault();if(busy)return;setBusy(true);setError("");try{done(await api<Client>(`${base}/clients/${encodeURIComponent(draft.id)}`,{method:"PUT",body:JSON.stringify({...draft,grants:grants.split(",").map(v=>v.trim()).filter(Boolean),scopes:scopes.split(",").map(v=>v.trim()).filter(Boolean)})}));}catch(reason){setError(adminError(reason));}finally{setBusy(false);}}
  return <WorkspaceForm onSubmit={save}><WorkspaceFieldGroup className="admin-field-grid" disabled={busy}>
    <label className="admin-field"><span>应用 ID</span><UiInput required maxLength={64} pattern="[a-zA-Z0-9_-]+" readOnly={!!initial} value={draft.id} onChange={e=>change("id",e.target.value)}/></label>
    <label className="admin-field"><span>名称</span><UiInput required maxLength={100} value={draft.name} onChange={e=>change("name",e.target.value)}/></label>
    <label className="admin-field"><span>环境</span><UiSelect disabled={!!initial} value={draft.environment} onChange={e=>change("environment",e.target.value)}><option value="development">开发</option><option value="test">测试</option><option value="production">生产</option></UiSelect></label>
    <label className="admin-field"><span>能力授权（id@version，逗号分隔）</span><UiInput value={grants} onChange={e=>setGrants(e.target.value)}/></label>
    <label className="admin-field"><span>API scope（逗号分隔）</span><UiInput required value={scopes} onChange={e=>setScopes(e.target.value)}/></label>
    <ContextScopeOptions value={scopes} onChange={setScopes}/>
    <p className="admin-muted">上下文资源仅供任务读取参考文本，不授予工具、原生知识库或用户权限。需要在应用与 Key 上同时授权对应 scope；已有 Key 不会自动获得新增权限。</p>
    <p className="admin-muted">人工回答需在应用与 Key 上显式授予 tasks:respond；委派签发、查询、撤销分别需 delegations:create、delegations:read、delegations:revoke。</p>
    {([['maxPending','最大未完成任务'],['maxRunning','最大执行并发'],['requestsPerMinute','每分钟请求'],['dailyTokens','每日预留 Token'],['maxTaskSeconds','任务最长秒数']] as const).map(([key,label])=><label className="admin-field" key={key}><span>{label}</span><UiInput type="number" min={1} required value={draft[key]} onChange={e=>change(key,Number(e.target.value))}/></label>)}
    <label className="admin-field"><span>允许接入</span><UiInput type="checkbox" checked={draft.enabled} onChange={e=>change("enabled",e.target.checked)}/></label>
  </WorkspaceFieldGroup>{error&&<WorkspaceState role="alert">{error}</WorkspaceState>}<UiButton intent="secondary" className="admin-button" disabled={busy}>{busy?"保存中…":"保存应用与配额"}</UiButton></WorkspaceForm>;
}
function Keys({api,client}:{api:AdminApi;client:Client}) {
  const path=`${base}/clients/${encodeURIComponent(client.id)}/keys`;
  const resource=useResource<KeyPage>(api,path);
  const [scopes,setScopes]=useState(client.scopes.join(",")),[days,setDays]=useState(30),[secret,setSecret]=useState(""),[visible,setVisible]=useState(false),[busy,setBusy]=useState(false),[error,setError]=useState("");
  const [history,setHistory]=useState<Key[]>([]),[nextCursor,setNextCursor]=useState<string|null>(null);
  useEffect(()=>{setSecret("");setVisible(false);setScopes(client.scopes.join(","));},[client.id,client.revision]);
  useEffect(()=>{setHistory([]);setNextCursor(resource.data?.nextCursor||null);},[resource.data]);
  async function issue(e:FormEvent){e.preventDefault();if(busy)return;setBusy(true);setSecret("");setVisible(false);setError("");try{const issued=await api<{credential:Key;apiKey:string}>(path,{method:"POST",body:JSON.stringify({scopes:scopes.split(",").map(v=>v.trim()).filter(Boolean),expiresAt:Date.now()+days*86400000})});setSecret(issued.apiKey);resource.reload();}catch(reason){setError(adminError(reason));}finally{setBusy(false);}}
  async function revoke(key:Key){setBusy(true);setError("");try{await api(`${path}/${encodeURIComponent(key.id)}`,{method:"DELETE"});resource.reload();}catch(reason){setError(adminError(reason));}finally{setBusy(false);}}
  async function loadMore(){if(busy||resource.busy||!nextCursor)return;setBusy(true);setError("");try{const page=await api<KeyPage>(`${path}?cursor=${encodeURIComponent(nextCursor)}&limit=100`);setHistory(old=>[...old,...page.items]);setNextCursor(page.nextCursor);}catch(reason){setError(adminError(reason));}finally{setBusy(false);}}
  const keys=[...new Map([...(resource.data?.items||[]),...history].map(key=>[key.id,key])).values()];
  return <WorkspaceSection className="admin-card" title={<> API Key · {client.name} </>}><p className="admin-footnote">密钥仅本次展示，不存入浏览器持久存储。轮换时先签发新 Key、更新业务后端，再撤销旧 Key；所有 Key 共用应用配额。</p>
    <WorkspaceForm onSubmit={issue}><WorkspaceFieldGroup className="admin-field-grid" disabled={busy}><label className="admin-field"><span>权限范围</span><UiInput required value={scopes} onChange={e=>setScopes(e.target.value)}/></label><ContextScopeOptions value={scopes} onChange={setScopes} allowed={client.scopes}/><label className="admin-field"><span>有效天数</span><UiInput type="number" required min={1} max={366} value={days} onChange={e=>setDays(Number(e.target.value))}/></label></WorkspaceFieldGroup><UiButton intent="secondary" className="admin-button" disabled={busy||!client.enabled}>签发新 Key</UiButton></WorkspaceForm>
    {secret&&<div role="status"><p>请保存到业务后端密钥管理中。关闭后无法再次读取。</p><UiInput aria-label="新签发的 API Key" autoComplete="off" type={visible?"text":"password"} readOnly value={secret}/><UiButton intent="secondary" className="admin-button secondary" onClick={()=>setVisible(v=>!v)}>{visible?"隐藏":"显示"}</UiButton><UiButton intent="secondary" className="admin-button secondary" onClick={()=>{setSecret("");setVisible(false);}}>我已保存，清除显示</UiButton></div>}
    {(error!==""||resource.error!=null)&&<WorkspaceState role="alert">{error||adminError(resource.error)}</WorkspaceState>}
    <p className="admin-footnote">有效 Key 优先展示；已撤销、已过期记录按创建时间倒序分页。</p>
    {keys.map(key=><WorkspaceToolbar className="admin-row-actions" key={key.id}><code>{key.id}</code><span>{key.revoked?"已撤销":key.expiresAt<=Date.now()?"已过期":`有效至 ${new Date(key.expiresAt).toLocaleString()}`}</span><UiButton intent="secondary" className="admin-button secondary" disabled={busy||key.revoked} onClick={()=>void revoke(key)}>撤销</UiButton></WorkspaceToolbar>)}
    {nextCursor&&<UiButton intent="secondary" className="admin-button secondary" disabled={busy||resource.busy} onClick={()=>void loadMore()}>加载更多历史 Key</UiButton>}
  </WorkspaceSection>;
}
function CapabilityState({api,entry,reload}:{api:AdminApi;entry:{definition:Definition;enabled:boolean};reload:()=>void}) {
  const [busy,setBusy]=useState(false),[error,setError]=useState("");const c=entry.definition.capability;
  async function toggle(){setBusy(true);try{await api(`${base}/capabilities/${encodeURIComponent(c.id)}/versions/${encodeURIComponent(c.version)}`,{method:"PUT",body:JSON.stringify({enabled:!entry.enabled})});reload();}catch(reason){setError(adminError(reason));}finally{setBusy(false);}}
  return <WorkspaceToolbar className="admin-row-actions"><code>{c.id}@{c.version}</code><span>{c.agentId}</span>{c.retrievalProfile&&<span>检索：{c.retrievalProfile.clientId} / {c.retrievalProfile.id}@{c.retrievalProfile.revision}</span>}<UiButton intent="secondary" className="admin-button secondary" disabled={busy} onClick={()=>void toggle()}>{entry.enabled?"停用":"启用"}</UiButton>{error&&<WorkspaceState role="alert">{error}</WorkspaceState>}</WorkspaceToolbar>;
}
export function CapabilityEditor({api,done}:{api:AdminApi;done:()=>void}) {
  const [modelBindingId,setModelBindingId]=useState(""),[executionProfileId,setExecutionProfileId]=useState("");
  const [retrievalProfile,setRetrievalProfile]=useState<RetrievalProfileRef>({clientId:"",id:"",revision:1});
  const [id,setId]=useState(""),[version,setVersion]=useState("1"),[agentId,setAgentId]=useState(""),[input,setInput]=useState(schema),[result,setResult]=useState(schema),[seconds,setSeconds]=useState(120),[busy,setBusy]=useState(false),[error,setError]=useState("");
  const [uncertain,setUncertain]=useState(false);const pending=useRef(false),active=useRef(true);
  useEffect(()=>{active.current=true;return()=>{active.current=false;};},[]);
  async function save(e:FormEvent){
    e.preventDefault();if(busy||uncertain||pending.current)return;pending.current=true;setBusy(true);setError("");let publicationSent=false;
    try{
      const body=JSON.stringify({id,version,agentId,inputSchema:JSON.parse(input),resultSchema:JSON.parse(result),deadlineSeconds:seconds,modelBindingId:modelBindingId.trim()||null,executionProfileId:executionProfileId.trim()||null,retrievalProfile:retrievalReference(retrievalProfile)});
      const check=await api<{agentId:string;agentRevision:number}>(`${base}/capabilities/validate`,{method:"POST",body});
      if(!active.current)return;
      if(check.agentId!==agentId||!Number.isSafeInteger(check.agentRevision)||check.agentRevision<0)throw new Error("发布检查返回的 Agent 版本不一致。");
      publicationSent=true;await api(`${base}/capabilities?expectedAgentRevision=${check.agentRevision}`,{method:"POST",body});if(active.current)done();
    }catch(reason){if(active.current){
      const unknown=publicationSent&&(!(reason instanceof AdminApiError)||reason.status>=500||reason.status===408);setUncertain(unknown);
      setError(unknown?"发布结果未知，请先刷新能力记录核对，不要重复发布或直接更换版本。":reason instanceof AdminApiError&&reason.code==="AGENT_REVISION_CONFLICT"?"Agent 配置已变化，请核对最新配置后重新发布。":reason instanceof AdminApiError&&reason.code==="PROCESSOR_PUBLICATION_INCOMPATIBLE"?"处理器规则与结果 Schema 不兼容，请核对必需字段和输出长度。":reason instanceof AdminApiError&&reason.code==="PUBLICATION_CONTEXT_EXCEEDED"?"系统指令与结果 Schema 超过可用上下文预算，请缩减内容或调整 Agent 与部署的上下文上限。":adminError(reason));
    }}finally{pending.current=false;if(active.current)setBusy(false);}
  }
  return <WorkspaceForm onSubmit={save}><WorkspaceFieldGroup className="admin-field-grid" disabled={busy||uncertain}>
    <label className="admin-field"><span>能力 ID</span><UiInput required maxLength={100} value={id} onChange={e=>setId(e.target.value)}/></label><label className="admin-field"><span>版本</span><UiInput required maxLength={32} value={version} onChange={e=>setVersion(e.target.value)}/></label><label className="admin-field"><span>专用 Agent ID</span><UiInput required maxLength={64} value={agentId} onChange={e=>setAgentId(e.target.value)}/></label><label className="admin-field"><span>执行期限（秒）</span><UiInput type="number" min={10} max={300} required value={seconds} onChange={e=>setSeconds(Number(e.target.value))}/></label>
    <label className="admin-field"><span>Provider 绑定 ID（可留空）</span><UiInput maxLength={64} value={modelBindingId} onChange={e=>setModelBindingId(e.target.value)}/></label>
    <label className="admin-field"><span>执行配置 ID（可留空）</span><UiInput maxLength={64} value={executionProfileId} onChange={e=>setExecutionProfileId(e.target.value)}/></label>
    <RetrievalProfileBinding api={api} value={retrievalProfile} onChange={setRetrievalProfile}/>
    <label className="admin-field"><span>输入 JSON Schema</span><UiTextarea required rows={8} maxLength={16000} value={input} onChange={e=>setInput(e.target.value)}/></label><label className="admin-field"><span>结果 JSON Schema</span><UiTextarea required rows={8} maxLength={16000} value={result} onChange={e=>setResult(e.target.value)}/></label>
  </WorkspaceFieldGroup>{error&&<WorkspaceState role="alert">{error}</WorkspaceState>}{uncertain&&<UiButton intent="secondary" type="button" className="admin-button secondary" onClick={()=>{setUncertain(false);setError("请依据核对后的发布记录编辑；已有版本不能覆盖。");}}>已核对发布记录，继续编辑</UiButton>}<UiButton intent="secondary" className="admin-button" disabled={busy||uncertain}>发布不可变能力版本</UiButton></WorkspaceForm>;
}

function ClientActivity({api,client}:{api:AdminApi;client:Client}) {
  const root=`${base}/clients/${encodeURIComponent(client.id)}`;
  const tasks=useResource<{items:{id:string;status:string;error:string|null}[]}>(api,`${root}/tasks`);
  const usage=useResource<unknown>(api,`${root}/usage`);
  return <WorkspaceSection className="admin-card" title={<> 调用记录与累计用量 </>}><p className="admin-footnote">最近 50 个任务；Token 为累计预留和已返回用量，不代表供应商费用账单。</p><UiButton intent="secondary" className="admin-button secondary" onClick={()=>{tasks.reload();usage.reload();}}>刷新调用与用量</UiButton>{(tasks.error!=null||usage.error!=null)&&<WorkspaceState role="alert">{adminError(tasks.error||usage.error)}</WorkspaceState>}<pre>{usage.data?JSON.stringify(usage.data,null,2):"正在加载用量…"}</pre>{tasks.data?.items.map(t=><p key={t.id}><code>{t.id}</code> · {t.status}{t.error?` · ${t.error}`:""}</p>)}</WorkspaceSection>;
}
