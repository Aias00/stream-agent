export type ApiValue={accountKey?:string;passwordChangeRequired?:boolean;displayName?:string;authenticated?:boolean;csrfToken?:string;enabled?:boolean;connected?:boolean;authorizationUrl?:string;draftId?:string;error?:string};
export class GmailRequestError extends Error { constructor(code:string,public status?:number){super(code);} }
async function jsonRequest(path:string,options:RequestInit={},uncertain=false):Promise<ApiValue>{
 const abort=new AbortController(),timer=setTimeout(()=>abort.abort(),path.startsWith("/api/login/google/")?60000:10000);
 try{
  const response=await fetch(path,{...options,signal:abort.signal,credentials:"same-origin",cache:"no-store",redirect:"error",headers:{Accept:"application/json",...options.headers}});
  const type=(response.headers.get("Content-Type")||"").split(";")[0].trim().toLowerCase();
  if(type!=="application/json"&&!type.endsWith("+json")){
   console.warn("Gmail API returned a non-JSON response",{path,status:response.status,contentType:type,requestId:response.headers.get("CF-Ray")||response.headers.get("X-Request-ID")});
   throw new GmailRequestError(uncertain?(path.endsWith("/send/confirm")?"gmail_send_outcome_unknown":"gmail_draft_outcome_unknown"):"gmail_service_unavailable",response.status);
  }
  let value:ApiValue;
  try{value=await response.json();if(!value||typeof value!=="object"||Array.isArray(value))throw new Error();}
  catch{throw new GmailRequestError(uncertain?(path.endsWith("/send/confirm")?"gmail_send_outcome_unknown":"gmail_draft_outcome_unknown"):"gmail_service_unavailable",response.status);}
  if(!response.ok)throw new GmailRequestError(typeof value.error==="string"?value.error:uncertain?(path.endsWith("/send/confirm")?"gmail_send_outcome_unknown":"gmail_draft_outcome_unknown"):"gmail_service_unavailable",response.status);
  return value;
 }catch(error){if(error instanceof GmailRequestError)throw error;throw new GmailRequestError(uncertain?(path.endsWith("/send/confirm")?"gmail_send_outcome_unknown":"gmail_draft_outcome_unknown"):"gmail_service_unavailable");}
 finally{clearTimeout(timer);}
}
// Share only simultaneous session reads, never cache credentials across operations/accounts.
let sessionRead:Promise<ApiValue>|undefined;
function currentSession(){if(!sessionRead){sessionRead=jsonRequest("/api/login/session").finally(()=>{sessionRead=undefined;});}return sessionRead;}
export async function gmailRequest<T=ApiValue>(path:string,body?:unknown,expectedAccount?:string):Promise<T>{
 const session=await currentSession();
 if(session.authenticated!==true||typeof session.csrfToken!=="string")throw new GmailRequestError("login_session_required");
 if(expectedAccount&&session.accountKey!==expectedAccount)throw new GmailRequestError("login_account_changed");
 const value=await jsonRequest(`/api/login/google/${path}`,{method:body===undefined?"GET":"POST",headers:{"Content-Type":"application/json","X-CSRF-Token":session.csrfToken,...(session.accountKey?{"X-Mail-Account":session.accountKey}:{})},body:body===undefined?undefined:JSON.stringify(body)},path==="drafts"||path==="send/confirm");
 if(path==="drafts"&&(typeof value.draftId!=="string"||!value.draftId))throw new GmailRequestError("gmail_draft_outcome_unknown");
 return value as T;
}
export const errors:Record<string,string>={gmail_service_unavailable:"邮件接入服务暂时不可用，请稍后重试。",login_session_required:"中台登录已失效，请重新登录后继续。",login_session_expired:"中台登录已失效，请重新登录后继续。",invalid_login_csrf:"登录验证已更新，请刷新页面后重试。",gmail_callback_not_registered:"当前访问地址尚未配置 Google 回调，请使用管理员配置的接入地址。",gmail_not_connected:"请先连接 Gmail。",gmail_upstream_rejected:"Google 拒绝了授权或请求，请重新连接 Gmail。",gmail_upstream_unavailable:"暂时无法连接 Google，请稍后重试。",gmail_draft_outcome_unknown:"创建结果尚不确定，请先检查 Gmail 草稿箱；重复点击不会再创建一封。",gmail_draft_in_progress:"此草稿正在创建，请稍后检查草稿箱。"};

export async function gmailSession(){return jsonRequest("/api/login/session");}
