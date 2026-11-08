import {useCatalog} from "./admin-catalog";
import {adminError,type AdminApi} from "./admin-api";
type ModelBinding={id:string;revision:number;name:string;enabled:boolean;route:string;model:string};
/** Only a reference is stored on the Agent; deployment addresses and credentials are never accepted. */
export function AgentModelBinding({api,value,onChange}:{api:AdminApi;value:string|null|undefined;onChange:(id:string|null)=>void}){
 const catalog=useCatalog<ModelBinding>(api,"/model-bindings",entry=>entry.id);const items=catalog.data?.items||[];const missing=Boolean(value)&&!items.some(entry=>entry.id===value);
 return <div><label className="admin-field"><span>Agent 专用模型</span><select value={value||""} onChange={event=>onChange(event.target.value||null)}><option value="">使用部署默认模型</option>{missing&&<option value={value!}>{value}（未加载或不可用）</option>}{items.map(entry=><option key={entry.id} value={entry.id} disabled={!entry.enabled&&entry.id!==value}>{entry.name} · {entry.model}{entry.enabled?"":"（停用）"}</option>)}</select></label>
 <p className="admin-footnote">未指定时使用部署默认模型。能力或会话发布时显式选择的模型优先；发布后冻结选择，修改 Agent 需发布新版本才影响应用任务。规划器和协作成员分别使用各自 Agent 的配置。</p>
 {catalog.error!=null&&<p role="alert">{adminError(catalog.error)}</p>}{catalog.data?.nextCursor&&<button type="button" className="admin-button secondary" disabled={catalog.busy} onClick={()=>void catalog.loadMore()}>加载更多模型绑定</button>}<button type="button" className="admin-button secondary" disabled={catalog.busy} onClick={catalog.reload}>刷新可用模型</button></div>;
}
