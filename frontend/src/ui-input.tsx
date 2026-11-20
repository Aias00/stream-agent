import './generated/arco-auth.css';
import {Children,Fragment,forwardRef,isValidElement,useId,useImperativeHandle,useLayoutEffect,useRef,type ComponentPropsWithoutRef,type ReactNode,type ChangeEvent,type MouseEvent as ReactMouseEvent,type ComponentProps} from 'react';
import {Input,Checkbox,Radio,Switch} from '@arco-design/web-react';
/** Arco renders checkbox/radio inputs internally. Forward native form attributes to those real inputs. */
const ChoiceInput=forwardRef<HTMLInputElement,ComponentPropsWithoutRef<'input'>>(function ChoiceInput({type,onChange,name,id,required,form,role,'aria-label':ariaLabel,...props},ref){
 const label=useRef<HTMLSpanElement>(null);
 useImperativeHandle(ref,()=>label.current?.querySelector('input') as HTMLInputElement);
 useLayoutEffect(()=>{const input=label.current?.querySelector('input');if(!input)return;for(const [key,value] of Object.entries({id,form,role,'aria-label':ariaLabel})){if(value!=null)input.setAttribute(key,String(value));else input.removeAttribute(key);}input.required=required===true;});
 if(role==='switch')return <><Switch aria-label={ariaLabel} checked={props.checked} defaultChecked={props.defaultChecked} disabled={props.disabled} onChange={(checked,event)=>onChange?.({...event,target:{checked,value:String(props.value??'on')},currentTarget:{checked,value:String(props.value??'on')}} as unknown as ChangeEvent<HTMLInputElement>)}/>{name&&props.checked&&<input type="hidden" name={name} value={String(props.value??'on')} disabled={props.disabled}/>}</>;
 return <span ref={label} className="ui-choice">{type==='radio'?<Radio {...props as ComponentProps<typeof Radio>} value={props.value as string} onChange={(_,e)=>onChange?.(e as unknown as ChangeEvent<HTMLInputElement>)}/>:<Checkbox {...props as ComponentProps<typeof Checkbox>} value={props.value as string} onChange={(_,e)=>onChange?.(e as unknown as ChangeEvent<HTMLInputElement>)}/>}{name&&props.checked&&<input type="hidden" name={name} value={String(props.value??'on')} disabled={props.disabled}/>}</span>;
});
export const UiInput=forwardRef<HTMLInputElement,ComponentPropsWithoutRef<'input'>>(function UiInput({size,color,type='text',value,defaultValue,onChange,...props},ref){
 const input=useRef<{dom:HTMLInputElement;focus:()=>void;blur:()=>void}|null>(null);useImperativeHandle(ref,()=>input.current?.dom as HTMLInputElement);
 if(['file','range','color','hidden'].includes(type))return <input {...props} ref={ref} type={type} value={value} defaultValue={defaultValue} onChange={onChange}/>;
 if(type==='checkbox'||type==='radio')return <ChoiceInput {...props} ref={ref} type={type} value={value} defaultValue={defaultValue} onChange={onChange}/>;
 return <Input {...props} ref={input} type={type} value={value==null?undefined:String(value)} defaultValue={defaultValue==null?undefined:String(defaultValue)} onChange={(_,e)=>onChange?.(e)}/>;
});
export const UiTextarea=forwardRef<HTMLTextAreaElement,ComponentPropsWithoutRef<'textarea'>>(function UiTextarea({color,value,defaultValue,onChange,...props},ref){
 const input=useRef<{dom:HTMLTextAreaElement;focus:()=>void;blur:()=>void}|null>(null);useImperativeHandle(ref,()=>input.current?.dom as HTMLTextAreaElement);
 return <Input.TextArea {...props} ref={input} value={value as string|undefined} defaultValue={defaultValue as string|undefined} onChange={(_,e)=>onChange?.(e)}/>;
});
