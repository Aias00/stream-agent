import {Children,Fragment,forwardRef,isValidElement,useId,useImperativeHandle,useRef,type ComponentPropsWithoutRef,type ReactNode,type ChangeEvent,type MouseEvent as ReactMouseEvent,type ComponentProps} from 'react';
import {Tag} from '@arco-design/web-react';
import {taskLifecycle} from './task-lifecycle';
type StatusTone='neutral'|'running'|'waiting'|'success'|'blocked';
export function UiStatusBadge({status,tone,children,className=''}:{status:string;tone?:StatusTone;children:ReactNode;className?:string}){
 const lifecycle=taskLifecycle(status.toUpperCase());
 const semantic=tone??(lifecycle.state==='FAILED'||lifecycle.waiting_reason==='REPAIR'||status==='RECOVERY_REQUIRED'?'blocked':lifecycle.state==='COMPLETED'||['RESOLVED','PUBLISHED','VALIDATED'].includes(status)?'success':lifecycle.state==='ACTIVE'||status==='DISPATCHED'?'running':lifecycle.state==='WAITING'||['OPEN_ATTENTION','AWAITING_VERIFICATION','WAITING_EXTERNAL','RETRY'].includes(status)?'waiting':'neutral');
 return <Tag className={className} color={semantic==='blocked'?'red':semantic==='success'?'green':semantic==='running'?'arcoblue':semantic==='waiting'?'orange':undefined} data-ui-tone={semantic}>{children}</Tag>;
}
