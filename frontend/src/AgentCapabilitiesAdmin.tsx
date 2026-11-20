import {WorkspaceFieldGroup} from './WorkspaceContent';
import {WorkspaceForm, WorkspaceSection, WorkspaceState, WorkspaceToolbar} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {UiSelect,UiButton,UiInput,UiTextarea} from "./ui";
import {useEffect,useRef,useState,type FormEvent} from "react";
import {modelToolNames,AdminApiError,adminError,type AdminApi,type AgentConfiguration} from "./admin-api";
import {useCatalog} from "./admin-catalog";
import {RetrievalProfileBinding,retrievalReference,type RetrievalProfileRef} from "./RetrievalProfileBinding";

type Policy={id:string;version:string;image:string;runtime:string;timeoutMs:number;maxOutputBytes:number};
type Contract={name:string;version:string;inputSchema:unknown;resultSchema:unknown;contractHash:string;sandboxPolicy?:Policy|null};
type PolicyEntry={policy:Policy;toolContract:Contract};
type Capability={id:string;version:string;agentId:string;retrievalProfile?:RetrievalProfileRef|null};
type Entry={enabled:boolean;definition:{capability:Capability;agentTaskPolicy:{tools:Contract[]}}};
type NamedConfiguration={id:string;name:string;enabled:boolean};
type ProviderModelConfiguration=NamedConfiguration&{route:string;model:string};
type PublicationCheck={agentId:string;agentRevision:number;processorPlanSha256:string;processorCount:number};
const base="/integrations";
const schema=JSON.stringify({type:"object",properties:{text:{type:"string",minLength:1,maxLength:2000}},required:["text"],additionalProperties:false},null,2);
const unavailable=(reason:unknown)=>reason instanceof AdminApiError&&reason.status===404;
function errorMessage(reason:unknown){
  if(reason instanceof AdminApiError){
    if(reason.code==="SANDBOX_POLICY_UNAVAILABLE"||reason.code==="SANDBOX_POLICY_DENIED")return "沙箱策略已不可用或与当前部署不一致，请刷新策略并核对部署。";
    if(reason.code==="TOOL_POLICY_DENIED")return "Agent 或部署未授权 sandbox_execute，请先核对工具配置。";
    if(reason.code==="CAPABILITY_VERSION_EXISTS")return "这个能力版本已经存在，请先查看发布记录；已有版本不能覆盖。";
    if(reason.code==="AGENT_REVISION_CONFLICT")return "Agent 配置已变化，请刷新发布配置并核对后重新发布。";
    if(reason.code==="PROCESSOR_PUBLICATION_INCOMPATIBLE")return "处理器规则与能力结果 Schema 不兼容，请核对必需字段和输出长度。";
    if(reason.code==="PUBLICATION_CONTEXT_EXCEEDED")return "系统指令与结果 Schema 超过可用上下文预算，请缩减内容或调整 Agent 与部署的上下文上限。";
    if(reason.status===400||reason.status===422)return `能力定义不符合要求（${reason.code}）。`;
  }
  return adminError(reason);
}

