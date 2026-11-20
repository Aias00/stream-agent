import {Table,Tooltip,Typography} from '@arco-design/web-react';
import {UiButton,UiStatusBadge} from './ui';
export type WorkTableRow={id:string;goal:string;phase:string;phaseLabel:string;tenant:string;subject:string;createdAt:number};
/** The data contract remains stable; the production table now uses Arco. */
export function MulticaWorkTable({rows,selected,onSelect,showDate=true,emptyMessage='没有符合条件的工作项。'}:{rows:WorkTableRow[];selected:string;onSelect:(id:string)=>void;showDate?:boolean;emptyMessage?:string}){
 return <Table<WorkTableRow> rowKey="id" size="small" data={rows} tableLayoutFixed scroll={{x:560}} pagination={rows.length>20?{pageSize:20,sizeCanChange:true}:false} noDataElement={emptyMessage} rowClassName={row=>row.id===selected?'arco-table-tr-checked':''} onRow={row=>({onClick:()=>onSelect(row.id)})} columns={[
 {title:'事项',dataIndex:'goal',width:280,sorter:(a,b)=>a.goal.localeCompare(b.goal),render:(_,row)=><Tooltip content={row.goal} trigger={['hover','focus']}><div><UiButton intent="ghost" type="button" className="work-title" data-work-id={row.id} aria-pressed={row.id===selected} onClick={event=>{event.stopPropagation();onSelect(row.id);}}>{row.goal.split(/[;\n]/)[0]}</UiButton><Typography.Text type="secondary">{row.tenant||'无业务租户'} / {row.subject||'service'}</Typography.Text></div></Tooltip>},
 {title:'状态',dataIndex:'phaseLabel',width:110,render:(_,row)=><UiStatusBadge status={row.phase}>{row.phaseLabel}</UiStatusBadge>},
 ...(showDate?[{title:'创建时间',dataIndex:'createdAt',width:140,sorter:(a:WorkTableRow,b:WorkTableRow)=>a.createdAt-b.createdAt,render:(value:number)=>value?new Date(value).toLocaleDateString():'—'}]:[]) ]}/>;
}
