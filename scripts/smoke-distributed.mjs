// Node 22+: exercise the ingress, Gateway, Runtime and Worker over a real WebSocket.
import assert from 'node:assert/strict';
import {writeFileSync} from 'node:fs';
const origin = process.env.COMPOSE_TEST_ORIGIN || 'http://127.0.0.1:18080';
const response = await fetch(origin+'/api/sessions',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({client_stream_id:crypto.randomUUID()})});
assert.equal(response.status,200);const credentials = await response.json();
const input = '分布式部署文字冒烟测试';
let final = '', submitted = false;
await new Promise((resolve,reject) => {
  const ws = new WebSocket(origin.replace('http:','ws:').replace('https:','wss:')+'/ws');
  const timer = setTimeout(() => {ws.close();reject(new Error('distributed smoke timed out'));},30000);
  ws.onopen = () => ws.send(JSON.stringify({type:'session.resume',...credentials,last_server_seq:0}));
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
const metrics = await fetch(origin+`/api/sessions/${credentials.session_id}/metrics`,{headers:{Authorization:`Bearer ${credentials.resume_token}`,'X-Client-Stream':credentials.client_stream_id}});
assert.equal(metrics.status,200);const body = await metrics.json();assert.equal(body.runs[0].status,'COMPLETED');assert.match(body.runs[0].trace_parent,/^00-[a-f0-9]{32}-[a-f0-9]{16}-[a-f0-9]{2}$/);
if (process.env.SMOKE_OUTPUT_FILE) writeFileSync(process.env.SMOKE_OUTPUT_FILE,JSON.stringify({trace_id:body.runs[0].trace_parent.split('-')[1],run_id:body.runs[0].run_id}));
console.log('Distributed ingress text smoke passed');
