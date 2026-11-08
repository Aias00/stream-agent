import {object,taskIdentifier,StreamAgentError,type JsonObject} from './protocol.js';
export interface RouteTarget { id:string;version:string }
export interface RouteRequest { text?:string;task_type?:string;channel?:string;target?:RouteTarget;input?:JsonObject;business_reference?:JsonObject;delegation_id?:string;context_refs?:{resource_id:string;revision:number;sha256:string}[] }
export interface RouteDecision { outcome:'SELECTED'|'NO_MATCH'|'AMBIGUOUS'|'UNAVAILABLE'|'NEEDS_INPUT'|'SHADOW_ONLY';source:'EXPLICIT'|'RULE'|'DEFAULT'|'NONE';target:RouteTarget|null;ruleIds:string[];reason:string;missingFields:string[] }
export interface RouteEvaluation { binding_revision:number;mode:'ACTIVE'|'SHADOW';policy_id:string;policy_version:string;policy_hash:string;decision:RouteDecision;proposal:RouteDecision }
export interface RouteReceipt extends RouteEvaluation { id:string;duration_ms:number;created_at:number;task_id?:string;links?:{task:string;events:string;result:string} }
const outcomes=['SELECTED','NO_MATCH','AMBIGUOUS','UNAVAILABLE','NEEDS_INPUT','SHADOW_ONLY'];
function decision(value:unknown):value is RouteDecision {
 if(!object(value)||!outcomes.includes(String(value.outcome))||!['EXPLICIT','RULE','DEFAULT','NONE'].includes(String(value.source))||typeof value.reason!=='string'||!Array.isArray(value.ruleIds)||!value.ruleIds.every(v=>typeof v==='string')||!Array.isArray(value.missingFields)||!value.missingFields.every(v=>typeof v==='string'))return false;
 if(value.target!==null&&(!object(value.target)||typeof value.target.id!=='string'||!/^[A-Za-z0-9_.-]{1,100}$/.test(value.target.id)||typeof value.target.version!=='string'||!/^[A-Za-z0-9_.-]{1,32}$/.test(value.target.version)))return false;
 return value.outcome!=='SELECTED'||value.target!==null;
}
export function validateRouteEvaluation(raw:unknown):RouteEvaluation {
 if(!object(raw)||!Number.isSafeInteger(raw.binding_revision)||Number(raw.binding_revision)<1||!['ACTIVE','SHADOW'].includes(String(raw.mode))||typeof raw.policy_id!=='string'||!/^[A-Za-z0-9_.-]{1,64}$/.test(raw.policy_id)||typeof raw.policy_version!=='string'||!/^[A-Za-z0-9_.-]{1,32}$/.test(raw.policy_version)||typeof raw.policy_hash!=='string'||!/^[a-f0-9]{64}$/.test(raw.policy_hash)||!decision(raw.decision)||!decision(raw.proposal))throw new StreamAgentError('INVALID_RESPONSE');return raw as unknown as RouteEvaluation;
}
export function validateRouteReceipt(raw:unknown):RouteReceipt {
 validateRouteEvaluation(raw);
 if(!object(raw)||!taskIdentifier(raw.id)||!Number.isSafeInteger(raw.duration_ms)||Number(raw.duration_ms)<0||!Number.isSafeInteger(raw.created_at)||Number(raw.created_at)<0)throw new StreamAgentError('INVALID_RESPONSE');
 const selected=(raw.decision as unknown as RouteDecision).outcome==='SELECTED';
 if(selected!==('task_id' in raw)||selected&&(!taskIdentifier(raw.task_id)||!object(raw.links)||raw.links.task!==`/api/v3/tasks/${raw.task_id}`||raw.links.events!==`/api/v3/tasks/${raw.task_id}/events`||raw.links.result!==`/api/v3/tasks/${raw.task_id}/result`))throw new StreamAgentError('INVALID_RESPONSE');
 return raw as unknown as RouteReceipt;
}
