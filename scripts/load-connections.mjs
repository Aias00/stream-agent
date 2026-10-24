// Node 22+. Run only against an isolated fake-model deployment; never prints credentials.
import { createHmac, randomUUID } from 'node:crypto';
import { writeFile,readFile,lstat,readdir } from 'node:fs/promises';
import { performance, monitorEventLoopDelay } from 'node:perf_hooks';

const env=process.env;
function number(name,fallback,min,max){const n=Number(env[name]??fallback);if(!Number.isInteger(n)||n<min||n>max)throw new Error(`Invalid ${name}`);return n;}
function originOf(value){const endpoint=new URL(value);if(!['http:','https:'].includes(endpoint.protocol))throw new Error('Load origins must use HTTP(S)');if(endpoint.username||endpoint.password||endpoint.pathname!=='/'||endpoint.search||endpoint.hash)throw new Error('Use an origin without credentials or a path');if(!['localhost','127.0.0.1','[::1]'].includes(endpoint.hostname)&&env.AGENT_LOAD_ALLOW_REMOTE!=='true')throw new Error('Remote load requires AGENT_LOAD_ALLOW_REMOTE=true');return endpoint.origin;}
if(env.AGENT_LOAD_ORIGIN&&env.AGENT_LOAD_ORIGINS)throw new Error('Set only one of AGENT_LOAD_ORIGIN or AGENT_LOAD_ORIGINS');
const supplied=env.AGENT_LOAD_ORIGINS?JSON.parse(env.AGENT_LOAD_ORIGINS):env.AGENT_LOAD_ORIGIN?[env.AGENT_LOAD_ORIGIN]:[];
if(!Array.isArray(supplied)||supplied.length<1||supplied.length>8||supplied.some(value=>typeof value!=='string'))throw new Error('Set one isolated origin or a JSON array of 1–8 origins');
const origins=supplied.map(originOf),origin=origins[0];if(new Set(origins).size!==origins.length)throw new Error('Duplicate load origins');
const phases=env.AGENT_LOAD_ACTIVITY_PHASES?env.AGENT_LOAD_ACTIVITY_PHASES.split(','):['activity'];
if(phases.length>8||phases.some(value=>!/^[-a-z0-9]{1,32}$/.test(value))||new Set(phases).size!==phases.length)throw new Error('Use 1–8 unique lowercase activity phase names');
const controlDir=env.AGENT_LOAD_CONTROL_DIR,controlTimeout=number('AGENT_LOAD_CONTROL_TIMEOUT_MS',60000,3000,300000);
if(controlDir){const dir=await lstat(controlDir);if(!dir.isDirectory()||dir.isSymbolicLink()||(dir.mode&0o077)!==0||dir.uid!==process.getuid()||(await readdir(controlDir)).length)throw new Error('Control directory must be empty, private and owned by this user');}
if(env.AGENT_LOAD_METRICS_URL&&env.AGENT_LOAD_METRICS_URLS)throw new Error('Set only one metric URL option');
const metricUrls=env.AGENT_LOAD_METRICS_URLS?JSON.parse(env.AGENT_LOAD_METRICS_URLS):env.AGENT_LOAD_METRICS_URL?[env.AGENT_LOAD_METRICS_URL]:[];
if(!Array.isArray(metricUrls)||metricUrls.length>16||metricUrls.some(value=>typeof value!=='string'))throw new Error('Use at most 16 metric URLs');
for(const value of metricUrls){const parsed=new URL(value);if(parsed.username||parsed.password||!['http:','https:'].includes(parsed.protocol))throw new Error('Metric URLs must use HTTP(S) without credentials');if(!['localhost','127.0.0.1','[::1]'].includes(parsed.hostname)&&env.AGENT_LOAD_ALLOW_REMOTE!=='true')throw new Error('Remote metrics require AGENT_LOAD_ALLOW_REMOTE=true');}
const count=number('AGENT_LOAD_CONNECTIONS',1000,1,100000),tenants=number('AGENT_LOAD_TENANTS',Math.ceil(count/50),1,2000),parallel=number('AGENT_LOAD_PARALLEL',16,1,256);
const idleMs=number('AGENT_LOAD_IDLE_MS',60000,1000,3600000),active=number('AGENT_LOAD_ACTIVE_RUNS',Math.min(64,count),0,count),reconnect=number('AGENT_LOAD_RECONNECT',Math.min(100,count),0,count);
const activityDistribution=env.AGENT_LOAD_ACTIVITY_DISTRIBUTION||'uniform';
if(!['uniform','hot-cold'].includes(activityDistribution))throw new Error('Invalid activity distribution');
const hotRuns=16;
if(activityDistribution==='hot-cold'&&(active<=hotRuns||tenants<active-hotRuns+1||Math.ceil(count/tenants)<hotRuns))throw new Error('Hot-cold needs 16 hot sessions and distinct quiet tenants');
const phaseHoldMs=number('AGENT_LOAD_ACTIVITY_HOLD_MS',0,0,300000);
const activityRounds=number('AGENT_LOAD_ACTIVITY_ROUNDS',1,1,100);
const activityDurationMs=number('AGENT_LOAD_ACTIVITY_DURATION_MS',0,0,7200000);
function phaseNumbers(name,fallback,min,max){const values=env[name]?JSON.parse(env[name]):phases.map(()=>fallback);if(!Array.isArray(values)||values.length!==phases.length||values.some(v=>!Number.isSafeInteger(v)||v<min||v>max))throw new Error(`Invalid ${name}`);return values;}
const phaseDurations=phaseNumbers('AGENT_LOAD_PHASE_DURATIONS_MS',activityDurationMs,0,7200000);
const phaseConcurrency=phaseNumbers('AGENT_LOAD_CONCURRENCY_STEPS',parallel,1,256);
if(phaseDurations.some(v=>v>0)&&(active===0||idleMs+phaseDurations.reduce((a,b)=>a+b,0)>6600000))throw new Error('Timed activity needs tasks and must leave ten minutes within fixture identity lifetime');
if(activityDistribution==='hot-cold'&&env.AGENT_LOAD_CONCURRENCY_STEPS)throw new Error('Concurrency stairs require uniform activity');
const tenantDailyTokens=number('AGENT_LOAD_TENANT_DAILY_TOKENS',0,0,1000000000000);

