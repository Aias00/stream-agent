import {test, expect} from '@playwright/test';
import {createChatController} from '../src/main/resources/static/chat-controller.js';

const runId = '7280f159-e359-4d47-a36a-eb651b325acd';
const controllers = [];
test.afterEach(() => { for (const controller of controllers.splice(0)) controller.stop(); });

const state = id => ({
  credentials:{session_id:id,resume_token:`private-${id}`,client_stream_id:`stream-${id}`},
  next_seq:1,cursor:0,pending:[],runs:[],audio_pending:[],rejection:null,
});

function fixture(overrides = {}) {
  let handlers, client;
  const sent = [], discarded = [];
  const controller = createChatController({createClient:callbacks => {
    handlers = callbacks;
    client = {
      state:state('old'),ready:true,halted:false,connectionBlocked:false,transitioning:false,
      conversations:[{id:'old',title:'旧对话',updated_at:100,run_count:1,pending_count:1,resume_token:'private-old'}],
      canResolveRejected:() => false,canDiscardRejected:() => false,
      start() {return new Promise(resolve => {this.resolveStopped = resolve;});},
      stop() {this.stopped = true;this.ready = false;handlers.onDisconnect();this.resolveStopped?.();},
      validateCommand() {},
      async enqueue(type,fields) {sent.push({type,...fields,session:this.state.credentials.session_id});},
      async discardAudio(id) {discarded.push(id);},
      ...overrides,
    };
    return client;
  }});
  controllers.push(controller);
  if(client.authRequired && overrides.account!==null)handlers.onAccount({tenant:'test-tenant',user:'alice',displayName:'Alice',expiresAt:Date.now()+60000,accountKey:'a'.repeat(64)});
  handlers.onState(client.state);
  handlers.onStatus('已连接');
  return {controller, client, handlers, sent, discarded};
}

test('conversation snapshots contain immutable metadata and keep all resume credentials private', async () => {
  const {controller, client, handlers} = fixture({
    async renameConversation(id,title) {
      this.conversations = this.conversations.map(item => item.id === id ? {...item,title} : item);
      handlers.onConversations(this.conversations);
    },
  });
  const first = controller.getSnapshot();
  expect(first.conversations).toEqual([{id:'old',title:'旧对话',updatedAt:100,runCount:1,pendingCount:1,active:true}]);
  expect(Object.isFrozen(first.conversations)).toBe(true);
  expect(Object.isFrozen(first.conversations[0])).toBe(true);
  await controller.renameConversation('old','修改后的名字');
  expect(controller.getSnapshot().conversations[0].title).toBe('修改后的名字');
  expect(first.conversations[0].title).toBe('旧对话');
  client.state = state('new');handlers.onState(client.state);
  handlers.onError(new Error('diagnostic private-old private-new Bearer identity-token'));
  expect(JSON.stringify(controller.getSnapshot())).not.toMatch(/private-old|private-new|identity-token/);
});

test('switching hides the previous state and never interrupts or discards old outputs', async () => {
  let complete;
  const old = state('old');old.runs = [{id:runId,status:'RUNNING'}];old.audio_pending = [{seq:7,generation:runId}];
  const {controller, client, handlers, sent, discarded} = fixture({
    async switchConversation() {
      await new Promise(resolve => {complete = resolve;});
      this.state = state('new');handlers.onState(this.state);
    },
  });
  client.state = old;handlers.onState(old);
  const switching = controller.switchConversation('new');
  expect(controller.getSnapshot().switching).toBe(true);
  expect(controller.getSnapshot().ready).toBe(false);
  expect(controller.getSnapshot().state).toBeNull();
  await expect(controller.submitText('must remain a draft')).rejects.toThrow('会话正在切换');
  complete();await switching;
  expect(controller.getSnapshot().sessionId).toBe('new');
  expect(controller.getSnapshot().switching).toBe(false);
  expect(controller.getSnapshot().state.runs).toEqual([]);
  expect(old.audio_pending).toHaveLength(1);
  expect(sent).toEqual([]);expect(discarded).toEqual([]);
});

