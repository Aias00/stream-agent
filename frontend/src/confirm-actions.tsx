import '@arco-design/web-react/es/_util/react-19-adapter';
import {Input,Modal} from '@arco-design/web-react';
const pending=new Set<()=>void>();
/** Static Arco roots must not outlive the account/authority which opened them. */
export function cancelAccountDialogs(){for(const cancel of [...pending])cancel();}
if(typeof window!=='undefined')window.addEventListener('stream-agent-account-invalidated',cancelAccountDialogs);
export function confirmAction(content:string):Promise<boolean>{return new Promise(resolve=>{
 let handle:ReturnType<typeof Modal.confirm>|undefined,settled=false;
 const finish=(value:boolean)=>{if(settled)return;settled=true;pending.delete(cancel);resolve(value);};
 const cancel=()=>{finish(false);handle?.close();};pending.add(cancel);
 handle=Modal.confirm({title:'确认操作',content,okText:'确认',cancelText:'取消',maskClosable:false,escToExit:true,focusLock:true,onOk:()=>finish(true),onCancel:()=>finish(false)});
});}
export function promptText(title:string,initial:string):Promise<string|null>{return new Promise(resolve=>{
 let value=initial,handle:ReturnType<typeof Modal.confirm>|undefined,settled=false;
 const finish=(next:string|null)=>{if(settled)return;settled=true;pending.delete(cancel);resolve(next);};
 const cancel=()=>{finish(null);handle?.close();};pending.add(cancel);
 handle=Modal.confirm({title,content:<Input autoFocus aria-label={title} defaultValue={initial} maxLength={80} onChange={next=>{value=next;}}/>,okText:'保存',cancelText:'取消',maskClosable:false,escToExit:true,focusLock:true,onOk:()=>finish(value),onCancel:()=>finish(null)});
});}
