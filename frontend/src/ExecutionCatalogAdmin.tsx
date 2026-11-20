import {WorkspaceFieldGroup} from './WorkspaceContent';
import {WorkspaceForm, WorkspaceSection, WorkspaceState, WorkspaceToolbar} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {UiSelect,UiButton,UiInput} from "./ui";
import { useRef, useState, type FormEvent } from "react";
import { adminError, type AdminApi } from "./admin-api";
import { useResource } from "./admin-resource";
import { useCatalog } from "./admin-catalog";

type Binding={id:string;revision:number;name:string;enabled:boolean;route:string;model:string};
type Profile={id:string;revision:number;name:string;enabled:boolean;maxTaskSeconds:number;generationSeconds:number;firstResponseSeconds:number;idleSeconds:number;maxInputTokens:number;maxOutputTokens:number;maxRunTokens:number};
const initialBinding:Binding={id:"",revision:0,name:"",enabled:true,route:"default",model:""};
const initialProfile:Profile={id:"",revision:0,name:"",enabled:true,maxTaskSeconds:120,generationSeconds:90,firstResponseSeconds:60,idleSeconds:15,maxInputTokens:16000,maxOutputTokens:2048,maxRunTokens:64000};
const root="/integrations";

export function ExecutionCatalogAdmin({api}:{api:AdminApi}) {
  const bindings=useCatalog<Binding>(api,`${root}/model-bindings`,binding=>binding.id);
  const profiles=useCatalog<Profile>(api,`${root}/execution-profiles`,profile=>profile.id);
  const routes=useResource<{items:string[]}>(api,`${root}/model-routes`);
  const [binding,setBinding]=useState<Binding>(initialBinding),[profile,setProfile]=useState<Profile>(initialProfile);
  const [bindingBusy,setBindingBusy]=useState(false),[profileBusy,setProfileBusy]=useState(false);
  const [bindingError,setBindingError]=useState(""),[profileError,setProfileError]=useState("");
  // A completed request may refresh its list, but only its original draft.
  const bindingRevision=useRef(0),profileRevision=useRef(0);
  function selectBinding(value:Binding){bindingRevision.current++;setBinding(value);setBindingBusy(false);setBindingError("");}
  function selectProfile(value:Profile){profileRevision.current++;setProfile({...value,firstResponseSeconds:value.firstResponseSeconds??value.idleSeconds});setProfileBusy(false);setProfileError("");}
  const routeIds=routes.data?.items||["default"];
  const routeUnavailable=!routeIds.includes(binding.route);
  const bindingRouteBlocked=binding.enabled&&(routes.busy||routes.error!=null||routeUnavailable);
  async function save(e:FormEvent,kind:"model-bindings"|"execution-profiles") {
    e.preventDefault();const isBinding=kind==="model-bindings";
    if(isBinding?(bindingBusy||bindingRouteBlocked):profileBusy)return;
    const selection=isBinding?bindingRevision:profileRevision,revision=selection.current;
    const setBusy=isBinding?setBindingBusy:setProfileBusy,setError=isBinding?setBindingError:setProfileError;
    setBusy(true);setError("");
    try{
      if(isBinding){const saved=await api<Binding>(`${root}/${kind}/${encodeURIComponent(binding.id)}`,{method:"PUT",body:JSON.stringify(binding)});if(selection.current===revision)setBinding(saved);bindings.reload();}
      else{const saved=await api<Profile>(`${root}/${kind}/${encodeURIComponent(profile.id)}`,{method:"PUT",body:JSON.stringify(profile)});if(selection.current===revision)setProfile(saved);profiles.reload();}
    }catch(reason){if(selection.current===revision)setError(adminError(reason));}finally{if(selection.current===revision)setBusy(false);}
  }
  const loadError=bindings.error||profiles.error||routes.error;
  return <WorkspaceSection id="integration-catalog" className="admin-card" title={<> Provider 与执行配置 </>}><p className="admin-footnote">能力发布时冻结配置；修改后发布新能力版本生效。停用会阻止引用该配置的能力继续执行。Provider 由部署方预置，包含地址、凭据和协议；此处将 Provider 与模型组合为绑定。</p>
    {loadError!=null&&<div><WorkspaceState role="alert">{adminError(loadError)}</WorkspaceState><UiButton intent="secondary" type="button" className="admin-button secondary" onClick={()=>{bindings.reload();profiles.reload();routes.reload();}}>重新加载 Provider 与执行配置</UiButton></div>}
    <WorkspacePageHeader compact level={3} title={<> Provider 与模型绑定 </>}/><WorkspaceToolbar className="admin-row-actions"><UiButton intent="secondary" type="button" className="admin-button secondary" onClick={()=>selectBinding({...initialBinding})}>新建 Provider 绑定</UiButton>{bindings.data?.items.map(b=><UiButton intent="secondary" type="button" className="admin-button secondary" key={b.id} onClick={()=>selectBinding(b)}>{b.name} · {b.enabled?"启用":"停用"}</UiButton>)}</WorkspaceToolbar>
    {bindings.data?.nextCursor&&<UiButton intent="secondary" type="button" className="admin-button secondary" disabled={bindings.busy} onClick={()=>void bindings.loadMore()}>加载更多 Provider 绑定</UiButton>}
    <WorkspaceForm onSubmit={e=>void save(e,"model-bindings")}><WorkspaceFieldGroup className="admin-field-grid" disabled={bindingBusy}>
      <label className="admin-field"><span>绑定 ID</span><UiInput required maxLength={64} pattern="[A-Za-z0-9_-]+" readOnly={binding.revision>0} value={binding.id} onChange={e=>setBinding({...binding,id:e.target.value})}/></label>
      <label className="admin-field"><span>名称</span><UiInput required maxLength={100} value={binding.name} onChange={e=>setBinding({...binding,name:e.target.value})}/></label>
      <label className="admin-field"><span>Provider（部署接入）</span><UiSelect value={binding.route} onChange={e=>setBinding({...binding,route:e.target.value})}>{routeUnavailable&&<option value={binding.route} disabled>{binding.route}（不可用）</option>}{routeIds.map(id=><option key={id}>{id}</option>)}</UiSelect></label>
      <label className="admin-field"><span>模型名称或路由分组</span><UiInput required maxLength={200} value={binding.model} onChange={e=>setBinding({...binding,model:e.target.value})}/></label>
      <label className="admin-field"><span>允许执行</span><UiInput type="checkbox" checked={binding.enabled} onChange={e=>setBinding({...binding,enabled:e.target.checked})}/></label>
    </WorkspaceFieldGroup>{bindingError&&<WorkspaceState role="alert">{bindingError}</WorkspaceState>}{routeUnavailable&&<p className="admin-footnote">当前 Provider 不可用，请选择可用 Provider后启用，或关闭“允许执行”以停用绑定。</p>}<UiButton intent="secondary" className="admin-button" disabled={bindingBusy||bindingRouteBlocked}>保存 Provider 绑定</UiButton></WorkspaceForm>
    <WorkspacePageHeader compact level={3} title={<> 执行配置 </>}/><WorkspaceToolbar className="admin-row-actions"><UiButton intent="secondary" type="button" className="admin-button secondary" onClick={()=>selectProfile({...initialProfile})}>新建执行配置</UiButton>{profiles.data?.items.map(p=><UiButton intent="secondary" type="button" className="admin-button secondary" key={p.id} onClick={()=>selectProfile(p)}>{p.name} · {p.enabled?"启用":"停用"}</UiButton>)}</WorkspaceToolbar>
    {profiles.data?.nextCursor&&<UiButton intent="secondary" type="button" className="admin-button secondary" disabled={profiles.busy} onClick={()=>void profiles.loadMore()}>加载更多执行配置</UiButton>}
    <WorkspaceForm onSubmit={e=>void save(e,"execution-profiles")}><WorkspaceFieldGroup className="admin-field-grid" disabled={profileBusy}>
      <label className="admin-field"><span>配置 ID</span><UiInput required maxLength={64} pattern="[A-Za-z0-9_-]+" readOnly={profile.revision>0} value={profile.id} onChange={e=>setProfile({...profile,id:e.target.value})}/></label>
      <label className="admin-field"><span>名称</span><UiInput required maxLength={100} value={profile.name} onChange={e=>setProfile({...profile,name:e.target.value})}/></label>
      {([['maxTaskSeconds','任务最长秒数',10,3600],['generationSeconds','生成最长秒数',1,profile.maxTaskSeconds],['firstResponseSeconds','首响应最长秒数',1,profile.generationSeconds],['idleSeconds','流式空闲秒数',1,Math.min(60,profile.generationSeconds)],['maxInputTokens','输入 Token 上限',64,1000000],['maxOutputTokens','输出 Token 上限',1,128000],['maxRunTokens','任务 Token 上限',1,10000000]] as const).map(([key,label,min,max])=><label className="admin-field" key={key}><span>{label}</span><UiInput type="number" required min={min} max={max} value={profile[key]} onChange={e=>setProfile({...profile,[key]:Number(e.target.value)})}/></label>)}
      <label className="admin-field"><span>允许执行</span><UiInput type="checkbox" checked={profile.enabled} onChange={e=>setProfile({...profile,enabled:e.target.checked})}/></label>
    </WorkspaceFieldGroup><p className="admin-footnote">首响应等待第一个模型流事件（包括心跳），不等同于首段文字；空闲限制后续事件之间的间隔。两者均受生成和任务总时限约束。</p>{profileError&&<WorkspaceState role="alert">{profileError}</WorkspaceState>}<UiButton intent="secondary" className="admin-button" disabled={profileBusy}>保存执行配置</UiButton></WorkspaceForm>
  </WorkspaceSection>;
}
