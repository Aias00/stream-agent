import {forwardRef, type ComponentPropsWithoutRef, type ReactNode} from 'react';
import {UiButton} from './ui';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import './workspace-content.css';

const classes=(base:string,extra?:string)=>`${base}${extra?' '+extra:''}`;
/** Content primitives retain native elements, handlers, validation and refs. No data fetching. */
export function WorkspacePage({className,...props}:ComponentPropsWithoutRef<'div'>){
 return <div {...props} className={classes('workspace-page',className)}/>;
}
export const WorkspaceSection=forwardRef<HTMLElement,Omit<ComponentPropsWithoutRef<'section'>,'title'>&{title?:ReactNode;description?:ReactNode}>(function WorkspaceSection({className,title,description,children,...props},ref){
 return <section {...props} ref={ref} className={classes('workspace-section',className)}>{title&&<WorkspacePageHeader title={title} description={description} compact/>}{children}</section>;
});
export const WorkspaceToolbar=forwardRef<HTMLDivElement,ComponentPropsWithoutRef<'div'>>(function WorkspaceToolbar({className,...props},ref){
 return <div {...props} ref={ref} className={classes('workspace-toolbar',className)}/>;
});
export const WorkspaceForm=forwardRef<HTMLFormElement,ComponentPropsWithoutRef<'form'>>(function WorkspaceForm({className,...props},ref){
 return <form {...props} ref={ref} className={classes('workspace-form',className)}/>;
});
export const WorkspaceDialog=forwardRef<HTMLDialogElement,ComponentPropsWithoutRef<'dialog'>>(function WorkspaceDialog({className,...props},ref){
 return <dialog {...props} ref={ref} className={classes('workspace-dialog',className)}/>;
});
export function WorkspaceTable({className,...props}:ComponentPropsWithoutRef<'table'>){
 return <div className="workspace-table-scroll" tabIndex={0} role="region" aria-label={props['aria-label']||'数据表格'}><table {...props} className={classes('workspace-table',className)}/></div>;
}
export const WorkspaceDetail=forwardRef<HTMLElement,ComponentPropsWithoutRef<'section'>>(function WorkspaceDetail({className,...props},ref){
 return <section {...props} ref={ref} className={classes('workspace-detail',className)}/>;
});
export function WorkspaceList({ordered=false,className,...props}:ComponentPropsWithoutRef<'ol'>&{ordered?:boolean}){
 return ordered?<ol {...props} className={classes('workspace-list',className)}/>:<ul {...props} className={classes('workspace-list',className)}/>;
}
/** Inline asynchronous feedback keeps the original live-region semantics. */
export function WorkspaceState({className,role,...props}:ComponentPropsWithoutRef<'p'>){
 return <p {...props} role={role} className={classes('workspace-state',className)} data-tone={role==='alert'?'error':'neutral'}/>;
}
/** In-page navigation for long configuration screens; no adapter mounting or writes. */
export function WorkspaceOutline({label,items}:{label:string;items:{id:string;label:string}[]}){
 return <nav className="workspace-outline" aria-label={label}>{items.map(item=><a key={item.id} href={'#'+item.id}>{item.label}</a>)}</nav>;
}
export function WorkspaceRecord({className,...props}:ComponentPropsWithoutRef<'article'>){
 return <article {...props} className={classes('workspace-record',className)}/>;
}
export const WorkspaceFieldGroup=forwardRef<HTMLFieldSetElement,ComponentPropsWithoutRef<'fieldset'>>(function WorkspaceFieldGroup({className,...props},ref){
 return <fieldset {...props} ref={ref} className={classes('workspace-field-group',className)}/>;
});

/** Button navigation preserves existing selection/authorization logic and keyboard reachability. */
export function WorkspaceSectionNav({label,value,items,onChange}:{label:string;value:string|undefined;items:{id:string;name:string}[];onChange:(id:string)=>void}){
 return <nav className="workspace-section-nav" aria-label={label}>{items.map(item=><UiButton key={item.id} type="button" intent="ghost" aria-pressed={item.id===value} onClick={()=>onChange(item.id)}>{item.name}</UiButton>)}</nav>;
}
