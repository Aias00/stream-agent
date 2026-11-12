import {forwardRef,type ComponentPropsWithoutRef,type ReactNode} from "react";
import {Button,TextField,TextArea} from "@radix-ui/themes";
import {taskLifecycle} from "./task-lifecycle";
/** Keep native form semantics and existing action handlers; delegate visuals to Radix. */
export type ButtonIntent="primary"|"secondary"|"ghost"|"danger";
type ButtonProps=ComponentPropsWithoutRef<"button">&{intent?:ButtonIntent};
export const UiButton=forwardRef<HTMLButtonElement,ButtonProps>(function UiButton({className="",type="submit",color,intent,...props},ref){
 // Compatibility for existing admin forms; new call sites declare their intent.
 const appearance=intent??(/danger/.test(className)?"danger":/primary|send-button/.test(className)?"primary":/text-action|icon-button|admin-nav|wb-mode|conversation-rename/.test(className)?"ghost":"secondary");
 return <Button {...props} ref={ref} type={type} size="2" variant={appearance==="primary"||appearance==="danger"?"solid":appearance==="ghost"?"ghost":"surface"} highContrast={appearance==="primary"||appearance==="danger"} color={appearance==="danger"?"red":"gray"} data-ui-intent={appearance} className={`${className} ui-control`}/>;
});
/** Chat actions default to the quiet appearance, independently of layout classes. */
export const ChatButton=forwardRef<HTMLButtonElement,ButtonProps>(function ChatButton({intent="ghost",...props},ref){return <UiButton {...props} intent={intent} ref={ref}/>;});
/** Links used as actions share the ghost button, while inline prose links stay native. */
export const UiLink=forwardRef<HTMLAnchorElement,ComponentPropsWithoutRef<"a">&{intent?:ButtonIntent}>(function UiLink({className="",intent="ghost",...props},ref){return <Button asChild size="2" variant={intent==="primary"||intent==="danger"?"solid":intent==="secondary"?"surface":"ghost"} highContrast={intent==="primary"} color={intent==="danger"?"red":"gray"} data-ui-intent={intent} className={`${className} ui-control`}><a {...props} ref={ref}/></Button>;});
export const UiInput=forwardRef<HTMLInputElement,ComponentPropsWithoutRef<"input">>(function UiInput({size,color,type="text",value,defaultValue,...props},ref){
 if(["checkbox","radio","file","range","color","submit","button","reset","image","hidden"].includes(type))return <input {...props} className={`${props.className||""}${["checkbox","radio"].includes(type)?" ui-check":""}`} ref={ref} type={type} value={value} defaultValue={defaultValue}/>;
 return <TextField.Root {...props} ref={ref} size="2" type={type as TextField.RootProps["type"]} value={value as string|number|undefined} defaultValue={defaultValue as string|number|undefined}/>;
});
export const UiTextarea=forwardRef<HTMLTextAreaElement,ComponentPropsWithoutRef<"textarea">>(function UiTextarea({color,value,defaultValue,...props},ref){return <TextArea {...props} value={value as string|undefined} defaultValue={defaultValue as string|undefined} ref={ref} size="2"/>;});
export const UiSelect=forwardRef<HTMLSelectElement,ComponentPropsWithoutRef<"select">>(function UiSelect({className="",...props},ref){return <select {...props} className={`${className} ui-select`} ref={ref}/>;});

type StatusTone="neutral"|"running"|"waiting"|"success"|"blocked";
export function UiStatusBadge({status,tone,children,className=""}:{status:string;tone?:StatusTone;children:ReactNode;className?:string}){
 const lifecycle=taskLifecycle(status.toUpperCase());
 const semantic=tone??(lifecycle.state==="FAILED"||lifecycle.waiting_reason==="REPAIR"||status==="RECOVERY_REQUIRED"?"blocked":lifecycle.state==="COMPLETED"||["RESOLVED","PUBLISHED","VALIDATED"].includes(status)?"success":lifecycle.state==="ACTIVE"||status==="DISPATCHED"?"running":lifecycle.state==="WAITING"||["OPEN_ATTENTION","AWAITING_VERIFICATION","WAITING_EXTERNAL","RETRY"].includes(status)?"waiting":"neutral");
 return <span className={`ui-status-badge ${className}`} data-ui-tone={semantic}>{children}</span>;
}

/** Automatic activation with roving focus and a labelled panel at the call site. */
export function UiTabs<T extends string>({id,label,value,options,onChange,className=""}:{id:string;label:string;value:T;options:{value:T;label:string}[];onChange:(value:T)=>void;className?:string}){
 return <div role="tablist" aria-label={label} className={`ui-tabs ${className}`}>{options.map((option,index)=><UiButton key={option.value} type="button" intent="ghost" role="tab" id={`${id}-tab-${option.value}`} aria-controls={`${id}-panel`} aria-selected={value===option.value} tabIndex={value===option.value?0:-1} onClick={()=>onChange(option.value)} onKeyDown={event=>{
  const next=event.key==="Home"?0:event.key==="End"?options.length-1:event.key==="ArrowRight"?(index+1)%options.length:event.key==="ArrowLeft"?(index+options.length-1)%options.length:-1;
  if(next<0)return;event.preventDefault();onChange(options[next].value);document.getElementById(`${id}-tab-${options[next].value}`)?.focus();
 }}>{option.label}</UiButton>)}</div>;
}
