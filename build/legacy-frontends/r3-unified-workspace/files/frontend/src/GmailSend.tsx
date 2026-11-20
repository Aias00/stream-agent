import {WorkspaceDialog, WorkspaceSection, WorkspaceState} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {UiSelect,UiButton,UiInput,UiTextarea} from "./ui";
import {useEffect,useRef,useState} from "react";
import {createPortal} from "react-dom";
import {X} from "lucide-react";
type Preview={operationId:string;confirmationToken:string;from:string;to:string[];cc:string[];subject:string;body:string;expiresAt:number;status:string};
type Props={subject:string;body:string;request:(path:string,body?:unknown)=>Promise<unknown>;disabled:boolean;onBusy:(busy:boolean)=>void};
const id=()=>crypto.randomUUID();
const errors:Record<string,string>={gmail_alias_permission_required:"请重新授权 Gmail，以读取已验证的代发地址。",gmail_sender_not_verified:"所选发件地址未验证或已被移除，请刷新地址列表。",gmail_senders_unavailable:"暂时无法读取 Gmail 发件地址，请稍后刷新。",invalid_gmail_recipients:"请输入有效邮箱地址；多个地址用逗号分隔，最多 20 个。",gmail_profile_unavailable:"无法确认 Gmail 发件账号，请检查 Gmail API 和账号授权。",gmail_account_changed:"绑定的 Google 账号已变化，请取消本次确认后重新准备。",gmail_confirmation_expired:"确认已过期，请重新准备邮件。",gmail_send_outcome_unknown:"发送结果尚未确认，请先检查 Gmail 已发送邮件；核对回执不会重复发送。",gmail_operation_conflict:"邮件内容与原操作不一致，请取消后重新准备。",gmail_not_connected:"请先连接 Gmail。",gmail_upstream_unavailable:"暂时无法连接 Google，请稍后重试。"};
export function GmailSend({subject,body,request,disabled,onBusy}:Props){
 const [open,setOpen]=useState(false),[to,setTo]=useState(""),[cc,setCc]=useState(""),[preview,setPreview]=useState<Preview|null>(null),[busy,setBusy]=useState(false),[locked,setLocked]=useState(false),[sent,setSent]=useState(false),[message,setMessage]=useState("");
 const [senders,setSenders]=useState<{email:string;primary:boolean;defaultSender:boolean}[]>([]),[from,setFrom]=useState(""),[needsAuth,setNeedsAuth]=useState(false),[loadingSenders,setLoadingSenders]=useState(false),[senderVersion,setSenderVersion]=useState(0),[senderError,setSenderError]=useState("");
 const sendersLoadedAt=useRef(0);
 useEffect(()=>{if(!open||locked||Date.now()-sendersLoadedAt.current<60000)return;let active=true;setLoadingSenders(true);setSenderError("");
 const choiceEpoch=epoch.current;
 const senderRequest=request("senders").then(raw=>{const value=raw as {items:{email:string;primary:boolean;defaultSender:boolean}[];requiresAuthorization:boolean};if(!Array.isArray(value.items)||value.items.some(v=>typeof v.email!=="string"))throw Error();return value;});
 const preferenceRequest=defaultLoaded.current?Promise.resolve(null):request("preferences").then(raw=>raw as {defaultSender:string;stale:boolean}).catch(()=>null);
 Promise.all([senderRequest,preferenceRequest]).then(([value,pref])=>{if(!active)return;setSenders(value.items);setNeedsAuth(value.requiresAuthorization===true);sendersLoadedAt.current=Date.now();
 if(!defaultLoaded.current){defaultLoaded.current=true;if(pref&&choiceEpoch===epoch.current&&pref.defaultSender&&!pref.stale){setFrom(pref.defaultSender);if(!value.items.some(v=>v.email.toLowerCase()===pref.defaultSender.toLowerCase()))setSenderError("默认发件地址已不可用，请前往邮箱设置更新。");}}
 }).catch(()=>{if(active)setSenderError("发件地址读取失败，可继续使用主邮箱，或刷新重试。");}).finally(()=>{if(active)setLoadingSenders(false);});return()=>{active=false;};},[open,locked,senderVersion,request]);
 const dialog=useRef<HTMLDialogElement>(null),trigger=useRef<HTMLButtonElement>(null);
 useEffect(()=>{if(!open)return;const element=dialog.current;const previousOverflow=document.documentElement.style.overflow;element?.showModal();document.documentElement.style.overflow="hidden";return()=>{element?.close();document.documentElement.style.overflow=previousOverflow;trigger.current?.focus({preventScroll:true});};},[open]);
 const operation=useRef(id()),inflight=useRef(false),defaultLoaded=useRef(false);const epoch=useRef(0);
 useEffect(()=>{if(!locked){epoch.current++;operation.current=id();setPreview(null);setMessage("");}},[subject,body]);
 function edit(change:()=>void){change();epoch.current++;operation.current=id();setPreview(null);setMessage("");}
 const recipients=(value:string)=>value.split(/[,;\n]/).map(v=>v.trim()).filter(Boolean);
 async function act(confirm:boolean){if(inflight.current)return;inflight.current=true;setBusy(true);onBusy(true);setMessage("");const version=epoch.current;
  try{if(!confirm){const value=await request("send/prepare",{operationId:operation.current,to:recipients(to),cc:recipients(cc),subject,body,...(from?{from}:{})}) as Preview;if(version!==epoch.current)return;
    if(value.operationId!==operation.current||!["PREPARED","SENT"].includes(value.status))throw Error("gmail_operation_conflict");
    if(value.status==="SENT"){setSent(true);setLocked(true);setMessage("这封邮件已发送。");return;}
    if(from&&value.from.toLowerCase()!==from.toLowerCase())throw Error("gmail_operation_conflict");
    if(!value.from||!value.confirmationToken||!Array.isArray(value.to)||!Array.isArray(value.cc)||value.subject!==subject||value.body!==body)throw Error("gmail_operation_conflict");setPreview(value);
   }else if(preview){setLocked(true);const value=await request("send/confirm",{operationId:preview.operationId,confirmationToken:preview.confirmationToken}) as {status:string;messageId:string};if(value.status!=="SENT"||!value.messageId)throw Error("gmail_send_outcome_unknown");setSent(true);setMessage("邮件已通过 Gmail 发送，发送回执已保存。");}
  }catch(e){const code=e instanceof Error?e.message:"";if(confirm&&["gmail_sender_not_verified","gmail_alias_permission_required","gmail_account_changed","gmail_confirmation_expired"].includes(code)){setLocked(false);setPreview(null);operation.current=id();}setMessage(errors[code]||(confirm?errors.gmail_send_outcome_unknown:"邮件准备失败，请核对登录、网络和 Gmail 配置后重试。"));}
  finally{inflight.current=false;setBusy(false);onBusy(false);}
 }
 return <div className="gmail-send"><UiButton ref={trigger} type="button" intent="primary" className="text-action" disabled={disabled} aria-haspopup="dialog" aria-expanded={open} onClick={()=>setOpen(true)}>{busy?"邮件处理中…":sent?"查看发送结果":"发送邮件"}</UiButton>
 {!open&&(busy||message)&&<WorkspaceState role="status">{busy?"邮件正在后台处理，可继续使用页面。":message}</WorkspaceState>}
 {open&&createPortal(<WorkspaceDialog ref={dialog} className="gmail-send-dialog" aria-label="发送邮件" onKeyDown={event=>{if(event.key!=="Tab")return;const items=Array.from(event.currentTarget.querySelectorAll<HTMLElement>('button:not(:disabled), input:not(:disabled), textarea:not(:disabled), select:not(:disabled), a[href], [tabindex="0"]')).filter(el=>el.getClientRects().length>0);const first=items[0],last=items[items.length-1];if(!first){event.preventDefault();return;}if(event.shiftKey&&document.activeElement===first){event.preventDefault();last.focus();}else if(!event.shiftKey&&document.activeElement===last){event.preventDefault();first.focus();}}} onCancel={event=>{event.preventDefault();setOpen(false);}}>
 <WorkspacePageHeader title={<> {sent?"邮件已发送":preview?"确认发送邮件":"发送邮件"} </>} description={<> {sent?"Gmail 发送回执已保存。":preview?"核对发件人、收件人和完整内容后确认发送。":"使用已绑定的 Gmail 邮箱或已验证的代发地址。"} </>} actions={<> <UiButton type="button" intent="ghost" className="gmail-send-close" aria-label="关闭发送邮件" onClick={()=>setOpen(false)}><X size={20}/></UiButton> </>}/>
 <WorkspaceSection className="gmail-send-panel" aria-label="Gmail 发送邮件">
 {!sent&&<><label>发件地址<UiSelect aria-label="邮件发件地址" value={from} disabled={busy||locked} onChange={e=>{defaultLoaded.current=true;edit(()=>setFrom(e.target.value));}}><option value="">授权账号主邮箱</option>{from&&!senders.some(s=>s.email.toLowerCase()===from.toLowerCase())&&<option value={from}>{from}（已不可用，请重新选择）</option>}{senders.filter(s=>!s.primary).map(s=><option key={s.email} value={s.email}>{s.email}{s.defaultSender?"（Gmail 默认）":""}</option>)}</UiSelect></label>
 {loadingSenders&&<WorkspaceState role="status">正在加载代发地址，可先填写收件人和查看正文…</WorkspaceState>}
 {!locked&&<><UiButton type="button" intent="ghost" className="text-action" disabled={loadingSenders||busy} onClick={()=>{sendersLoadedAt.current=0;setSenderVersion(v=>v+1);}}>刷新发件地址</UiButton><a href="/settings/mail">管理邮箱与代发地址</a>{needsAuth&&<p>请在邮箱设置中补充代发授权。</p>}{senderError&&<WorkspaceState role="status">{senderError}</WorkspaceState>}</>}
 <label>收件人<UiInput aria-label="邮件收件人" value={to} disabled={busy||locked} onChange={e=>edit(()=>setTo(e.target.value))} placeholder="name@example.org"/></label><label>抄送（可选）<UiInput aria-label="邮件抄送" value={cc} disabled={busy||locked} onChange={e=>edit(()=>setCc(e.target.value))}/></label>
 {!preview&&<><label>主题<UiInput aria-label="邮件主题" readOnly value={subject}/></label><label>正文<UiTextarea aria-label="邮件正文" readOnly value={body} rows={8}/></label></>}
 {!preview&&<UiButton type="button" intent="primary" className="text-action" disabled={disabled||busy||!to.trim()||locked||Boolean(from)&&!senders.some(s=>s.email.toLowerCase()===from.toLowerCase())} onClick={()=>void act(false)}>{busy?"正在准备…":"预览并确认邮件"}</UiButton>}
 {preview&&<div className="gmail-send-preview"><h4>确认发送内容</h4><p>发件人：<strong>{preview.from}</strong></p><p>收件人：{preview.to.join(", ")}</p>{preview.cc.length>0&&<p>抄送：{preview.cc.join(", ")}</p>}<p>主题：{preview.subject}</p><UiTextarea aria-label="待发送邮件完整正文" readOnly value={preview.body} rows={12}/><p>点击确认后将真实发送此邮件。</p>
 <UiButton type="button" intent="primary" className="text-action" disabled={disabled||busy} onClick={()=>void act(true)}>{busy?"正在处理…":locked?"核对发送回执":"确认发送邮件"}</UiButton>
 {!locked&&<UiButton type="button" intent="secondary" className="text-action" disabled={busy} onClick={()=>edit(()=>setPreview(null))}>取消确认</UiButton>}</div>}</>}
 {message&&<WorkspaceState role="status">{message}</WorkspaceState>}{sent&&<a href="https://mail.google.com/mail/#sent" target="_blank" rel="noopener noreferrer">打开 Gmail 已发送邮件</a>}
 </WorkspaceSection>
 </WorkspaceDialog>,document.body)}
 </div>;
}
