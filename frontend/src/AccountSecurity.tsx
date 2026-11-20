import {confirmAction} from './confirm-actions';
import type {WorkspaceDialogHandle} from './WorkspaceContent';
import {WorkspaceFieldGroup} from './WorkspaceContent';
import {WorkspaceDialog, WorkspaceForm, WorkspaceList, WorkspaceSection, WorkspaceState} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {UiButton,UiInput} from "./ui";
import { useEffect, useRef, useState, type FormEvent } from "react";
import { createPortal } from "react-dom";
import { loginRequest, loginError } from "./UserAccountLogin";
import "./tenant-management.css";

class AccountSessionError extends Error {}
interface Session { authenticated:boolean; accountKey:string; csrfToken:string; hasPassword:boolean }
export function AccountSecurity({accountKey}:{accountKey:string}) {
  const [open,setOpen]=useState(false);
  return <><UiButton type="button" intent="ghost" id="account-security" onClick={()=>setOpen(true)}>账号安全</UiButton>{open&&createPortal(<SecurityDialog key={accountKey} accountKey={accountKey} close={()=>setOpen(false)}/>,document.body)}</>;
}
function SecurityDialog({accountKey,close}:{accountKey:string;close:()=>void}) {
  const ref=useRef<WorkspaceDialogHandle>(null),pending=useRef<AbortController|null>(null);
  const [session,setSession]=useState<Session|null>(null),[busy,setBusy]=useState(true),[error,setError]=useState("");
  const [current,setCurrent]=useState(""),[next,setNext]=useState(""),[confirm,setConfirm]=useState("");
  async function checkedSession(signal:AbortSignal) {
    const value=await loginRequest<Session>("/session",undefined,undefined,signal);
    if(!value.authenticated)throw new AccountSessionError("登录会话已失效，请重新登录。");
    if(value.accountKey!==accountKey)throw new AccountSessionError("浏览器登录状态属于其他账户，请重新登录当前账户后再修改密码。");
    return value;
  }
  useEffect(()=>{
    ref.current?.showModal();const action=new AbortController();pending.current=action;
    checkedSession(action.signal).then(value=>{if(!action.signal.aborted)setSession(value);}).catch(reason=>{if(!action.signal.aborted)setError(reason instanceof AccountSessionError?reason.message:loginError(reason));}).finally(()=>{if(!action.signal.aborted)setBusy(false);});
    return()=>action.abort();
  },[accountKey]);
  useEffect(()=>()=>pending.current?.abort(),[]);
  async function submit(event:FormEvent) {
    event.preventDefault();if(busy||!session?.hasPassword)return;
    if(next!==confirm||Array.from(next).length<10||Array.from(next).length>128){setError("请确认两次新密码一致，长度为 10–128 个字符。");return;}
    if(current===next){setError("新密码须与当前密码不同。");return;}
    pending.current?.abort();const action=new AbortController();pending.current=action;setBusy(true);setError("");
    const password=current,newPassword=next;setCurrent("");setNext("");setConfirm("");
    try {
      const fresh=await checkedSession(action.signal);
      await loginRequest("/password/change",{currentPassword:password,newPassword,accountKey},fresh.csrfToken,action.signal);
      if(!action.signal.aborted)location.reload();
    }catch(reason){if(!action.signal.aborted)setError(reason instanceof AccountSessionError?reason.message:loginError(reason));}
    finally{if(!action.signal.aborted)setBusy(false);}
  }
  return <WorkspaceDialog ref={ref} className="tenant-admin-dialog" aria-label="账号安全" onCancel={event=>{event.preventDefault();if(!busy)close();}}>
    <WorkspacePageHeader compact level={1} title="账号安全" actions={<UiButton intent="secondary" type="button" disabled={busy} onClick={close}>关闭</UiButton>}/>
    <div className="tenant-admin-content">
      {busy&&!session&&<WorkspaceState role="status" kind="loading">正在验证当前账户…</WorkspaceState>}
      {error&&<WorkspaceState role="alert">{error}</WorkspaceState>}
      {session&&!session.hasPassword&&<p>此账户未设置本地密码。请通过企业身份源管理登录凭据。</p>}
      {session&&<LoginSessions accountKey={accountKey}/>}
      {session?.hasPassword&&<WorkspaceForm onSubmit={submit}>
        <p>修改后将撤销此账户的现有登录并停止相关活动任务，随后重新载入当前账户。已保存的对话仍会保留。</p>
        <WorkspaceFieldGroup disabled={busy}><legend>修改密码</legend>
          <label>当前密码<UiInput name="currentPassword" type="password" autoComplete="current-password" required maxLength={256} value={current} onChange={event=>setCurrent(event.target.value)}/></label>
          <label>新密码<UiInput name="newPassword" type="password" autoComplete="new-password" required maxLength={256} value={next} onChange={event=>setNext(event.target.value)}/></label>
          <label>确认新密码<UiInput name="confirmPassword" type="password" autoComplete="new-password" required maxLength={256} value={confirm} onChange={event=>setConfirm(event.target.value)}/></label>
          <UiButton intent="secondary" type="submit">{busy?"正在更新…":"更新密码"}</UiButton>
        </WorkspaceFieldGroup>
      </WorkspaceForm>}
    </div>
  </WorkspaceDialog>;
}

