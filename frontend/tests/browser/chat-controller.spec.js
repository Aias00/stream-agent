import {test, expect} from '@playwright/test';
import {createChatController} from '../../src/browser/chat-controller.js';

const runningId = '7280f159-e359-4d47-a36a-eb651b325acd';
const controllers = [];
let audioContextDescriptor;

test.beforeEach(() => {
  audioContextDescriptor = Object.getOwnPropertyDescriptor(globalThis,'AudioContext');
});
test.afterEach(() => {
  for (const controller of controllers.splice(0)) controller.stop();
  if (audioContextDescriptor) Object.defineProperty(globalThis,'AudioContext',audioContextDescriptor);
  else delete globalThis.AudioContext;
});

function fixture({runs = [], enqueue, request} = {}) {
  let handlers, client;
  const sent = [];
  const state = {
    credentials:{session_id:'test-session',resume_token:'private-resume-token',client_stream_id:'test-stream'},
    next_seq:1,cursor:0,pending:[],runs,audio_pending:[],rejection:null,
  };
  const controller = createChatController({createClient:callbacks => {
    handlers = callbacks;
    client = {
      state,ready:true,halted:false,connectionBlocked:false,startCalls:0,
      canResolveRejected:() => false,canDiscardRejected:() => false,
      start() {
        this.startCalls++;
        return new Promise(resolve => { this.resolveStopped = resolve; });
      },
      stop() {
        this.stopped = true;this.ready = false;
        handlers.onDisconnect();this.resolveStopped?.();
      },
      validateCommand() {},
      async discardAudio() {},
      async request(...args) {return request(...args);},
      async enqueue(type, fields) {
        if (enqueue) await enqueue(type,fields);
        sent.push({type,...fields});
      },
    };
    return client;
  }});
  controllers.push(controller);
  handlers.onState(state);
  return {controller, client, handlers, sent};
}

function setAudioContext(value) {
  Object.defineProperty(globalThis,'AudioContext',{configurable:true,writable:true,value});
}

test('a rejected replacement submission leaves the running task interruptible', async () => {
  const {controller, sent} = fixture({
    runs:[{id:runningId,status:'RUNNING',input:'previous input',partial_text:'still generating'}],
    enqueue:async type => {if (type === 'text.submit') throw new Error('本地未确认队列已满');},
  });

  await expect(controller.submitText('replacement input')).rejects.toThrow('本地未确认队列已满');
  expect(sent).toEqual([]);
  await controller.interrupt();

  expect(sent).toEqual([{type:'interrupt',generation_id:runningId}]);
  expect(controller.getSnapshot().errors.at(-1).message).toContain('本地未确认队列已满');
});

test('missing AudioContext reports playback failure and still submits text', async () => {
  setAudioContext(undefined);
  const {controller, handlers, sent} = fixture();
  handlers.onConfig({mode:'fake',server_tts:true});

  await controller.submitText('text remains available');

  expect(sent).toEqual([{type:'text.submit',text:'text remains available'}]);
  expect(controller.getSnapshot().errors).toHaveLength(1);
  expect(controller.getSnapshot().errors[0].message).toContain('当前浏览器不支持音频播放');
  await expect(controller.enablePlayback()).rejects.toThrow('当前浏览器不支持音频播放');
});

test('denied audio resume falls back to text while manual playback still rejects', async () => {
  setAudioContext(class {
    state = 'suspended';
    async resume() {throw new Error('音频播放被浏览器阻止');}
    async close() {this.state = 'closed';}
  });
  const {controller, handlers, sent} = fixture();
  handlers.onConfig({mode:'fake',server_tts:true});

  await controller.submitText('send despite blocked audio');
  expect(sent).toEqual([{type:'text.submit',text:'send despite blocked audio'}]);
  expect(controller.getSnapshot().errors[0].message).toBe('音频播放被浏览器阻止');
  await expect(controller.enablePlayback()).rejects.toThrow('音频播放被浏览器阻止');
  expect(controller.getSnapshot().playbackEnabled).toBe(false);
});

