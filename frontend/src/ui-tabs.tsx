import {useLayoutEffect,useRef,type KeyboardEvent,type ReactNode} from 'react';
import {Tabs} from '@arco-design/web-react';
/** Arco owns the real panels and their IDs. This adapter adds a named tablist and roving keyboard focus. */
export function UiTabs<T extends string>({id,label,value,options,onChange,className='',children}:{id:string;label:string;value:T;options:{value:T;label:string}[];onChange:(value:T)=>void;className?:string;children?:ReactNode}){
 const header=useRef<HTMLDivElement>(null);
 useLayoutEffect(()=>{header.current?.querySelectorAll<HTMLElement>('[role=tab]').forEach(tab=>{tab.tabIndex=tab.getAttribute('aria-selected')==='true'?0:-1;});},[value]);
 function move(event:KeyboardEvent){
  if(!['ArrowLeft','ArrowRight','Home','End'].includes(event.key))return;
  const current=(event.target as HTMLElement).closest('[role=tab]');if(!current)return;
  const tabs=[...header.current!.querySelectorAll<HTMLElement>('[role=tab]:not([aria-disabled=true])')],index=tabs.indexOf(current as HTMLElement);if(index<0)return;
  const next=event.key==='Home'?0:event.key==='End'?tabs.length-1:(index+(event.key==='ArrowRight'?1:-1)+tabs.length)%tabs.length;
  event.preventDefault();tabs[next].focus();tabs[next].click();
 }
 return <Tabs className={`ui-tabs ${className}`} activeTab={value} onChange={key=>onChange(key as T)} destroyOnHide renderTabHeader={(props,Header)=><div ref={header} role="tablist" aria-label={label} onKeyDown={move}><Header {...props}/></div>}>{options.map(option=><Tabs.TabPane key={option.value} title={<span id={`${id}-tab-${option.value}`}>{option.label}</span>}>{option.value===value?children:null}</Tabs.TabPane>)}</Tabs>;
}
