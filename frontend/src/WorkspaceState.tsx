import type {ComponentPropsWithoutRef} from 'react';
import {Alert,Empty,Skeleton} from '@arco-design/web-react';
const classes=(base:string,extra?:string)=>`${base}${extra?' '+extra:''}`;
export function WorkspaceState({className,role,kind,...props}:ComponentPropsWithoutRef<'p'>&{kind?:'loading'|'empty'}){
 if(kind==='loading')return <div role={role||'status'} className={classes('workspace-state',className)}><Skeleton animation text={{rows:2}}/><span>{props.children}</span></div>;
 if(kind==='empty')return <Empty className={className} description={props.children}/>;
 return <Alert {...props} role={role} type={role==='alert'?'error':'info'} className={classes('workspace-state',className)} content={props.children} />;
}
