// Isolated offline fixture. Uses the real image's pinned Pi; all upstreams are local Unix sockets.
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import http from 'node:http';
import net from 'node:net';
import {spawn,execFileSync} from 'node:child_process';
import {createInterface} from 'node:readline';
import {createHash} from 'node:crypto';
const kind=process.argv[2]??'tool',dir='/run/streamagent',token='fixture_token_12345678901234567890';
let calls=0,toolCalls=0,child;const observations=[],connections=new Set();
const cli='/opt/pi/node_modules/@earendil-works/pi-coding-agent/dist/bundle/cli.js';
assert.equal(execFileSync('node',[cli,'--version'],{encoding:'utf8'}).trim(),'1.5.2');
const pluginSha=createHash('sha256').update(await fs.readFile('/opt/pi/relay/observability.mjs')).digest('hex');
assert.equal(pluginSha,'b526ad57552f11133b76cabce52c9883158098e7792d1d11983ae4f6ecc19699');
const obs=net.createServer(s=>{connections.add(s);s.on('close',()=>connections.delete(s));let partial='';s.on('data',b=>{partial+=b;let at;while((at=partial.indexOf('\n'))>=0){observations.push(JSON.parse(partial.slice(0,at)));partial=partial.slice(at+1);assert.ok(partial.length<16384);}});});
await new Promise(r=>obs.listen(dir+'/o.sock',r));
const tool=kind==='tool'||kind==='denied';
await fs.writeFile(dir+'/manifest.json',JSON.stringify({model:{name:'test-model',token},...(tool?{tools:{token,names:['resource_read']}}:{})}),{mode:0o600});
const mcp=http.createServer((req,res)=>{assert.equal(req.headers.authorization,'Bearer '+token);if(req.method!=='POST'){res.writeHead(405).end();return;}let body='';req.on('data',b=>body+=b);req.on('end',()=>{const q=JSON.parse(body);if(q.id===undefined){res.writeHead(204).end();return;}let result={};if(q.method==='initialize')result={protocolVersion:'2025-03-26',capabilities:{tools:{}},serverInfo:{name:'offline',version:'1'}};else if(q.method==='tools/list')result={tools:[{name:'resource_read',description:'offline fixture',inputSchema:{type:'object',properties:{ref:{type:'string'}}}}]};else if(q.method==='tools/call'){toolCalls++;result={content:[{type:'text',text:'synthetic evidence'}]};}res.writeHead(200,{'content-type':'application/json'}).end(JSON.stringify({jsonrpc:'2.0',id:q.id,result}));});});
if(tool)await new Promise(r=>mcp.listen(dir+'/mcp.sock',r));
const server=http.createServer((req,res)=>{let body='';req.on('data',b=>body+=b);req.on('end',()=>{calls++;assert.ok(body.length<200000);res.writeHead(kind==='model-error'?400:200,{'content-type':kind==='model-error'?'application/json':'text/event-stream'});if(kind==='model-error'){res.end(JSON.stringify({error:{message:'synthetic private failure must not be treated as end_turn'}}));return;}if(kind==='cancel'){res.flushHeaders();setTimeout(()=>{if(child&&!cancelled){cancelled=true;child.stdin.write(JSON.stringify({jsonrpc:'2.0',method:'session/cancel',params:{sessionId:session}})+'\n');}},150);return;}
const choices=tool && calls===1?[{delta:{role:'assistant',tool_calls:[{index:0,id:'fixture_call',type:'function',function:{name:kind==='denied'?'bash':'mcp__streamagent__resource_read',arguments:'{"ref":"fixture"}'}}]},finish_reason:null},{delta:{},finish_reason:'tool_calls'}]:[{delta:{role:'assistant',content:'{"result":"ok"}'},finish_reason:null},{delta:{},finish_reason:'stop'}];for(const c of choices)res.write('data: '+JSON.stringify({id:'offline',object:'chat.completion.chunk',model:'test-model',choices:[{index:0,...c}]})+'\n\n');res.end('data: [DONE]\n\n');});});
await new Promise(r=>server.listen(dir+'/model.sock',r));
let terminal=null,session=null,updates=0,nativeSettled=false,frames=0,cancelled=false;
try {
 child=spawn('node',['/opt/pi/relay/container-entry.mjs'],{stdio:['pipe','pipe','pipe'],env:{PATH:'/usr/local/bin:/usr/bin:/bin',HOME:'/tmp',PI_OFFLINE:'1'}});child.stdin.on('error',()=>{});child.stderr.resume();
 const lines=createInterface({input:child.stdout});const send=v=>child.stdin.write(JSON.stringify(v)+'\n');
 send({jsonrpc:'2.0',id:'initialize',method:'initialize',params:{protocolVersion:1,clientCapabilities:{}}});
 const timer=setTimeout(()=>child.kill('SIGKILL'),25000);
 try{for await(const line of lines){const r=JSON.parse(line);frames++;assert.equal(r.jsonrpc,'2.0');assert.ok(Buffer.byteLength(line)<=1048576);
 if(r.id==='initialize'){assert.equal(r.result.protocolVersion,1);assert.equal(r.result.agentCapabilities.loadSession,false);send({jsonrpc:'2.0',id:'session',method:'session/new',params:{cwd:'/run/streamagent',mcpServers:[]}});}
 else if(r.id==='session'){session=r.result.sessionId;assert.match(session,/^[a-f0-9-]{36}$/);send({jsonrpc:'2.0',id:'prompt',method:'session/prompt',params:{sessionId:session,prompt:[{type:'text',text:'Return synthetic result using only granted tools.'}]}});}
 else if(r.method==='session/update'){assert.equal(r.params.sessionId,session);updates++;}
 else if(r.method==='_streamagent/pi_event'){assert.equal(r.params.sessionId,session);if(r.params.record.type==='agent_settled')nativeSettled=true;}
 else if(r.id==='prompt'){terminal=r;break;}
 }}finally{clearTimeout(timer);lines.close();}
 assert.ok(terminal,'no terminal ACP response');
 if(kind==='model-error'){assert.ok(terminal.error);assert.equal(terminal.result,undefined);}
 else if(kind==='cancel'){assert.equal(terminal.result?.stopReason,'cancelled');assert.ok(nativeSettled);assert.equal(calls,1);}
 else if(kind==='denied'){assert.equal(toolCalls,0);assert.ok(terminal.error || terminal.result?.stopReason==='end_turn');}
 else {assert.equal(terminal.result?.stopReason,'end_turn');assert.ok(nativeSettled);assert.ok(updates>0);if(tool){assert.equal(toolCalls,1);assert.equal(calls,2);}}
 await new Promise(r=>setTimeout(r,150));assert.ok(observations.length>0,'trusted Pi reporting plugin produced no observations');
 console.log(JSON.stringify({passed:true,kind,pi:'1.5.2',plugin_sha256:pluginSha,calls,toolCalls,updates,nativeSettled,frames,terminal:terminal.error?'error':terminal.result.stopReason,observations:observations.length,network:'none/local Unix sockets only'}));
}finally{
 if(child&&child.exitCode===null){const exited=new Promise(r=>child.once('exit',r));child.kill('SIGTERM');await exited;}
 for(const s of connections)s.destroy();await new Promise(r=>obs.close(r));server.closeAllConnections();await new Promise(r=>server.close(r));if(tool){mcp.closeAllConnections();await new Promise(r=>mcp.close(r));}
}
