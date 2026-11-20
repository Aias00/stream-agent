import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import {PassThrough,Readable,Writable} from 'node:stream';
import {EventEmitter} from 'node:events';
import {createInterface} from 'node:readline';
import {createRequire} from 'node:module';
import {pathToFileURL} from 'node:url';
import {attachAcp} from './adapter.mjs';
const require=createRequire(new URL('../../../target/pi-acp-sdk-fixture/package.json',import.meta.url));
const sdk=await import(pathToFileURL(require.resolve('@agentclientprotocol/sdk')).href);
const pkg=JSON.parse(await fs.readFile(new URL('../../../package.json',pathToFileURL(require.resolve('@agentclientprotocol/sdk'))),'utf8'));assert.equal(pkg.version,'2.8.0');
const child=new EventEmitter();child.stdin=new PassThrough();child.stdout=new PassThrough();child.stderr=new PassThrough();
let stopped=false,nativePrompts=0,updates=0;
const runtime={child,close:async()=>{if(stopped)return;stopped=true;child.stdin.end();child.stdout.end();child.stderr.end();}};
const input=new PassThrough(),output=new PassThrough();
const adapter=attachAcp(runtime,{input,output});
const native=frame=>child.stdout.write(JSON.stringify(frame)+'\n');
const lines=createInterface({input:child.stdin});lines.on('line',line=>{
 const r=JSON.parse(line);
 if(r.type==='get_state')native({type:'response',id:'state',command:'get_state',success:true,data:{}});
 if(r.type==='prompt'){
  nativePrompts++;native({type:'response',id:'prompt',command:'prompt',success:true,data:{disposition:'started'}});
  native({type:'message_start',message:{role:'assistant'}});
  native({type:'message_update',assistantMessageEvent:{type:'text_delta',delta:'synthetic'}});
  native({type:'message_end',message:{role:'assistant',stopReason:'stop',usage:{input:1,output:1},content:[{type:'text',text:'synthetic'}]}});
  native({type:'agent_settled',aborted:false});
 }
});
const app=sdk.client().onNotification('session/update',ctx=>{assert.equal(ctx.params.update.sessionUpdate,'agent_message_chunk');updates++;}).onNotification('*',()=>{});
const connection=app.connect(sdk.ndJsonStream(Writable.toWeb(input),Readable.toWeb(output)));
try {
 const init=await connection.agent.request('initialize',{protocolVersion:1,clientCapabilities:{},clientInfo:{name:'offline-fixture',version:'1'}});assert.equal(init.protocolVersion,1);assert.equal(init.agentCapabilities.loadSession,false);
 const session=await connection.agent.request('session/new',{cwd:'/run/streamagent',mcpServers:[]});
 const result=await connection.agent.request('session/prompt',{sessionId:session.sessionId,prompt:[{type:'text',text:'synthetic'}]});
 assert.equal(result.stopReason,'end_turn');assert.equal(nativePrompts,1);assert.equal(updates,1);
 await assert.rejects(connection.agent.request('session/prompt',{sessionId:session.sessionId,prompt:[{type:'text',text:'duplicate'}]}));assert.equal(nativePrompts,1);
 await assert.rejects(connection.agent.request('session/prompt',{sessionId:'foreign',prompt:[{type:'text',text:'foreign'}]}));assert.equal(nativePrompts,1);
 await assert.rejects(connection.agent.request('session/load',{sessionId:session.sessionId,cwd:'/run/streamagent',mcpServers:[]}));
 console.log(JSON.stringify({passed:true,sdk:'2.8.0',protocolVersion:1,standardSchemaValidated:true,updates,oneNativePrompt:true,duplicateForeignAndLoadRejected:true}));
}finally{connection.close();lines.close();await adapter.close();input.destroy();output.destroy();}
