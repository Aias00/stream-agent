import {WorkspaceList, WorkspaceState} from './WorkspaceContent';
import {useEffect,useState} from "react";
import type {ChatController,ChatRun,RouteCall,RunRouting} from "/chat-controller.js";
import "./routing-flow.css";

const labels:Record<RouteCall["state"],string>={DISPATCHED:"调用中",COMPLETED:"已完成",FAILED:"失败",CANCELLED:"已取消",UNKNOWN:"状态待核对"};
const running=(run:ChatRun)=>run.status==="CREATED"||run.status==="RUNNING";
export function RoutingFlow({controller,run,ready}:{controller:ChatController;run:ChatRun;ready:boolean}){
  const [open,setOpen]=useState(false);
  const [result,setResult]=useState<{id:string;data?:RunRouting;error?:string}>();
  useEffect(()=>{
    if(!open||!ready)return;
    const abort=new AbortController();let timer:ReturnType<typeof setTimeout>;
    const load=async()=>{
      try{const section=await controller.getRunRouting(run.id,{signal:abort.signal});
        if(!abort.signal.aborted)setResult({id:run.id,data:section.data??undefined,error:section.error});
      }catch{if(!abort.signal.aborted)setResult({id:run.id,error:"暂时无法读取路由记录"});}
      if(!abort.signal.aborted&&running(run))timer=setTimeout(load,2500);
    };
    void load();return()=>{abort.abort();clearTimeout(timer);};
  },[controller,run.id,run.status,ready,open]);
  const data=result?.id===run.id?result.data:undefined;
  const calls=data?.calls??[];
  return <details className="routing-flow" open={open} onToggle={event=>setOpen(event.currentTarget.open)}>
    <summary>路由流转{data&&<span>{data.total} 次调用</span>}</summary>
    <div className="routing-flow-body">
      {!ready?<p>连接恢复后读取路由记录</p>:result?.id===run.id&&result.error?<WorkspaceState role="status">{result.error}</WorkspaceState>:!data?<p>正在读取路由记录…</p>:!calls.length?<WorkspaceState kind="empty">暂无路由记录。历史任务不会按当前配置补绘。</WorkspaceState>:<>
        <WorkspaceList ordered className="routing-calls">{calls.map((call,index)=>{
          const state=call.state==="DISPATCHED"&&!running(run)?"UNKNOWN":call.state;
          return <li key={call.call_id} data-state={state}>
            <div className="routing-call-heading"><span>调用 {data.total-index}</span><span>{labels[state]}</span>{call.finished_at>0&&<span>{Math.max(0,(call.finished_at-call.admitted_at)/1000).toFixed(1)} s</span>}</div>
            <div className="routing-stage" aria-label={`Agent 经 ${call.route_id||"默认路由"} 调用 ${call.model_name}，${labels[state]}`}>
              <div className="routing-node"><small>Agent</small><strong>{call.agent_id||"默认 Agent"}</strong></div>
              <svg className="routing-wire" viewBox="0 0 80 24" aria-hidden="true"><path d="M0 12H80"/></svg>
              <div className="routing-node"><small>路由</small><strong>{call.route_id||"default"}</strong></div>
              <svg className="routing-wire" viewBox="0 0 80 24" aria-hidden="true"><path d="M0 12H80"/></svg>
              <div className="routing-node"><small>{call.provider_label||"兼容接口"}</small><strong>{call.model_name||"未记录模型"}</strong><small>{call.protocol}</small></div>
            </div>
          </li>;
        })}</WorkspaceList>
        {data.truncated&&<p>显示最近 {calls.length} 次，共 {data.total} 次。</p>}
        <p className="routing-caveat">展示中台实际选择的路由和模型；上游网关内部的供应商分派尚未回传。</p>
      </>}
    </div>
  </details>;
}
