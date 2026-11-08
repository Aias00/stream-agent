import { object, StreamAgentError } from './protocol.js';
export interface CapacityBucket { resource: string; active: number; limit: number; available: number; can_submit: boolean }
export interface ExecutionCapacity { protocol_version: '1'; advisory: true; tasks: CapacityBucket; executions: CapacityBucket; max_running: number; dispatch_available: number; retry_after_seconds: number }
export function validateCapacity(value: unknown): ExecutionCapacity {
  const integer = (v: unknown): v is number => Number.isSafeInteger(v) && (v as number) >= 0 && (v as number) <= 2147483647;
  if (!object(value) || value.protocol_version !== '1' || value.advisory !== true || !integer(value.max_running) || value.max_running < 1
    || !integer(value.dispatch_available) || value.dispatch_available > value.max_running || !integer(value.retry_after_seconds)) throw new StreamAgentError('INVALID_RESPONSE');
  for (const name of ['tasks','executions']) {
    const b=value[name];
    if (!object(b) || b.resource!==name || !integer(b.active) || !integer(b.limit) || b.limit < 1 || !integer(b.available)
      || b.available!==Math.max(0,b.limit-b.active) || b.can_submit!==(b.available>0)) throw new StreamAgentError('INVALID_RESPONSE');
  }
  return value as unknown as ExecutionCapacity;
}
export interface CapacityFeedback { retryable: boolean; retryAfterMs: number; reason?: string }
/** Bounded, sanitized feedback. Never retain the raw problem body or upstream message. */
export async function capacityFeedback(response: Response): Promise<CapacityFeedback> {
  const header=response.headers.get('retry-after');
  let seconds=header===null?1:/^\d+$/.test(header)?Number(header):(Date.parse(header)-Date.now())/1000;
  if (!Number.isFinite(seconds) || seconds<0) seconds=1;
  const result:CapacityFeedback={retryable:[429,502,503,504].includes(response.status),retryAfterMs:Math.min(3600000,seconds*1000)};
  const reader=response.body?.getReader();if (!reader)return result;
  try {
    const chunks:Uint8Array[]=[];let size=0;
    for (;;) {const next=await reader.read();if(next.done)break;size+=next.value.length;if(size>8192)return result;chunks.push(next.value);}
    const bytes=new Uint8Array(size);let offset=0;for(const chunk of chunks){bytes.set(chunk,offset);offset+=chunk.length;}
    const value:unknown=JSON.parse(new TextDecoder('utf-8',{fatal:true}).decode(bytes));
    if(object(value)) {
      if(typeof value.code==='string' && /^[A-Z_]{1,100}$/.test(value.code))result.reason=value.code;
      if(value.retryable===false)result.retryable=false;
      if(header===null && Number.isSafeInteger(value.retry_after_seconds) && (value.retry_after_seconds as number)>=0)
        result.retryAfterMs=Math.min(3600000,(value.retry_after_seconds as number)*1000);
    }
  }catch { /* Missing/non-JSON feedback retains legacy HTTP behavior. */ }
  finally {await reader.cancel().catch(()=>{});reader.releaseLock();}
  return result;
}