test('shutdown during audio startup cannot submit text after the controller stopped', async () => {
  let resume;
  setAudioContext(class {
    state = 'suspended';
    resume() {return new Promise(resolve => {resume = resolve;});}
    async close() {this.state = 'closed';}
  });
  const {controller, handlers, sent} = fixture();
  handlers.onConfig({mode:'fake',server_tts:true});

  const submission = controller.submitText('must not be submitted later');
  controller.stop();resume();

  await expect(submission).rejects.toHaveProperty('name','AbortError');
  expect(sent).toEqual([]);
  expect(controller.getSnapshot().errors).toEqual([]);
});

test('new user operations after shutdown surface an actionable error', async () => {
  const {controller, sent} = fixture();
  controller.stop();

  await expect(controller.submitText('keep this draft')).rejects.toThrow('连接已停止，请刷新页面恢复');
  await expect(controller.login('private-identity-token')).rejects.toThrow('连接已停止，请刷新页面恢复');

  const snapshot = controller.getSnapshot();
  expect(snapshot.errors).toHaveLength(2);
  expect(snapshot.errors[0].message).toContain('未确认消息仍保留在本机');
  expect(JSON.stringify(snapshot)).not.toContain('private-identity-token');
  expect(JSON.stringify(snapshot)).not.toContain('private-resume-token');
  expect(sent).toEqual([]);
});

test('StrictMode effect replay starts once and real detach shuts down', async () => {
  const {controller, client} = fixture();
  const detach = controller.attach();detach();
  const detachAgain = controller.attach();
  await Promise.resolve();
  expect(client.startCalls).toBe(1);
  expect(controller.getSnapshot().stopped).toBe(false);

  detachAgain();await Promise.resolve();
  expect(controller.getSnapshot().stopped).toBe(true);
  expect(controller.getSnapshot().ready).toBe(false);
});

test('task details use authenticated read-only requests and preserve unknown actual usage', async () => {
  const requests = [];
  const {controller} = fixture({request:async (path, options, json, signal) => {
    requests.push({path,options,json,signal});
    const data = path.endsWith('/metrics') ? {summary:{},runs:[{run_id:runningId,started_at:123,finished_at:456}]} :
      path.endsWith('/context') ? {model_usage:[{call_id:'model-call',actual_input_tokens:null,actual_output_tokens:null}],
        provenance:{knowledge:[{chunk_id:'chunk',document_id:'document',score:0.7,sha256:'content-hash'}]}} : [];
    return {response:{ok:true},data};
  }});
  const signal = new AbortController().signal;

  const details = await controller.getRunDetails(runningId,{signal});

  expect(requests).toHaveLength(4);
  expect(requests.map(request => request.path)).toEqual([
    '/api/sessions/test-session/metrics',
    `/api/sessions/test-session/runs/${runningId}/context`,
    `/api/sessions/test-session/runs/${runningId}/tools`,
    `/api/sessions/test-session/runs/${runningId}/steps`,
  ]);
  for (const request of requests) {
    expect(request.options.method).toBe('GET');
    expect(request.options.headers).toEqual({Authorization:'Bearer private-resume-token','X-Client-Stream':'test-stream'});
    expect(request.json).toBe(true);expect(request.signal).toBeInstanceOf(AbortSignal);
    expect(request.signal.aborted).toBe(false);
  }
  expect(details.metrics.data.runs[0].started_at).toBe(123);
  expect(details.context.data.model_usage[0].actual_input_tokens).toBeNull();
  expect(details.context.data.model_usage[0].actual_output_tokens).toBeNull();
  expect(details.context.data.provenance.knowledge[0].sha256).toBe('content-hash');
  expect(JSON.stringify(details)).not.toContain('private-resume-token');
  expect(controller.getSnapshot().errors).toEqual([]);
});

