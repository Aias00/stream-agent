import {WorkspaceFieldGroup} from './WorkspaceContent';
import {WorkspaceForm, WorkspaceList, WorkspaceSection, WorkspaceState, WorkspaceToolbar} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {UiSelect,UiButton,UiInput,UiTextarea} from "./ui";
import { useState, type FormEvent } from "react";
import { adminError, tenantPath, type AdminApi, type AgentConfiguration, type OrganizationRole } from "./admin-api";
import { useResource } from "./admin-resource";

type ReaderRole = Pick<OrganizationRole,"id"|"name"|"enabled">;
type AgentOption = Pick<AgentConfiguration,"id"|"name">;
type Library = { id: string; revision: number; name: string; enabled: boolean; readUsers: string[]; readRoles: string[]; allowedAgents: string[]; updatedAt: number };
type Document = { document_id: string; title: string; source: string; created_at: number };
const empty: Library = { id: "", revision: 0, name: "", enabled: true, readUsers: [], readRoles: [], allowedAgents: [], updatedAt: 0 };
const toggle = (values: string[], id: string, checked: boolean) => checked ? [...new Set([...values,id])] : values.filter(value => value !== id);

export function SharedKnowledgeAdmin({ api, tenant, enabled, delegated=false }: { api: AdminApi; tenant: string; enabled: boolean; delegated?: boolean }) {
  const path = delegated ? "/knowledge" : `${tenantPath(tenant)}/knowledge`;
  const libraries = useResource<{ items: Library[] }>(api,path);
  const roles = useResource<{ items: ReaderRole[] }>(api,delegated?"/knowledge/reader-roles":`${tenantPath(tenant)}/roles`);
  const agents = useResource<{ items: AgentOption[] }>(api,delegated?"/knowledge/agents":"/agents");
  const [selected,setSelected] = useState("");
  const [busy,setBusy] = useState(false);
  const error = libraries.error || roles.error || agents.error;
  return <WorkspaceSection className="admin-card" aria-label="共享知识库">
    <div className="admin-card-heading"><WorkspacePageHeader compact level={2} title={<> 共享知识库 </>}/></div>
    <p className="admin-footnote">租户内共享，成员或角色命中其一即可读取，同时需要知识读取权限和允许的 Agent。未授予任何读者时无人可读。更改知识或授权会取消已使用该库的会话任务，并要求重新连接；撤权后这些会话暂停访问，可新建会话继续。</p>
    {delegated && <p className="admin-footnote">此处仅列出允许 Agent 全部位于委派范围内的知识库。知识管理授权允许维护这些库的内容与读者，不会授予普通聊天检索权限。</p>}
    {!enabled && <p>启用认证、组织和成员校验后，才可维护共享知识库。</p>}
    {error ? <WorkspaceState role="alert">{adminError(error)}</WorkspaceState> : libraries.busy || roles.busy || agents.busy ? <WorkspaceState role="status" kind="loading">正在加载共享知识库…</WorkspaceState> : <>
      <WorkspaceToolbar className="admin-row-actions"><label>选择知识库 <UiSelect aria-label="选择知识库" value={selected} disabled={busy} onChange={e=>setSelected(e.target.value)}><option value="">新建知识库</option>{libraries.data?.items.map(l=><option key={l.id} value={l.id}>{l.name} · {l.id}</option>)}</UiSelect></label></WorkspaceToolbar>
      <LibraryEditor key={`${tenant}:${selected}`} api={api} path={path} initial={libraries.data?.items.find(l=>l.id===selected)||empty} roles={roles.data?.items||[]} agents={agents.data?.items||[]} enabled={enabled} onBusy={setBusy} onSaved={id=>{setSelected(id);libraries.reload();}} />
    </>}
    <UiButton intent="secondary" type="button" className="admin-button secondary" disabled={busy} onClick={()=>{libraries.reload();roles.reload();agents.reload();}}>重新加载知识库</UiButton>
  </WorkspaceSection>;
}

