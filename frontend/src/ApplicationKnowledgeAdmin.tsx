import {confirmAction} from './confirm-actions';
import {WorkspaceFieldGroup} from './WorkspaceContent';
import {WorkspaceForm, WorkspaceSection, WorkspaceState, WorkspaceToolbar} from './WorkspaceContent';
import {UiSelect,UiButton,UiInput,UiTextarea} from "./ui";
import {useRef,useState,type FormEvent} from "react";
import {adminError,type AdminApi} from "./admin-api";
import {useResource} from "./admin-resource";

type Library={id:string;revision:number;name:string;enabled:boolean;scope:string;allowedAgents:string[]};
type Profile={id:string;revision:number;clientId:string;libraries:string[];strategy:string;topK:number;maxCharacters:number;minScore:number;minCoverage:number;relativeScore:number;maxPerDocument:number};
type Document={document_id:string;title:string;deleted:boolean;library_revision:number;characters:number};
const initialLibrary={id:"",revision:0,name:"",enabled:true,scope:"APPLICATION",allowedAgents:[]};
export function ApplicationKnowledgeAdmin({api,clientId}:{api:AdminApi;clientId:string}) {
 const root=`/integrations/clients/${encodeURIComponent(clientId)}`;
 const libraries=useResource<{items:Library[]}>(api,`${root}/knowledge-bases`);
 const profiles=useResource<{items:{profile:Profile;enabled:boolean}[]}>(api,`${root}/retrieval-profiles`);
 const [draft,setDraft]=useState<Library>(initialLibrary),[agents,setAgents]=useState("");
 const [selected,setSelected]=useState(""),[tenant,setTenant]=useState(""),[subject,setSubject]=useState("");
 const [partition,setPartition]=useState<{library:string;tenant:string;subject:string}|null>(null);
 const [title,setTitle]=useState(""),[source,setSource]=useState(""),[text,setText]=useState("");
 const [profile,setProfile]=useState(JSON.stringify({id:"",revision:1,clientId,libraries:[],strategy:"bm25",topK:4,maxCharacters:4000,minScore:0,minCoverage:0,relativeScore:0,maxPerDocument:2},null,2));
 const [busy,setBusy]=useState(false),[error,setError]=useState(""),[notice,setNotice]=useState("");const pending=useRef(false);
 const library=libraries.data?.items.find(item=>item.id===selected);
 const documents=useResource<{items:Document[]}>(api,partition?`${root}/knowledge-bases/${encodeURIComponent(partition.library)}/documents?businessTenant=${encodeURIComponent(partition.tenant)}&businessSubject=${encodeURIComponent(partition.subject)}`:null);
 async function mutate(work:()=>Promise<unknown>,message:string){if(pending.current)return;pending.current=true;setBusy(true);setError("");setNotice("");try{await work();libraries.reload();profiles.reload();documents.reload();setNotice(message);}catch(reason){setError(adminError(reason)+" 请刷新记录核对结果后再操作；版本冲突时使用当前版本。");}finally{pending.current=false;setBusy(false);}}
 function choose(item:Library){setSelected(item.id);setTenant("");setSubject("");setPartition(null);setText("");setDraft(item);setAgents(item.allowedAgents.join(","));}
 function load(event:FormEvent){event.preventDefault();if(!library)return;setPartition({library:library.id,tenant:library.scope==="APPLICATION"?"":tenant,subject:library.scope==="SUBJECT"?subject:""});}
 async function saveLibrary(event:FormEvent){event.preventDefault();await mutate(async()=>{const saved=await api<Library>(`${root}/knowledge-bases/${encodeURIComponent(draft.id)}`,{method:"PUT",body:JSON.stringify({...draft,allowedAgents:agents.split(",").map(v=>v.trim()).filter(Boolean)})});setDraft(saved);},"知识库已保存。");}
 async function upload(event:FormEvent){event.preventDefault();if(!library||!partition)return;await mutate(async()=>{await api(`${root}/knowledge-bases/${encodeURIComponent(library.id)}/documents`,{method:"POST",body:JSON.stringify({expectedRevision:library.revision,document:{title,source,text,businessTenant:partition.tenant,businessSubject:partition.subject}})});setText("");},"资料已导入。");}
 return <WorkspaceSection className="admin-card" title={<> 应用知识库与检索策略 · {clientId} </>}>
 <p className="admin-footnote">先建库并导入资料，再发布检索策略，在能力发布表单绑定应用、策略 ID 和版本。资料使用 BM25 词法检索。</p>
 <UiButton intent="secondary" className="admin-button secondary" disabled={busy} onClick={async ()=>{libraries.reload();profiles.reload();documents.reload();}}>刷新知识配置</UiButton>
 {[libraries.error,profiles.error,documents.error].filter(v=>v!=null).map((value,index)=><WorkspaceState role="alert" key={index}>{adminError(value)}</WorkspaceState>)}
 {error&&<WorkspaceState role="alert">{error}</WorkspaceState>}{notice&&<WorkspaceState role="status">{notice}</WorkspaceState>}
 <WorkspaceFieldGroup disabled={busy}><legend>知识库</legend><WorkspaceToolbar className="admin-row-actions">{libraries.data?.items.map(item=><UiButton intent="secondary" type="button" className="admin-button secondary" key={item.id} onClick={()=>choose(item)}>{item.name} · {item.scope} · v{item.revision} · {item.enabled?"启用":"停用"}</UiButton>)}<UiButton intent="secondary" type="button" className="admin-button secondary" onClick={async ()=>{setDraft(initialLibrary);setAgents("");setSelected("");setPartition(null);}}>新建知识库</UiButton></WorkspaceToolbar>
 <WorkspaceForm onSubmit={saveLibrary}><div className="admin-field-grid">
 <label className="admin-field">知识库 ID<UiInput required pattern="[a-z][a-z0-9_-]*" maxLength={64} readOnly={draft.revision>0} value={draft.id} onChange={e=>setDraft({...draft,id:e.target.value})}/></label>
 <label className="admin-field">知识库名称<UiInput required maxLength={200} value={draft.name} onChange={e=>setDraft({...draft,name:e.target.value})}/></label>
 <label className="admin-field">资料范围<UiSelect disabled={draft.revision>0} value={draft.scope} onChange={e=>setDraft({...draft,scope:e.target.value})}><option value="APPLICATION">应用共享</option><option value="TENANT">业务租户</option><option value="SUBJECT">用户私有</option></UiSelect></label>
 <label className="admin-field">允许的 Agent ID（逗号分隔）<UiInput required value={agents} onChange={e=>setAgents(e.target.value)}/></label>
 <label className="admin-field">启用知识库<UiInput type="checkbox" checked={draft.enabled} onChange={e=>setDraft({...draft,enabled:e.target.checked})}/></label></div>
 <p className="admin-muted">当前编辑版本：{draft.revision}。停用或收紧 Agent 授权会取消依赖的活动叶子任务。</p><UiButton intent="secondary" className="admin-button">保存知识库</UiButton></WorkspaceForm>
 </WorkspaceFieldGroup>
 {library&&<WorkspaceFieldGroup disabled={busy}><legend>资料 · {library.name}</legend><WorkspaceForm onSubmit={load}><div className="admin-field-grid">
 {library.scope!=="APPLICATION"&&<label className="admin-field">业务租户<UiInput required maxLength={128} value={tenant} onChange={e=>{setTenant(e.target.value);setPartition(null);}}/></label>}
 {library.scope==="SUBJECT"&&<label className="admin-field">业务用户<UiInput required maxLength={128} value={subject} onChange={e=>{setSubject(e.target.value);setPartition(null);}}/></label>}
 </div><UiButton intent="secondary" className="admin-button secondary">查看该范围资料</UiButton></WorkspaceForm>
 {partition&&<><p>当前资料范围：{partition.tenant||"应用共享"}{partition.subject?` / ${partition.subject}`:""}</p>
 {documents.data?.items.map(doc=><WorkspaceToolbar className="admin-row-actions" key={doc.document_id}><span>{doc.title} · {doc.characters} 字符 · {doc.deleted?"已删除":"保留正文"}</span><UiButton intent="secondary" className="admin-button secondary" disabled={doc.deleted||documents.busy} onClick={async ()=>{if(await confirmAction("删除资料并取消该范围内依赖此库的活动叶子任务？"))void mutate(()=>api(`${root}/knowledge-bases/${encodeURIComponent(library.id)}/documents/${encodeURIComponent(doc.document_id)}?revision=${library.revision}`,{method:"DELETE"}),"资料已删除，历史完成结果保留。");}}>删除资料</UiButton></WorkspaceToolbar>)}
 <WorkspaceForm onSubmit={upload}><label className="admin-field">资料标题<UiInput required maxLength={256} value={title} onChange={e=>setTitle(e.target.value)}/></label><label className="admin-field">来源标签<UiInput maxLength={512} value={source} onChange={e=>setSource(e.target.value)}/></label><label className="admin-field">文本或 Markdown 正文<UiTextarea required rows={8} value={text} onChange={e=>setText(e.target.value)}/></label><p className="admin-muted">最多 64000 个字符、256 KiB。来源不会自动下载；相同资料重试去重，修改需导入新文档。</p><UiButton intent="secondary" className="admin-button" disabled={libraries.busy}>导入资料</UiButton></WorkspaceForm></>}
 </WorkspaceFieldGroup>}
 <WorkspaceFieldGroup disabled={busy}><legend>不可变检索策略</legend>{profiles.data?.items.map(entry=><div key={`${entry.profile.id}@${entry.profile.revision}`}><WorkspaceToolbar className="admin-row-actions"><code>{entry.profile.id}@{entry.profile.revision}</code><span>{entry.profile.libraries.join(", ")}</span><UiButton intent="secondary" className="admin-button secondary" onClick={async ()=>{if(entry.enabled&&!await confirmAction("停用策略会取消依赖的活动叶子任务，是否继续？"))return;void mutate(()=>api(`${root}/retrieval-profiles/${encodeURIComponent(entry.profile.id)}/versions/${entry.profile.revision}`,{method:"PUT",body:JSON.stringify({enabled:!entry.enabled})}),"策略状态已更新。");}}>{entry.enabled?"停用策略":"启用策略"}</UiButton><UiButton intent="secondary" className="admin-button secondary" onClick={()=>setProfile(JSON.stringify({...entry.profile,revision:entry.profile.revision+1},null,2))}>复制为新版本</UiButton></WorkspaceToolbar></div>)}
 <WorkspaceForm onSubmit={e=>{e.preventDefault();let value:Profile;try{value=JSON.parse(profile);if(!value||value.clientId!==clientId)throw new Error("策略所属应用必须与当前应用一致。");}catch(reason){setError(reason instanceof SyntaxError?"检索策略必须是有效 JSON。":"策略所属应用必须与当前应用一致。");return;}void mutate(async()=>{await api(`${root}/retrieval-profiles`,{method:"POST",body:JSON.stringify(value)});},"检索策略已发布；请在能力发布表单绑定此版本。");}}><label className="admin-field">检索策略 JSON<UiTextarea aria-label="检索策略 JSON" required rows={12} value={profile} onChange={e=>setProfile(e.target.value)}/></label><p className="admin-muted">libraries 填上方知识库 ID；修改配置需新 revision。策略发布不会调用模型。</p><UiButton intent="secondary" className="admin-button">发布检索策略</UiButton></WorkspaceForm></WorkspaceFieldGroup>
 </WorkspaceSection>;
}
