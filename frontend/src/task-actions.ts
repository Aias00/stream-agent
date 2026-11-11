/** Versioned UI hints only; every mutation must be independently authorized by its backend. */
export type TaskAction="answer"|"supplement"|"retry"|"stop";
export type TaskActionDescriptor={id:TaskAction;enabled:boolean;reason?:string;input?:{maxLength:number;question?:string;reference?:string}};
export type TaskInteraction={version:1;target:{id:string};state:"READY"|"STOPPING";actions:TaskActionDescriptor[]};
const ids=new Set<TaskAction>(["answer","supplement","retry","stop"]);
export function taskInteraction(value:unknown,target:string):TaskInteraction|null{
 if(!value||typeof value!=="object")return null;const v=value as TaskInteraction;
 if(v.version!==1||v.target?.id!==target||!["READY","STOPPING"].includes(v.state)||!Array.isArray(v.actions)||v.actions.length>4)return null;
 const seen=new Set<string>();
 for(const a of v.actions){if(!a||!ids.has(a.id)||seen.has(a.id)||typeof a.enabled!=="boolean"||a.reason!==undefined&&(typeof a.reason!=="string"||a.reason.length>200))return null;seen.add(a.id);
  if(a.input&&(typeof a.input!=="object"||!Number.isInteger(a.input.maxLength)||a.input.maxLength<1||a.input.maxLength>4000||a.input.question!==undefined&&(typeof a.input.question!=="string"||a.input.question.length>65536)||a.input.reference!==undefined&&(typeof a.input.reference!=="string"||a.input.reference.length>128)))return null;
  if(a.enabled&&["answer","supplement"].includes(a.id)&&!a.input)return null;
  if(a.id==="answer"&&a.enabled&&(!a.input?.reference||!a.input.question))return null;
  if(v.state==="STOPPING"&&a.enabled&&a.id!=="stop")return null;
 }
 return v;
}
