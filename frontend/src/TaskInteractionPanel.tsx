import {WorkspaceSection, WorkspaceState} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {UiButton,UiTextarea} from "./ui";
// Adapted from OpenSuperAgent task detail composer; Apache-2.0.
// Copyright 2026 OpenSuperAgent contributors. See vendor/opensuperagent/NOTICE.
import {useState} from "react";
import {Send,Square,RotateCcw} from "./icons";
import type {TaskAction,TaskInteraction} from "./task-actions";
export type {TaskAction} from "./task-actions";
type Props={busy:boolean;interaction:TaskInteraction|null;onAction:(action:TaskAction,text:string)=>Promise<boolean>};
/** Rendering only: backend descriptors never grant mutation authority. */
export function TaskInteractionPanel({busy,interaction,onAction}:Props){
 const [text,setText]=useState("");
 const enabled=(id:TaskAction)=>interaction?.actions.find(a=>a.id===id&&a.enabled);
 const answer=enabled("answer"),supplement=enabled("supplement"),input=answer?.input||supplement?.input;
 const question=answer?.input?.question,canSupplement=Boolean(supplement),canStop=Boolean(enabled("stop")),canRetry=Boolean(enabled("retry")),stopping=interaction?.state==="STOPPING";
 async function act(action:TaskAction){if(await onAction(action,text))setText("");}
 if(!interaction)return <WorkspaceState role="status">暂时无法读取任务操作，请刷新；执行状态仍可查看。</WorkspaceState>;
 return <WorkspaceSection className="task-interaction" aria-label="任务操作"><WorkspacePageHeader compact level={3} title={stopping?"正在停止本次执行":question?"需要你补充":"继续推进"}/>
 {question&&<p className="task-question">{question}</p>}
 {stopping?<div><WorkspaceState role="status">停止请求已保存，正在确认取消结果；不会继续派发本次审阅。</WorkspaceState><UiButton intent="secondary" type="button" className="admin-button secondary" disabled={busy} onClick={()=>void act("stop")}>核对停止结果</UiButton></div>:<>
 {(question||canSupplement)&&<><UiTextarea aria-label={question?"审阅事项人工回答":"补充任务要求"} maxLength={input?.maxLength} value={text} disabled={busy} onChange={e=>setText(e.target.value)} placeholder={question?"回答当前问题…":"补充审阅重点或后续要求…"}/><p className="admin-muted">{question?"回答将关联当前问题并进入续办队列。":"补充内容会保存为后续分析任务，不会打断当前模型调用。"}</p></>}
 <div className="task-composer-actions"><div>{canStop&&<UiButton intent="secondary" type="button" className="admin-button secondary task-stop" disabled={busy} onClick={()=>void act("stop")}><Square size={14}/>停止本次执行</UiButton>}{canRetry&&<UiButton intent="secondary" type="button" className="admin-button secondary" disabled={busy} onClick={()=>void act("retry")}><RotateCcw size={14}/>恢复失败执行</UiButton>}</div>{(question||canSupplement)&&<UiButton intent="primary" type="button" className="admin-button primary" disabled={busy||!text.trim()} onClick={()=>void act(question?"answer":"supplement")}><Send size={14}/>{question?"提交回答并续办":"保存补充并排队"}</UiButton>}</div>
 </>}
 </WorkspaceSection>;
}
