import {WorkspaceState} from './WorkspaceContent';
import {UiButton,UiInput} from "./ui";
import {useResource} from "./admin-resource";
import {adminError,type AdminApi,type AgentToolBinding} from "./admin-api";
type Entry={name:string;version:string;executor:string;available:boolean};
export function AgentToolsEditor({api,value,onChange,fallback}:{api:AdminApi;value:AgentToolBinding[];onChange:(value:AgentToolBinding[])=>void;fallback:string[]}){
 const catalog=useResource<{items:Entry[]}>(api,"/tools");
 const entries=catalog.data?.items??fallback.map(name=>({name,version:"1",executor:"MODEL",available:true}));
 const known=new Set(entries.map(e=>`${e.name}@${e.version}`));
 return <div>
  {Boolean(catalog.error)&&<WorkspaceState role="alert">工具目录读取失败：{adminError(catalog.error)}。已有工具引用保留。</WorkspaceState>}
  <div className="admin-tool-list">{entries.map(entry=>{
   const ref=`${entry.name}@${entry.version}`;
   return <label className="admin-check" key={ref}><UiInput type="checkbox" name="tools" value={ref} checked={value.some(b=>b.ref===ref)} onChange={e=>onChange(e.target.checked?[...value,{ref}]:value.filter(b=>b.ref!==ref))}/><span><strong>{ref}</strong><small>{entry.available?"已登记工具":"部署未启用"}</small></span></label>;
  })}</div>
  {value.filter(b=>!known.has(b.ref)).map(binding=><p key={binding.ref}>{binding.ref}（目录中不可用） <UiButton intent="secondary" type="button" onClick={()=>onChange(value.filter(b=>b.ref!==binding.ref))}>移除 {binding.ref}</UiButton></p>)}
  <p className="admin-footnote">绑定工具不授予资源访问权限。中台执行时还会检查 Agent 的 ACL 授权；工具引用随 Agent 一起保存。</p>
 </div>;
}
