import {clearBrowserSession,refreshBrowserSession} from './browser-session';
import {createUiController} from './create-ui-controller';
import {lazy,Suspense,useEffect,useState,useSyncExternalStore} from 'react';
import {Spin} from '@arco-design/web-react';
import {createChatController,type ChatController} from '/chat-controller.js';
import {UserAccountLogin} from './UserAccountLogin';
import {WorkspaceBrand} from './WorkspaceBrand';
import {WorkspaceState} from './WorkspaceState';
const loadConversation=()=>import('./App').then(m=>({default:m.App}));
const Conversation=lazy(loadConversation);
/** Start the lightweight durable bootstrap once. Chat runtime/Markdown/admin are lazy. */
function PublicWorkspaceEpoch({controllerFactory=createUiController,onRestart}:{controllerFactory?:typeof createChatController;onRestart:()=>void}){
 const [controller]=useState(controllerFactory);const snapshot=useSyncExternalStore(controller.subscribe,controller.getSnapshot);
 const [restoring,setRestoring]=useState(true),[entered,setEntered]=useState(false);
 useEffect(()=>{if(Object.hasOwn(snapshot.config,'auth_required')&&!snapshot.accountLocked)setEntered(true);},[snapshot.config,snapshot.accountLocked]);
 useEffect(()=>controller.attach(),[controller]);
 // Fetch the workspace while authentication restores, avoiding a second serial download.
 useEffect(()=>{void loadConversation().catch(()=>{});},[]);
 useEffect(()=>{if(snapshot.accountLoggedOut){clearBrowserSession();}else if(snapshot.account){void refreshBrowserSession();}},[snapshot.account?.accountKey,snapshot.accountLoggedOut]);
 if(!Object.hasOwn(snapshot.config,'auth_required'))return <main className="workspace-auth-layout"><Spin tip="正在加载连接配置…"/></main>;
 if(entered||!snapshot.accountLocked)return <Suspense fallback={<main className="workspace-loading" role="status" aria-live="polite"><Spin tip="正在加载工作空间…"/></main>}><Conversation controllerFactory={()=>controller} onRestart={onRestart}/></Suspense>;
 return <main id="account-gate" className="workspace-auth-layout" aria-label="账户登录"><WorkspaceBrand/><div className="workspace-auth-slot">{restoring&&snapshot.authPrompt&&<div className="account-restore" role="status"><Spin/>正在恢复工作空间…</div>}<section className="workspace-auth-content" hidden={restoring&&snapshot.authPrompt} aria-label="登录工作空间"><UserAccountLogin controller={controller} snapshot={snapshot} visible={snapshot.authPrompt} cancellable={false} creating={false} accountGate onRestoringChange={setRestoring}/>{!snapshot.authPrompt&&<WorkspaceState role="status">{snapshot.status}</WorkspaceState>}{snapshot.logoutError&&<WorkspaceState role="alert">{snapshot.logoutError}</WorkspaceState>}{snapshot.errors.map(e=><WorkspaceState role="alert" key={e.id}>{e.message}</WorkspaceState>)}</section></div><span className="workspace-auth-footer">Stream Agent 工作空间</span></main>;
}

export default function PublicWorkspace({controllerFactory=createUiController}:{controllerFactory?:typeof createChatController}){const [generation,setGeneration]=useState(0);return <PublicWorkspaceEpoch key={generation} controllerFactory={controllerFactory} onRestart={()=>setGeneration(n=>n+1)}/>;}
