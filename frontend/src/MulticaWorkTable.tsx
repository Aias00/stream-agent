import {UiButton,UiStatusBadge} from "./ui";
import {taskLifecycle} from "./task-lifecycle";
import {useMemo,useState} from "react";
import {getCoreRowModel,getSortedRowModel,useReactTable,type ColumnDef,type SortingState} from "@tanstack/react-table";
import {DataTable} from "../vendor/multica/packages/ui/components/ui/data-table";
import notice from "../vendor/multica/NOTICE?url";
import license from "../vendor/multica/LICENSE?url";
import {TaskStatusIcon} from "../vendor/multica/packages/views/issues/components/task-status-icon";
import logo from "../vendor/multica/docs/assets/logo-light.svg";
import "./multica-workbench.css";

export type WorkTableRow={id:string;goal:string;phase:string;phaseLabel:string;tenant:string;subject:string;createdAt:number};
/** Adapter only. Table rendering, resizing, selection and virtualization come from Multica. */
export function MulticaWorkTable({rows,selected,onSelect,showDate=true,emptyMessage="没有符合条件的工作项。"}:{rows:WorkTableRow[];selected:string;onSelect:(id:string)=>void;showDate?:boolean;emptyMessage?:string}){
 const [sorting,setSorting]=useState<SortingState>([]);
 const columns=useMemo<ColumnDef<WorkTableRow>[]>(()=>[
  {accessorKey:"goal",header:()=> <UiButton type="button" onClick={()=>setSorting(old=>[{id:"goal",desc:!old[0]?.desc}])}>事项 ↕</UiButton>,size:280,minSize:180,meta:{grow:true},cell:({row})=><UiButton type="button" intent="ghost" className="wb-multica-title" data-work-id={row.original.id} aria-pressed={row.original.id===selected} onClick={event=>{event.stopPropagation();onSelect(row.original.id);}}><span title={row.original.goal}>{row.original.goal.split(/[;\n]/)[0]}</span><small>{row.original.tenant||"无业务租户"} / {row.original.subject||"service"}</small></UiButton>},
  {accessorKey:"phaseLabel",header:"状态",size:110,minSize:85,cell:({row})=><UiStatusBadge status={row.original.phase} className={`wb-badge wb-${row.original.phase.toLowerCase()}`}><TaskStatusIcon status={taskLifecycle(row.original.phase).state.toLowerCase()}/>{row.original.phaseLabel}</UiStatusBadge>},
  {accessorKey:"createdAt",header:"创建时间",size:130,minSize:100,cell:({getValue})=>getValue<number>()?new Date(getValue<number>()).toLocaleDateString():"—"},
 ],[selected,onSelect]);
 const visibleColumns=useMemo(()=>showDate?columns:columns.filter(c=>!("accessorKey" in c)||c.accessorKey!=="createdAt"),[columns,showDate]);
 const table=useReactTable({data:rows,columns:visibleColumns,getRowId:row=>row.id,getCoreRowModel:getCoreRowModel(),getSortedRowModel:getSortedRowModel(),enableColumnResizing:true,columnResizeMode:"onChange",state:{sorting,rowSelection:selected?{[selected]:true}:{}},onSortingChange:setSorting});
 return <div className="wb-multica-list"><div className="multica-credit"><a href="https://github.com/multica-ai/multica" target="_blank" rel="noopener noreferrer"><img src={logo} alt="Multica"/></a><span>Multica · © 2025–2026 Index Labs (Hong Kong) Limited · Stream Agent 数据适配</span><a href={license} target="_blank" rel="noopener noreferrer">许可声明</a><a href={notice} target="_blank" rel="noopener noreferrer">NOTICE</a></div><div className="multica-table"><DataTable table={table} emptyMessage={emptyMessage} onRowClick={row=>onSelect(row.original.id)} virtualizeRows={rows.length>100} virtualRowHeight={70}/></div></div>;
}