test('task detail sections independently degrade without exposing upstream errors or reconnecting', async () => {
  const {controller, client} = fixture({request:async path => {
    if (path.endsWith('/steps')) throw new Error('internal diagnostics private-resume-token');
    if (path.endsWith('/tools')) return {response:{ok:true},data:[]};
    return {response:{ok:false,status:path.endsWith('/metrics') ? 401 : 403,
      text() {throw new Error('error body must not be read');}},data:'private upstream error body'};
  }});

  const details = await controller.getRunDetails(runningId);

  expect(details.metrics).toEqual({data:null,error:'会话凭证已失效，请重新连接或登录后查看详情'});
  expect(details.context).toEqual({data:null,error:'当前身份无权查看此项任务详情'});
  expect(details.tools).toEqual({data:[]});
  expect(details.steps).toEqual({data:null,error:'暂时无法读取此项任务详情，请稍后重试'});
  expect(JSON.stringify(details)).not.toContain('private');
  expect(controller.getSnapshot().errors).toEqual([]);
  expect(controller.getSnapshot().ready).toBe(true);
  expect(client.halted).toBe(false);
  expect(client.startCalls).toBe(0);
});

test('cancelling task details aborts all section requests and rejects the batch as AbortError', async () => {
  let aborted = 0;
  const {controller} = fixture({request:async (_path, _options, _json, signal) => new Promise((_resolve, reject) => {
    signal.addEventListener('abort',() => {aborted++;reject(signal.reason);},{once:true});
  })});
  const cancel = new AbortController();

  const details = controller.getRunDetails(runningId,{signal:cancel.signal});
  cancel.abort(new Error('private cancellation diagnostic'));

  await expect(details).rejects.toHaveProperty('name','AbortError');
  expect(aborted).toBe(4);
  expect(controller.getSnapshot().errors).toEqual([]);
});

test('task details do not request without credentials or after shutdown', async () => {
  let requests = 0;
  const {controller, client} = fixture({request:async () => {requests++;}});
  client.state.credentials = null;
  await expect(controller.getRunDetails(runningId)).rejects.toThrow('会话尚未初始化');
  controller.stop();
  await expect(controller.getRunDetails(runningId)).rejects.toThrow('连接已停止');
  expect(requests).toBe(0);
});


test('transient reconnect errors are deduplicated and cleared only after connection recovery',()=>{
  const {controller,client,handlers}=fixture();client.ready=false;
  handlers.onError(new Error('Unrelated task failure'));
  for(let i=0;i<5;i++)handlers.onError(Object.assign(new Error('暂时无法验证会话，正在重试；消息已保留'),{recovery:'connection'}));
  for(const message of ['请求超时，正在恢复连接','Failed to fetch'])handlers.onError(Object.assign(new Error(message),{recovery:'connection'}));
  expect(controller.getSnapshot().errors).toHaveLength(2);
  expect(controller.getSnapshot().errors[1].message).toBe('连接暂时中断，正在自动重试；消息已保留');
  handlers.onStatus('正在重试身份验证');expect(controller.getSnapshot().errors).toHaveLength(2);
  client.ready=true;handlers.onStatus('已连接 · 历史已恢复');
  expect(controller.getSnapshot().errors.map(error=>error.message)).toEqual(['Unrelated task failure']);
  handlers.onError(new Error('Unrelated task failure'));expect(controller.getSnapshot().errors).toHaveLength(2);
});
test('restore candidates never enter public state and takeover alerts clear only when ready',()=>{
 const {controller,client,handlers}=fixture();client.ready=false;
 handlers.onState({...client.state,restore_candidate:{resume_token:'private-candidate'}});
 expect(controller.getSnapshot().state).not.toHaveProperty('restore_candidate');
 handlers.onError(new Error('private-candidate'));expect(controller.getSnapshot().errors[0].message).toBe('[已隐藏凭证]');
 handlers.onError(Object.assign(new Error('此对话已在另一处继续'),{recovery:'takeover'}));handlers.onStatus('需要显式继续');expect(controller.getSnapshot().errors).toHaveLength(2);
 client.ready=true;handlers.onStatus('已连接');expect(controller.getSnapshot().errors).toHaveLength(1);
});
test('explicit continue acquires fresh credentials instead of retrying a replaced capability',async()=>{
 const {controller,client}=fixture();let continues=0,oldConnects=0;client.historyEnabled=true;client.connectionBlocked=true;
 client.continueConversation=async()=>{continues++;};client.connect=async()=>{oldConnects++;};
 await controller.connect();expect(continues).toBe(1);expect(oldConnects).toBe(0);
});