function LibraryEditor({ api,path,initial,roles,agents,enabled,onBusy,onSaved }: { api: AdminApi;path: string;initial: Library;roles: ReaderRole[];agents: AgentOption[];enabled: boolean;onBusy: (value:boolean)=>void;onSaved: (id:string)=>void }) {
  const [draft,setDraft]=useState(initial);
  const [users,setUsers]=useState(initial.readUsers.join(", "));
  const [title,setTitle]=useState(""),[source,setSource]=useState(""),[content,setContent]=useState("");
  const [busy,setBusy]=useState(false),[error,setError]=useState<unknown>(null);
  const documents=useResource<{items:Document[]}>(api,initial.revision>0?`${path}/${encodeURIComponent(initial.id)}/documents`:null);
  async function mutate(work:()=>Promise<unknown>) {
    if(busy)return;setBusy(true);onBusy(true);setError(null);
    try{await work();onSaved(draft.id);}catch(reason){setError(reason);}finally{setBusy(false);onBusy(false);}
  }
  function save(event:FormEvent){event.preventDefault();void mutate(()=>api(`${path}/${encodeURIComponent(draft.id)}`,{method:"PUT",body:JSON.stringify({...draft,readUsers:[...new Set(users.split(/[,，\s]+/).filter(Boolean))]})}));}
  function ingest(event:FormEvent){event.preventDefault();void mutate(()=>api(`${path}/${encodeURIComponent(initial.id)}/documents`,{method:"POST",body:JSON.stringify({revision:initial.revision,title,source,content})}));}
  return <>
    <WorkspaceForm onSubmit={save}>
      <WorkspaceFieldGroup className="admin-field-grid" disabled={!enabled||busy}>
        <legend>知识库策略</legend>
        <label className="admin-field"><span>知识库 ID</span><UiInput name="libraryId" required maxLength={128} pattern="[A-Za-z0-9_.:@-]{1,128}" readOnly={initial.revision>0} value={draft.id} onChange={e=>setDraft({...draft,id:e.target.value})}/></label>
        <label className="admin-field"><span>知识库名称</span><UiInput name="libraryName" required maxLength={256} value={draft.name} onChange={e=>setDraft({...draft,name:e.target.value})}/></label>
        <label><UiInput name="libraryEnabled" type="checkbox" checked={draft.enabled} onChange={e=>setDraft({...draft,enabled:e.target.checked})}/>知识库可用</label>
        <label className="admin-field"><span>读者用户 ID（逗号分隔）</span><UiTextarea name="libraryReaders" maxLength={13000} value={users} onChange={e=>setUsers(e.target.value)}/></label>
      </WorkspaceFieldGroup>
      <WorkspaceFieldGroup disabled={!enabled||busy}><legend>读者角色</legend><div className="admin-field-grid">{roles.map(r=><label key={r.id}><UiInput type="checkbox" aria-label={`知识库读者角色 ${r.id}`} checked={draft.readRoles.includes(r.id)} onChange={e=>setDraft({...draft,readRoles:toggle(draft.readRoles,r.id,e.target.checked)})}/>{r.name}{!r.enabled&&"（已停用）"}</label>)}</div></WorkspaceFieldGroup>
      <WorkspaceFieldGroup disabled={!enabled||busy}><legend>知识库允许的 Agent（至少一个）</legend><div className="admin-field-grid">{agents.map(a=><label key={a.id}><UiInput type="checkbox" aria-label={`知识库 Agent ${a.id}`} checked={draft.allowedAgents.includes(a.id)} onChange={e=>setDraft({...draft,allowedAgents:toggle(draft.allowedAgents,a.id,e.target.checked)})}/>{a.name}</label>)}</div></WorkspaceFieldGroup>
      <UiButton intent="primary" className="admin-button primary" disabled={!enabled||busy||!draft.allowedAgents.length}>保存知识库</UiButton>
    </WorkspaceForm>
    {initial.revision>0&&<>
      <WorkspacePageHeader compact level={3} title={<> 共享文档 </>}/>
      {documents.busy?<WorkspaceState role="status" kind="loading">正在加载共享文档…</WorkspaceState>:documents.error?<WorkspaceState role="alert">{adminError(documents.error)}</WorkspaceState>:<WorkspaceList>{documents.data?.items.map(doc=><li key={doc.document_id}><span>{doc.title} · {doc.source}</span> <UiButton intent="secondary" type="button" className="admin-button secondary" aria-label={`删除共享文档 ${doc.title}`} disabled={!enabled||busy} onClick={()=>void mutate(()=>api(`${path}/${encodeURIComponent(initial.id)}/documents/${encodeURIComponent(doc.document_id)}?revision=${initial.revision}`,{method:"DELETE"}))}>删除</UiButton></li>)}</WorkspaceList>}
      <WorkspaceForm onSubmit={ingest}><WorkspaceFieldGroup className="admin-field-grid" disabled={!enabled||busy}><legend>新增共享文档</legend>
        <label className="admin-field"><span>共享文档标题</span><UiInput name="sharedDocumentTitle" required maxLength={256} value={title} onChange={e=>setTitle(e.target.value)}/></label>
        <label className="admin-field"><span>共享文档来源</span><UiInput name="sharedDocumentSource" maxLength={512} value={source} onChange={e=>setSource(e.target.value)}/></label>
        <label className="admin-field"><span>共享文档正文</span><UiTextarea name="sharedDocumentContent" required maxLength={64000} rows={8} value={content} onChange={e=>setContent(e.target.value)}/></label>
      </WorkspaceFieldGroup><UiButton intent="primary" className="admin-button primary" disabled={!enabled||busy}>添加共享文档</UiButton></WorkspaceForm>
    </>}
    {error!=null&&<WorkspaceState role="alert">{adminError(error)}。如策略已变化，请重新加载知识库后再操作。</WorkspaceState>}
  </>;
}
