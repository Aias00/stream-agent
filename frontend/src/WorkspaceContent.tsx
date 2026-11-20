import './generated/arco-workspace.css';
import {Alert,Card,Empty,Form,Modal,Skeleton,Table,Menu,Tooltip} from '@arco-design/web-react';
import {Children,Fragment,isValidElement,useImperativeHandle,useState,useRef,useEffect,forwardRef, type ComponentPropsWithoutRef, type ReactNode} from 'react';
import {UiButton} from './ui';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import './workspace-content.css';

const classes=(base:string,extra?:string)=>`${base}${extra?' '+extra:''}`;
/** Content primitives retain native elements, handlers, validation and refs. No data fetching. */
export function WorkspacePage({className,...props}:ComponentPropsWithoutRef<'div'>){
 return <div {...props} className={classes('workspace-page',className)}/>;
}
export const WorkspaceSection=forwardRef<HTMLElement,Omit<ComponentPropsWithoutRef<'section'>,'title'>&{title?:ReactNode;description?:ReactNode}>(function WorkspaceSection({className,title,description,children,...props},ref){
 return <section {...props} ref={ref} className={classes('workspace-section',className)}><Card bordered={false}>{title&&<WorkspacePageHeader title={title} description={description} compact/>}{children}</Card></section>;
});
export const WorkspaceToolbar=forwardRef<HTMLDivElement,ComponentPropsWithoutRef<'div'>>(function WorkspaceToolbar({className,...props},ref){
 return <div {...props} ref={ref} className={classes('workspace-toolbar',className)}/>;
});
export {WorkspaceForm} from './WorkspaceForm';
export type WorkspaceDialogHandle={showModal:()=>void;close:()=>void};
type DialogProps=Omit<ComponentPropsWithoutRef<'dialog'>,'onCancel'|'onKeyDown'>&{onCancel?:(e:{preventDefault:()=>void})=>void};
export const WorkspaceDialog=forwardRef<WorkspaceDialogHandle,DialogProps>(function WorkspaceDialog({className,children,onCancel,onClose,open=true,...props},ref){
 const [visible,setVisible]=useState(open);const restoreTarget=useRef<HTMLElement|null>(typeof document==='undefined'?null:document.activeElement as HTMLElement);
 useEffect(()=>{if(!visible)return;return()=>{const target=restoreTarget.current;requestAnimationFrame(()=>{if(target?.isConnected)target.focus({preventScroll:true});});};},[visible]);
 useImperativeHandle(ref,()=>({showModal:()=>setVisible(true),close:()=>setVisible(false)}),[]);
 return <Modal visible={visible} title={props['aria-label']} className={classes('workspace-dialog',className)} footer={null} style={{width:'min(900px,calc(100vw - 32px))'}} maskClosable={false} escToExit autoFocus focusLock onCancel={()=>{if(onCancel)onCancel({preventDefault(){}});else setVisible(false);}}>{children}</Modal>;
});
type NodeProps={children?:ReactNode;colSpan?:number;rowSpan?:number};
function nodes(children:ReactNode):React.ReactElement<NodeProps>[] {return Children.toArray(children).flatMap(child=>!isValidElement<NodeProps>(child)?[]:child.type===Fragment?nodes(child.props.children):[child]);}
/** Declarative table data is retained while Arco owns table rendering and keyboard controls. */
export function WorkspaceTable({className,children,actionColumn,...props}:ComponentPropsWithoutRef<'table'>&{actionColumn?:number}){
 const sections=nodes(children),head=sections.find(n=>n.type==='thead'),body=sections.find(n=>n.type==='tbody');
 const headers=nodes(nodes(head?.props.children)[0]?.props.children);
 const rows=nodes(body?.props.children).map((row,index)=>({key:String(row.key??index),cells:nodes(row.props.children)}));
 return <Table<(typeof rows)[number]> className={classes('workspace-table',className)} aria-label={props['aria-label']||'数据表格'} size="small" tableLayoutFixed scroll={{x:640}} pagination={false} data={rows} rowKey="key" columns={headers.map((h,index)=>({title:h.props.children,key:String(index),...(actionColumn===index?{fixed:'right' as const,width:100}:{}),render:(_,row)=>({children:typeof row.cells[index]?.props.children==='string'?<Tooltip content={row.cells[index]?.props.children}><span className="record-ellipsis">{row.cells[index]?.props.children}</span></Tooltip>:row.cells[index]?.props.children,props:{colSpan:row.cells[index]?.props.colSpan,rowSpan:row.cells[index]?.props.rowSpan}})}))}/>;
}
export const WorkspaceDetail=forwardRef<HTMLElement,ComponentPropsWithoutRef<'section'>>(function WorkspaceDetail({className,...props},ref){
 return <section {...props} ref={ref} className={classes('workspace-detail',className)}/>;
});
export function WorkspaceList({ordered=false,className,...props}:ComponentPropsWithoutRef<'ol'>&{ordered?:boolean}){
 return ordered?<ol {...props} className={classes('workspace-list',className)}/>:<ul {...props} className={classes('workspace-list',className)}/>;
}
/** Inline asynchronous feedback keeps the original live-region semantics. */
export {WorkspaceState} from './WorkspaceState';
/** In-page navigation for long configuration screens; no adapter mounting or writes. */
export function WorkspaceOutline({label,items}:{label:string;items:{id:string;label:string}[]}){
 return <nav className="workspace-outline" aria-label={label}>{items.map(item=><a key={item.id} href={'#'+item.id}>{item.label}</a>)}</nav>;
}
export function WorkspaceRecord({className,...props}:ComponentPropsWithoutRef<'article'>){
 return <article {...props} className={classes('workspace-record',className)}/>;
}
export {WorkspaceFieldGroup} from './WorkspaceForm';
/** Button navigation preserves existing selection/authorization logic and keyboard reachability. */
export function WorkspaceSectionNav({label,value,items,onChange}:{label:string;value:string|undefined;items:{id:string;name:string}[];onChange:(id:string)=>void}){
 return <nav className="workspace-section-nav" aria-label={label}>{items.map(item=><UiButton key={item.id} type="button" intent="ghost" aria-pressed={item.id===value} onClick={()=>onChange(item.id)}>{item.name}</UiButton>)}</nav>;
}