test('automatic submission dispatches only clear advice, keeps clarification text, and fences session changes',async()=>{
 const f=fixture();const c=f.controller;c._account={accountKey:'owner'};c._client.historyEnabled=true;c._client.channelMode=true;
 let submitted=[],created=[];c.submitText=async text=>submitted.push(text);c.newConversation=async(...args)=>created.push(args);
 c.routeTask=async()=>({action:'NEW_TASK',agentId:'reviewer',sessionId:''});await c.submitRoutedText('review code');expect(created).toEqual([['reviewer',{automatic:true}]]);expect(submitted).toEqual(['review code']);
 c.routeTask=async()=>({action:'CLARIFY',question:'Which task?'});await expect(c.submitRoutedText('continue')).rejects.toThrow('Which task?');expect(submitted).toHaveLength(1);
 c.routeTask=async()=>{c._sessionEpoch++;return {action:'NEW_TASK',agentId:'reviewer'};};await expect(c.submitRoutedText('different task')).rejects.toThrow();expect(created).toHaveLength(1);
});


test('task supplementation preserves other running executions and stale task actions are rejected',async()=>{
 const f=fixture();const c=f.controller;c._account={accountKey:'owner'};let actions=[];
 c.accountTaskDetails=async()=>({task:{data:{id:runningId,actions:['supplement']}}});c.switchConversation=async id=>actions.push(['switch',id]);c.enqueue=async(type,body)=>actions.push([type,body]);
 await c.accountTaskAction('session',runningId,'supplement','more evidence');expect(actions).toEqual([['switch','session'],['text.submit',{text:'more evidence'}]]);
 await expect(c.accountTaskAction('session',runningId,'stop')).rejects.toThrow('任务状态或权限已变化');expect(actions).toHaveLength(2);
});

