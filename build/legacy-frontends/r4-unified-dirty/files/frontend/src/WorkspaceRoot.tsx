import {lazy} from 'react';
import {App} from './App';
import {WorkspaceShell} from './WorkspaceShell';
import type {createChatController} from '/chat-controller.js';
const MailSettings=lazy(()=>import('./MailSettings'));
const Admin=lazy(()=>import('./Admin'));
/** Page routes mount only their own adapters; opening mail/admin never starts chat. */
export function WorkspaceRoot({controllerFactory}:{controllerFactory?:typeof createChatController}){
  if(/^\/settings\/mail\/?$/.test(location.pathname))return <WorkspaceShell title="邮箱与发送" active="mail"><MailSettings/></WorkspaceShell>;
  if(/^\/admin\/?$/.test(location.pathname))return <Admin/>;
  return <App controllerFactory={controllerFactory}/>;
}
