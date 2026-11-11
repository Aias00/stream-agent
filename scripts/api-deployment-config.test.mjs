import {test} from 'node:test';
import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {readFileSync} from 'node:fs';

test('distributed ingress admits large knowledge and application context text only on bounded upload paths',()=>{
  const nginx=readFileSync('deploy/distributed/nginx.conf','utf8');
  const uploadBlocks=[...nginx.matchAll(/location\s+~\s+(\S+)\s*\{([^}]+)\}/g)]
    .filter(([, ,body])=>/client_max_body_size\s+1m;/.test(body));
  assert.equal(uploadBlocks.length,1,'use one bounded upload policy for document and context APIs');
  const uploadPath=new RegExp(uploadBlocks[0][1]);
  for(const path of ['/api/sessions/session-1/knowledge','/api/sessions/session-1/knowledge/import','/api/sessions/session-1/knowledge/01234567-89ab-cdef-0123-456789abcdef','/api/sessions/session-1/knowledge/01234567-89ab-cdef-0123-456789abcdef/rebuild','/api/tenant-admin/knowledge/menu/documents','/api/tenant-admin/knowledge/org%3Arecipes/documents','/api/v1/context-resources'])
    assert.ok(uploadPath.test(path),path);
  for(const path of ['/api/sessions','/api/v1/tasks','/api/v2/tasks','/api/v3/tasks','/api/v1/context-resources/resource-id','/api/v1/context-resources/','/api/v2/context-resources','/api/v3/context-resources','/api/sessions/session-1/knowledge/search','/api/sessions/session-1/knowledge/import/extra','/api/sessions/session-1/knowledge/01234567-89ab-cdef-0123-456789abcdef/extra','/api/tenant-admin/knowledge/menu','/api/tenant-admin/knowledge/menu/documents/doc-1','/api/tenant-admin/knowledge/menu/documents/extra','/api/admin/console/tenants/acme/knowledge/menu/documents'])
    assert.equal(uploadPath.test(path),false,path);
  assert.match(nginx,/client_max_body_size\s+64k;/);
  assert.match(nginx,/location\s+\/api\/admin\s*\{\s*return\s+404;/);
  for(const content of ['食'.repeat(22000),'食'.repeat(64000),'x\u0000'.repeat(32000)]) {
    const bytes=Buffer.byteLength(JSON.stringify({revision:1,title:'upload limit regression',source:'',content}));
    assert.ok(bytes>64*1024 && bytes<1024*1024,'valid Unicode/escaped documents must fit the bounded upload allowance');
  }
  for(const text of ['食'.repeat(64000),'😀'.repeat(64000),'\n'.repeat(63999)+'x']) {
    const body=JSON.stringify({name:'context.txt',media_type:'text/plain',text});
    const escaped=body.replace(/[\u007f-\uffff]/g,char=>'\\u'+char.charCodeAt(0).toString(16).padStart(4,'0'));
    assert.ok(Buffer.byteLength(text)<=256*1024,'decoded context text stays within its own byte budget');
    assert.ok(Buffer.byteLength(body)<=1024*1024 && Buffer.byteLength(escaped)<=1024*1024,'raw and escaped valid context uploads fit the 1 MiB parser/proxy budget');
  }
});