interface LoginSession { id:string; source:string; createdAt:number; expiresAt:number; current:boolean }
interface SessionPage { items:LoginSession[]; nextCursor:string }
function LoginSessions({accountKey}:{accountKey:string}) {
  const [page,setPage]=useState<SessionPage|null>(null),[cursors,setCursors]=useState([""]),[busy,setBusy]=useState(false),[error,setError]=useState(""),[revision,setRevision]=useState(0);
  const pending=useRef<AbortController|null>(null),cursor=cursors[cursors.length-1];
  useEffect(()=>{
    const action=new AbortController();pending.current=action;setBusy(true);setError("");setPage(null);
    loginRequest<SessionPage>(`/sessions?accountKey=${encodeURIComponent(accountKey)}&cursor=${encodeURIComponent(cursor)}`,undefined,undefined,action.signal).then(value=>{if(!action.signal.aborted)setPage(value);}).catch(reason=>{if(!action.signal.aborted)setError(loginError(reason));}).finally(()=>{if(!action.signal.aborted)setBusy(false);});
    return()=>action.abort();
  },[accountKey,cursor,revision]);
  useEffect(()=>()=>pending.current?.abort(),[]);
  async function revoke(id?:string) {
    if(!id&&!await confirmAction("撤销本账户的其他所有登录，并停止由它们接受的活动任务？当前登录会保留。"))return;
    pending.current?.abort();const action=new AbortController();pending.current=action;setBusy(true);setError("");
    try {
      const session=await loginRequest<Session>("/session",undefined,undefined,action.signal);
      if(!session.authenticated||session.accountKey!==accountKey)throw new AccountSessionError("登录账户已变更，请重新登录当前账户。");
      await loginRequest(id?`/sessions/${encodeURIComponent(id)}/revoke`:"/sessions/revoke-others",{accountKey},session.csrfToken,action.signal);
      if(!action.signal.aborted){if(!id)setCursors([""]);setRevision(value=>value+1);}
    }catch(reason){if(!action.signal.aborted)setError(reason instanceof AccountSessionError?reason.message:loginError(reason));}
    finally{if(!action.signal.aborted)setBusy(false);}
  }
  return <WorkspaceSection aria-label="登录会话" title={<> 登录会话 </>}><p>可撤销本账户的其他登录，同时停止由该登录接受的活动任务。当前登录请使用侧栏退出。</p>
    {error&&<WorkspaceState role="alert">{error}</WorkspaceState>}{busy&&<WorkspaceState role="status" kind="loading">正在更新登录会话…</WorkspaceState>}
    {page&&<WorkspaceList>{page.items.map(item=><li key={item.id} data-login-session={item.id}>
      <span>{item.current?"当前登录":"其他登录"} · {item.source==="oidc"?"企业登录":"密码登录"} · {new Date(item.createdAt).toLocaleString()} · 到期 {new Date(item.expiresAt).toLocaleString()}</span>
      {!item.current&&<UiButton intent="secondary" type="button" disabled={busy} onClick={()=>revoke(item.id)}>撤销此登录</UiButton>}
    </li>)}</WorkspaceList>}
    <div className="tenant-admin-actions"><UiButton intent="secondary" type="button" disabled={busy||!page} onClick={()=>revoke()}>撤销其他所有登录</UiButton><UiButton intent="secondary" type="button" disabled={busy} onClick={()=>setRevision(value=>value+1)}>刷新登录会话</UiButton><UiButton intent="secondary" type="button" disabled={busy||cursors.length===1} onClick={()=>setCursors(value=>value.slice(0,-1))}>上一页登录</UiButton><UiButton intent="secondary" type="button" disabled={busy||!page?.nextCursor} onClick={()=>setCursors(value=>[...value,page!.nextCursor])}>下一页登录</UiButton></div>
  </WorkspaceSection>;
}
