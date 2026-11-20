import {useState} from "react";
import {ChatButton as Button,UiLink} from "./ui";
import type {ChatController,GapRecovery} from "/chat-controller.js";
export function CapabilityRequests({controller}:{controller:ChatController}) {
 const [items,setItems]=useState<{gapId:string;status:string;source:string;requirementText:string|null}[]>(),[selected,setSelected]=useState<GapRecovery>(),[error,setError]=useState(""),[busy,setBusy]=useState(false);
 async function refresh(id?:string) {
  if(busy)return;setBusy(true);setError("");
  try {if(id)setSelected(await controller.accountGapRecovery(id));else setItems((await controller.accountGaps()).items);}
  catch {setError("暂时无法读取你的配置请求，请检查登录后重试。");}
  finally {setBusy(false);}
 }
 async function renew() {
  const original=items?.find(item=>item.gapId===selected?.gapId);
  if(!selected?.requirementText||!original||busy)return;
  setBusy(true);setError("");
  try {await controller.createCapabilityGap(selected.requirementText,original.source,selected.sessionId||undefined);setSelected(await controller.accountGapRecovery(selected.gapId));}
  catch {setError("暂时无法更新请求身份验证，请返回原对话检查登录和权限后重新记录需求。");}
  finally {setBusy(false);}
 }
 return <details className="capability-requests"><summary>我的配置请求</summary>
  <Button type="button" disabled={busy} onClick={()=>void refresh()}>刷新我的请求</Button>
  {items?.length===0&&<p>你还没有配置请求。</p>}
  {items?.map(item=><article key={item.gapId}><p>{item.requirementText??"原文已过期"} · {({OPEN:"待处理",CONFIGURING:"配置中",RESOLVED:"已解决",EXPIRED:"已过期"} as Record<string,string>)[item.status]??item.status}</p><Button type="button" disabled={busy} onClick={()=>void refresh(item.gapId)}>查看可用配置</Button></article>)}
  {selected&&<div role="status"><p>{selected.status==="RESOLVED"&&selected.usable?"已解决，配置当前可用，可返回对话确认目标后重试。":selected.status==="RESOLVED"?"配置或权限已变化，请联系管理员重新核对。":"等待管理员配置。"}</p><p>当前可选 Agent：{selected.choices.map(a=>a.name).join("、")||"暂无已授权且可用的 Agent"}</p>{selected.reasonCode==="REQUESTER_REVALIDATION_REQUIRED"&&<><p>此记录的身份验证需要更新，更新后请管理员重新校验。</p><Button type="button" disabled={busy} onClick={()=>void renew()}>更新请求身份验证</Button></>}{selected.status!=="EXPIRED"&&<UiLink href={`/?recoveryGap=${selected.gapId}`}>返回原对话重试</UiLink>}</div>}
  {error&&<p role="alert">{error}</p>}
 </details>;
}
