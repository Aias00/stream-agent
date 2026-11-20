import { uuid } from './browser/uuid.js';
import {useEffect,useSyncExternalStore} from 'react';
export type AccountSession={authenticated:boolean;capabilities?:{platformManagement:boolean;businessWorkspace:boolean};unifiedLogin?:boolean;uiRole?:'administrator'|'ordinary-user';tenant?:string;user?:string;displayName?:string;accountKey?:string;csrfToken?:string;expiresAt?:number;passwordChangeRequired?:boolean};
let value:AccountSession|null|undefined, failure=false, pending:Promise<AccountSession>|undefined;
let epoch=0,requestSequence=0,pendingController:AbortController|undefined;
const listeners=new Set<()=>void>();
const publish=()=>listeners.forEach(fn=>fn());
function invalidateDialogs(next:AccountSession|null|undefined){
 const previous=value;
 if(previous?.authenticated!==next?.authenticated||previous?.accountKey!==next?.accountKey||previous?.uiRole!==next?.uiRole||previous?.passwordChangeRequired!==next?.passwordChangeRequired||previous?.csrfToken!==next?.csrfToken||previous?.capabilities?.platformManagement!==next?.capabilities?.platformManagement||previous?.capabilities?.businessWorkspace!==next?.capabilities?.businessWorkspace){
  if(typeof window!=='undefined'&&typeof window.dispatchEvent==='function')window.dispatchEvent(new Event('stream-agent-account-invalidated'));
 }
}

function abortFlight(){requestSequence++;pendingController?.abort();pendingController=undefined;pending=undefined;}
export function acceptAccountSession(next:AccountSession){epoch++;invalidateDialogs(next);value=next;failure=false;publish();if(next.authenticated)watch();}
export function clearAccountSession(){abortFlight();acceptAccountSession({authenticated:false});}
export function accountSessionFetch(signal?:AbortSignal):Promise<AccountSession>{
  if(!pending){
    const generation=epoch,sequence=++requestSequence,deadline=new AbortController();pendingController=deadline;
    const timer=window.setTimeout(()=>deadline.abort(),10000);
    pending=fetch('/api/login/session',{credentials:'same-origin',cache:'no-store',signal:deadline.signal})
      .then(async r=>{
        if(!r.ok)throw Error('identity_unavailable');
        const next=await r.json() as AccountSession;
        if(typeof next.authenticated!=='boolean')throw Error('identity_unavailable');
        if(generation===epoch){invalidateDialogs(next);value=next;failure=false;publish();}
        return next;
      })
      .catch(e=>{if(generation===epoch){invalidateDialogs(null);value=null;failure=true;publish();}throw e;})
      .finally(()=>{clearTimeout(timer);if(sequence===requestSequence){pending=undefined;pendingController=undefined;}});
  }
  return pending.then(next=>{if(signal?.aborted)throw new DOMException('Aborted','AbortError');return next;});
}
export function refreshAccountSession(){return accountSessionFetch();}
function subscribe(fn:()=>void){listeners.add(fn);return()=>{listeners.delete(fn);};}
let watching=false;
function watch(){
 if(watching)return;watching=true;
 const refresh=()=>{if(document.visibilityState!=='hidden'&&(value?.authenticated||failure))void refreshAccountSession().catch(()=>{});};
 const invalidate=()=>{epoch++;abortFlight();invalidateDialogs(undefined);value=undefined;failure=false;publish();};
 window.addEventListener('focus',refresh);
 window.addEventListener('pagehide',invalidate);
 window.addEventListener('pageshow',event=>{if(event.persisted){invalidate();void refreshAccountSession().catch(()=>{});}});
 document.addEventListener('visibilitychange',refresh);
 const message=(m:{type?:string;accountKey?:string})=>{
   if(m.type==='logout'&&(!value?.accountKey||m.accountKey===value.accountKey))clearAccountSession();
   if(m.type==='authority-change')refresh();
 };
 if(typeof BroadcastChannel==='function'){const channel=new BroadcastChannel('stream-agent-account-events');channel.onmessage=e=>message(e.data||{});}
 window.addEventListener('storage',e=>{if(e.key==='stream-agent-account-logout'&&e.newValue)try{message(JSON.parse(e.newValue));}catch{}});
 window.setInterval(refresh,30000);
}
export function notifyAuthorityChange(){
 if(typeof BroadcastChannel==='function'){const c=new BroadcastChannel('stream-agent-account-events');c.postMessage({type:'authority-change'});c.close();}
 void refreshAccountSession().catch(()=>{});
}
export function useAccountSession(load=true){
 const session=useSyncExternalStore(subscribe,()=>value,()=>undefined);
 useEffect(()=>{if(!load)return;watch();if(value===undefined)void accountSessionFetch().catch(()=>{});},[load]);
 return {session,loading:session===undefined,error:failure};
}
export async function logoutUnified(){
 const current=value;if(!current?.csrfToken)throw Error('login_session_required');
 const response=await fetch('/api/login/logout',{method:'POST',credentials:'same-origin',headers:{'X-CSRF-Token':current.csrfToken,'Content-Type':'application/json'},body:'{}'});
 if(!response.ok && response.status!==401)throw Error('logout_failed');
 const message={type:'logout',accountKey:current.accountKey,nonce:uuid()};
 clearAccountSession();
 if(typeof BroadcastChannel==='function'){const c=new BroadcastChannel('stream-agent-account-events');c.postMessage(message);c.close();}
 try{sessionStorage.setItem('stream-agent-login-manual','1');sessionStorage.removeItem('stream-agent-login-expected');localStorage.setItem('stream-agent-account-logout',JSON.stringify(message));localStorage.removeItem('stream-agent-account-logout');}catch{}
}
export function accountLoginHref(){return '/?returnTo='+encodeURIComponent(location.pathname+location.search);}
export function safeReturnTo(){const path=new URLSearchParams(location.search).get('returnTo');if(!path)return null;try{const u=new URL(path,location.origin);return path.startsWith('/')&&!path.startsWith('//')&&u.origin===location.origin&&/^\/(|admin\/?|business(?:\/[a-z0-9-]+)?\/?|settings\/mail\/?)$/.test(u.pathname)?u.pathname+u.search:null;}catch{return null;}}
