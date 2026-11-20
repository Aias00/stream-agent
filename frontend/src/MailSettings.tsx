import {confirmAction} from './confirm-actions';
import {WorkspaceList, WorkspaceSection, WorkspaceState, WorkspaceTable, WorkspaceToolbar} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {UiSelect,UiButton} from "./ui";
import {useEffect,useRef,useState} from "react";
import {gmailRequest,gmailSession,errors} from "./gmail-api";
import "./mail-settings.css";
type Sender={email:string;primary:boolean;defaultSender:boolean};type Preference={defaultSender:string;revision:number;stale:boolean};type Delivery={operationId:string;status:string;messageId?:string;createdAt:number};
const labels:Record<string,string>={SENT:"已发送",UNKNOWN:"结果未知",PREPARED:"待确认",EXPIRED:"确认已过期"};
export default function MailSettings(){
 const [owner,setOwner]=useState(""),[name,setName]=useState(""),[authReady,setAuthReady]=useState(false),[enabled,setEnabled]=useState(false),[connected,setConnected]=useState(false),[senders,setSenders]=useState<Sender[]>([]),[needsAuth,setNeedsAuth]=useState(false),[pref,setPref]=useState<Preference|null>(null),[selected,setSelected]=useState(""),[history,setHistory]=useState<Delivery[]>([]),[busy,setBusy]=useState(false),[loading,setLoading]=useState(false),[error,setError]=useState(""),[notice,setNotice]=useState(""),[version,setVersion]=useState(0);const epoch=useRef(0);
 useEffect(()=>{const result=new URLSearchParams(location.search).get("gmail");if(result==="connected")setNotice("Gmail 授权已更新。");if(result==="authorization_failed")setError("Google 授权未完成，请核对测试用户、回调地址和授权权限后重试。");},[]);
 useEffect(()=>{let active=true;gmailSession().then(s=>{if(!active)return;if(s.authenticated&&s.accountKey&&!s.passwordChangeRequired){setOwner(s.accountKey);setName(s.displayName||"");}setAuthReady(true);}).catch(()=>{if(active){setError("无法验证登录状态，请刷新重试。");setAuthReady(true);}});return()=>{active=false;};},[]);
 useEffect(()=>{if(!owner)return;const v=++epoch.current;setLoading(true);setError("");const request=<T,>(p:string)=>gmailRequest<T>(p,undefined,owner);
 request<{enabled:boolean;connected:boolean}>("status").then(async status=>{if(v!==epoch.current)return;setEnabled(status.enabled);setConnected(status.connected);setSenders([]);setPref(null);setSelected("");setNeedsAuth(false);
 const results=await Promise.allSettled([request<Preference>("preferences"),request<{items:Delivery[]}>("deliveries"),...(status.connected?[request<{items:Sender[];requiresAuthorization:boolean}>("senders")]:[])]);if(v!==epoch.current)return;
 if(results.some(r=>r.status==="rejected"&&["login_account_changed","login_session_required","login_session_expired"].includes(r.reason?.message))){setOwner("");setSenders([]);setHistory([]);setError("登录账户已变更或失效，请重新登录。");return;}
 const preference=results[0];if(preference.status==="fulfilled"){setPref(preference.value as Preference);setSelected((preference.value as Preference).defaultSender);}else setError("默认发件地址读取失败，请刷新后再修改。");
 const records=results[1];if(records.status==="fulfilled")setHistory((records.value as {items:Delivery[]}).items);else{setHistory([]);setError("发送记录读取失败，请稍后刷新。");}
 if(status.connected){const result=results[2];if(result.status==="fulfilled"){const value=result.value as {items:Sender[];requiresAuthorization:boolean};setSenders(value.items);setNeedsAuth(value.requiresAuthorization);}else setError("Gmail 地址读取失败，请检查授权或稍后刷新。");}
 }).catch(e=>{if(v===epoch.current){setError(errors[(e as Error).message]||"邮箱设置加载失败，请重新登录后重试。");if((e as Error).message==="login_account_changed"|| (e as Error).message==="login_session_required"){setOwner("");setSenders([]);setHistory([]);}}}).finally(()=>{if(v===epoch.current)setLoading(false);});return()=>{epoch.current++;};
 },[owner,version]);
 async function act(action:"connect"|"aliases"|"disconnect"|"save"){
 if(busy||!owner)return;if(action==="disconnect"&&!await confirmAction("解除当前账号的 Gmail 绑定？之后无法创建草稿或发送，已发送邮件不受影响。"))return;
 setBusy(true);setError("");setNotice("");try{
 if(action==="connect"||action==="aliases"){const value=await gmailRequest<{authorizationUrl:string}>("start",{aliases:action==="aliases"},owner);const url=new URL(value.authorizationUrl);if(url.origin!=="https://accounts.google.com")throw Error();window.location.assign(url.href);return;}
 if(action==="disconnect"){await gmailRequest("disconnect",{},owner);setNotice("已解除 Gmail 绑定。");}
 if(action==="save"){if(!pref)return;const value=await gmailRequest<Preference>("preferences",{defaultSender:selected,expectedRevision:pref.revision},owner);setPref(value);setNotice("默认发件地址已保存，同账号跨设备生效。");}
 setVersion(v=>v+1);
 }catch(e){const code=(e as Error).message;if(["login_account_changed","login_session_required","login_session_expired"].includes(code)){setOwner("");setSenders([]);setHistory([]);}setError(code==="gmail_preference_conflict"?"设置已被其他设备修改，请刷新后重试。":errors[code]||"操作未完成，请刷新状态后核对。结果未确认时不要重复操作。");}finally{setBusy(false);}
 }
 const invalidDefault=Boolean(selected)&&!senders.some(s=>s.email.toLowerCase()===selected.toLowerCase());
 return <main className="mail-settings"><WorkspacePageHeader level={1} title="邮箱与发送" description={name?`${name} · 账号设置`:"账号设置"}/>
 {!authReady?<WorkspaceState role="status" kind="loading">正在恢复登录…</WorkspaceState>:!owner?<WorkspaceSection title={<> 请先登录中台账号 </>}><a href="/?after_login=mail">前往登录</a></WorkspaceSection>:<>
 {error&&<WorkspaceState role="alert" className="mail-notice">{error}</WorkspaceState>}{notice&&<WorkspaceState role="status" className="mail-notice">{notice}</WorkspaceState>}{loading&&<WorkspaceState role="status" kind="loading">正在读取邮箱设置…</WorkspaceState>}
 <WorkspaceSection title={<> Gmail 连接 </>}><p>{!enabled?"管理员尚未启用 Gmail 接入。":connected?"已连接 Gmail":"尚未连接 Gmail"}</p>{senders.find(s=>s.primary)&&<p>Google 主邮箱：<strong>{senders.find(s=>s.primary)!.email}</strong></p>}
 <WorkspaceToolbar className="mail-setting-actions">{enabled&&!connected&&<UiButton disabled={busy||loading} intent="primary" onClick={()=>void act("connect")}>连接 Gmail</UiButton>}{connected&&<><UiButton intent="secondary" disabled={busy||loading} onClick={()=>void act("aliases")}>{needsAuth?"授权读取代发地址":"更新 Google 授权"}</UiButton><UiButton disabled={busy||loading} intent="danger" onClick={()=>void act("disconnect")}>解除绑定</UiButton></>}<UiButton intent="secondary" disabled={busy||loading} onClick={()=>setVersion(v=>v+1)}>刷新设置</UiButton></WorkspaceToolbar>
 </WorkspaceSection>
 {connected&&<WorkspaceSection title={<> 发件地址 </>}><p>代发地址请先在 Gmail 设置 → 账号和导入 → 用这个地址发送邮件 中添加并验证。</p>{needsAuth&&<p>当前授权仅支持主邮箱。点击上方“授权读取代发地址”后，可读取已验证地址。</p>}
 <WorkspaceList>{senders.map(s=><li key={s.email}><strong>{s.email}</strong> · {s.primary?"主邮箱":"已验证代发地址"}{s.defaultSender?" · Gmail 默认":""}</li>)}</WorkspaceList>
 <label>中台默认发件地址<UiSelect aria-label="默认发件地址" value={selected} disabled={busy||loading||!pref} onChange={e=>setSelected(e.target.value)}><option value="">使用 Google 主邮箱</option>{invalidDefault&&<option value={selected}>{selected}（已不可用）</option>}{senders.filter(s=>!s.primary).map(s=><option key={s.email} value={s.email}>{s.email}</option>)}</UiSelect></label>
 {pref?.stale&&<p>Google 绑定已变化，请重新确认默认发件地址。</p>}{invalidDefault&&<WorkspaceState role="alert">原默认地址已不可用，请选择有效地址后保存。</WorkspaceState>}<UiButton disabled={busy||loading||!pref||invalidDefault} intent="primary" onClick={()=>void act("save")}>保存默认发件地址</UiButton><p>此默认值用于新准备的邮件，每封邮件仍可单独更换；已确认的内容不会被修改。</p></WorkspaceSection>}
 <WorkspaceSection title={<> 最近发送记录 </>}><p>最近 30 条操作。成功回执表示 Gmail 已接受发送，不代表收件人已收到。</p>{history.length?<div className="mail-history"><WorkspaceTable><thead><tr><th>时间</th><th>状态</th><th>操作／回执</th></tr></thead><tbody>{history.map(item=><tr key={item.operationId}><td>{new Date(item.createdAt).toLocaleString()}</td><td>{labels[item.status]||item.status}</td><td><code>{item.operationId}</code>{item.messageId&&<div>Message ID：{item.messageId}</div>}</td></tr>)}</tbody></WorkspaceTable></div>:<WorkspaceState kind="empty">暂无发送记录。</WorkspaceState>}<p>结果未知时请先核对 Gmail 已发送邮件，不要重新创建发送操作。</p><a href="https://mail.google.com/mail/#sent" target="_blank" rel="noopener noreferrer">打开 Gmail 已发送邮件 ↗</a></WorkspaceSection>
 </>}
 </main>;
}