test('switching aborts every old detail request before presenting the target conversation', async () => {
  let aborted = 0;
  const {controller, handlers} = fixture({
    async request(_path,_options,_json,signal) {
      return new Promise((_resolve,reject) => {
        signal.addEventListener('abort',() => {aborted++;reject(new Error('private-old'));},{once:true});
      });
    },
    async switchConversation() {this.state = state('new');handlers.onState(this.state);},
  });
  const details = controller.getRunDetails(runId);
  const rejected = expect(details).rejects.toHaveProperty('name','AbortError');
  await controller.switchConversation('new');
  await rejected;
  expect(aborted).toBe(4);
  expect(controller.getSnapshot().errors).toEqual([]);
});

test('a delayed text submission cannot enqueue into a later conversation', async () => {
  let resume;
  const descriptor = Object.getOwnPropertyDescriptor(globalThis,'AudioContext');
  Object.defineProperty(globalThis,'AudioContext',{configurable:true,value:class {
    state = 'suspended';
    resume() {return new Promise(resolve => {resume = resolve;});}
    async close() {this.state = 'closed';}
  }});
  try {
    const {controller, handlers, sent} = fixture({
      async switchConversation() {this.state = state('new');handlers.onState(this.state);},
    });
    handlers.onConfig({mode:'fake',server_tts:true});
    const submission = controller.submitText('belongs to old');
    const rejected = expect(submission).rejects.toHaveProperty('name','AbortError');
    await controller.switchConversation('new');
    resume();await rejected;
    expect(sent).toEqual([]);
    expect(controller.getSnapshot().errors).toEqual([]);
  } finally {
    if (descriptor) Object.defineProperty(globalThis,'AudioContext',descriptor);
    else delete globalThis.AudioContext;
  }
});

test('a late old audio completion cannot acknowledge or remove a new conversation source with the same sequence', async () => {
  const sources = [], played = [];
  const {controller, client, handlers, discarded} = fixture({
    async audio() {return {bytes:new ArrayBuffer(2),length:2};},
    async played(meta) {played.push(meta.generation);},
    async switchConversation() {
      this.state = state('new');
      this.state.audio_pending = [{seq:1,generation:'new-generation',output_seq:1}];
      handlers.onState(this.state);
    },
  });
  client.state.audio_pending = [{seq:1,generation:'old-generation',output_seq:1}];
  controller._playbackContext = {
    state:'running',currentTime:0,destination:{},
    createBuffer() {return {getChannelData:() => new Float32Array(1),duration:1 / 24000};},
    createBufferSource() {
      const source = {connect() {},disconnect() {},start() {},stop() {}};
      sources.push(source);return source;
    },
    async close() {this.state = 'closed';},
  };
  await controller._pumpPlayback();
  await controller.switchConversation('new');
  await Promise.resolve();
  expect(sources).toHaveLength(2);
  sources[0].onended();
  expect(controller._playing.get(1)?.source).toBe(sources[1]);
  expect(played).toEqual([]);expect(discarded).toEqual([]);
  sources[1].onended();await Promise.resolve();
  expect(played).toEqual(['new-generation']);
});

test('cancelling new-conversation authentication restores the usable old session', async () => {
  const {controller, handlers} = fixture({
    authRequired:true,
    async newConversation({signal}) {
      const token = await handlers.authenticate(signal);
      if (!token) throw new DOMException('已取消','AbortError');
    },
  });
  const creating = controller.newConversation();
  const rejected = expect(creating).rejects.toHaveProperty('name','AbortError');
  expect(controller.getSnapshot().authPrompt).toBe(true);
  expect(controller.getSnapshot().authCancellable).toBe(true);
  await controller.cancelLogin();await rejected;
  const snapshot = controller.getSnapshot();
  expect(snapshot.authPrompt).toBe(false);expect(snapshot.authCancellable).toBe(false);
  expect(snapshot.switching).toBe(false);expect(snapshot.ready).toBe(true);
  expect(snapshot.sessionId).toBe('old');expect(snapshot.status).toBe('已连接');
  expect(snapshot.errors).toEqual([]);
});

