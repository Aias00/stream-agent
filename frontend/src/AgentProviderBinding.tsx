import {WorkspaceState} from './WorkspaceContent';
import {UiSelect,UiButton} from "./ui";
import {useCatalog} from "./admin-catalog";
import {adminError,type AdminApi} from "./admin-api";
type ProviderBinding={id:string;revision:number;name:string;enabled:boolean;providerId:string;model:string};
/** A reference selects both the deployed Provider and its model; credentials stay in the control plane. */
export function AgentProviderBinding({api,value,onChange}:{api:AdminApi;value:string|null|undefined;onChange:(id:string|null)=>void}){
 const catalog=useCatalog<ProviderBinding>(api,"/provider-bindings",entry=>entry.id);const items=catalog.data?.items||[];const missing=Boolean(value)&&!items.some(entry=>entry.id===value);const selected=items.find(entry=>entry.id===value);
 return <div><label className="admin-field"><span>模型来源</span><UiSelect value={value||""} onChange={event=>onChange(event.target.value||null)}><option value="">使用部署默认 Provider 和模型</option>{missing&&<option value={value!}>{value}（未加载或不可用）</option>}{items.map(entry=><option key={entry.id} value={entry.id} disabled={!entry.enabled&&entry.id!==value}>{entry.name} · {entry.providerId} / {entry.model}{entry.enabled?"":"（停用）"}</option>)}</UiSelect></label>
 {!value&&<p className="admin-footnote">继承平台默认 Provider 和模型</p>}
 {missing&&<p className="admin-footnote">当前绑定信息未加载或不可用，无法确认对应模型，请刷新后核对。</p>}
 {selected&&<p className="admin-footnote">当前选择：{selected.providerId} · 模型：{selected.model} · {selected.enabled?"绑定已启用":"绑定已停用"}</p>}
 <p className="admin-footnote">绑定包含 Provider 和模型，地址、凭据、协议由 Provider 的部署配置管理。未指定时使用默认 Provider 和模型。能力或会话的显式发布绑定优先；发布后冻结选择。规划器和协作成员分别使用各自 Agent 的配置。</p>
 {catalog.error!=null&&<WorkspaceState role="alert">{adminError(catalog.error)}</WorkspaceState>}{catalog.data?.nextCursor&&<UiButton intent="secondary" type="button" className="admin-button secondary" disabled={catalog.busy} onClick={()=>void catalog.loadMore()}>加载更多 Provider 绑定</UiButton>}<UiButton intent="secondary" type="button" className="admin-button secondary" disabled={catalog.busy} onClick={catalog.reload}>刷新 Provider 绑定</UiButton></div>;
}
