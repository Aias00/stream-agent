import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
const {trace_id:trace} = JSON.parse(readFileSync(process.env.SMOKE_OUTPUT_FILE,'utf8'));
async function poll(check,label) {
  const end=Date.now()+60000;let lastError="condition not satisfied";
  while(Date.now()<end){try{if(await check())return;}catch(error){lastError=error.message;}await new Promise(resolve=>setTimeout(resolve,1000));}
  throw new Error(`Observability smoke failed: ${label}; last check: ${lastError}`);
}
await poll(async()=> {
  const response=await fetch(`http://127.0.0.1:3200/api/traces/${trace}`,{headers:{Accept:'application/json'},signal:AbortSignal.timeout(3000)});
  if(!response.ok)throw new Error(`Tempo trace ${trace}: HTTP ${response.status}`);
  const body=await response.text();const missing=['agent.gateway.command','agent.runtime.command','agent.run'].filter(name=>!body.includes(name));
  if(missing.length)throw new Error(`Tempo trace ${trace} missing spans: ${missing.join(', ')}`);return true;
},'end-to-end trace in Tempo');
await poll(async()=> {
  const response=await fetch('http://127.0.0.1:9095/api/v1/targets',{signal:AbortSignal.timeout(3000)});
  const body=await response.json();return body.data.activeTargets.filter(target=>target.labels.job==='stream-agent' && target.health==='up').length>=6;
},'all six application replicas scraped');
await poll(async()=> {
  const expression=encodeURIComponent('max(agent_tasks_persisted{status="COMPLETED"})');
  const response=await fetch(`http://127.0.0.1:9095/api/v1/query?query=${expression}`,{signal:AbortSignal.timeout(3000)});
  const body=await response.json();return body.status==='success' && Number(body.data.result[0]?.value?.[1])>=1;
},'durable task metrics in Prometheus');
await poll(async()=> {
  const response=await fetch('http://127.0.0.1:3000/api/health',{signal:AbortSignal.timeout(3000)});return response.ok && (await response.json()).database==='ok';
},'Grafana health');
const auth='Basic '+Buffer.from('admin:'+process.env.GRAFANA_ADMIN_PASSWORD).toString('base64');
const dashboard=await fetch('http://127.0.0.1:3000/api/dashboards/uid/stream-agent',{headers:{Authorization:auth},signal:AbortSignal.timeout(3000)});
assert.equal(dashboard.status,200);assert.ok((await dashboard.json()).dashboard.panels.length>=6);
console.log('Tempo trace, Prometheus durable metrics and Grafana dashboard smoke passed');