test('cancelling an existing session authentication preserves its pending commands and permits switching away', async () => {
  const {controller, client, handlers, sent, discarded} = fixture({
    authRequired:true,
    async switchConversation() {
      this.state = state('available');this.connectionBlocked = false;this.ready = true;
      handlers.onState(this.state);handlers.onStatus('已连接');
    },
  });
  const original = client.state;
  original.pending.push({type:'text.submit',text:'keep me',client_seq:1,command_id:'pending-old'});
  client.ready = false;
  const attempt = client.connectController = new AbortController();
  let reopened = false;
  const authentication = handlers.authenticate(attempt.signal).then(token => {
    if (!attempt.signal.aborted) {reopened = true;throw new Error(`stale identity ${token}`);}
    return token;
  });
  expect(controller.getSnapshot().authPrompt).toBe(true);
  expect(controller.getSnapshot().authCancellable).toBe(true);
  await controller.cancelLogin();
  await expect(authentication).resolves.toBe('');
  expect(attempt.signal.aborted).toBe(true);expect(reopened).toBe(false);
  const cancelled = controller.getSnapshot();
  expect(cancelled.authPrompt).toBe(false);expect(cancelled.authCancellable).toBe(false);
  expect(cancelled.ready).toBe(false);expect(cancelled.connectionBlocked).toBe(true);
  expect(cancelled.status).toContain('可切换其他对话或重新登录');
  expect(cancelled.sessionId).toBe('old');expect(cancelled.stopped).toBe(false);
  expect(original.pending).toHaveLength(1);
  expect(sent).toEqual([]);expect(discarded).toEqual([]);
  await controller.switchConversation('available');
  expect(controller.getSnapshot().sessionId).toBe('available');
  expect(controller.getSnapshot().ready).toBe(true);
  expect(original.pending[0].text).toBe('keep me');
  expect(controller.getSnapshot().errors).toEqual([]);
});

test('initial authentication without saved credentials remains available until login completes', async () => {
  const {controller, client, handlers} = fixture({authRequired:true,account:null});
  client.state.credentials = null;handlers.onState(client.state);
  const attempt = client.connectController = new AbortController();
  const authentication = handlers.authenticate(attempt.signal);
  expect(controller.getSnapshot().authPrompt).toBe(true);
  expect(controller.getSnapshot().authCancellable).toBe(false);
  await expect(controller.cancelLogin()).rejects.toThrow('请完成登录以连接会话');
  expect(attempt.signal.aborted).toBe(false);
  expect(controller.getSnapshot().authPrompt).toBe(true);
  expect(controller.getSnapshot().stopped).toBe(false);
  await controller.login('identity-token');
  await expect(authentication).resolves.toBe('identity-token');
  handlers.onError(new Error('provider echoed identity-token'));
  expect(JSON.stringify(controller.getSnapshot())).not.toContain('identity-token');
  expect(controller.getSnapshot().errors.at(-1).message).toContain('[已隐藏凭证]');
});

test('an unverified account cannot expose a supplied local state or conversation directory', async () => {
  const {controller,client,handlers}=fixture({authRequired:true,account:null,agents:[{id:'secret-agent',name:'private agent'}]});
  client.state.runs.push({id:runId,status:'COMPLETED',text:'PRIVATE_OLD_HISTORY'});
  handlers.onState(client.state);
  const snapshot=controller.getSnapshot();
  expect(snapshot.accountLocked).toBe(true);expect(snapshot.account).toBeNull();expect(snapshot.state).toBeNull();
  expect(snapshot.conversations).toEqual([]);expect(snapshot.agents).toEqual([]);expect(snapshot.sessionId).toBeNull();expect(snapshot.ready).toBe(false);
  expect(JSON.stringify(snapshot)).not.toContain('PRIVATE_OLD_HISTORY');
  await expect(controller.submitText('unauthenticated write')).rejects.toThrow('请先验证账户身份');
});