export function AgentCapabilitiesAdmin({api,onPublished}:{api:AdminApi;onPublished?:()=>void}){
  const catalog=useCatalog<Entry>(api,`${base}/agent-capabilities`,entry=>`${entry.definition.capability.id}@${entry.definition.capability.version}`);
  const [editor,setEditor]=useState(false);
  return <WorkspaceSection id="integration-agent-capabilities" className="admin-card" title={<> 受控工具基础能力（v2） </>}>
    <p className="admin-footnote">Sandbox 能力使用部署方预置的 Python 沙箱策略。发布后按能力版本授权应用，可用于单 Agent、工作流节点、多 Agent 成员和后台试运行。</p>
    {unavailable(catalog.error)?<WorkspaceState role="status">应用工具能力接口尚未启用。</WorkspaceState>:catalog.error!=null&&<WorkspaceState role="alert">{errorMessage(catalog.error)}</WorkspaceState>}
    <WorkspaceToolbar className="admin-row-actions"><UiButton intent="secondary" className="admin-button secondary" disabled={catalog.busy} onClick={catalog.reload}>刷新工具能力记录</UiButton><UiButton intent="secondary" className="admin-button secondary" disabled={editor||catalog.data===null} onClick={()=>setEditor(true)}>发布 Sandbox 基础能力</UiButton></WorkspaceToolbar>
    {catalog.data?.items.map(entry=>{const capability=entry.definition.capability,policies=entry.definition.agentTaskPolicy.tools.flatMap(tool=>tool.sandboxPolicy?[tool.sandboxPolicy]:[]);return <div key={`${capability.id}@${capability.version}`}><p><code>{capability.id}@{capability.version}</code> · {capability.agentId} · {entry.enabled?"启用":"停用"} · {policies.length?"Sandbox":"只读工具"}</p>{capability.retrievalProfile&&<p className="admin-footnote">检索：{capability.retrievalProfile.clientId} / {capability.retrievalProfile.id}@{capability.retrievalProfile.revision}</p>}{policies.map(policy=><p className="admin-footnote" key={`${policy.id}@${policy.version}`}>沙箱策略 {policy.id}@{policy.version} · {policy.timeoutMs} 毫秒 · 输出最多 {policy.maxOutputBytes} 字节</p>)}</div>;})}
    {catalog.data?.nextCursor&&<UiButton intent="secondary" className="admin-button secondary" disabled={catalog.busy} onClick={()=>void catalog.loadMore()}>加载更多工具能力记录</UiButton>}
    {editor&&<SandboxCapabilityEditor api={api} published={()=>{catalog.reload();onPublished?.();}}/>}
  </WorkspaceSection>;
}

