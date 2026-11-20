import {WorkspaceState} from './WorkspaceContent';
import {UiButton,UiLink} from "./ui";
import {GmailSend} from "./GmailSend";
import {useEffect,useRef,useState} from "react";

import {gmailRequest as request,GmailRequestError,errors} from "./gmail-api";

export function GmailDraft({subject,body}:{subject:string;body:string}){
 const [sendBusy,setSendBusy]=useState(false);
 const [connected,setConnected]=useState(false),[enabled,setEnabled]=useState(false),[busy,setBusy]=useState(false),[message,setMessage]=useState(""),[saved,setSaved]=useState(false);
 const operation=useRef((globalThis.crypto?.randomUUID?.() || `draft-${Date.now()}-${Math.random().toString(36).slice(2)}`));
 useEffect(()=>{operation.current=(globalThis.crypto?.randomUUID?.() || `draft-${Date.now()}-${Math.random().toString(36).slice(2)}`);setSaved(false);setMessage("");},[subject,body]);
 useEffect(()=>{let active=true;request("status").then(s=>{if(active){setEnabled(s.enabled===true);setConnected(s.connected===true);if(new URLSearchParams(window.location.search).get("gmail")==="authorization_failed")setMessage("Google 授权未完成，请确认回调地址、测试用户和授权权限后重新连接。");}}).catch(()=>{});return()=>{active=false;};},[]);
 const run=async(action:()=>Promise<void>)=>{setBusy(true);setMessage("");try{await action();}catch(e){const code=e instanceof Error?e.message:"创建失败";setMessage((errors[code]||"邮件请求未完成，请稍后重试。")+(e instanceof GmailRequestError&&e.status?`（HTTP ${e.status}）`:""));}finally{setBusy(false);}};
 if(!enabled)return <UiLink intent="ghost" href="/settings/mail">前往邮箱设置</UiLink>;
 return <div className="gmail-draft">
  {connected&&<GmailSend subject={subject} body={body} request={request} disabled={busy} onBusy={setSendBusy}/>}
  <details className="gmail-more"><summary>更多</summary><div className="gmail-more-menu">
  <UiButton type="button" intent="ghost" className="text-action" disabled={busy||sendBusy||saved} onClick={()=>void run(async()=>{
   if(!connected){window.location.assign("/settings/mail");return;}
   // Reserve the browsing context synchronously inside the user click, before any await.
   let mailbox:Window|null=null;
   try{mailbox=window.open("about:blank","_blank");if(mailbox){mailbox.opener=null;mailbox.document.title="正在保存邮件…";mailbox.document.body.textContent="正在保存邮件，完成后自动进入 Gmail 草稿箱…";}}catch{mailbox?.close();mailbox=null;}
   try{await request("drafts",{operationId:operation.current,subject,body});}
   catch(error){if(mailbox&&!mailbox.closed)mailbox.close();throw error;}
   setSaved(true);
   let opened=false;
   if(mailbox&&!mailbox.closed){try{mailbox.location.replace("https://mail.google.com/mail/#drafts");opened=true;try{mailbox.focus();}catch{/* Browser controls tab focus. */}}catch{/* Keep the saved receipt and offer a manual link. */}}
   setMessage(opened?"完整邮件已保存，已在新窗口打开 Gmail 草稿箱。":"完整邮件已保存。浏览器未允许自动打开新窗口，请点击下方入口进入 Gmail 草稿箱。");
  })}>{busy?"正在处理…":saved?"草稿已创建":connected?"保存邮件并打开 Gmail":"前往邮箱设置"}</UiButton>
  {saved&&<UiLink intent="ghost" href="https://mail.google.com/mail/#drafts" target="_blank" rel="noopener noreferrer">打开 Gmail 草稿箱</UiLink>}
  <UiLink intent="ghost" href="/settings/mail">邮箱与发送设置</UiLink>
  </div></details>
  {message&&<WorkspaceState role="status">{message}</WorkspaceState>}
 </div>;
}
