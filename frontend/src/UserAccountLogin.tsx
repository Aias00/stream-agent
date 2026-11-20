import {acceptBrowserSession,type BrowserSession as AuthoritySession} from './browser-session';
import {accountSessionFetch,safeReturnTo} from './unified-session';
import {WorkspaceFieldGroup} from './WorkspaceForm';
import {WorkspaceForm} from './WorkspaceForm';
import {WorkspaceState} from './WorkspaceState';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {UiButton,UiInput} from "./ui-auth";
import { useEffect, useRef, useState, type FormEvent } from "react";
import type { ChatController, ChatSnapshot } from "/chat-controller.js";

type LoginResult = AuthoritySession & { accessToken?: string; csrfToken: string; passwordChangeRequired: boolean; accountKey: string; expiresAt: number };
type BrowserSession = LoginResult & { authenticated: boolean; tenant: string; displayName: string };
class LoginFailure extends Error { constructor(public code: string) { super(code); } }
async function request<T>(path: string, body?: unknown, csrf?: string, signal?: AbortSignal): Promise<T> {
  const deadline=new AbortController(),abort=()=>deadline.abort(signal?.reason);signal?.addEventListener("abort",abort,{once:true});if(signal?.aborted)abort();
  const timer=setTimeout(()=>deadline.abort(new DOMException('登录请求超时','TimeoutError')),10000);
  try {
    const response=await fetch(`/api/login${path}`, { method:body===undefined?"GET":"POST",credentials:"same-origin",cache:"no-store",headers:{"Content-Type":"application/json",...(csrf?{"X-CSRF-Token":csrf}:{})},...(body===undefined?{}:{body:JSON.stringify(body)}),signal:deadline.signal });
    const value=await response.json().catch(reason=>{if(deadline.signal.aborted)throw reason;throw new LoginFailure(body===undefined?"login_service_unavailable":"login_response_uncertain");});
    if(!response.ok)throw new LoginFailure(response.status>=500?"login_service_unavailable":typeof value.error==="string"?value.error:"login_failed");return value as T;
  }catch(reason){
    if(signal?.aborted)throw signal.reason || reason;
    if(deadline.signal.aborted)throw new LoginFailure(body===undefined?"login_timeout":"login_response_uncertain");
    if(reason instanceof LoginFailure)throw reason;
    throw new LoginFailure(body===undefined?"login_service_unavailable":"login_response_uncertain");
  }finally{clearTimeout(timer);signal?.removeEventListener("abort",abort);}
}
function message(error: unknown): string {
  if(error instanceof LoginFailure) {
    if(error.code==="login_timeout")return "登录状态请求超时，请检查网络后重试。";
    if(error.code==="login_response_uncertain")return "登录请求的响应未确认。请先检查浏览器登录状态，不要重复提交密码。";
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
async function readBrowserSession(signal:AbortSignal):Promise<BrowserSession>{try{return await accountSessionFetch(signal) as BrowserSession;}catch(e){if(signal.aborted)throw e;throw new LoginFailure((e as Error).name==='AbortError'?'login_timeout':'login_service_unavailable');}}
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
  const [uncertain,setUncertain]=useState(false),[recovered,setRecovered]=useState<BrowserSession|null>(null);
  const submitting=useRef(false);
  const pending=useRef<AbortController | null>(null);
  const ssoFailure=useRef("");
  const restoreAttempted=useRef(false);
  async function accept(value: LoginResult, signal: AbortSignal) {
    if(signal.aborted)return;
    if((value as unknown as AuthoritySession).authenticated)acceptBrowserSession(value as unknown as AuthoritySession);
    setCsrf(value.csrfToken);
    if(value.passwordChangeRequired){setChange(true);setChangeKey(value.accountKey);try{sessionStorage.setItem("stream-agent-login-expected",value.accountKey);}catch{}return;}
    if(typeof value.accessToken!=="string")throw new LoginFailure("login_failed");
    try{sessionStorage.removeItem("stream-agent-login-manual");}catch{}
    await controller.login(value.accessToken,value.csrfToken);
    if(value.unifiedLogin)acceptBrowserSession({...value,authenticated:true});
    const target=safeReturnTo();if(target)location.replace(target);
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
    if(!restore || restoreAttempted.current){setBusy(false);onRestoringChange?.(false);return()=>action.abort();}
    setBusy(true);onRestoringChange?.(true);
    readBrowserSession(action.signal).then(async session=>{
      if(action.signal.aborted)return;
      restoreAttempted.current=true;
      if(!session.authenticated)return;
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
        const session=await readBrowserSession(action.signal);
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
    event.preventDefault();if(busy || submitting.current || uncertain)return;
    if(manual){submitting.current=true;const value=token;setToken("");setBusy(true);try{await controller.login(value).catch(()=>{});}finally{submitting.current=false;setBusy(false);}return;}
    if(change && (next!==confirm || Array.from(next).length<10 || Array.from(next).length>128)){setError("请确认两次新密码一致，长度为 10–128 个字符。");return;}
    submitting.current=true;
    pending.current?.abort();const action=new AbortController();pending.current=action;setBusy(true);setError("");
    const current=password,newPassword=next;setPassword("");setNext("");setConfirm("");
    try{
      const value=change?await request<LoginResult>("/password/change",{currentPassword:current,newPassword,accountKey:changeKey},csrf,action.signal):
        await request<LoginResult>("/password",{loginName:name,password:current,accountKey:expected(snapshot.account)},undefined,action.signal);
      await accept(value,action.signal);
    }catch(reason){if(!action.signal.aborted){setError(message(reason));if(reason instanceof LoginFailure && reason.code==="login_response_uncertain")setUncertain(true);}}
    finally{submitting.current=false;if(!action.signal.aborted)setBusy(false);}
  }
  async function reconcile() {
    if(busy || submitting.current)return;
    submitting.current=true;pending.current?.abort();const action=new AbortController();pending.current=action;setBusy(true);setError("");
    try {
      const session=await readBrowserSession(action.signal);
      if(action.signal.aborted)return;
      const owner=expected(snapshot.account) || (change?changeKey:undefined);
      if(owner && session.authenticated && session.accountKey!==owner)throw new LoginFailure("login_account_changed");
      if(!session.authenticated){setUncertain(false);setRecovered(null);setError("浏览器尚无已确认的登录。先前请求可能仍在处理，请稍后检查；再次提交密码须由你手动操作。");return;}
      // Without a previously verified owner, the cookie may belong to another
      // tab. Show its server-provided identity and require an explicit continue.
      setRecovered(session);
    }catch(reason){if(!action.signal.aborted)setError(message(reason));}
    finally{submitting.current=false;if(!action.signal.aborted)setBusy(false);}
  }
  async function resumeRecovered() {
    if(!recovered || busy || submitting.current)return;
    submitting.current=true;pending.current?.abort();const action=new AbortController();pending.current=action;setBusy(true);setError("");
    try {
      // Recheck cookie ownership/CSRF; the displayed session is never an auth cache.
      const session=await readBrowserSession(action.signal);
      if(!session.authenticated || session.accountKey!==recovered.accountKey)throw new LoginFailure("login_account_changed");
      if(session.passwordChangeRequired)await accept(session,action.signal);
      else await accept(await request<LoginResult>("/token",{accountKey:session.accountKey},session.csrfToken,action.signal),action.signal);
      if(!action.signal.aborted){setRecovered(null);setUncertain(false);}
    }catch(reason){if(!action.signal.aborted)setError(message(reason));}
    finally{submitting.current=false;if(!action.signal.aborted)setBusy(false);}
  }
  return <WorkspaceForm id="account-login" className="login-panel workspace-auth-form" aria-label="账户登录" hidden={!visible} onSubmit={submit}>
    <div className="login-content">
      <WorkspacePageHeader compact={!accountGate} level={accountGate?1:2} title={change?"首次登录：设置新密码":accountGate?"登录 Stream Agent":"登录你的账户"} description={change?"请重新输入当前密码，设置 10–128 个字符的新密码。":undefined}/>
      <WorkspaceFieldGroup className="account-login-fields" disabled={busy || uncertain}>
        <legend hidden>账户登录</legend>
        {manual?<label>访问令牌<UiInput id="identity-token" type="password" autoComplete="off" required value={token} onChange={e=>setToken(e.target.value)} /></label>:<>
          {!change && <>{snapshot.config.user_login?.oidc && <label>企业登录组织（仅企业登录使用）<UiInput id="login-tenant" maxLength={128} value={tenant} autoComplete="organization" onChange={e=>setTenant(e.target.value)} /></label>}
          <label>账号<UiInput id="login-name" required maxLength={128} value={name} autoComplete="username" onChange={e=>setName(e.target.value)} /></label></>}
          <label>{change?"当前密码":"密码"}<UiInput id="login-password" type="password" autoComplete="current-password" required maxLength={256} value={password} onChange={e=>setPassword(e.target.value)} /></label>
          {change && <><label>新密码<UiInput id="login-new-password" type="password" autoComplete="new-password" required maxLength={256} value={next} onChange={e=>setNext(e.target.value)} /></label>
          <label>确认新密码<UiInput id="login-confirm-password" type="password" autoComplete="new-password" required maxLength={256} value={confirm} onChange={e=>setConfirm(e.target.value)} /></label></>}
        </>}
        <UiButton intent="primary" id="account-login-submit" className="primary-button" type="submit">{busy?"正在验证…":change?"更新密码并登录":"登录"}</UiButton>
      </WorkspaceFieldGroup>
      {error && <WorkspaceState role="alert">{error}</WorkspaceState>}
      {uncertain && <div className="workspace-auth-actions"><UiButton intent="secondary" type="button" disabled={busy} onClick={()=>void reconcile()}>检查浏览器登录状态</UiButton>{recovered && <UiButton intent="secondary" type="button" disabled={busy} onClick={()=>void resumeRecovered()}>继续验证 {recovered.displayName || "浏览器当前账户"}</UiButton>}</div>}
      <div className="workspace-auth-actions">
      {snapshot.config.user_login?.oidc && !change && !manual && <UiButton intent="ghost" type="button" id="oidc-login" className="text-action" disabled={busy} onClick={startSso}>使用企业登录</UiButton>}
      {!snapshot.account && allowSwitch && expected(snapshot.account) && !change && <UiButton intent="ghost" type="button" className="text-action" disabled={busy} onClick={()=>{try{sessionStorage.removeItem("stream-agent-login-expected");sessionStorage.setItem("stream-agent-login-manual","1");}catch{}setAllowSwitch(false);setError("");}}>使用其他账户登录</UiButton>}
      {snapshot.config.user_login?.externalJwt && !change && <UiButton intent="ghost" type="button" className="text-action" disabled={busy} onClick={()=>{setManual(!manual);setError("");}}>{manual?"使用账号密码":"使用外部身份凭据"}</UiButton>}
      {change && <UiButton intent="ghost" type="button" className="text-action" disabled={busy} onClick={()=>{setChange(false);setError("");}}>返回登录</UiButton>}
      {cancellable && <UiButton intent="ghost" type="button" id="cancel-identity" className="text-action" onMouseDown={(event) => event.preventDefault()} onClick={()=>controller.cancelLogin().catch(()=>{})}>{creating?"取消新建":"取消认证"}</UiButton>}
      </div>
    </div>
  </WorkspaceForm>;
}
