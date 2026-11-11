// Node 22+: exercise the ingress, Gateway, Runtime and Worker over a real WebSocket.
import assert from 'node:assert/strict';
import {writeFileSync} from 'node:fs';
import {createHmac} from 'node:crypto';
const origin = process.env.COMPOSE_TEST_ORIGIN || 'http://127.0.0.1:18080';
const headers={'Content-Type':'application/json'};
const authenticated=process.env.AGENT_AUTH_ENABLED==='true';
if(authenticated){
  const denied=await fetch(origin+'/api/sessions',{method:'POST',headers,body:JSON.stringify({client_stream_id:crypto.randomUUID()})});assert.equal(denied.status,401);
  const payload={iss:process.env.AGENT_AUTH_ISSUER,aud:process.env.AGENT_AUTH_AUDIENCE,sub:'smoke-user',tenant_id:'smoke-tenant',scope:'runs:read runs:execute tenant:usage knowledge:write knowledge:read',exp:Math.floor(Date.now()/1000)+600};
  const unsigned=Buffer.from(JSON.stringify({alg:'HS256',typ:'JWT'})).toString('base64url')+'.'+Buffer.from(JSON.stringify(payload)).toString('base64url');
  headers.Authorization='Bearer '+unsigned+'.'+createHmac('sha256',process.env.AGENT_AUTH_JWT_SECRET).update(unsigned).digest('base64url');
}
const response = await fetch(origin+'/api/sessions',{method:'POST',headers,body:JSON.stringify({client_stream_id:crypto.randomUUID()})});
assert.equal(response.status,200);const credentials = await response.json();
const capability={Authorization:`Bearer ${credentials.resume_token}`,'X-Client-Stream':credentials.client_stream_id,...(authenticated?{'X-Identity-Token':headers.Authorization}:{})};
// Exercise the actual ingress with UTF-8 and escaped JSON bodies above its old 64 KiB limit.
const knowledgeUrl=origin+`/api/sessions/${credentials.session_id}/knowledge`;
for(const content of ['中'.repeat(64000),'x\n'.repeat(32000)]) {
  const body=JSON.stringify({title:'ingress size regression',content});assert.ok(Buffer.byteLength(body)>65536);
  const uploaded=await fetch(knowledgeUrl,{method:'POST',headers:{...capability,'Content-Type':'application/json'},body});
  assert.equal(uploaded.status,200,await uploaded.text());
}
const tooLarge=await fetch(knowledgeUrl,{method:'POST',headers:{...capability,'Content-Type':'application/json'},body:JSON.stringify({title:'too large',content:'中'.repeat(64001)})});
assert.equal(tooLarge.status,400);
const invalidText=await fetch(knowledgeUrl,{method:'POST',headers:{...capability,'Content-Type':'application/json'},body:JSON.stringify({title:'invalid text',content:'x\u0000'})});
assert.equal(invalidText.status,400);

const ingressRejected=await fetch(knowledgeUrl,{method:'POST',headers:{...capability,'Content-Type':'application/json'},body:JSON.stringify({title:'over ingress budget',content:'x'.repeat(1100000)})});
assert.equal(ingressRejected.status,413);
if(authenticated){
  // This ordinary identity has no delegated knowledge authority. Reaching its
  // 403 proves large shared uploads pass the proxy without weakening auth.
  const sharedUrl=origin+'/api/tenant-admin/knowledge/ingress-probe/documents';
  for(const content of ['中'.repeat(64000),'x\n'.repeat(32000)]) {
    const body=JSON.stringify({revision:0,title:'shared ingress regression',source:'',content});
    assert.ok(Buffer.byteLength(body)>65536);
    const denied=await fetch(sharedUrl,{method:'POST',headers,body});
    assert.equal(denied.status,403,'shared upload must reach application authorization, not fail the proxy body limit');
    await denied.arrayBuffer();
  }
  const tooLargeShared=await fetch(sharedUrl,{method:'POST',headers,body:JSON.stringify({revision:0,title:'over ingress budget',source:'',content:'x'.repeat(1100000)})});
  assert.equal(tooLargeShared.status,413);await tooLargeShared.arrayBuffer();
}
const documents=await fetch(knowledgeUrl,{headers:capability});assert.equal(documents.status,200);
for(const document of await documents.json())assert.equal((await fetch(knowledgeUrl+'/'+document.document_id,{method:'DELETE',headers:capability})).status,200);
console.log('Ingress knowledge Unicode/JSON size limits passed');
const input = '分布式部署文字冒烟测试';
let final = '', submitted = false;
await new Promise((resolve,reject) => {
  const ws = new WebSocket(origin.replace('http:','ws:').replace('https:','wss:')+'/ws');
  const timer = setTimeout(() => {ws.close();reject(new Error('distributed smoke timed out'));},30000);
  ws.onopen = () => ws.send(JSON.stringify({type:'session.resume',...credentials,last_server_seq:0,...(authenticated?{identity_token:headers.Authorization}:{})}));
  ws.onerror = reject;
  ws.onmessage = ({data}) => {
    try {
      const event = JSON.parse(data);
      if (event.server_seq > 0) ws.send(JSON.stringify({type:'event.ack',server_seq:event.server_seq}));
      if (event.type === 'recovery.error' || event.type === 'command.nack' || event.type === 'generation.failed') throw new Error(event.type);
      if (event.type === 'session.ready' && !submitted) { submitted = true;ws.send(JSON.stringify({type:'text.submit',text:input,command_id:crypto.randomUUID(),client_seq:1})); }
      if (event.type === 'text.final') final = event.text;
      if (event.type === 'generation.completed') {assert.ok(final.includes(input));clearTimeout(timer);ws.close();resolve();}
    }catch(error){clearTimeout(timer);ws.close();reject(error);}
  };
});
const metrics = await fetch(origin+`/api/sessions/${credentials.session_id}/metrics`,{headers:capability});
assert.equal(metrics.status,200);const body = await metrics.json();assert.equal(body.runs[0].status,'COMPLETED');assert.match(body.runs[0].trace_parent,/^00-[a-f0-9]{32}-[a-f0-9]{16}-[a-f0-9]{2}$/);
if(authenticated){
  const usage=await fetch(origin+`/api/sessions/${credentials.session_id}/tenant-usage`,{headers:capability});
  assert.equal(usage.status,200);assert.equal((await usage.json()).tenant_id,'smoke-tenant');
}
if (process.env.SMOKE_OUTPUT_FILE) writeFileSync(process.env.SMOKE_OUTPUT_FILE,JSON.stringify({trace_id:body.runs[0].trace_parent.split('-')[1],run_id:body.runs[0].run_id}));
console.log(authenticated?'Authenticated distributed ingress text smoke passed':'Distributed ingress text smoke passed');