const modelCapacity={
  AGENT_MODELS_CAPACITY_BUCKET:['agent.models.capacity-bucket','default','reporting'],
  AGENT_MODELS_CAPACITY_ENABLED:['agent.models.capacity.enabled','false','true'],
  AGENT_MODELS_CAPACITY_MAX_CALL_SECONDS:['agent.models.capacity.max-call-seconds','120','45'],
  AGENT_MODELS_CAPACITY_EXPIRY_GRACE_MS:['agent.models.capacity.expiry-grace-ms','5000','2000'],
  AGENT_MODELS_CAPACITY_DEFAULT_MAX_CONCURRENT:['agent.models.capacity.buckets.default.max-concurrent','32','7'],
  AGENT_MODELS_CAPACITY_DEFAULT_REQUESTS_PER_MINUTE:['agent.models.capacity.buckets.default.requests-per-minute','0','60'],
  AGENT_MODELS_CAPACITY_DEFAULT_TOKENS_PER_MINUTE:['agent.models.capacity.buckets.default.tokens-per-minute','0','4096'],
};
const contextRetention={
  AGENT_API_CONTEXT_UNUSED_RETENTION_MS:['agent.api.context.unused-retention-ms','0','86400000'],
  AGENT_API_CONTEXT_TERMINAL_RETENTION_MS:['agent.api.context.terminal-retention-ms','0','604800000'],
  AGENT_API_CONTEXT_CLEANUP_DRY_RUN:['agent.api.context.cleanup-dry-run','true','false'],
  AGENT_API_CONTEXT_CLEANUP_BATCH:['agent.api.context.cleanup-batch','32','16'],
  AGENT_API_CONTEXT_CLEANUP_DELAY_MS:['agent.api.context.cleanup-delay-ms','60000','15000'],
  AGENT_API_CONTEXT_STORAGE_CLIENT_BODIES:['agent.api.context.storage.client-bodies','256','128'],
  AGENT_API_CONTEXT_STORAGE_CLIENT_BYTES:['agent.api.context.storage.client-bytes','16777216','8388608'],
  AGENT_API_CONTEXT_STORAGE_SCOPE_BODIES:['agent.api.context.storage.scope-bodies','64','32'],
  AGENT_API_CONTEXT_STORAGE_SCOPE_BYTES:['agent.api.context.storage.scope-bytes','4194304','2097152'],
  AGENT_API_CONTEXT_HISTORY_CLIENTS:['agent.api.context.history-clients','','example-app'],
  AGENT_API_CONTEXT_HISTORY_RETENTION_MS:['agent.api.context.history-retention-ms','2592000000','604800000'],
  AGENT_API_CONTEXT_HISTORY_CLEANUP_BATCH:['agent.api.context.history-cleanup-batch','32','16'],
};
const budgets={
  ...modelCapacity,
  ...contextRetention,
  AGENT_CONTEXT_SUMMARY_ENABLED:['agent.context.summary.enabled','false','true'],
  AGENT_CONTEXT_SUMMARY_BATCH_TURNS:['agent.context.summary.batch-turns','4','2'],
  AGENT_CONTEXT_SUMMARY_MAX_INPUT_CHARACTERS:['agent.context.summary.max-input-characters','6000','4000'],
  AGENT_CONTEXT_SUMMARY_MAX_SUMMARY_CHARACTERS:['agent.context.summary.max-summary-characters','1200','800'],
  AGENT_CONTEXT_SUMMARY_TIMEOUT_SECONDS:['agent.context.summary.timeout-seconds','5','3'],
  AGENT_SKILLS_CONFIG:['agent.skills.config','','/opt/agent/skills/catalog'],
  AGENT_SKILLS_MAX_CHARACTERS:['agent.skills.max-characters','4000','3000'],
  AGENT_EXECUTION_PROCESSORS_ALLOWED:['agent.execution.processors.allowed','context.static@1,model.output-limit@1,tool.deny@1,result.required-fields@1',''],
  AGENT_SANDBOX_ENABLED:['agent.sandbox.enabled','false','true'],
  AGENT_SANDBOX_APPLICATION_ENABLED:['agent.sandbox.application-enabled','false','true'],
  AGENT_SANDBOX_POLICY_ID:['agent.sandbox.policy-id','python','python-report'],
  AGENT_SANDBOX_POLICY_VERSION:['agent.sandbox.policy-version','1','2'],
  AGENT_SANDBOX_IMAGE:['agent.sandbox.image','python:3.12-alpine',`python@sha256:${'a'.repeat(64)}`],
  AGENT_SANDBOX_RUNTIME:['agent.sandbox.runtime','','isolated'],
  AGENT_SANDBOX_TIMEOUT_MS:['agent.sandbox.timeout-ms','3000','2000'],
  AGENT_SANDBOX_MAX_OUTPUT_BYTES:['agent.sandbox.max-output-bytes','8192','4096'],
  AGENT_SANDBOX_MAX_CONCURRENT:['agent.sandbox.max-concurrent','2','1'],
  AGENT_SANDBOX_BACKEND_ID:['agent.sandbox.backend.id','','daemon-test'],
  AGENT_SANDBOX_BACKEND_PROBE_INTERVAL_MS:['agent.sandbox.backend.probe-interval-ms','10000','2000'],
  AGENT_SANDBOX_BACKEND_PROBE_TIMEOUT_MS:['agent.sandbox.backend.probe-timeout-ms','3000','1000'],
  AGENT_SANDBOX_BACKEND_STALE_AFTER_MS:['agent.sandbox.backend.stale-after-ms','30000','5000'],
  AGENT_API_EXECUTIONS_ENABLED:['agent.api.executions-enabled','false','true'],
  AGENT_API_MULTI_AGENT_ENABLED:['agent.api.multi-agent-enabled','false','true'],
  AGENT_API_WORKFLOWS_ENABLED:['agent.api.workflows-enabled','false','true'],
  AGENT_GRPC_FLOW_CONTROL_WRITE_STALL_MS:['agent.grpc.flow-control.write-stall-ms','30000','15000'],
  AGENT_GRPC_FLOW_CONTROL_MAX_UNACKED_BYTES:['agent.grpc.flow-control.max-unacked-bytes','4194304','2097152'],
  AGENT_TRANSPORT_WS_MAX_FRAME_BYTES:['agent.transport.ws-max-frame-bytes','4194304','1048576'],
  AGENT_TRANSPORT_WS_MAX_PENDING_BYTES:['agent.transport.ws-max-pending-bytes','4194304','2097152'],
  AGENT_TRANSPORT_WS_WRITE_STALL_MS:['agent.transport.ws-write-stall-ms','30000','15000'],
  AGENT_API_STREAM_PAGE_BYTES:['agent.api.stream.page-bytes','262144','131072'],
  AGENT_API_STREAM_MAX_FRAME_BYTES:['agent.api.stream.max-frame-bytes','131072','65536'],
  AGENT_API_STREAM_MAX_PENDING_BYTES:['agent.api.stream.max-pending-bytes','524288','262144'],
  AGENT_API_STREAM_WRITE_STALL_MS:['agent.api.stream.write-stall-ms','30000','15000'],
  AGENT_API_EVENTS_RETENTION_MS:['agent.api.events.retention-ms','604800000','172800000'],
  AGENT_API_EVENTS_V1_RETENTION_MS:['agent.api.events.v1-retention-ms','0','43200000'],
  AGENT_API_EVENTS_CLEANUP_BATCH:['agent.api.events.cleanup-batch','256','64'],
  AGENT_API_EVENTS_CLEANUP_DELAY_MS:['agent.api.events.cleanup-delay-ms','60000','15000'],
  AGENT_MODELS_MAX_SSE_EVENT_BYTES:['agent.models.max-sse-event-bytes','262144','131072'],
  AGENT_MODELS_PROTOCOL:['agent.models.protocol','openai-chat','anthropic'],
  AGENT_MODELS_PROVIDER_PROFILE:['agent.models.provider-profile','none','none'],
  AGENT_MODELS_MAX_STREAM_BYTES:['agent.models.max-stream-bytes','4194304','2097152'],
  AGENT_MODELS_MAX_STREAM_EVENTS:['agent.models.max-stream-events','8192','4096'],
};
test('API features, native transport, model capacity and SSE limits match deployment defaults',()=>{
  const properties=readFileSync('src/main/resources/application.properties','utf8');
  const kubernetes=readFileSync('deploy/kubernetes/infrastructure.yml','utf8');
  for(const [env,[property,value]] of Object.entries(budgets)){
    assert.ok(properties.includes(`${property}=\${${env}:${value}}`),property);
    assert.ok(kubernetes.includes(`  ${env}: "${value}"`),env);
    for(const file of ['.env.example','deploy/distributed/.env.example'])
      assert.ok(readFileSync(file,'utf8').split('\n').includes(`${env}=${value}`),`${file}: ${env}`);
  }
});

