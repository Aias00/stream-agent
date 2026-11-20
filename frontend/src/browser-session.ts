/** Arco presentation bridge to the reviewed role worker's single account-session store. */
import {acceptAccountSession,clearAccountSession,refreshAccountSession,useAccountSession,type AccountSession} from './unified-session';
export type BrowserSession=AccountSession;
export const acceptBrowserSession=acceptAccountSession;
export const clearBrowserSession=clearAccountSession;
// The store reports errors to every mounted consumer. Fire-and-forget UI refreshes never leak rejection.
export async function refreshBrowserSession(){await refreshAccountSession().catch(()=>{});}
export function useBrowserSession(){const {session,loading,error}=useAccountSession();return {session:session??null,status:loading?'loading' as const:error?'error' as const:'ready' as const};}
export function platformAllowed(session:BrowserSession|null){return session?.authenticated===true&&session.passwordChangeRequired!==true&&session.uiRole==='administrator'&&session.capabilities?.platformManagement===true;}
export function businessAllowed(session:BrowserSession|null){return session?.authenticated===true&&session.passwordChangeRequired!==true&&['administrator','ordinary-user'].includes(session.uiRole||'')&&session.capabilities?.businessWorkspace===true;}
