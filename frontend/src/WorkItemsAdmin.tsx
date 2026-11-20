import {WorkspaceSection} from './WorkspaceContent';
import {UiButton} from "./ui";
import {useState} from "react";
import type {AdminApi} from "./admin-api";
import {WorkItemsBoard} from "./WorkBench";

/** Application configuration embeds the same scoped board used by execution monitoring. */
export function WorkItemsAdmin({api,clientId}:{api:AdminApi;clientId:string}){
 const [open,setOpen]=useState(false);
 return <WorkspaceSection className="admin-card" title={<> 持续工作与人工待办 </>}><p className="admin-footnote">查看当前应用的事项、执行记录、报告和待办。</p><UiButton intent="secondary" type="button" className="admin-button secondary" aria-expanded={open} onClick={()=>setOpen(value=>!value)}>{open?"收起持续工作":"查看持续工作"}</UiButton>{open&&<WorkItemsBoard key={clientId} api={api} client={clientId}/>}</WorkspaceSection>;
}