const heartbeatMs=number('AGENT_LOAD_HEARTBEAT_MS',10000,1000,30000),deadlineMs=number('AGENT_LOAD_DEADLINE_MS',30000,3000,120000);
let heartbeatDeadlineMs;
const prefix=env.AGENT_LOAD_PREFIX||`load-${Date.now().toString(36)}`;
if(!/^load-[a-zA-Z0-9_-]{1,48}$/.test(prefix))throw new Error('AGENT_LOAD_PREFIX must begin load- and fit 53 characters');
if(!env.AGENT_LOAD_ADMIN_KEY||!env.AGENT_LOAD_JWT_SECRET||Buffer.byteLength(env.AGENT_LOAD_JWT_SECRET)<32||!env.AGENT_LOAD_ISSUER||!env.AGENT_LOAD_AUDIENCE)throw new Error('Set isolated fixture admin and JWT configuration');
const startedAt=new Date().toISOString(),opened=[],activityPhases=[],latency={connect:[],heartbeat:[],run:[],reconnect:[]},faults=[];
let finishing=false,heartbeatTimer,unexpectedClose=0,protocolErrors=0,completed=0,submitted=0,clientTaskErrors=0,expectedRuns=0,progress=0,phaseHeartbeat=null,phaseRunSample=null,phaseProgress=null;
// Aggregate-only diagnostics: no session IDs, credentials or message bodies.
const loopDelay=monitorEventLoopDelay({resolution:20});loopDelay.enable();
let lastDiagnosticAt=performance.now(),lastCpu=process.cpuUsage(),lastUtil=performance.eventLoopUtilization();
const traffic={heartbeatSent:0,probeReplies:0,pongReceived:0,transportErrors:0,maxHeartbeatSendLatenessMs:0};
function diagnostics(){
  const now=performance.now(),elapsed=now-lastDiagnosticAt,cpu=process.cpuUsage(),util=performance.eventLoopUtilization();
  let live=0,bufferedBytes=0,maxBufferedBytes=0,pendingPongs=0,oldestPingMs=0;
  for(const peer of opened){if(peer.socket?.readyState===WebSocket.OPEN)live++;const bytes=peer.socket?.bufferedAmount??0;bufferedBytes+=bytes;maxBufferedBytes=Math.max(maxBufferedBytes,bytes);if(peer.ping){pendingPongs++;oldestPingMs=Math.max(oldestPingMs,now-peer.ping.at);}}
  const value={at:new Date().toISOString(),elapsedMs:elapsed,live,bufferedBytes,maxBufferedBytes,pendingPongs,oldestPingMs,traffic:{...traffic},rssBytes:process.memoryUsage().rss,eventLoop:{p99Ms:loopDelay.percentile(99)/1e6,maxMs:loopDelay.max/1e6,utilization:performance.eventLoopUtilization(util,lastUtil).utilization},cpuCores:(cpu.user-lastCpu.user+cpu.system-lastCpu.system)/Math.max(1,elapsed*1000)};
  lastDiagnosticAt=now;lastCpu=cpu;lastUtil=util;loopDelay.reset();return value;
}
const diagnosticTimer=setInterval(()=>console.log(JSON.stringify({stage:'client-diagnostics',...diagnostics()})),5000);diagnosticTimer.unref();
const heartbeatSample={values:latency.heartbeat,observations:0,limit:100000};
const runSample={values:latency.run,observations:0,limit:100000};
function offer(sample,value){sample.observations++;if(sample.values.length<sample.limit)sample.values.push(value);else{const index=Math.floor(Math.random()*sample.observations);if(index<sample.limit)sample.values[index]=value;}}
const stage=name=>console.log(JSON.stringify({stage:name,at:new Date().toISOString(),connections:opened.length}));
const sleep=ms=>new Promise(resolve=>setTimeout(resolve,ms));
function deferred(ms,label){let timer;const value={};value.promise=new Promise((resolve,reject)=>{value.resolve=v=>{clearTimeout(timer);resolve(v);};value.reject=e=>{clearTimeout(timer);reject(e);};timer=setTimeout(()=>reject(new Error(label)),ms);});return value;}
function fault(message){protocolErrors++;if(faults.length<10)faults.push(message);}
async function request(path,body,headers={},method=body===undefined?'GET':'POST',base=origin){
  const response=await fetch(base+path,{method,headers:{'Content-Type':'application/json',...headers},...(body===undefined?{}:{body:JSON.stringify(body)}),signal:AbortSignal.timeout(deadlineMs)});
  if(!response.ok)throw new Error(`HTTP ${response.status} on ${path.split('?')[0]}`);return response.json();
}
async function concurrent(items,operation,width=parallel){let index=0,cancelled=false;const results=await Promise.allSettled(Array.from({length:Math.min(width,items.length)},async()=>{while(!cancelled&&index<items.length){const i=index++;try{await operation(items[i],i);}catch(error){cancelled=true;throw error;}}}));const failed=results.find(result=>result.status==='rejected');if(failed)throw failed.reason;}
function jwt(tenant){const first=Buffer.from(JSON.stringify({alg:'HS256',typ:'JWT'})).toString('base64url');const second=Buffer.from(JSON.stringify({iss:env.AGENT_LOAD_ISSUER,aud:env.AGENT_LOAD_AUDIENCE,sub:'capacity-user',tenant_id:tenant,scope:'runs:read runs:execute runs:cancel',exp:Math.floor(Date.now()/1000)+7200})).toString('base64url');const text=first+'.'+second;return text+'.'+createHmac('sha256',env.AGENT_LOAD_JWT_SECRET).update(text).digest('base64url');}
class Peer {
  constructor(credentials,identity,index,base){this.origin=base;this.initialOrigin=base;this.credentials=credentials;this.identity=identity;this.index=index;this.cursor=0;this.nextSequence=1;this.socket=null;this.intentional=false;this.task=null;this.nextHeartbeat=0;this.ping=null;}
  async connect(isReconnect=false){
    const start=performance.now(),ready=deferred(deadlineMs,'WebSocket ready deadline');this.intentional=false;
    const socket=this.socket=new WebSocket(this.origin.replace(/^http/,'ws')+'/ws');
    socket.onopen=()=>socket.send(JSON.stringify({type:'session.resume',...this.credentials,last_server_seq:this.cursor,identity_token:'Bearer '+this.identity}));
    socket.onmessage=({data})=>{
      try {
        if(typeof data!=='string')throw new Error('Unexpected audio in text load');const event=JSON.parse(data);
        if(event.type==='heartbeat.ping'){if(socket===this.socket && socket.readyState===WebSocket.OPEN){socket.send(JSON.stringify({type:'heartbeat',request_id:event.request_id}));traffic.probeReplies++;}return;}
        if(event.server_seq>0){if(event.server_seq!==this.cursor+1)throw new Error('Durable event sequence gap or duplicate');this.cursor=event.server_seq;socket.send(JSON.stringify({type:'event.ack',server_seq:this.cursor}));}
        if(event.type==='session.ready'){this.nextSequence=event.expected_client_seq;this.nextHeartbeat=performance.now()+((this.index*137)%heartbeatMs);latency[isReconnect?'reconnect':'connect'].push(performance.now()-start);ready.resolve();}
        if(event.type==='heartbeat.pong'&&this.ping?.id===event.request_id){traffic.pongReceived++;const value=performance.now()-this.ping.at;offer(heartbeatSample,value);if(phaseHeartbeat)offer(phaseHeartbeat,value);this.ping=null;}
        if(event.type==='text.final'&&this.task)this.task.final=event.text;
        if(event.type==='generation.completed'&&this.task){if(!this.task.final?.trim())throw new Error('Completed task has no final output');const duration=performance.now()-this.task.at;offer(runSample,duration);if(phaseRunSample)offer(phaseRunSample,duration);completed++;this.task.done.resolve(duration);this.task=null;}
        if(['command.nack','generation.failed','recovery.error','recovery.gap'].includes(event.type))throw new Error(`Protocol ${event.type}`);
      }catch(error){fault(error.message);ready.reject(error);this.task?.done.reject(error);}
    };
    socket.onerror=()=>{traffic.transportErrors++;ready.reject(new Error('WebSocket transport error'));};
    socket.onclose=()=>{if(!this.intentional&&!finishing){unexpectedClose++;ready.reject(new Error('Unexpected WebSocket close'));this.task?.done.reject(new Error('Task connection closed'));}};
    await ready.promise;
  }
  heartbeat(at){if(this.socket?.readyState!==WebSocket.OPEN||at<this.nextHeartbeat)return;if(this.ping){if(at-this.ping.at>=heartbeatDeadlineMs){fault('Heartbeat deadline');this.ping=null;}else return;}if(this.nextHeartbeat>0)traffic.maxHeartbeatSendLatenessMs=Math.max(traffic.maxHeartbeatSendLatenessMs,performance.now()-this.nextHeartbeat);const id=randomUUID();this.ping={id,at};this.socket.send(JSON.stringify({type:'heartbeat',request_id:id}));traffic.heartbeatSent++;this.nextHeartbeat=at+heartbeatMs;}
  async submit(){submitted++;const done=deferred(deadlineMs,'Task completion deadline');this.task={done,at:performance.now(),final:''};try{this.socket.send(JSON.stringify({type:'text.submit',text:'Capacity fixture: respond briefly.',command_id:randomUUID(),client_seq:this.nextSequence++}));return await done.promise;}catch(error){clientTaskErrors++;done.reject(error);try{await done.promise;}catch{}throw error;}}
  async disconnect(){this.intentional=true;this.ping=null;const socket=this.socket;if(!socket||socket.readyState===WebSocket.CLOSED)return;await new Promise(resolve=>{const timer=setTimeout(resolve,3000);socket.addEventListener('close',()=>{clearTimeout(timer);resolve();},{once:true});socket.close();});}
}
function summary(values){if(!values.length)return{samples:0};const sorted=[...values].sort((a,b)=>a-b),p=n=>Math.round(sorted[Math.min(sorted.length-1,Math.ceil(sorted.length*n)-1)]*100)/100;return{samples:values.length,p50:p(.5),p95:p(.95),p99:p(.99),max:Math.round(sorted.at(-1)*100)/100};}
async function metrics(){return Promise.all(metricUrls.map(async(url,instance)=>{const r=await fetch(url,{signal:AbortSignal.timeout(5000)});if(!r.ok)throw new Error(`Metrics HTTP ${r.status}`);const text=await r.text();return{instance,lines:text.split('\n').filter(line=>/^(agent_runtime_(connections|connection_slots_inuse|maintenance_active|heartbeat_maintenance_active|release_(active|pending))|agent_output_(cache_(open|inflight|requests_total|transport_activations_total)|fallback_(inflight|requests_total)|projection_budget_total)|process_cpu_usage|process_resident_memory_bytes|jvm_memory_used_bytes|jvm_threads_live_threads|hikaricp_|agent_database_(http_|unavailable_responses_total)|agent_operations_total\{.*operation="(runtime.connection_(checkpoint|release|renewal)|runtime.ack|runtime.heartbeat|durable.sequence_reuse|worker.text_fragment)")/.test(line))};}));}
async function phaseBarrier(name,index){
  if(!controlDir)return null;
  const value={run:prefix,phase:name,index};await writeFile(`${controlDir}/ready-${index}.json`,JSON.stringify(value),{mode:0o600,flag:'wx'});console.log(JSON.stringify({stage:'barrier',...value}));
  const end=performance.now()+controlTimeout,file=`${controlDir}/release-${index}.json`;
  while(performance.now()<end){
    try{const stat=await lstat(file);if(!stat.isFile()||stat.isSymbolicLink()||stat.size>512||(stat.mode&0o077)!==0||stat.uid!==process.getuid())throw new Error('Unsafe phase release file');const released=JSON.parse(await readFile(file,'utf8'));if(released.run!==prefix||released.phase!==name||released.index!==index)throw new Error('Mismatched phase release');return{released:true};}
    catch(error){if(error.code!=='ENOENT')throw error;}
    if(unexpectedClose||protocolErrors)throw new Error('Connection failure while waiting for phase control');await sleep(50);
  }throw new Error('Phase control deadline');
}
let result,failure;
try {
  for(const base of origins){const config=await request('/api/config',undefined,{},'GET',base);if(!config.auth_required)throw new Error('Load requires authenticated deployment');if(config.mode!=='fake')throw new Error('Load harness requires fake models');const heartbeatTimeout=config.transport?.heartbeat_timeout_ms??deadlineMs;if(!Number.isSafeInteger(heartbeatTimeout)||heartbeatTimeout<100)throw new Error('Invalid advertised heartbeat timeout');heartbeatDeadlineMs=Math.min(heartbeatDeadlineMs??heartbeatTimeout,heartbeatTimeout);}
  const response=await fetch(origin+'/api/admin/console/login',{method:'POST',headers:{Origin:origin,'Content-Type':'application/json'},body:JSON.stringify({key:env.AGENT_LOAD_ADMIN_KEY}),signal:AbortSignal.timeout(deadlineMs)});
  if(!response.ok)throw new Error(`Admin HTTP ${response.status}`);const session=await response.json(),cookie=response.headers.get('set-cookie')?.split(';')[0];if(!cookie)throw new Error('Missing management cookie');
  const adminHeaders={Origin:origin,Cookie:cookie,'X-CSRF-Token':session.csrfToken};
  stage('provision');const names=Array.from({length:tenants},(_,i)=>`${prefix}-${i}`);
  await concurrent(names,async tenant=>{
    const root=`/api/admin/console/tenants/${tenant}`;
    await request(root+'/organization',{tenantId:tenant,revision:0,name:tenant,managed:true,enabled:true,updatedAt:0},adminHeaders,'PUT');
    await request(root+'/roles/load',{id:'load',revision:0,name:'Capacity',enabled:true,permissions:['runs:read','runs:execute','runs:cancel'],allowedAgents:['default'],updatedAt:0},adminHeaders,'PUT');
    await request(root+'/members/capacity-user',{userId:'capacity-user',revision:0,displayName:'Capacity fixture',enabled:true,roleIds:['load'],updatedAt:0},adminHeaders,'PUT');
    if(tenantDailyTokens)await request(root+'/quota',{maxActiveRuns:16,dailyTokens:tenantDailyTokens,monthlyTokens:tenantDailyTokens},adminHeaders,'PUT');
  });
  if(activityDistribution==='hot-cold')await request(`/api/admin/console/tenants/${names[0]}/resources`,{maxConnections:256,maxRunningRuns:2},adminHeaders,'PUT');
  stage('connect');heartbeatTimer=setInterval(()=>{const at=performance.now();for(const peer of opened)peer.heartbeat(at);},250);
  const rampAt=performance.now();await concurrent(Array.from({length:count},(_,i)=>i),async i=>{
    if(unexpectedClose||protocolErrors)throw new Error('Connections failed during ramp');
    const base=origins[(i%tenants+Math.floor(i/tenants))%origins.length],identity=jwt(names[i%tenants]),credentials=await request('/api/sessions',{client_stream_id:randomUUID()},{Authorization:'Bearer '+identity},'POST',base);
    const peer=new Peer(credentials,identity,i,base);opened.push(peer);await peer.connect();if(unexpectedClose||protocolErrors)throw new Error('Connections failed during ramp');if(++progress%1000===0)console.log(JSON.stringify({stage:'ramp',ready:progress}));
  });const rampMs=Math.round(performance.now()-rampAt);
  if(unexpectedClose||protocolErrors)throw new Error('Connections failed during ramp');
  stage('idle');const before=await metrics(),idleAt=performance.now();
  while(performance.now()-idleAt<idleMs){await sleep(500);if(unexpectedClose||protocolErrors)throw new Error('Connection failure during idle');}
  const after=await metrics();
  for(const [index,name] of phases.entries()){
    const control=await phaseBarrier(name,index);stage('activity:'+name);const before=await metrics(),start=performance.now(),startedAt=new Date().toISOString(),prior=completed;phaseHeartbeat={values:[],observations:0,limit:10000};
    let cohorts=null;const activityBatches=[];phaseRunSample={values:[],observations:0,limit:100000};
    phaseProgress={name,index,startedAt,requestedDurationMs:phaseDurations[index],clientConcurrency:phaseConcurrency[index],completedBefore:prior,submittedBefore:submitted};
    for(let round=1;round<=activityRounds || performance.now()-start<phaseDurations[index];round++){
    if(round>10000)throw new Error('Activity batch report budget exceeded');
    expectedRuns+=active;
    if(activityDistribution==='hot-cold'){
      const ordered=[...opened].sort((a,b)=>a.index-b.index),hot=ordered.filter(peer=>peer.index%tenants===0).slice(0,hotRuns),quiet=ordered.filter(peer=>peer.index>0&&peer.index<tenants).slice(0,active-hotRuns);
      if(hot.length!==hotRuns||quiet.length!==active-hotRuns)throw new Error('Missing activity cohort');
      const hotLatency=[],quietLatency=[];let hotCompleted=0,quietCompletedBeforeHotDrain=0;
      // Separate pools prevent client-side hot backlog from starving quiet submissions.
      await Promise.all([concurrent(hot,async peer=>{hotLatency.push(await peer.submit());hotCompleted++;},16),concurrent(quiet,async peer=>{quietLatency.push(await peer.submit());if(hotCompleted<hot.length)quietCompletedBeforeHotDrain++;},16)]);
      cohorts={hot:{tenants:1,runs:hot.length,runningLimit:2,latencyMs:summary(hotLatency)},quiet:{tenants:quiet.length,runs:quiet.length,latencyMs:summary(quietLatency)},clientConcurrencyPerCohort:16,quietCompletedBeforeHotDrain};
      if(!quietCompletedBeforeHotDrain)throw new Error('Quiet tenants made no progress before hot cohort drained');
    }else await concurrent(opened.slice(0,active),peer=>peer.submit(),phaseConcurrency[index]);
    const onlineConnections=opened.reduce((n,peer)=>n+(peer.socket?.readyState===WebSocket.OPEN?1:0),0);
    if(onlineConnections!==count||unexpectedClose||protocolErrors)throw new Error('Connection or protocol failure during sustained activity');
    activityBatches.push({round,cohorts,completed:completed-prior,onlineConnections});
    console.log(JSON.stringify({stage:'activity-batch',phase:name,round,completed,onlineConnections}));
    }
    if(activityBatches.length>1)cohorts=null;
    const activeDurationMs=Math.round(performance.now()-start),commandsFinishedAt=new Date().toISOString();
    while(performance.now()-start<phaseHoldMs){if(unexpectedClose||protocolErrors)throw new Error('Connection failure during activity hold');await sleep(250);}
    const heartbeat=phaseHeartbeat;phaseHeartbeat=null;activityPhases.push({name,index,control,cohorts,activityBatches,requestedDurationMs:phaseDurations[index],clientConcurrency:phaseConcurrency[index],startedAt,commandsFinishedAt,finishedAt:new Date().toISOString(),completed:completed-prior,activeDurationMs,durationMs:Math.round(performance.now()-start),throughputPerSecond:(completed-prior)/Math.max(.001,activeDurationMs/1000),latencyMs:{...summary(phaseRunSample.values),observations:phaseRunSample.observations},runLatencySampleMs:phaseRunSample.values,heartbeatLatencyMs:{...summary(heartbeat.values),observations:heartbeat.observations},metricsBefore:before,metricsAfter:await metrics()});phaseProgress=null;phaseRunSample=null;
  }
  stage('reconnect');await concurrent(opened.slice(0,reconnect),async peer=>{await peer.disconnect();if(origins.length>1)peer.origin=origins[(origins.indexOf(peer.origin)+1)%origins.length];await peer.connect(true);});
  if(unexpectedClose||protocolErrors||completed!==expectedRuns||submitted!==expectedRuns)throw new Error('Load invariants failed');
  const tenantOrigins=Array.from({length:tenants},()=>new Set());for(const peer of opened)tenantOrigins[peer.index%tenants].add(peer.initialOrigin);
  result={status:'passed',startedAt,finishedAt:new Date().toISOString(),origin,origins,initialConnectionsByOrigin:origins.map(base=>opened.filter(peer=>peer.initialOrigin===base).length),tenantsSpanningOrigins:tenantOrigins.filter(set=>set.size>1).length,fixture:true,connections:count,tenants,parallel,heartbeatMs,heartbeatTimeoutMs:heartbeatDeadlineMs,activityDistribution,activityClientConcurrency:activityDistribution==='hot-cold'?32:parallel,idleMs,activeRuns:active,activityRounds,phaseDurations,phaseConcurrency,tenantDailyTokens,totalRuns:expectedRuns,submitted,clientTaskErrors,activityPhases,reconnected:reconnect,rampMs,unexpectedClose,protocolErrors,completed,latencyMs:Object.fromEntries(Object.entries(latency).map(([name,values])=>[name,name==='heartbeat'?{...summary(values),observations:heartbeatSample.observations}:name==='run'?{...summary(values),observations:runSample.observations}:summary(values)])),metricsBeforeIdle:before[0]?.lines??null,metricsAfterIdle:after[0]?.lines??null,metricsByInstanceBeforeIdle:before,metricsByInstanceAfterIdle:after};
}catch(error){failure=error;result={status:'failed',startedAt,finishedAt:new Date().toISOString(),fixture:true,requestedConnections:count,ready:progress,origins,activityPhases,unexpectedClose,protocolErrors,completed,submitted,clientTaskErrors,expectedRuns,incompletePhase:phaseProgress?{...phaseProgress,completed:completed-phaseProgress.completedBefore,submitted:submitted-phaseProgress.submittedBefore,latencyMs:summary(phaseRunSample?.values??[])}:null,faults,error:error.message};}
finally{result.diagnostics=diagnostics();clearInterval(diagnosticTimer);loopDelay.disable();finishing=true;clearInterval(heartbeatTimer);stage('close');await concurrent(opened,peer=>peer.disconnect(),48);}
if(env.AGENT_LOAD_REPORT)await writeFile(env.AGENT_LOAD_REPORT,JSON.stringify(result,null,2)+'\n',{mode:0o600});
// All protocol checks, bounded disconnects and report writes have finished. A WebSocket
// close handshake can retain an Undici handle after its disconnect deadline; do not let
// that transport cleanup keep this standalone fixture alive indefinitely.
await new Promise((resolve,reject)=>process.stdout.write(JSON.stringify(result)+'\n',error=>error?reject(error):resolve()));
process.exit(failure?1:0);
