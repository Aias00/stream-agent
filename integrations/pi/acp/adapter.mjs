// Trusted ACP v1 adapter for the existing restricted Pi launcher. No installs, auth discovery,
// workspace writes, external terminals or permission grants are performed by this adapter.
import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { TextDecoder } from 'node:util';

const LIMIT = 1024 * 1024;
export function attachAcp(runtime, { input=process.stdin, output=process.stdout, tools=[], initial=Buffer.alloc(0) }={}) {
  const child=runtime.child, allowed=new Set(tools);
  let initialized=false, session=null, createId=null, promptId=null, stopReason=null, settled=false, dead=false, prompted=false;
  let outputChain=Promise.resolve(), queuedBytes=0;
  const write=frame=>{
    const data=JSON.stringify(frame)+'\n';
    if(Buffer.byteLength(data)>LIMIT)throw new Error('ACP_OUTPUT_LIMIT');
    queuedBytes+=Buffer.byteLength(data);if(queuedBytes>2*LIMIT)throw new Error('ACP_QUEUE_LIMIT');
    child.stdout.pause();
    outputChain=outputChain.then(async()=>{try{if(!output.write(data))await once(output,'drain');}finally{queuedBytes-=Buffer.byteLength(data);if(queuedBytes<65536&&!dead)child.stdout.resume();}});
    outputChain.catch(()=>{void close();});
  };
  const result=(id,value)=>write({jsonrpc:'2.0',id,result:value});
  const error=(id,code,message)=>write({jsonrpc:'2.0',id,error:{code,message}});
  const notify=(method,params)=>write({jsonrpc:'2.0',method,params});
  const native=frame=>{const bytes=JSON.stringify(frame)+'\n';if(Buffer.byteLength(bytes)>LIMIT)throw new Error('ACP_INPUT_LIMIT');child.stdin.write(bytes);};
  const close=async()=>{if(dead)return;dead=true;await runtime.close();};
  const protocolFailure=(reason='INVALID_FRAME')=>{
    if(reason instanceof Error)reason=reason.message;
    if(!new Set(['FRAME_LIMIT','ACP_INPUT_LIMIT','ACP_OUTPUT_LIMIT','ACP_QUEUE_LIMIT','TOOL_NOT_ALLOWED','INVALID_FRAME']).has(reason))reason='INVALID_FRAME';
    if(dead)return;
    try{if(promptId!==null)error(promptId,-32000,'PI_ACP_'+reason);else if(createId!==null)error(createId,-32000,'PI_ACP_STARTUP_'+reason);}catch{}
    void close();
  };
  const validId=x=>(typeof x==='string' && x.length>0 && x.length<=128)||Number.isSafeInteger(x);
  const update=value=>notify('session/update',{sessionId:session,update:value});
  function receive(frame) {
    if(!frame || typeof frame!=='object' || Array.isArray(frame) || frame.jsonrpc!=='2.0' || typeof frame.method!=='string')return protocolFailure();
    const {method,id,params={}}=frame;
    const notification=id===undefined;
    if(!notification && !validId(id))return protocolFailure();
    if(method==='initialize') {
      if(notification || initialized || !Number.isInteger(params.protocolVersion))return error(id,-32602,'INVALID_INITIALIZE');
      initialized=true;return result(id,{protocolVersion:1,agentCapabilities:{loadSession:false,promptCapabilities:{image:false,audio:false,embeddedContext:false},mcpCapabilities:{http:false,sse:false}},authMethods:[],agentInfo:{name:'stream-agent-pi',version:'1.0.0'}});
    }
    if(!initialized)return notification?protocolFailure():error(id,-32002,'NOT_INITIALIZED');
    if(method==='session/new') {
      if(notification || session || createId!==null || params.cwd!=='/run/streamagent' || !Array.isArray(params.mcpServers) || params.mcpServers.length!==0)return error(id,-32602,'INVALID_SESSION');
      createId=id;notify('_streamagent/pi_status',{record:{type:'acp_session_requested'}});native({id:'state',type:'get_state'});return;
    }
    if(!session || params.sessionId!==session)return notification?protocolFailure():error(id,-32602,'SESSION_SCOPE_DENIED');
    if(method==='session/prompt') {
      if(notification || prompted || !Array.isArray(params.prompt) || params.prompt.length!==1 || params.prompt[0]?.type!=='text' || typeof params.prompt[0].text!=='string')return error(id,-32602,'INVALID_PROMPT');
      // A physical execution accepts exactly one prompt; never replay after unknown acceptance.
      prompted=true;promptId=id;native({id:'prompt',type:'prompt',message:params.prompt[0].text});return;
    }
    if(method==='session/cancel') {
      if(!notification)return error(id,-32600,'CANCEL_IS_NOTIFICATION');
      if(promptId!==null)native({id:'abort',type:'abort'});return;
    }
    if(!notification)error(id,-32601,'METHOD_NOT_SUPPORTED');
  }
  function piEvent(record) {
    if(!record || typeof record!=='object' || typeof record.type!=='string')return protocolFailure();
    if(record.type==='response' && record.id==='state') {
      if(createId===null || session || record.command!=='get_state' || record.success!==true)return protocolFailure();
      session=randomUUID();result(createId,{sessionId:session,_meta:{'stream-agent/engine':'pi@1.5.2'}});createId=null;return;
    }
    if(record.type==='extension_error' || record.type==='extension_ui_request')return protocolFailure();
    if(!session || promptId===null)return; // Ignore unprompted lifecycle hints, never a task result.
    if(settled)return protocolFailure();
    if(record.type.startsWith('tool_execution_')) {
      const name=record.toolName?.replace(/^mcp__streamagent__/,'');
      if(!allowed.has(name))return protocolFailure('TOOL_NOT_ALLOWED');
      const callId=record.toolCallId;
      if(typeof callId!=='string' || callId.length>200)return protocolFailure();
      update(record.type==='tool_execution_start'?{sessionUpdate:'tool_call',toolCallId:callId,title:name,kind:'read',status:'in_progress'}:
        {sessionUpdate:'tool_call_update',toolCallId:callId,status:record.type==='tool_execution_end'?(record.isError?'failed':'completed'):'in_progress'});
    }
    if(record.type==='message_update' && record.assistantMessageEvent?.type==='text_delta') {
      if(typeof record.assistantMessageEvent.delta!=='string')return protocolFailure();
      update({sessionUpdate:'agent_message_chunk',content:{type:'text',text:record.assistantMessageEvent.delta}});
    }
    if(record.type==='message_start' && record.message?.role==='assistant')stopReason=null;
    if(record.type==='message_end' && record.message?.role==='assistant')stopReason=record.message.stopReason;
    // Fixed private extension retains Pi-native usage, compaction and definitive settlement.
    // The Java client validates these independently; ACP end_turn is never enough for success.
    notify('_streamagent/pi_event',{sessionId:session,record});
    if(record.type==='agent_settled') {
      settled=true;const current=promptId;promptId=null;
      if(record.aborted===true)result(current,{stopReason:'cancelled'});
      else if(record.aborted!==false || stopReason!=='stop')error(current,-32000,'PI_MODEL_OR_SETTLEMENT_FAILURE');
      else result(current,{stopReason:'end_turn'});
    }
  }
  function consume(stream, handler) {
    let pending=Buffer.alloc(0);const decoder=new TextDecoder('utf-8',{fatal:true});
    const feed=chunk=>{
      if(dead)return;
      try{
        let rest=Buffer.isBuffer(chunk)?chunk:Buffer.from(chunk);
        while(rest.length){const at=rest.indexOf(10);const piece=at<0?rest:rest.subarray(0,at);if(pending.length+piece.length>LIMIT)throw new Error('FRAME_LIMIT');pending=Buffer.concat([pending,piece]);if(at<0)break;
          const line=pending;pending=Buffer.alloc(0);rest=rest.subarray(at+1);handler(JSON.parse(decoder.decode(line)));}
      }catch(error){protocolFailure(error);}
    };
    stream.on('data',feed);
    stream.once('end',()=>{if(pending.length)protocolFailure();});
    stream.once('error',protocolFailure);return feed;
  }
  const feed=consume(input,receive);consume(child.stdout,piEvent);child.stderr.resume();
  if(initial.length)feed(initial);input.resume();
  child.stdin.on('error',protocolFailure);child.once('error',protocolFailure);
  output.on('error',()=>{void close();});
  input.once('end',()=>{void close();});
  child.once('exit',()=>{if(!settled && (promptId!==null || createId!==null))protocolFailure();});
  return {close,status:record=>{if(!dead&&queuedBytes<65536)try{notify('_streamagent/pi_status',{record});}catch{}},flushed:()=>outputChain};
}