test('manual Agent selection bypasses advisor failure and owns one in-flight submission',async()=>{
 const {controller:c,client,sent}=fixture();c._account={accountKey:'owner'};client.historyEnabled=true;client.channelMode=true;client.agents=[{id:'reviewer',name:'Reviewer'}];
 let classified=0,created=0,release;const held=new Promise(r=>release=r);
 c.routeTask=async()=>{classified++;throw new Error('advisor offline');};c.newConversation=async()=>{created++;await held;};
 const first=c.submitRoutedText('test data',{action:'NEW_TASK',agentId:'reviewer'});
 await expect(c.submitRoutedText('test data',{action:'NEW_TASK',agentId:'reviewer'})).rejects.toThrow('正在提交');release();await first;
 expect(classified).toBe(0);expect(created).toBe(1);expect(sent).toEqual([{type:'text.submit',text:'test data'}]);
 await expect(c.submitRoutedText('unauthorized',{action:'NEW_TASK',agentId:'forbidden'})).rejects.toThrow('已授权');expect(created).toBe(1);
});
test('failed enqueue retries the selected conversation without another advisor or conversation creation',async()=>{
 let attempts=0;const {controller:c,client,sent}=fixture({enqueue:async()=>{if(++attempts===1)throw new Error('local storage temporarily unavailable');}});
 c._account={accountKey:'owner'};client.historyEnabled=true;client.channelMode=true;let routed=0,created=0;c.newConversation=async()=>{created++;};c.routeTask=async()=>{routed++;return {action:'NEW_TASK',agentId:'reviewer'};};
 await expect(c.submitRoutedText('preserve draft')).rejects.toThrow('storage');expect(c.getSnapshot().routingDraft).toBe('preserve draft');
 await c.submitRoutedText('preserve draft');expect(routed).toBe(1);expect(created).toBe(1);expect(sent).toEqual([{type:'text.submit',text:'preserve draft'}]);expect(c.getSnapshot().routingDraft).toBeNull();
 client.state.pending=[{type:'text.submit',text:'unacknowledged',command_id:'original',client_seq:7}];await c.submitRoutedText('unacknowledged');expect(sent).toHaveLength(1);expect(client.state.pending[0].command_id).toBe('original');
});
test('stop and continuation action errors cannot fall through to task creation or text submission',async()=>{
 const {controller:c,client,sent}=fixture();c._account={accountKey:'owner'};client.historyEnabled=true;client.channelMode=true;let created=0;c.newConversation=async()=>{created++;};c.accountTaskAction=async()=>{throw new Error('permission changed');};
 const confirm=globalThis.confirm;globalThis.confirm=()=>true;
 try{for(const action of ['STOP_TASK','CONTINUE_TASK'])await expect(c.submitRoutedText('original',{action,sessionId:'owned',runId:runningId})).rejects.toThrow('permission changed');}
 finally{globalThis.confirm=confirm;}
 expect(created).toBe(0);expect(sent).toEqual([]);
});
test('transient classification failures and closed goals never become capability gap claims',async()=>{
 const {controller:c,client}=fixture();c._account={accountKey:'owner'};client.historyEnabled=true;client.channelMode=true;
 for(const source of ['MODEL_UNAVAILABLE','MODEL_TIMEOUT','MODEL_RATE_LIMIT','MODEL_INVALID','GOAL_STATE']){
  c.routeTask=async()=>({action:'CLARIFY',question:'select a target',source});await expect(c.submitRoutedText('original')).rejects.toThrow();expect(c.getSnapshot().errors.at(-1).capabilityGap).toBeUndefined();expect(c.getSnapshot().errors.at(-1).routingRecovery.text).toBe('original');
 }
});
test('routing failure leaves pending audio bytes and command identity intact',async()=>{
 const {controller:c,client}=fixture();c._account={accountKey:'owner'};client.historyEnabled=true;client.channelMode=true;
 const bytes=new Uint8Array([1,2,3,4]).buffer;const audio={type:'audio.end',command_id:'audio-original',client_seq:2,audio:bytes};client.state.pending=[audio];
 c.submitText=async()=>{throw new Error('connection unavailable');};await expect(c.submitRoutedText('draft')).rejects.toThrow('connection unavailable');
 expect(client.state.pending).toEqual([audio]);expect(new Uint8Array(client.state.pending[0].audio)).toEqual(new Uint8Array([1,2,3,4]));
});
test('explicit stop remains a stop when identical text is pending from a failed submission',async()=>{
 const {controller:c,client,sent}=fixture();c._account={accountKey:'owner'};client.state.pending=[{type:'text.submit',text:'same',command_id:'preserved'}];c._routedRetry={text:'same',account:c._accountEpoch,sessionId:'test-session'};
 let actions=[];c.accountTaskAction=async(...args)=>actions.push(args);const original=globalThis.confirm;globalThis.confirm=()=>true;
 try{await c.submitRoutedText('same',{action:'STOP_TASK',sessionId:'owned',runId:runningId});}finally{globalThis.confirm=original;}
 expect(actions).toEqual([['owned',runningId,'stop','same']]);expect(sent).toEqual([]);expect(client.state.pending[0].command_id).toBe('preserved');
});