test('logout immediately removes loaded account data and waits for durable ownership release', async () => {
  let release;
  const {controller,client,handlers,sent,discarded}=fixture({
    authRequired:true,
    logoutAccount() {
      this.ready=false;this.state=null;this.conversations=[];this.agents=[];
      handlers.onAccount(null,{loggedOut:true});
      return new Promise(resolve=>{release=resolve;});
    },
  });
  const old=client.state;old.pending.push({type:'text.submit',command_id:'saved-command',client_seq:1,text:'PRIVATE_PENDING'});
  old.runs.push({id:runId,status:'COMPLETED',text:'PRIVATE_HISTORY'});handlers.onState(old);
  handlers.onAccount({tenant:'test-tenant',user:'alice',displayName:'Alice',expiresAt:Date.now()+60000,accountKey:'a'.repeat(64),identity_token:'PRIVATE_JWT'});
  handlers.onError(new Error('PRIVATE_OLD_ERROR'));
  const logout=controller.logoutAccount();let completed=false;logout.then(()=>{completed=true;});
  await Promise.resolve();
  expect(completed).toBe(false);
  const snapshot=controller.getSnapshot();
  expect(snapshot.accountLoggedOut).toBe(true);expect(snapshot.account).toBeNull();expect(snapshot.state).toBeNull();
  expect(snapshot.conversations).toEqual([]);expect(snapshot.errors).toEqual([]);expect(snapshot.sessionId).toBeNull();expect(snapshot.stopped).toBe(true);
  handlers.onState(old);handlers.onError(new Error('PRIVATE_LATE_ERROR'));
  expect(JSON.stringify(controller.getSnapshot())).not.toMatch(/PRIVATE_(JWT|HISTORY|PENDING|OLD_ERROR|LATE_ERROR)/);
  expect(old.pending[0].command_id).toBe('saved-command');expect(sent).toEqual([]);expect(discarded).toEqual([]);
  release();await logout;expect(completed).toBe(true);
});

test('recording and an unsubmitted recording release both block conversation switching', async () => {
  let released;
  let switched = false;
  const {controller} = fixture({async switchConversation() {switched = true;}});
  controller._recording = {
    size:0,chunks:[],
    worklet:{port:{},disconnect() {}},source:{disconnect() {}},stream:{getTracks:() => []},
    context:{state:'running',close:() => new Promise(resolve => {released = resolve;})},
  };
  await expect(controller.switchConversation('new')).rejects.toThrow('请先结束录音');
  const ending = controller.stopRecording();
  await expect(controller.switchConversation('new')).rejects.toThrow('请先结束录音');
  expect(switched).toBe(false);
  released();await ending;
  await controller.switchConversation('new');expect(switched).toBe(true);
});

test('a microphone permission result arriving after switching is released without submitting audio', async () => {
  let grant, requested;
  const permissionRequested = new Promise(resolve => {requested = resolve;});
  const descriptor = Object.getOwnPropertyDescriptor(globalThis,'navigator');
  let stopped = 0;
  Object.defineProperty(globalThis,'navigator',{configurable:true,value:{mediaDevices:{getUserMedia() {
    requested();return new Promise(resolve => {grant = resolve;});
  }}}});
  try {
    const {controller, handlers, sent} = fixture({
      async switchConversation() {this.state = state('new');handlers.onState(this.state);},
    });
    controller._canRecord = true;
    const recording = controller.toggleRecording();
    const rejected = expect(recording).rejects.toHaveProperty('name','AbortError');
    await permissionRequested;
    await controller.switchConversation('new');
    expect(controller.getSnapshot().recordingStarting).toBe(false);
    grant({getTracks:() => [{stop() {stopped++;}}]});await rejected;
    expect(stopped).toBe(1);expect(sent).toEqual([]);
    expect(controller.getSnapshot().recording).toBe(false);
    expect(controller.getSnapshot().errors).toEqual([]);
  } finally {
    if (descriptor) Object.defineProperty(globalThis,'navigator',descriptor);
    else delete globalThis.navigator;
  }
});
