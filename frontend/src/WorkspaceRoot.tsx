import {canonicalWorkspaceUrl} from './workspace-modules';
import {lazy,useSyncExternalStore} from 'react';
import PublicWorkspace from './PublicWorkspace';
import type {createChatController} from '/chat-controller.js';
const MailSettings=lazy(()=>import('./MailPage'));
const Admin=lazy(()=>import('./Admin'));
const Business=lazy(()=>import('./BusinessPage'));
function subscribeLocation(onChange:()=>void){window.addEventListener('popstate',onChange);window.addEventListener('hashchange',onChange);return()=>{window.removeEventListener('popstate',onChange);window.removeEventListener('hashchange',onChange);};}
function locationSnapshot(){return location.pathname+location.search+location.hash;}
/** Page routes mount only their own adapters; opening mail/admin never starts chat. */
export function WorkspaceRoot({controllerFactory}:{controllerFactory?:typeof createChatController}){
  useSyncExternalStore(subscribeLocation,locationSnapshot,()=>'/');
  const url=canonicalWorkspaceUrl(new URL(location.href));
  if(url.href!==location.href)history.replaceState(null,'',url);
  if (/^\/business(?:\/|$)/.test(location.pathname)) return <Business/>;
  if(/^\/settings\/mail\/?$/.test(location.pathname))return <MailSettings/>;
  if(/^\/admin\/?$/.test(location.pathname))return <Admin/>;
  return <PublicWorkspace controllerFactory={controllerFactory}/>;
}
