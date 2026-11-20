import {WorkspaceFieldGroup} from './WorkspaceContent';
import {WorkspaceForm, WorkspaceState} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {UiButton,UiInput} from "./ui";
import { useEffect, useRef, useState, type FormEvent } from "react";
import type { ChatController, ChatSnapshot } from "/chat-controller.js";

type LoginResult = { accessToken?: string; csrfToken: string; passwordChangeRequired: boolean; accountKey: string; expiresAt: number };
type BrowserSession = LoginResult & { authenticated: boolean; tenant: string; displayName: string };
class LoginFailure extends Error { constructor(public code: string) { super(code); } }
async function request<T>(path: string, body?: unknown, csrf?: string, signal?: AbortSignal): Promise<T> {
  const deadline=new AbortController(),abort=()=>deadline.abort();signal?.addEventListener("abort",abort,{once:true});if(signal?.aborted)abort();
  const timer=setTimeout(abort,10000);
  try {
    const response=await fetch(`/api/login${path}`, { method:body===undefined?"GET":"POST",credentials:"same-origin",cache:"no-store",headers:{"Content-Type":"application/json",...(csrf?{"X-CSRF-Token":csrf}:{})},...(body===undefined?{}:{body:JSON.stringify(body)}),signal:deadline.signal });
    const value=await response.json().catch(()=>({}));
    if(!response.ok)throw new LoginFailure(response.status>=500?"login_service_unavailable":typeof value.error==="string"?value.error:"login_failed");return value as T;
  }finally{clearTimeout(timer);signal?.removeEventListener("abort",abort);}
}
function message(error: unknown): string {
  if(error instanceof LoginFailure) {
    if(error.code==="login_service_unavailable" || error.code==="database_unavailable")return "登录服务暂时不可用，请稍后重试。";
    if(error.code==="login_rate_limited")return "登录尝试过于频繁，请稍后再试。";
    if(error.code==="login_token_limit")return "当前登录的有效凭据已达上限，请稍后重试或重新登录。";
    if(error.code==="login_session_limit")return "此账户的有效登录已达上限，请在已登录设备的账号安全中撤销其他登录，或联系管理员。";
    if(error.code==="login_busy")return "登录服务繁忙，请稍后再试。";
    if(error.code==="login_account_changed")return "浏览器登录状态属于其他账户，请重新输入当前账户的登录信息。";
    if(error.code==="login_session_not_found")return "该登录已不可用，请刷新登录会话列表。";
    if(error.code==="use_logout_for_current_session")return "请使用侧栏退出当前登录。";
    if(error.code==="invalid_login_request")return "请检查输入；新密码须为 10–128 个字符。";
    if(error.code==="invalid_login_origin" || error.code==="secure_login_transport_required")return "请通过管理员配置的安全登录地址访问。";
    if(error.code==="login_session_expired" || error.code==="login_session_required")return "登录会话已失效，请重新登录。";
  }
  return "登录未完成，请核对账号和密码后重试。";
}
export { request as loginRequest, message as loginError };
function expected(account: ChatSnapshot["account"]): string | undefined {
  if(account)return account.accountKey;
  try{return sessionStorage.getItem("stream-agent-login-expected") || undefined;}catch{return undefined;}
}
export function UserAccountLogin({ controller, snapshot, visible, cancellable, creating, accountGate = false, onRestoringChange }: { onRestoringChange?: (restoring: boolean) => void; controller: ChatController; snapshot: ChatSnapshot; visible: boolean; cancellable: boolean; creating: boolean; accountGate?: boolean }) {
  const [tenant,setTenant]=useState(""),[name,setName]=useState(""),[password,setPassword]=useState(""),[next,setNext]=useState(""),[confirm,setConfirm]=useState("");
  const [csrf,setCsrf]=useState(""),[changeKey,setChangeKey]=useState(""),[change,setChange]=useState(false),[manual,setManual]=useState(false),[token,setToken]=useState("");
  const [busy,setBusy]=useState(false),[error,setError]=useState("");
  const [allowSwitch,setAllowSwitch]=useState(true);
  const pending=useRef<AbortController | null>(null);
  const ssoFailure=useRef("");
  async function accept(value: LoginResult, signal: AbortSignal) {
    if(signal.aborted)return;
    setCsrf(value.csrfToken);
    if(value.passwordChangeRequired){setChange(true);setChangeKey(value.accountKey);try{sessionStorage.setItem("stream-agent-login-expected",value.accountKey);}catch{}return;}
    if(typeof value.accessToken!=="string")throw new LoginFailure("login_failed");
    try{sessionStorage.removeItem("stream-agent-login-manual");}catch{}
    await controller.login(value.accessToken,value.csrfToken);
  }
  useEffect(()=>{
    if(!visible)return;
    const action=new AbortController();pending.current=action;setChange(false);
    const url=new URL(location.href);
    if(["oidc","session_limit","unavailable"].includes(url.searchParams.get("login_error")||"")) {
      ssoFailure.current=url.searchParams.get("login_error")==="session_limit"?message(new LoginFailure("login_session_limit")):url.searchParams.get("login_error")==="unavailable"?"企业登录服务暂时不可用，请稍后重新发起登录。":"企业登录未完成。请重试；若仍失败，请联系管理员核对账号绑定。";url.searchParams.delete("login_error");history.replaceState(null,"",url.pathname+url.search+url.hash);
      try{sessionStorage.setItem("stream-agent-login-manual","1");}catch{}
    }
    setError(ssoFailure.current);
    let restore=true;
    try{restore=sessionStorage.getItem("stream-agent-login-manual")!=="1";}catch{restore=false;}
    if(!restore){setBusy(false);onRestoringChange?.(false);return()=>action.abort();}
    setBusy(true);onRestoringChange?.(true);
    request<BrowserSession>("/session",undefined,undefined,action.signal).then(async session=>{
      if(action.signal.aborted || !session.authenticated)return;
      const owner=expected(snapshot.account);
      if(owner && owner!==session.accountKey)throw new LoginFailure("login_account_changed");
      if(session.passwordChangeRequired){await accept(session,action.signal);return;}
      await accept(await request<LoginResult>("/token",{accountKey:owner},session.csrfToken,action.signal),action.signal);
    }).catch(reason=>{if(!action.signal.aborted)setError(message(reason));}).finally(()=>{if(!action.signal.aborted){setBusy(false);onRestoringChange?.(false);}});
    return()=>action.abort();
  },[visible,controller,snapshot.account?.accountKey,onRestoringChange]);
  useEffect(()=>{
    const account=snapshot.account;if(!account || visible || snapshot.stopped)return;
    const action=new AbortController();
    const timer=setTimeout(async()=>{
      try{
        const session=await request<BrowserSession>("/session",undefined,undefined,action.signal);
        if(!session.authenticated || session.accountKey!==account.accountKey || session.passwordChangeRequired)return;
        const fresh=await request<LoginResult>("/token",{accountKey:account.accountKey},session.csrfToken,action.signal);
        if(fresh.accessToken && !action.signal.aborted)await controller.renewLogin(fresh.accessToken,fresh.csrfToken,action.signal);
      }catch{/* Existing identity expires normally if renewal is unavailable. */}
    },Math.max(1000,account.expiresAt-Date.now()-Math.min(30000,Math.max(5000,(account.expiresAt-Date.now())/4))));
    return()=>{clearTimeout(timer);action.abort();};
  },[snapshot.account?.accountKey,snapshot.account?.expiresAt,snapshot.stopped,visible,controller]);
  useEffect(()=>()=>{pending.current?.abort();},[]);
  async function startSso() {
    if(busy)return;
    if(!tenant.trim()){setError("请先填写租户，再使用企业登录。");return;}
    pending.current?.abort();const action=new AbortController();pending.current=action;setBusy(true);setError("");
    try {
      const result=await request<{authorizationUrl:string}>("/oidc/start",{tenant,accountKey:expected(snapshot.account)},undefined,action.signal);
      if(action.signal.aborted)return;
      const target=new URL(result.authorizationUrl);if(!["https:","http:"].includes(target.protocol))throw new LoginFailure("login_failed");
      try{sessionStorage.removeItem("stream-agent-login-manual");}catch{}
      location.assign(target.href);
    }catch(reason){if(!action.signal.aborted){setError(message(reason));setBusy(false);}}
  }
  async function submit(event: FormEvent) {
    event.preventDefault();if(busy)return;
    if(manual){const value=token;setToken("");await controller.login(value).catch(()=>{});return;}
    if(change && (next!==confirm || Array.from(next).length<10 || Array.from(next).length>128)){setError("请确认两次新密码一致，长度为 10–128 个字符。");return;}
    pending.current?.abort();const action=new AbortController();pending.current=action;setBusy(true);setError("");
    const current=password,newPassword=next;setPassword("");setNext("");setConfirm("");
    try{
      const value=change?await request<LoginResult>("/password/change",{currentPassword:current,newPassword,accountKey:changeKey},csrf,action.signal):
        await request<LoginResult>("/password",{loginName:name,password:current,accountKey:expected(snapshot.account)},undefined,action.signal);
      await accept(value,action.signal);
    }catch(reason){if(!action.signal.aborted)setError(message(reason));}
    finally{if(!action.signal.aborted)setBusy(false);}
  }
  return <WorkspaceForm id="account-login" className="login-panel workspace-auth-form" aria-label="账户登录" hidden={!visible} onSubmit={submit}>
    <div className="login-content">
      <WorkspacePageHeader compact={!accountGate} level={accountGate?1:2} title={change?"首次登录：设置新密码":accountGate?"登录 Stream Agent":"登录你的账户"} description={change?"请重新输入当前密码，设置 10–128 个字符的新密码。":undefined}/>
      <WorkspaceFieldGroup className="account-login-fields" disabled={busy}>
        <legend hidden>账户登录</legend>
        {manual?<label>访问令牌<UiInput id="identity-token" type="password" autoComplete="off" required value={token} onChange={e=>setToken(e.target.value)} /></label>:<>
          {!change && <>{snapshot.config.user_login?.oidc && <label>企业登录组织（仅企业登录使用）<UiInput id="login-tenant" maxLength={128} value={tenant} autoComplete="organization" onChange={e=>setTenant(e.target.value)} /></label>}
          <label>账号<UiInput id="login-name" required maxLength={128} value={name} autoComplete="username" onChange={e=>setName(e.target.value)} /></label></>}
          <label>{change?"当前密码":"密码"}<UiInput id="login-password" type="password" autoComplete="current-password" required maxLength={256} value={password} onChange={e=>setPassword(e.target.value)} /></label>
          {change && <><label>新密码<UiInput id="login-new-password" type="password" autoComplete="new-password" required maxLength={256} value={next} onChange={e=>setNext(e.target.value)} /></label>
          <label>确认新密码<UiInput id="login-confirm-password" type="password" autoComplete="new-password" required maxLength={256} value={confirm} onChange={e=>setConfirm(e.target.value)} /></label></>}
        </>}
        <UiButton id="account-login-submit" className="primary-button" type="submit">{busy?"正在验证…":change?"更新密码并登录":"登录"}</UiButton>
      </WorkspaceFieldGroup>
      {error && <WorkspaceState role="alert">{error}</WorkspaceState>}
      <div className="workspace-auth-actions">
      {snapshot.config.user_login?.oidc && !change && !manual && <UiButton type="button" id="oidc-login" className="text-action" disabled={busy} onClick={startSso}>使用企业登录</UiButton>}
      {!snapshot.account && allowSwitch && expected(snapshot.account) && !change && <UiButton type="button" className="text-action" disabled={busy} onClick={()=>{try{sessionStorage.removeItem("stream-agent-login-expected");sessionStorage.setItem("stream-agent-login-manual","1");}catch{}setAllowSwitch(false);setError("");}}>使用其他账户登录</UiButton>}
      {snapshot.config.user_login?.externalJwt && !change && <UiButton type="button" className="text-action" disabled={busy} onClick={()=>{setManual(!manual);setError("");}}>{manual?"使用账号密码":"使用外部身份凭据"}</UiButton>}
      {change && <UiButton type="button" className="text-action" disabled={busy} onClick={()=>{setChange(false);setError("");}}>返回登录</UiButton>}
      {cancellable && <UiButton type="button" id="cancel-identity" className="text-action" onMouseDown={(event) => event.preventDefault()} onClick={()=>controller.cancelLogin().catch(()=>{})}>{creating?"取消新建":"取消认证"}</UiButton>}
      </div>
    </div>
  </WorkspaceForm>;
}