function SandboxCapabilityEditor({api,published}:{api:AdminApi;published:()=>void}){
  const policies=useCatalog<PolicyEntry>(api,`${base}/sandbox-policies`,entry=>`${entry.policy.id}@${entry.policy.version}`);
  const agents=useCatalog<AgentConfiguration>(api,"/agents",agent=>agent.id);
  const models=useCatalog<ProviderModelConfiguration>(api,`${base}/model-bindings`,binding=>binding.id);
  const profiles=useCatalog<NamedConfiguration>(api,`${base}/execution-profiles`,profile=>profile.id);
  const [policyId,setPolicyId]=useState(""),[agentId,setAgentId]=useState(""),[modelBindingId,setModelBindingId]=useState(""),[executionProfileId,setExecutionProfileId]=useState("");
  const [retrievalProfile,setRetrievalProfile]=useState<RetrievalProfileRef>({clientId:"",id:"",revision:1});
  const [id,setId]=useState(""),[version,setVersion]=useState("1"),[seconds,setSeconds]=useState(120),[input,setInput]=useState(schema),[result,setResult]=useState(schema);
  const [busy,setBusy]=useState(false),[uncertain,setUncertain]=useState(false),[error,setError]=useState(""),[notice,setNotice]=useState(""),[completed,setCompleted]=useState("");
  const active=useRef(true),pending=useRef(false);useEffect(()=>{active.current=true;return()=>{active.current=false;};},[]);
  const policy=policies.data?.items.find(entry=>`${entry.policy.id}@${entry.policy.version}`===policyId);
  const eligibleAgents=agents.data?.items.filter(agent=>agent.enabled&&agent.historyTurns===0&&modelToolNames(agent).includes("sandbox_execute"))||[];
  const agent=eligibleAgents.find(agent=>agent.id===agentId);
  const available=!!policy&&!!agent&&Number.isSafeInteger(agent.revision)&&agent.revision>=0&&(!modelBindingId||models.data?.items.some(model=>model.id===modelBindingId&&model.enabled))&&(!executionProfileId||profiles.data?.items.some(profile=>profile.id===executionProfileId&&profile.enabled));
  const blocked=busy||uncertain||policies.busy||agents.busy||models.busy||profiles.busy||!available||completed===`${id.trim()}@${version.trim()}`;
  function refresh(){setPolicyId("");policies.reload();agents.reload();models.reload();profiles.reload();}
  function object(raw:string,label:string){let value:unknown;try{value=JSON.parse(raw);}catch{throw new Error(`${label}不是有效 JSON。`);}if(value===null||typeof value!=="object"||Array.isArray(value)||(value as {type?:string}).type!=="object")throw new Error(`${label}必须是 type 为 object 的 JSON Schema。`);return value;}
  async function submit(event:FormEvent){
    event.preventDefault();if(blocked||pending.current||!policy||!agent)return;setError("");setNotice("");let body:string;
    try{body=JSON.stringify({capability:{id:id.trim(),version:version.trim(),agentId,inputSchema:object(input,"Sandbox 输入 Schema"),resultSchema:object(result,"Sandbox 结果 Schema"),deadlineSeconds:seconds,modelBindingId:modelBindingId||null,executionProfileId:executionProfileId||null,retrievalProfile:retrievalReference(retrievalProfile)},agentTaskPolicy:{tools:[policy.toolContract]}});if(new TextEncoder().encode(body).length>65536)throw new Error("能力定义超过 64 KiB，请缩减 Schema。");}
    catch(reason){setError(reason instanceof Error?reason.message:"定义格式不正确。");return;}
    pending.current=true;setBusy(true);const identity=`${id.trim()}@${version.trim()}`,precondition=`?expectedAgentRevision=${agent.revision}`;let publicationSent=false;
    try{
      const check=await api<PublicationCheck>(`${base}/agent-capabilities/validate${precondition}`,{method:"POST",body});
      if(!active.current)return;
      if(check.agentId!==agentId||check.agentRevision!==agent.revision)throw new Error("发布检查返回的 Agent 版本不一致，请刷新配置。");
      publicationSent=true;await api(`${base}/agent-capabilities${precondition}`,{method:"POST",body});if(!active.current)return;
      setCompleted(identity);setNotice(`已发布 ${identity}，使用 Agent 版本 ${check.agentRevision}。将该基础能力授权给应用，再发布引用它的统一执行版本即可试运行。发布本身不会执行代码。`);published();
    }
    catch(reason){if(active.current){const unknown=publicationSent&&(!(reason instanceof AdminApiError)||reason.status>=500||reason.status===408);setUncertain(unknown);setError(unknown?`发布结果未知，${identity} 可能已存在。请刷新工具能力记录核对，不要直接创建另一个版本。`:errorMessage(reason));}}
    finally{pending.current=false;if(active.current)setBusy(false);}
  }
  const loadErrors=[policies.error,agents.error,models.error,profiles.error].filter(reason=>reason!=null);
  return <WorkspaceForm onSubmit={submit}><WorkspacePageHeader compact level={3} title={<> 发布 Sandbox 能力版本 </>}/>
    <p className="admin-footnote">先在 Agent 管理中配置零历史、启用 sandbox_execute 的专用 Agent。镜像、运行时及执行权限由部署方管理；这里选择固定策略，不修改宿主配置或签发 API Key。</p>
    {loadErrors.map((reason,index)=><WorkspaceState role="alert" key={index}>{unavailable(reason)?"沙箱策略或配置目录尚未启用，请核对部署开关。":errorMessage(reason)}</WorkspaceState>)}
    <UiButton intent="secondary" className="admin-button secondary" type="button" disabled={busy||uncertain} onClick={refresh}>刷新 Sandbox 发布配置</UiButton>
    {!policies.busy&&policies.data?.items.length===0&&<WorkspaceState role="status">当前没有可发布的沙箱策略，请先由部署方配置并开启应用 Sandbox。</WorkspaceState>}
    <WorkspaceFieldGroup className="admin-field-grid" disabled={busy||uncertain}>
      <label className="admin-field"><span>Sandbox 能力 ID</span><UiInput aria-label="Sandbox 能力 ID" required maxLength={100} value={id} onChange={event=>setId(event.target.value)}/></label>
      <label className="admin-field"><span>Sandbox 能力版本</span><UiInput aria-label="Sandbox 能力版本" required maxLength={32} value={version} onChange={event=>setVersion(event.target.value)}/></label>
      <label className="admin-field"><span>Sandbox 专用 Agent</span><UiSelect aria-label="Sandbox 专用 Agent" required value={agentId} onChange={event=>setAgentId(event.target.value)}><option value="">请选择已授权 Agent</option>{eligibleAgents.map(agent=><option key={agent.id} value={agent.id}>{agent.name} · {agent.id}</option>)}</UiSelect></label>
      <label className="admin-field"><span>Sandbox 策略版本</span><UiSelect aria-label="Sandbox 策略版本" required value={policyId} onChange={event=>setPolicyId(event.target.value)}><option value="">请选择部署预置策略</option>{policies.data?.items.map(entry=><option key={`${entry.policy.id}@${entry.policy.version}`} value={`${entry.policy.id}@${entry.policy.version}`}>{entry.policy.id}@{entry.policy.version}</option>)}</UiSelect></label>
      <label className="admin-field"><span>Sandbox 任务期限（秒）</span><UiInput aria-label="Sandbox 任务期限（秒）" required type="number" min={10} max={300} value={seconds} onChange={event=>setSeconds(Number(event.target.value))}/></label>
      <label className="admin-field"><span>Sandbox Provider 绑定</span><UiSelect aria-label="Sandbox Provider 绑定" value={modelBindingId} onChange={event=>setModelBindingId(event.target.value)}><option value="">继承 Agent / 默认 Provider</option>{models.data?.items.filter(model=>model.enabled).map(model=><option key={model.id} value={model.id}>{model.name}{model.route&&model.model?` · ${model.route} / ${model.model}`:""}</option>)}</UiSelect></label>
      <label className="admin-field"><span>Sandbox 执行配置</span><UiSelect aria-label="Sandbox 执行配置" value={executionProfileId} onChange={event=>setExecutionProfileId(event.target.value)}><option value="">Agent 默认限额</option>{profiles.data?.items.filter(profile=>profile.enabled).map(profile=><option key={profile.id} value={profile.id}>{profile.name}</option>)}</UiSelect></label>
      <RetrievalProfileBinding api={api} value={retrievalProfile} onChange={setRetrievalProfile} prefix="Sandbox "/>
      <label className="admin-field"><span>Sandbox 输入 JSON Schema</span><UiTextarea aria-label="Sandbox 输入 JSON Schema" required rows={8} maxLength={16000} value={input} onChange={event=>setInput(event.target.value)}/></label>
      <label className="admin-field"><span>Sandbox 结果 JSON Schema</span><UiTextarea aria-label="Sandbox 结果 JSON Schema" required rows={8} maxLength={16000} value={result} onChange={event=>setResult(event.target.value)}/></label>
    </WorkspaceFieldGroup>
    <WorkspaceToolbar className="admin-row-actions">{agents.data?.nextCursor&&<UiButton intent="secondary" type="button" className="admin-button secondary" disabled={busy||uncertain||agents.busy} onClick={()=>void agents.loadMore()}>加载更多 Sandbox Agent</UiButton>}{models.data?.nextCursor&&<UiButton intent="secondary" type="button" className="admin-button secondary" disabled={busy||uncertain||models.busy} onClick={()=>void models.loadMore()}>加载更多 Sandbox Provider 绑定</UiButton>}{profiles.data?.nextCursor&&<UiButton intent="secondary" type="button" className="admin-button secondary" disabled={busy||uncertain||profiles.busy} onClick={()=>void profiles.loadMore()}>加载更多 Sandbox 执行配置</UiButton>}{policies.data?.nextCursor&&<UiButton intent="secondary" type="button" className="admin-button secondary" disabled={busy||uncertain||policies.busy} onClick={()=>void policies.loadMore()}>加载更多 Sandbox 策略</UiButton>}</WorkspaceToolbar>
    {policy&&<div><p>策略 {policy.policy.id}@{policy.policy.version} · 单次最多 {policy.policy.timeoutMs} 毫秒 · 输出最多 {policy.policy.maxOutputBytes} 字节</p><p className="admin-footnote">Python、无网络、非 root、只读根目录、无宿主挂载；128 MiB 内存、0.5 CPU、64 PID、16 MiB 临时目录。任务与工具总预算仍会进一步收紧单次执行时间。</p><details><summary>查看部署策略与冻结工具契约</summary><pre>{JSON.stringify(policy,null,2)}</pre></details></div>}
    {error&&<WorkspaceState role="alert">{error}</WorkspaceState>}{notice&&<WorkspaceState role="status">{notice}</WorkspaceState>}
    {uncertain&&<UiButton intent="secondary" type="button" className="admin-button secondary" onClick={()=>{setUncertain(false);setError("");setNotice("请依据已核对的发布记录编辑；相同能力版本不能覆盖。发布仍需再次点击确认。");}}>已核对发布记录，继续编辑</UiButton>}
    <UiButton intent="secondary" className="admin-button" disabled={blocked}>{busy?"正在发布 Sandbox 能力…":"发布 Sandbox 能力版本"}</UiButton>
  </WorkspaceForm>;
}