test('every model capacity environment parameter has deployment coverage',()=>{
  const properties=readFileSync('src/main/resources/application.properties','utf8');
  const names=[...properties.matchAll(/\$\{(AGENT_MODELS_CAPACITY_[A-Z_]+):/g)].map(([,name])=>name);
  assert.deepEqual(names.sort(),Object.keys(modelCapacity).sort());
});

test('every context retention parameter has deployment coverage and defaults to no purge',()=>{
  const properties=readFileSync('src/main/resources/application.properties','utf8');
  const names=[...properties.matchAll(/\$\{(AGENT_API_CONTEXT_[A-Z_]+):/g)].map(([,name])=>name);
  assert.deepEqual(names.sort(),Object.keys(contextRetention).sort());
  assert.equal(contextRetention.AGENT_API_CONTEXT_UNUSED_RETENTION_MS[1],'0');
  assert.equal(contextRetention.AGENT_API_CONTEXT_TERMINAL_RETENTION_MS[1],'0');
  assert.equal(contextRetention.AGENT_API_CONTEXT_CLEANUP_DRY_RUN[1],'true');
});

test('Kubernetes provides capacity configuration without sharing model credentials with gateway or runtime',()=>{
  const infrastructure=readFileSync('deploy/kubernetes/infrastructure.yml','utf8');
  const configMap=infrastructure.split(/^---\s*$/m).find(resource=>/kind: ConfigMap\s/.test(resource)&&/name: agent-config\s/.test(resource));
  assert.ok(configMap,'agent-config must exist');
  for(const [key,[,value]] of Object.entries(modelCapacity))assert.ok(configMap.includes(`  ${key}: "${value}"`),key);
  assert.doesNotMatch(configMap,/AGENT_MODELS_API_KEY|agent-model/);
  for(const role of ['worker','gateway','runtime']){
    const deployment=readFileSync(`deploy/kubernetes/${role}.yml`,'utf8');
    assert.match(deployment,/envFrom:\s*- configMapRef: \{name: agent-config\}/,role);
    if(role==='worker')assert.match(deployment,/- name: AGENT_MODELS_API_KEY\s+valueFrom:\s+secretKeyRef: \{name: agent-model, key: api-key, optional: true\}/);
    else assert.doesNotMatch(deployment,/AGENT_MODELS_API_KEY|agent-model/,role);
  }
});

// Render the real Compose inputs without loading operator .env files or requiring a daemon.
const compose=spawnSync('docker',['compose','version'],{encoding:'utf8'});
for(const file of ['compose.yml','deploy/distributed/compose.yml']) {
  test(`${file}: unified single/workflow execution does not enable raw workflow or dynamic APIs`,{skip:compose.status!==0},()=>{
    const env=Object.fromEntries(Object.entries(process.env).filter(([key])=>!key.startsWith('AGENT_')&&!key.startsWith('COMPOSE_')&&!key.startsWith('MYSQL_')));
    for(const [,key] of readFileSync(file,'utf8').matchAll(/\$\{([A-Z0-9_]+):\?/g))env[key]='configuration-test-placeholder';
    Object.assign(env,{AGENT_AUTH_ENABLED:'true',AGENT_API_ENABLED:'true',AGENT_API_EXECUTIONS_ENABLED:'true',AGENT_API_WORKFLOWS_ENABLED:'false',AGENT_API_MULTI_AGENT_ENABLED:'false',AGENT_API_AGENT_TASKS_ENABLED:'false'});
    const result=spawnSync('docker',['compose','--env-file','/dev/null','-f',file,'config','--format','json'],{env,encoding:'utf8'});
    assert.equal(result.status,0,'Compose must render successfully');
    const services=Object.values(JSON.parse(result.stdout).services).filter(service=>service.environment?.AGENT_ROLE);
    for(const {environment} of services){
      assert.equal(environment.AGENT_API_EXECUTIONS_ENABLED,'true');
      for(const key of ['AGENT_API_WORKFLOWS_ENABLED','AGENT_API_MULTI_AGENT_ENABLED','AGENT_API_AGENT_TASKS_ENABLED'])assert.equal(environment[key],'false');
    }
  });
  test(`${file}: workflows can be enabled independently of v2 tool tasks`,{skip:compose.status!==0},()=>{
    const env=Object.fromEntries(Object.entries(process.env).filter(([key])=>!key.startsWith('AGENT_')&&!key.startsWith('COMPOSE_')&&!key.startsWith('MYSQL_')));
    for(const [,key] of readFileSync(file,'utf8').matchAll(/\$\{([A-Z0-9_]+):\?/g))env[key]='configuration-test-placeholder';
    Object.assign(env,{AGENT_AUTH_ENABLED:'true',AGENT_API_ENABLED:'true',AGENT_API_WORKFLOWS_ENABLED:'true',AGENT_API_AGENT_TASKS_ENABLED:'false'});
    const result=spawnSync('docker',['compose','--env-file','/dev/null','-f',file,'config','--format','json'],{env,encoding:'utf8'});
    assert.equal(result.status,0,'Compose must render successfully');
    const services=Object.values(JSON.parse(result.stdout).services).filter(service=>service.environment?.AGENT_ROLE);
    for(const {environment} of services){
      assert.equal(environment.AGENT_API_ENABLED,'true');assert.equal(environment.AGENT_AUTH_ENABLED,'true');
      assert.equal(environment.AGENT_API_WORKFLOWS_ENABLED,'true');assert.equal(environment.AGENT_API_AGENT_TASKS_ENABLED,'false');
    }
  });
  for(const enabled of [false,true])test(`${file}: API, transport and model capacity settings reach every execution role (${enabled})`,{skip:compose.status!==0},()=>{
    const env=Object.fromEntries(Object.entries(process.env).filter(([key])=>!key.startsWith('AGENT_')&&!key.startsWith('COMPOSE_')&&!key.startsWith('MYSQL_')));
    for(const [,key] of readFileSync(file,'utf8').matchAll(/\$\{([A-Z0-9_]+):\?/g))env[key]='configuration-test-placeholder';
    if(enabled)Object.assign(env,{AGENT_AUTH_ENABLED:'true',AGENT_API_ENABLED:'true',AGENT_API_AGENT_TASKS_ENABLED:'true',AGENT_API_ALLOW_INSECURE_LOOPBACK:'true'});
    if(enabled)for(const [key,[,,value]] of Object.entries(budgets))env[key]=value;
    const result=spawnSync('docker',['compose','--env-file','/dev/null','-f',file,'config','--format','json'],{env,encoding:'utf8'});
    assert.equal(result.status,0,'Compose must render successfully');
    const services=Object.values(JSON.parse(result.stdout).services).filter(service=>service.environment?.AGENT_ROLE);
    assert.deepEqual(services.map(service=>service.environment.AGENT_ROLE).sort(),file==='compose.yml'?['all']:['gateway','runtime','worker']);
    for(const {environment} of services) {
      assert.equal(environment.AGENT_API_ENABLED,String(enabled));
      assert.equal(environment.AGENT_API_AGENT_TASKS_ENABLED,String(enabled));
      assert.equal(environment.AGENT_API_ALLOW_INSECURE_LOOPBACK,String(enabled));
      assert.equal(environment.AGENT_AUTH_ENABLED,String(enabled));
      for(const [key,[,defaultValue,override]] of Object.entries(budgets))assert.equal(environment[key],enabled?override:defaultValue,`${file}: ${key}`);
    }
  });
  test(`${file}: only model execution roles receive the provider credential`,{skip:compose.status!==0},()=>{
    const env=Object.fromEntries(Object.entries(process.env).filter(([key])=>!key.startsWith('AGENT_')&&!key.startsWith('COMPOSE_')&&!key.startsWith('MYSQL_')));
    for(const [,key] of readFileSync(file,'utf8').matchAll(/\$\{([A-Z0-9_]+):\?/g))env[key]='configuration-test-placeholder';
    env.AGENT_MODELS_API_KEY='configuration-test-model-credential';
    const result=spawnSync('docker',['compose','--env-file','/dev/null','-f',file,'config','--format','json'],{env,encoding:'utf8'});
    assert.equal(result.status,0,'Compose must render successfully');
    const services=Object.values(JSON.parse(result.stdout).services).filter(service=>service.environment?.AGENT_ROLE);
    assert.deepEqual(services.map(service=>service.environment.AGENT_ROLE).sort(),file==='compose.yml'?['all']:['gateway','runtime','worker']);
    for(const {environment} of services){
      if(['all','worker'].includes(environment.AGENT_ROLE))assert.equal(environment.AGENT_MODELS_API_KEY,env.AGENT_MODELS_API_KEY);
      else assert.equal(Object.hasOwn(environment,'AGENT_MODELS_API_KEY'),false,environment.AGENT_ROLE);
    }
  });
  test(`${file}: DeepSeek profile is projected with its supported chat protocol`,{skip:compose.status!==0},()=>{
    const env=Object.fromEntries(Object.entries(process.env).filter(([key])=>!key.startsWith('AGENT_')&&!key.startsWith('COMPOSE_')&&!key.startsWith('MYSQL_')));
    for(const [,key] of readFileSync(file,'utf8').matchAll(/\$\{([A-Z0-9_]+):\?/g))env[key]='configuration-test-placeholder';
    Object.assign(env,{AGENT_MODELS_PROTOCOL:'openai-chat',AGENT_MODELS_PROVIDER_PROFILE:'deepseek-chat'});
    const result=spawnSync('docker',['compose','--env-file','/dev/null','-f',file,'config','--format','json'],{env,encoding:'utf8'});
    assert.equal(result.status,0,'Compose must render successfully');
    const services=Object.values(JSON.parse(result.stdout).services).filter(service=>service.environment?.AGENT_ROLE);
    for(const {environment} of services){
      assert.equal(environment.AGENT_MODELS_PROTOCOL,'openai-chat');
      assert.equal(environment.AGENT_MODELS_PROVIDER_PROFILE,'deepseek-chat');
    }
  });
}
