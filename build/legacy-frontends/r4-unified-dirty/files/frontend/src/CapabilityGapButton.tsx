import {WorkspaceState} from './WorkspaceContent';
import {useRef,useState} from "react";
import {ChatButton as Button} from "./ui";
import type {CapabilityGap,ChatController} from "/chat-controller.js";
import "./personal-tasks.css";

export function CapabilityGapButton({controller,gap}:{controller:ChatController;gap:CapabilityGap}) {
  const active=useRef(false);
  const [busy,setBusy]=useState(false),[recorded,setRecorded]=useState(false),[error,setError]=useState("");
  async function create() {
    if(active.current || recorded)return;
    active.current=true;setBusy(true);setError("");
    try {await controller.createCapabilityGap(gap.text,gap.source,gap.sessionId);setRecorded(true);}
    catch(reason){if((reason as Error).name!=="AbortError")setError((reason as Error).message);}
    finally{active.current=false;setBusy(false);}
  }
  return <div className="capability-gap-action">{recorded?<WorkspaceState role="status">已记录，等待管理员配置</WorkspaceState>:<Button type="button" disabled={busy} onClick={()=>void create()}>{busy?"正在记录…":"为这个需求起草 Agent"}</Button>}{error&&<WorkspaceState role="alert">{error}</WorkspaceState>}</div>;
}
