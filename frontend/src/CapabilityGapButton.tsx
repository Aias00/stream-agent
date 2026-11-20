import {WorkspaceState} from './WorkspaceContent';
import {useRef,useState} from "react";
import {ChatButton as Button,UiLink} from "./ui";
import type {CapabilityGap,ChatController} from "/chat-controller.js";
import "./personal-tasks.css";

export function CapabilityGapButton({controller,gap}:{controller:ChatController;gap:CapabilityGap}) {
  const active=useRef(false);
  const [busy,setBusy]=useState(false),[recorded,setRecorded]=useState(""),[error,setError]=useState("");
  async function create() {
    if(active.current || recorded)return;
    active.current=true;setBusy(true);setError("");
    try {const created=await controller.createCapabilityGap(gap.text,gap.source,gap.sessionId);setRecorded(created.gapId);}
    catch(reason){if((reason as Error).name!=="AbortError")setError((reason as Error).message);}
    finally{active.current=false;setBusy(false);}
  }
  return <div className="capability-gap-action">{recorded?<div><WorkspaceState role="status">已记录，等待管理员配置</WorkspaceState><UiLink intent="ghost" href={`/?recoveryGap=${recorded}`}>查看请求并返回对话</UiLink></div>:<Button intent="ghost" type="button" disabled={busy} onClick={()=>void create()}>{busy?"正在记录…":"为这个需求起草 Agent"}</Button>}{error&&<WorkspaceState role="alert">{error}</WorkspaceState>}</div>;
}
