import {ConversationChannelSocket} from './channel-transport.js';
import {uuid,WriterLease,WriterOwnershipError} from './client-ownership.js';
import {openChatDatabase,migrateLegacyAccount,preferredPagePartition,openParallelPage} from './account-storage.js';

export function reconnectDelay(attempt, random = Math.random) {
  const ceiling = Math.min(30000,1000 * 2 ** Math.min(attempt,5));
  return Math.floor(ceiling / 2 + random() * ceiling / 2);
}
const rejectedInputCodes=new Set(['empty_input','input_too_large','invalid_command_type','invalid_command','audio_discarded','run_not_retryable','work_not_open','work_attempt_limit']);
const rejectedPermissionCodes=new Set(['unauthorized','forbidden','permission_denied','agent_disabled']);
const rejectionKind=code=>rejectedInputCodes.has(code)?'input':rejectedPermissionCodes.has(code)?'permission':code==='tenant_quota_exceeded'?'quota':'protocol';
const encodedBytes = value => typeof value === 'string' ? new TextEncoder().encode(value).byteLength : value.byteLength;
const conversationKey = id => `conversation:${id}`;
const sequenceGap=(message)=>Object.assign(new Error(message),{code:'SEQUENCE_GAP',recovery:'connection'});
const sessionChanged = () => new DOMException('会话已切换，操作已取消；原会话数据仍保留','AbortError');
const compact = (value,limit) => Array.from(String(value || '').replace(/[\u0000-\u001f\u007f]/g,' ').replace(/\s+/g,' ').trim()).slice(0,limit).join('');
const emptyState = () => ({next_seq:1,cursor:0,pending:[],runs:[],audio_pending:[],played:{},discarded:{},rejected_history:[]});
const discardGenerationAudio = (state,tx,generation) => {
  if(!generation)return;
  for(const audio of state.audio_pending.filter(audio=>audio.generation===generation))tx.objectStore('audio').delete([state.credentials.session_id,audio.seq]);
  state.audio_pending=state.audio_pending.filter(audio=>audio.generation!==generation);
  state.discarded[generation]=true;
};
const normalizeState = state => {
  state.pending ||= [];state.runs ||= [];state.next_seq ??= 1;state.cursor ??= 0;
  state.audio_pending ||= [];state.played ||= {};state.discarded ||= {};state.rejected_history ||= [];
  const id=state.credentials?.session_id;
  if(id)for(const meta of state.audio_pending)meta.session_id=id;
  return state;
};
const activity = state => JSON.stringify([state.next_seq,state.cursor,state.pending.map(command=>[command.command_id,command.delivery]),state.rejection]);
const metadata = state => {
  const id=state.credentials.session_id,now=Date.now();
  state.conversation ||= {created_at:now,updated_at:now,custom_title:false};
  const info=state.conversation;
  info.created_at ||= now;info.updated_at ||= info.created_at;
  if(!info.custom_title && (!info.title || info.title==='新对话'))info.title=compact(state.runs.find(run=>run.input)?.input || state.pending.find(command=>command.type==='text.submit')?.text,80) || info.title || '新对话';
  const latest=state.runs.at(-1);
  return {id,title:info.title || '新对话',created_at:info.created_at,updated_at:info.updated_at,
    preview:compact(latest?.text || latest?.partial_text || latest?.input || state.pending.at(-1)?.text,120),
    pending_count:state.pending.length,custom_title:Boolean(info.custom_title),run_count:Math.max(state.runs.length,info.server_run_count || 0),status:latest?.status || 'EMPTY'};
};
// A single IndexedDB transaction persists each command or applied event and its cursor.
export class DurableClient {
  constructor(handlers) { Object.assign(this, handlers); this.ready = false; this.inflight = null; this.halted = false; this.retryAttempt = 0;
    this.httpControllers = new Set();
    this.conversations=Object.freeze([]);this.agents=Object.freeze([]);this.transitioning=false;this.sessionEpoch=0;this.eventChains=new Set();
    this.account=null;this.identityToken=null;this.accountEpoch=0;
    this.transport = {heartbeat_interval_ms:15000,heartbeat_timeout_ms:45000,connect_timeout_ms:10000,max_frame_bytes:32768,queue_events:128,queue_bytes:4194304};
  }
  async start() {
    const stopped = new Promise(resolve => { this.resolveStopped=resolve; });
    this.closed=new Promise(resolve=>{this.resolveClosed=resolve;});
    window.addEventListener('pagehide',() => this.stop(),{once:true});
    try {
      // Identity is verified before opening ANY chat database or acquiring its
      // writer. A reload never unlocks cached account data without a fresh JWT.
      const {response:config,data:configuration}=await this.request('/api/config',{},true);
      if(!config.ok)throw new Error('读取连接配置失败');
      this.channelMode=Boolean(configuration.account_channels && configuration.auth_required);this.channelId=configuration.transport?.account_channel || 'web';this.historyEnabled=Boolean(configuration.account_history && configuration.auth_required);this.authRequired=configuration.auth_required;Object.assign(this.transport,configuration.transport || {});this.onConfig?.(configuration);
      if(this.authRequired){
        this.loginController=new AbortController();
        while(!this.stopped && !this.account){
          const token=await this.authenticate?.(this.loginController.signal);
          if(this.stopped)return;
          if(!token)continue;
          try{await this.verifyAccount(token,this.loginController.signal);}catch(error){if(this.stopped)return;this.onError(error);}
        }
        if(this.stopped)return;
        this.installAccountBroadcast();
      }
      this.onStatus('正在恢复会话与待确认消息');
      const channelSuffix=this.channelMode && this.channelId!=='web'?`:channel:${this.channelId}`:'';
      const base=this.authRequired?`stream-agent-account-${this.account.accountKey}${channelSuffix}`:'stream-agent-v2';
      const run=async({parallel=false}={})=>{
      const options={onLost:error=>{this.onError?.(error);this.onStatus?.('当前页面的发送队列已失效，正在保留未确认消息');this.stop();}};
      let seedSessionId;
      if(parallel){const opened=await openParallelPage(base,options);this.db=opened.db;this.writer=opened.writer;seedSessionId=opened.seedSessionId;}
      else this.db=await openChatDatabase(base);
      if(this.stopped)return;
      if(!parallel){
        this.writer=new WriterLease(this.db,options);
        try{await this.writer.acquire();}catch(error){
          if(!this.channelMode || error.code!=='WRITER_BUSY')throw error;
          this.db.close();this.db=null;return run({parallel:true});
        }
      }
      if(this.stopped)return;
      if(this.authRequired && !parallel){
        let retry=0;
        while(!this.stopped)try{await migrateLegacyAccount(this,{metadata,normalizeState});break;}catch(error){
          if(this.stopped)return;
          this.onStatus('旧版会话迁移尚未完成，正在重试；不会替换原有待发消息');
          if(!retry)this.onError(new Error('旧版会话暂时无法验证或保存，原始数据仍保留；请检查网络或关闭旧页面'));
          await Promise.race([stopped,new Promise(resolve=>setTimeout(resolve,Math.min(5000,500*2**Math.min(retry++,4))))]);
        }
      }
      if(this.stopped)return;
      await this.change(s => s,{sessionId:null});if(this.channelMode)await this.initializeChannelDevice();this.halted=Boolean(this.state.rejection);if(this.stopped)return;
      if(parallel && !this.state.credentials && seedSessionId){
        try{await this.syncConversations();await this.viewConversation(seedSessionId);this.pausedForTransition=false;}
        catch(error){if(error.status!==404)throw error;}
      }
      if (!this.state.credentials) {
        this.loginController=new AbortController();
        const credentials=await this.createCredentials({signal:this.loginController.signal});
        await this.change(s => { s.credentials = credentials; return s; });
      }
      if(this.stopped)return;this.onState(this.state); this.connect();this.startHistorySync();
      await stopped;
      };
      if(this.channelMode && preferredPagePartition(base))await run({parallel:true});
      else if(navigator.locks?.request)await navigator.locks.request(this.authRequired?`stream-agent-session-writer:${this.account.accountKey}${channelSuffix}`:'stream-agent-session-writer',{ifAvailable:true},lock=>{
        if(!lock){if(this.channelMode)return run({parallel:true});throw new Error('当前会话已在另一个标签页打开，请只保留一个写入页面');}
        return run();
      });
      else await run();
    }catch(error){this.stop();throw error;}
    finally {
      try{await Promise.allSettled([...this.eventChains,this.playChain,this.transitionChain].filter(Boolean));await this.writer?.release();}
      finally{this.db?.close();this.db=null;this.resolveClosed?.();}
    }
  }
  get accountLocked(){return Boolean(this.authRequired && !this.account);}
  async verifyAccount(raw,signal,{sameOwner=false}={}) {
    const token=typeof raw==='string'?raw.replace(/^Bearer\s+/i,'').trim():'';
    if(!token)throw new Error('请输入有效登录凭证');
    const epoch=this.accountEpoch;
    const {response,data}=await this.request('/api/identity',{headers:{Authorization:'Bearer '+token}},true,signal);
    if(this.stopped || epoch!==this.accountEpoch || signal?.aborted)throw new DOMException('认证已取消','AbortError');
    if(!response.ok || !data || !/^[a-f0-9]{64}$/.test(data.accountKey) || typeof data.tenant!=='string' || typeof data.user!=='string' || !Number.isFinite(data.expiresAt) || data.expiresAt<=Date.now())throw new Error('登录凭证无效或已过期，请重新登录');
    if(sameOwner && (!this.account || data.accountKey!==this.account.accountKey || data.tenant!==this.account.tenant || data.user!==this.account.user))throw new Error('此凭证属于其他账号，请使用“切换账号”；原账号消息已保留');
    // In-flight bootstrap reads belong to this exact identity generation.
    this.historyAbort?.abort();this.historyRequest=null;
    this.identityToken=token;this.account=Object.freeze({tenant:data.tenant,user:data.user,displayName:typeof data.displayName==='string'?data.displayName:data.user,expiresAt:data.expiresAt,accountKey:data.accountKey});
    clearTimeout(this.identityExpiry);
    this.identityExpiry=setTimeout(()=>this.logoutAccount({expired:true}),Math.min(2147483647,Math.max(0,data.expiresAt-Date.now())));
    this.onAccount?.(this.account);return token;
  }
  installAccountBroadcast() {
    if(typeof BroadcastChannel==='function'){
      this.accountChannel=new BroadcastChannel('stream-agent-account-events');
      this.accountChannel.onmessage=event=>{if(event.data?.type==='logout' && event.data.accountKey===this.account?.accountKey)this.logoutAccount({broadcast:false,remote:true,expired:Boolean(event.data.expired)});};
    }
    this.accountStorageListener=event=>{if(event.key==='stream-agent-account-logout' && event.newValue)try{const value=JSON.parse(event.newValue);if(value.accountKey===this.account?.accountKey)this.logoutAccount({broadcast:false,remote:true,expired:Boolean(value.expired)});}catch{}};
    window.addEventListener('storage',this.accountStorageListener);
  }
  logoutAccount({broadcast=true,remote=false,expired=false}={}) {
    if(this.accountLogout)return this.accountLogout;
    this.accountLogout=this.closed || Promise.resolve();
    const accountKey=this.account?.accountKey;
    this.onLogout?.({token:this.identityToken,accountKey,expired,remote});
    if(broadcast && accountKey){const message={type:'logout',accountKey,expired,nonce:uuid()};this.accountChannel?.postMessage(message);try{localStorage.setItem('stream-agent-account-logout',JSON.stringify(message));localStorage.removeItem('stream-agent-account-logout');}catch{}}
    this.loggedOut=true;this.stop();this.onAccount?.(null,{loggedOut:true,remote,expired});
    return this.accountLogout;
  }
  switchAccount(){return this.logoutAccount();}
  ownsWriter() {
    if(this.stopped)return false;
    if(this.authRequired && this.account && this.account.expiresAt<=Date.now()){this.logoutAccount({expired:true});return false;}
    return !this.writer || this.writer.check();
  }
  async initializeChannelDevice() {
    this.channelDeviceId=await new Promise((resolve,reject)=>{
      const tx=this.db.transaction('state','readwrite'),store=tx.objectStore('state');let id,failure;
      this.writer.assert(tx,()=>{const read=store.get('channel-device-id');read.onsuccess=()=>{id=read.result || uuid();if(!read.result)store.put(id,'channel-device-id');};},error=>{failure=error;});
      tx.oncomplete=()=>resolve(id);tx.onabort=tx.onerror=()=>reject(failure || tx.error);
    });
  }
  async rebuildChannelProjection(sessionId) {
    // Old read-only history could contain output counters with cursor=0. Rebuild
    // from the authoritative journal, preserving command IDs and final text.
    const page=await this.accountHistoryRequest('/'+sessionId+'/history');
    if(!Number.isSafeInteger(page.server_seq) || page.server_seq<0)throw new Error('会话恢复位置无效');
    await this.change((state,tx)=>{
      for(const audio of state.audio_pending || [])tx.objectStore('audio').delete([sessionId,audio.seq]);
      state.audio_pending=[];state.cursor=0;
      state.runs=(state.runs || []).map(run=>({...run,last_output_seq:0,partial_text:''}));
      // Server playback receipts remain intact; stale local ACKs must not precede replay delivery.
      state.played={};
      state.channel_replay_until=page.server_seq;state.channel_replay_required=false;return state;
    },{sessionId});
  }
  async prepareChannel(opened,sessionId) {
    if((this.state.channel_projection_version!==1 || this.state.channel_replay_required) && (this.state.cursor>0 || this.state.runs?.length || this.state.channel_replay_required))await this.rebuildChannelProjection(sessionId);
    await this.change(state=>{
      const accepted=new Set(opened.accepted_command_ids || []);const same=state.channel_identity===this.channelId+':'+this.channelDeviceId;let next=opened.expected_client_seq;
      state.pending=state.pending.filter(command=>!accepted.has(command.command_id)).map(command=>({...command,client_seq:next++,delivery:'never_sent'}));state.next_seq=next;
      if(!same || !state.rejection || !state.pending.some(command=>command.command_id===state.rejection.command_id))state.rejection=null;
      else state.rejection={...state.rejection,expected:opened.expected_client_seq,epoch:opened.connection_epoch};
      state.history_read_only=false;state.channel_projection_version=1;state.channel_identity=this.channelId+':'+this.channelDeviceId;state.restore_candidate=null;return state;
    },{sessionId});this.onState(this.state);
  }
  async accountHistoryRequest(path='',options={},signal) {
    const result=await this.request('/api/account/conversations'+path,{...options,headers:{'Content-Type':'application/json',Authorization:'Bearer '+this.identityToken,...options.headers}},true,signal);
    if(!result.response.ok)throw Object.assign(new Error(result.response.status===409?'对话连接已变化，请重新选择后接管':result.response.status===404?'当前账号无法访问此历史对话':'历史同步暂不可用，请重试'),{status:result.response.status});
    return result.data;
  }
  syncConversations(options={}) {
    if(!this.historyEnabled || !this.db || !this.account || this.stopped)return Promise.resolve();
    const key=options.more && this.historyCursor?this.historyCursor:'';
    if(this.historyRequest)return key===this.historyReadKey?this.historyRequest:this.historyRequest.then(()=>this.syncConversations(options));
    this.historyReadKey=key;
    const scope=this.historyAbort=new AbortController();
    const promise=this.syncConversationPage(options,scope.signal);
    this.historyRequest=promise;
    promise.finally(()=>{if(this.historyRequest===promise)this.historyRequest=null;}).catch(()=>{});
    return promise;
  }
  async syncConversationPage({more=false}={},signal) {
    this.historySyncing=true;this.onConversations?.(this.conversations);
    try {
      const page=await this.accountHistoryRequest('?limit=30'+(more && this.historyCursor?'&cursor='+encodeURIComponent(this.historyCursor):''),{},signal);
      if(this.stopped || signal.aborted)return;
      const items=[];
      for(const item of page.items) {
        const local=this.conversations.find(entry=>entry.id===item.id);
        if(local?.custom_title && !item.custom_title) {
          await this.accountHistoryRequest('/'+item.id,{method:'PATCH',body:JSON.stringify({title:local.title})},signal);item.title=local.title;item.custom_title=true;
        }
        items.push({...item,remote:local?Boolean(local.remote):true});
      }
      await new Promise((resolve,reject)=>{
        const tx=this.db.transaction('state','readwrite'),store=tx.objectStore('state');let catalogue,failure;
        this.writer.assert(tx,()=>{const read=store.get('conversations');read.onsuccess=()=>{try{catalogue=[...(read.result || []).filter(entry=>!items.some(item=>item.id===entry.id)),...items];store.put(catalogue,'conversations');}catch(error){failure=error;tx.abort();}};},error=>{failure=error;});
        tx.oncomplete=()=>{if(!this.stopped)this.publishConversations(catalogue);resolve();};tx.onabort=tx.onerror=()=>reject(failure || tx.error);
      });
      const current=items.find(item=>item.id===this.state?.credentials?.session_id);
      if(current){await this.change(state=>{state.conversation={...state.conversation,title:current.title,custom_title:current.custom_title,created_at:current.created_at,updated_at:Math.max(state.conversation?.updated_at || 0,current.updated_at),server_run_count:current.run_count};return state;});this.onState(this.state);}
      this.historyCursor=page.next_cursor || '';this.historyError=null;
      if(this.connectionBlocked && this.state?.credentials && !this.state.pending.length)await this.refreshReadOnlyHistory();
    }catch(error){if(!signal.aborted)this.historyError='历史同步暂不可用，可点击重试';throw error;}
    finally{if(this.historyAbort?.signal===signal){this.historySyncing=false;this.onConversations?.(this.conversations);}}
  }
  startHistorySync() {
    if(!this.historyEnabled)return;
    this.historyFocus=()=>{if(document.visibilityState!=='hidden' && !this.stopped){this.syncConversations().catch(()=>{});if(!this.ready && !this.ws && !this.retryTimer && !this.identityCheck && !this.transitioning && !this.connectionBlocked && this.ownsWriter())this.connect();}};
    this.historyTimer=setInterval(this.historyFocus,15000);window.addEventListener('focus',this.historyFocus);document.addEventListener('visibilitychange',this.historyFocus);this.historyFocus();
  }
  async cachedConversation(id) {
    return new Promise((resolve,reject)=>{const tx=this.db.transaction('state');const value=tx.objectStore('state').get(conversationKey(id));tx.oncomplete=()=>resolve(value.result);tx.onabort=tx.onerror=()=>reject(tx.error);});
  }
  historyRuns(rows){return rows.map(row=>({id:row.run_id,status:row.status,input:row.input_text,text:row.output_text,last_output_seq:row.output_seq || 0,source_channel:row.source_channel,source_device:row.source_device}));}
  async refreshReadOnlyHistory() {
    const id=this.state.credentials.session_id,epoch=this.sessionEpoch;const page=await this.accountHistoryRequest('/'+id+'/history');
    if(this.stopped || epoch!==this.sessionEpoch)return;
    await this.change(state=>{if(state.pending.length)return state;const latest=this.historyRuns(page.runs);const overlap=latest.some(item=>state.runs.some(run=>run.id===item.id));const hadHistory=state.runs.length>0;state.runs=[...state.runs.filter(run=>!latest.some(item=>item.id===run.id)),...latest];if(!overlap || !hadHistory || state.history_before===undefined)state.history_before=page.next_before;if(state.conversation?.server_run_count<=state.runs.length)state.history_before=0;return state;},{sessionId:id});this.onState(this.state);
  }
  async loadOlderMessages() {
    if(!this.historyEnabled || !this.state?.history_before)return;
    const id=this.state.credentials.session_id,epoch=this.sessionEpoch;const page=await this.accountHistoryRequest('/'+id+'/history?before='+this.state.history_before);
    if(this.stopped || epoch!==this.sessionEpoch)return;
    await this.change(state=>{const older=this.historyRuns(page.runs).filter(run=>!state.runs.some(item=>item.id===run.id));state.runs=[...older,...state.runs];state.history_before=page.next_before;return state;},{sessionId:id});this.onState(this.state);
  }
  async viewConversation(id,signal) {
    const cached=await this.cachedConversation(id);
    if(cached?.pending?.length){await this.activateConversation(id,{signal});return id;}
    const page=await this.accountHistoryRequest('/'+id+'/history',{},signal);
    const info=this.conversations.find(item=>item.id===id);
    const state={...emptyState(),credentials:{session_id:id,agent_id:info?.agent_id || 'default',resume_token:'',client_stream_id:''},cursor:page.server_seq || 0,history_read_only:!this.channelMode,runs:this.historyRuns(page.runs),history_before:page.next_before,
      conversation:{title:info?.title || '新对话',custom_title:Boolean(info?.custom_title),created_at:info?.created_at || Date.now(),updated_at:info?.updated_at || Date.now(),server_run_count:info?.run_count || page.runs.length}};
    await this.activateConversation(id,{state,signal});return id;
  }
  continueConversation() {
    return this.transition(signal=>this.restoreConversation(this.state.credentials.session_id,signal));
  }
  async restoreConversation(id,signal) {
    const cached=await this.cachedConversation(id);
    if(cached?.pending?.length)throw new Error('此对话在本机仍有未确认消息，已保留；请先处理这些消息后再接管');
    let candidate=this.state.restore_candidate;
    if(candidate?.id!==id) {
      const page=await this.accountHistoryRequest('/'+id+'/history',{},signal);
      candidate={id,client_stream_id:uuid(),resume_token:uuid()+'-'+uuid(),expected_connection_epoch:page.connection_epoch};
      await this.change(state=>{state.restore_candidate=candidate;return state;});
    }
    let result;try{const {id:ignored,...request}=candidate;result=await this.accountHistoryRequest('/'+id+'/restore',{method:'POST',body:JSON.stringify(request)},signal);}catch(error){if(error.status===409)await this.change(state=>{state.restore_candidate=null;return state;});throw error;}
    if(signal?.aborted || this.stopped)throw signal?.reason || sessionChanged();
    const info=this.conversations.find(item=>item.id===id);
    const state={...emptyState(),credentials:result.credentials,cursor:result.server_seq,next_seq:result.expected_client_seq,runs:this.historyRuns(result.runs),history_before:result.next_before,
      conversation:{title:info?.title || '新对话',custom_title:Boolean(info?.custom_title),created_at:info?.created_at || Date.now(),updated_at:info?.updated_at || Date.now(),server_run_count:info?.run_count || result.runs.length}};
    await this.activateConversation(id,{state,signal});return id;
  }
  publishConversations(list) {
    this.conversations=Object.freeze(list.map(item=>Object.freeze({...item})).sort((a,b)=>b.updated_at-a.updated_at || b.created_at-a.created_at || a.id.localeCompare(b.id)));
    this.onConversations?.(this.conversations);
  }
  // The active mirror, its archive, the catalogue and audio changes share the
  // writer fence and commit. Session credentials never enter the catalogue.
  change(update,{sessionId=this.state?.credentials?.session_id}={}) {
    if(this.stopped)return Promise.reject(new DOMException('连接已停止','AbortError'));
    if(!this.writer?.check())return Promise.reject(this.writer?.error || new WriterOwnershipError());
    return new Promise((resolve,reject) => {
      const tx = this.db.transaction(['state','audio'],'readwrite'); const store = tx.objectStore('state');
      let result,failure,catalogue;const accountEpoch=this.accountEpoch;
      this.writer.assert(tx,()=>{
        const read = store.get('session');
        read.onsuccess = () => {
          const index=store.get('conversations');
          index.onsuccess=()=>{try {
            if(!this.writer.check())throw this.writer.error || new WriterOwnershipError();
            const current=normalizeState(read.result || emptyState());
            if(sessionId && current.credentials?.session_id!==sessionId)throw sessionChanged();
            const before=activity(current);result=normalizeState(update(current,tx));
            catalogue=Array.isArray(index.result)?index.result:[];
            if(result.credentials?.session_id){
              const item=metadata(result);
              if(before!==activity(result))result.conversation.updated_at=item.updated_at=Date.now();
              catalogue=[...catalogue.filter(entry=>entry.id!==item.id),item];
              store.put(result,conversationKey(item.id));
              this.migrateAudio(tx,item.id);
            }
            store.put(result,'session');store.put(catalogue,'conversations');
          }catch(error){failure=error;tx.abort();}};
        };
      },error=>{failure=error;});
      tx.oncomplete = () => { if(!this.stopped && accountEpoch===this.accountEpoch){this.state = result;this.publishConversations(catalogue);}resolve(result); };
      tx.onerror = () => reject(failure || tx.error); tx.onabort = () => reject(failure || tx.error || new Error('本地持久化失败'));
    });
  }
  migrateAudio(tx,sessionId) {
    const state=tx.objectStore('state'),marker=state.get('conversation-audio-v1');
    marker.onsuccess=()=>{
      if(marker.result)return;
      const audio=tx.objectStore('audio'),request=audio.openCursor();
      request.onsuccess=()=>{
        const cursor=request.result;
        if(!cursor){state.put(true,'conversation-audio-v1');return;}
        if(typeof cursor.key==='number'){
          audio.put({...cursor.value,session_id:sessionId},[sessionId,cursor.key]);cursor.delete();
        }
        cursor.continue();
      };
    };
  }
  async createCredentials({token,signal,agentId,automatic=false}={}) {
    const headers={'Content-Type':'application/json'};
    if(this.authRequired){
      token ??= this.identityToken;
      token ??= await this.authenticate?.(signal);
      if(signal?.aborted || this.stopped)throw signal?.reason || sessionChanged();
      if(!token)throw new DOMException('已取消新建对话，原会话已保留','AbortError');
      if(token.replace(/^Bearer\s+/i,'').trim()!==this.identityToken)token=await this.verifyAccount(token,signal,{sameOwner:Boolean(this.account)});
      headers.Authorization='Bearer '+this.identityToken;
    }
    const {response,data}=await this.request('/api/sessions',{method:'POST',headers,body:JSON.stringify({client_stream_id:uuid(),...(agentId?{agent_id:agentId}:{}),...(automatic?{routing_mode:"automatic"}:{})})},true,signal);
    const retained=this.state?.credentials?'；当前会话已保留':'';
    if(!response.ok){
      const message=response.status===409?'该 Agent 已停用，无法创建新对话。请选择其他 Agent':response.status===401?'登录已过期或无效，请重新登录':response.status===403?'你没有使用该 Agent 的权限':response.status===404?'该 Agent 不存在，请选择其他 Agent':'暂时无法创建对话，请稍后重试';
      throw new Error(message+retained);
    }
    if(!data || typeof data.session_id!=='string' || typeof data.resume_token!=='string' || typeof data.client_stream_id!=='string')throw new Error('创建会话响应格式无效'+retained);
    return {session_id:data.session_id,resume_token:data.resume_token,client_stream_id:data.client_stream_id,...(typeof data.agent_id==='string'?{agent_id:data.agent_id}:{})};
  }
  async loadAgents(signal) {
    const credentials=this.state?.credentials;
    if(!credentials)return;
    const epoch=this.sessionEpoch;
    const {response,data}=this.channelMode?{response:{ok:true},data:await this.accountHistoryRequest('/'+credentials.session_id+'/agents',{},signal)}:await this.request(`/api/sessions/${credentials.session_id}/agents`,{headers:{Authorization:'Bearer '+credentials.resume_token,'X-Client-Stream':credentials.client_stream_id}},true,signal);
    if(this.stopped || epoch!==this.sessionEpoch || credentials.session_id!==this.state?.credentials?.session_id)return;
    if(!response.ok)throw new Error('读取 Agent 列表失败，请重新连接后重试');
    if(!Array.isArray(data?.items) || data.items.some(item=>typeof item?.id!=='string' || !/^[A-Za-z0-9_-]{1,64}$/.test(item.id) || typeof item.name!=='string'))throw new Error('Agent 列表格式无效');
    this.agents=Object.freeze(data.items.map(({id,name})=>Object.freeze({id,name})));
    this.onAgents?.(this.agents);
  }
  transition(operation,{signal}={}) {
    const perform=async()=>{
      if(this.stopped || signal?.aborted)throw signal?.reason || sessionChanged();
      if(!this.state?.credentials)throw new Error('会话尚未初始化');
      const controller=this.transitionController=new AbortController();
      const abort=()=>controller.abort(signal.reason);
      signal?.addEventListener('abort',abort,{once:true});
      this.transitioning=true;this.onConversations?.(this.conversations);
      try {
        await this.change(s=>s);
        if(controller.signal.aborted)throw controller.signal.reason || sessionChanged();
        return await operation(controller.signal);
      }finally{
        signal?.removeEventListener('abort',abort);
        if(this.transitionController===controller)this.transitionController=null;
        this.transitioning=false;this.onConversations?.(this.conversations);
        if(this.pausedForTransition && this.ownsWriter()){
          this.pausedForTransition=false;this.connect();
        }else if(this.ownsWriter()){
          if(!this.ws && !this.identityCheck && !this.connectionBlocked)this.connect();
          else this.flush();
        }
      }
    };
    const result=(this.transitionChain || Promise.resolve()).then(perform);
    this.transitionChain=result.catch(()=>{});return result;
  }
  newConversation({title,token,signal,agentId,automatic=false}={}) {
    const clean=title===undefined?undefined:compact(title,80);
    if(clean==='')return Promise.reject(new Error('对话名称不能为空'));
    return this.transition(async activeSignal=>{
      // A pending re-authentication belongs to the old connect attempt. Keep a
      // healthy socket open while creating, but do not run two login prompts.
      if(this.identityCheck)this.connectController?.abort();
      const credentials=await this.createCredentials({token,signal:activeSignal,agentId,automatic});
      if(activeSignal.aborted || this.stopped)throw activeSignal.reason || sessionChanged();
      const state={...emptyState(),credentials};
      if(clean!==undefined)state.conversation={title:clean,custom_title:true,created_at:Date.now(),updated_at:Date.now()};
      await this.activateConversation(credentials.session_id,{state,signal:activeSignal});
      return credentials.session_id;
    },{signal});
  }
  switchConversation(id) {
    return this.transition(async signal=>{
      if(typeof id!=='string' || !this.conversations.some(item=>item.id===id))throw new Error('本机未保存此会话');
      if(this.historyEnabled && (this.state.credentials.session_id!==id || this.connectionBlocked))return this.viewConversation(id,signal);
      if(this.state.credentials.session_id!==id)await this.activateConversation(id,{signal});
      return id;
    });
  }
  renameConversation(id,title) {
    const clean=compact(title,80);
    if(!clean)return Promise.reject(new Error('对话名称不能为空'));
    return this.transition(async signal=>{
      if(this.historyEnabled){await this.accountHistoryRequest('/'+id,{method:'PATCH',body:JSON.stringify({title:clean})},signal);const cached=await this.cachedConversation(id);if(cached)await this.writeConversation(id,{title:clean,signal});await this.syncConversations();return id;}
      await this.writeConversation(id,{title:clean,signal});return id;
    });
  }
  async activateConversation(id,{state,signal}={}) {
    this.pausedForTransition=true;this.sessionEpoch++;
    this.agents=Object.freeze([]);this.onAgents?.(this.agents);
    this.connectController?.abort();this.clearTimers();
    const ws=this.ws;this.ws=null;this.ready=false;ws?.close();this.onDisconnect?.();
    // An event already inside an IDB commit belongs to the old conversation.
    // Drain it before replacing the active mirror; later socket events are ignored.
    await Promise.all([...this.eventChains,this.playChain]);
    if(signal?.aborted || this.stopped)throw signal?.reason || sessionChanged();
    this.inflight=null;this.expected=undefined;this.connectionEpoch=null;this.retryAttempt=0;
    await this.writeConversation(id,{state,activate:true,signal});
    this.halted=Boolean(this.state.rejection);this.connectionBlocked=false;this.identityCheck=false;
    this.onStatus('正在恢复对话');
  }
  writeConversation(id,{state:newState,activate=false,title,signal}={}) {
    if(!this.ownsWriter())return Promise.reject(this.writer?.error || new WriterOwnershipError());
    return new Promise((resolve,reject)=>{
      const tx=this.db.transaction(['state','audio'],'readwrite'),store=tx.objectStore('state');
      let result,catalogue,failure,isActive=false;
      const abort=()=>{failure=signal?.reason || sessionChanged();try{tx.abort();}catch{/* The transaction has already finished. */}};
      signal?.addEventListener('abort',abort,{once:true});
      this.writer.assert(tx,()=>{
        const active=store.get('session'),archived=store.get(conversationKey(id)),index=store.get('conversations');
        index.onsuccess=()=>{try{
          if(signal?.aborted || this.stopped)throw signal?.reason || sessionChanged();
          if(!this.writer.check())throw this.writer.error || new WriterOwnershipError();
          isActive=active.result?.credentials?.session_id===id;
          result=newState || (isActive?active.result:archived.result);
          if(result?.credentials?.session_id!==id)throw new Error('本机未保存此会话');
          normalizeState(result);
          const item=metadata(result);
          if(title!==undefined){result.conversation.title=item.title=title;result.conversation.custom_title=true;result.conversation.updated_at=item.updated_at=Date.now();}
          catalogue=[...(Array.isArray(index.result)?index.result:[]).filter(entry=>entry.id!==id),item];
          store.put(result,conversationKey(id));store.put(catalogue,'conversations');
          if(activate || isActive)store.put(result,'session');
        }catch(error){failure=error;tx.abort();}};
      },error=>{failure=error;});
      const accountEpoch=this.accountEpoch;
      tx.oncomplete=()=>{signal?.removeEventListener('abort',abort);if(!this.stopped && accountEpoch===this.accountEpoch){if(activate || isActive){this.state=result;this.halted=Boolean(result.rejection);this.onState(this.state);}this.publishConversations(catalogue);}resolve(result);};
      tx.onerror=tx.onabort=()=>{signal?.removeEventListener('abort',abort);reject(failure || tx.error || new Error('本机会话保存失败'));};
    });
  }
  clearTimers() {
    clearInterval(this.heartbeat);clearTimeout(this.connectTimer);clearTimeout(this.stableTimer);clearTimeout(this.retryTimer);clearTimeout(this.ackTimer);
  }
  reconnect(ws,{renewIdentity=false}={}) {
    if (ws !== this.ws || !this.ownsWriter()) return;
    this.ws = null;this.ready = false;this.clearTimers();ws.close();
    this.onDisconnect();this.onStatus(renewIdentity?'连接身份需要重新验证；未确认消息已保留':'连接中断，任务继续执行；正在恢复');
    this.retryTimer = setTimeout(() => this.connect({renewIdentity}),reconnectDelay(this.retryAttempt++));
  }
  send(ws,data) {
    if(!this.ownsWriter())throw this.writer?.error || new WriterOwnershipError();
    const bytes = encodedBytes(data);
    if (ws !== this.ws || ws.readyState !== WebSocket.OPEN) throw new Error('连接已中断');
    if (bytes > this.transport.max_frame_bytes || ws.bufferedAmount + bytes > 65536) throw new Error('发送队列已满或消息过大');
    ws.send(data);
  }
  async request(url, options = {}, json = false, parentSignal) {
    if(this.stopped || parentSignal?.aborted)throw new DOMException('连接已停止','AbortError');
    if(!this.ownsWriter())throw this.writer?.error || new WriterOwnershipError();
    if(this.writer && !['GET','HEAD','OPTIONS'].includes((options.method || 'GET').toUpperCase())) {
      // In particular, a login promise can finish after the page was frozen.
      // Fence mutating HTTP requests before creating or refreshing a session.
      await this.change(s=>s);
      if(parentSignal?.aborted || !this.ownsWriter())throw parentSignal?.reason || this.writer?.error || new WriterOwnershipError();
    }
    const controller=new AbortController();this.httpControllers.add(controller);
    const abort=()=>controller.abort(parentSignal.reason);
    parentSignal?.addEventListener('abort',abort,{once:true});
    const timeout=setTimeout(()=>controller.abort(new DOMException('请求超时，正在恢复连接','TimeoutError')),url==='/api/identity'?Math.min(10000,this.transport.connect_timeout_ms):this.transport.connect_timeout_ms);
    try {
      const headers=new Headers(options.headers);
      if(this.authRequired && this.identityToken && url.startsWith('/api/sessions/'))headers.set('X-Identity-Token','Bearer '+this.identityToken);
      const response=await fetch(url,{cache:'no-store',...options,headers,signal:controller.signal});
      const data=json && response.ok?await response.json():undefined;
      if(controller.signal.aborted)throw controller.signal.reason;
      return {response,data};
    } catch(error) {
      if(controller.signal.aborted)throw controller.signal.reason || error;throw error;
    } finally {
      clearTimeout(timeout);parentSignal?.removeEventListener('abort',abort);this.httpControllers.delete(controller);
    }
  }
  stop() {
    if(this.stopped)return;
    clearInterval(this.historyTimer);if(this.historyFocus){window.removeEventListener('focus',this.historyFocus);document.removeEventListener('visibilitychange',this.historyFocus);}
    this.stopped=true;this.accountEpoch++;this.sessionEpoch++;this.connectController?.abort();this.loginController?.abort();this.transitionController?.abort();this.historyAbort?.abort();this.historyRequest=null;
    clearTimeout(this.identityExpiry);this.identityToken=null;this.account=null;this.accountChannel?.close();
    if(this.accountStorageListener)window.removeEventListener('storage',this.accountStorageListener);
    if(this.authRequired){this.state=null;this.conversations=Object.freeze([]);this.agents=Object.freeze([]);this.onState(null);this.onConversations?.(this.conversations);this.onAgents?.(this.agents);this.onAccount?.(null);}
    for(const controller of this.httpControllers)controller.abort();
    this.clearTimers();const ws=this.ws;this.ws=null;this.ready=false;ws?.close();this.onDisconnect?.();this.resolveStopped?.();
    this.writer?.release().catch(error=>this.onError?.(error));
  }
  async connect({refreshIdentity=false,renewIdentity=false}={}) {
    if(this.transitioning || !this.ownsWriter())return;
    if(this.state?.history_read_only && !this.channelMode){this.ready=false;this.connectionBlocked=true;this.onStatus('正在浏览历史；点击“在此设备继续”发送消息');return;}
    this.connectController?.abort();const attempt=this.connectController=new AbortController();
    const sessionEpoch=this.sessionEpoch;
    const current=()=>this.ownsWriter() && this.connectController===attempt && !attempt.signal.aborted && this.sessionEpoch===sessionEpoch;
    this.clearTimers();this.connectionBlocked=false;
    this.agents=Object.freeze([]);this.onAgents?.(this.agents);
    const previous=this.ws;this.ws=null;this.ready=false;previous?.close();if(previous)this.onDisconnect?.();
    if(this.authRequired && !this.channelMode){
      this.identityCheck=true;
      try {
        const c=this.state.credentials;
        const {response}=await this.request(`/api/sessions/${c.session_id}`,{headers:{Authorization:'Bearer '+c.resume_token,'X-Client-Stream':c.client_stream_id}},false,attempt.signal);
        if(!current())return;
        if(response.status>=500)throw new Error('暂时无法验证会话，正在重试；消息已保留');
        if(response.status===401 || refreshIdentity || renewIdentity){
          const refresh=token=>this.request(`/api/sessions/${c.session_id}/identity`,{method:'POST',headers:{Authorization:'Bearer '+token,'X-Session-Token':c.resume_token,'X-Client-Stream':c.client_stream_id}},false,attempt.signal);
          let refreshed;
          // The account JWT was already verified before opening this store.
          // Renew an older session identity with that proof before asking again.
          if(!refreshIdentity && this.identityToken){
            ({response:refreshed}=await refresh(this.identityToken));if(!current())return;
            if(!refreshed.ok && refreshed.status>=500)throw new Error('身份服务暂时不可用，正在重试；消息已保留');
          }
          if(!refreshed?.ok && this.historyEnabled && refreshed?.status===401){
            try{await this.accountHistoryRequest('/'+c.session_id+'/history',{},attempt.signal);this.connectionBlocked=true;this.onStatus('此对话已在另一处继续，当前可查看历史；点击“在此设备继续”恢复发送');}catch(error){if(this.connectionBlocked)throw error;}
            if(this.connectionBlocked)throw Object.assign(new Error('此对话已在另一处继续；消息已保留，点击“在此设备继续”恢复发送'),{recovery:'takeover'});
          }
          if(!refreshed?.ok){
            this.onStatus('登录已过期，请重新认证；未确认消息仍保留');
            const token=await this.authenticate?.(attempt.signal);if(!current())return;
            if(!token){this.connectionBlocked=true;throw new Error('重新认证未完成，消息已保留');}
            let verified;
            try{verified=await this.verifyAccount(token,attempt.signal,{sameOwner:true});}catch(error){this.connectionBlocked=true;throw error;}
            ({response:refreshed}=await refresh(verified));
          }
          if(!current())return;
          if(!refreshed.ok){
            if(refreshed.status<500){this.connectionBlocked=true;throw new Error('重新认证失败：必须使用原租户和用户，已撤销会话不能恢复；消息已保留');}
            throw new Error('身份服务暂时不可用，正在重试；消息已保留');
          }
          this.halted=Boolean(this.state.rejection);
        }else if(!response.ok){
          if(response.status<500){this.connectionBlocked=true;throw new Error('当前身份无法访问此会话；未确认消息已保留');}
          throw new Error('暂时无法验证会话，正在重试；消息已保留');
        }
      }catch(error){
        if(!current())return;
        const reported=this.connectionBlocked?error:Object.assign(new Error(error.message),{name:error.name || 'Error',recovery:'connection'});
        this.onError(reported);this.onState(this.state);
        if(!this.connectionBlocked){
          this.onStatus('连接中断，正在重试身份验证；消息已保留');
          this.retryTimer=setTimeout(()=>{if(current())this.connect({renewIdentity:renewIdentity || refreshIdentity});},reconnectDelay(this.retryAttempt++));
        }
        return;
      }finally{if(this.connectController===attempt)this.identityCheck=false;}
    }
    if(current()){
      this.loadAgents(attempt.signal).catch(()=>{});
      this.openSocket();
    }
  }
  openSocket() {
    if (!this.ownsWriter()) return;
    this.clearTimers();
    this.onStatus('正在连接，未确认消息已保留');
    const sessionId=this.state.credentials.session_id;
    const ws = this.ws = this.channelMode?new ConversationChannelSocket({sessionId,channel:this.channelId,device:this.channelDeviceId,token:()=>this.identityToken,pending:()=>this.state.pending,cursor:()=>this.state.cursor,connectTimeout:this.transport.connect_timeout_ms,prepare:async opened=>{if(ws!==this.ws || this.stopped)throw sessionChanged();await this.prepareChannel(opened,sessionId);},settled:()=>this.chain}):new WebSocket(`${location.protocol === 'https:' ? 'wss:' : 'ws:'}//${location.host}/ws`);
    ws.binaryType = 'arraybuffer';
    let queuedEvents = 0, queuedBytes = 0, ping = null;
    this.connectTimer = setTimeout(() => this.reconnect(ws),this.transport.connect_timeout_ms); this.ready = false; this.inflight = null; this.chain = Promise.resolve();
    ws.onopen = async () => {
      // A connection may finish after this page was suspended and another page
      // took its lease. Fence it before it can replace the server connection.
      try { await this.change(s=>s);if(ws!==this.ws || !this.ownsWriter())return; }
      catch(error){if(ws===this.ws && !this.stopped){this.onError(error);this.reconnect(ws);}return;}
      try { this.send(ws,JSON.stringify({type:'session.resume',...this.state.credentials,last_server_seq:this.state.cursor,...(this.authRequired?{identity_token:this.identityToken}:{})})); }
      catch (error) { this.onError(error);this.reconnect(ws);return; }
      let nextPing = performance.now() + this.transport.heartbeat_interval_ms;
      this.heartbeat = setInterval(() => {
        if (ws !== this.ws || ws.readyState !== WebSocket.OPEN) return;
        const now = performance.now();
        if (ping && now - ping.at >= this.transport.heartbeat_timeout_ms) { this.reconnect(ws);return; }
        if (!ping && now >= nextPing) {
          ping = {id:uuid(),at:now};nextPing = now + this.transport.heartbeat_interval_ms;
          try { this.send(ws,JSON.stringify({type:'heartbeat',request_id:ping.id})); } catch (error) { this.onError(error);this.reconnect(ws); }
        }
      },Math.min(1000,this.transport.heartbeat_interval_ms));
    };
    ws.onmessage = ({data}) => {
      if (ws !== this.ws) return;
      let event;
      try {
        if (typeof data === 'string') event = JSON.parse(data);
        // Network events still run when a background tab's timer is throttled.
        if (event?.type === 'heartbeat.ping') { this.send(ws,JSON.stringify({type:'heartbeat',request_id:event.request_id}));return; }
        if (event?.type === 'heartbeat.pong') { if (ping && event.request_id === ping.id) ping = null;return; }
      } catch (error) { this.onError(error);this.reconnect(ws);return; }
      const bytes = encodedBytes(data);queuedEvents++;queuedBytes += bytes;
      if (queuedEvents > this.transport.queue_events || queuedBytes > this.transport.queue_bytes) { this.onError(new Error('接收队列已满，重连后补发'));this.reconnect(ws);return; }
      const queued = this.chain = this.chain.then(async () => {
        if (ws !== this.ws) return;
        if (data instanceof ArrayBuffer) { await this.receiveAudio(data,ws); return; }

        if(event.type==='channel.blocked'){this.connectionBlocked=true;this.ready=false;this.clearTimers();this.ws=null;ws.close();this.onDisconnect?.();this.onStatus(event.text);return;}
        if(event.type==='channel.connected'){this.onStatus(this.state.channel_replay_until>this.state.cursor?'已连接 · 正在同步历史':'已连接 · 历史已恢复');return;}
        if (event.type === 'session.ready') {
          this.expected = event.expected_client_seq;this.connectionEpoch=event.connection_epoch;this.halted=Boolean(this.state.rejection); this.ready = true;clearTimeout(this.connectTimer);
          this.stableTimer = setTimeout(() => { this.retryAttempt = 0; },30000); this.onState(this.state); this.onStatus(event.journal_connecting?'发送通道已验证 · 正在连接事件流':this.state.channel_replay_until>this.state.cursor?'已连接 · 正在同步历史':'已连接 · 历史已恢复'); this.ack(); for (const [id,seq] of Object.entries(this.state.played)) this.playAck(id,seq); for (const id of Object.keys(this.state.discarded)) this.discardAck(id); this.flush(); return;
        }
        if (event.type === 'command.ack') {
          if(event.connection_epoch!==this.connectionEpoch || event.command_id!==this.inflight || event.command_id!==this.state.pending[0]?.command_id)return;
          await this.change(s => { if(s.pending[0]?.command_id===event.command_id){s.pending.shift();s.rejection=null;} return s; });
          if(ws!==this.ws)return;
          this.expected=event.expected_client_seq;
          if (this.inflight === event.command_id) this.inflight = null;
          clearTimeout(this.ackTimer); this.onState(this.state); this.flush(); return;
        }
        // Recoverable disconnects belong in connection status, not permanent error cards.
        if (event.type === 'recovery.error') { this.reconnect(ws);return; }
        if (event.type === 'agent.selected') {
          await this.change(state=>{if(state.credentials)state.credentials.agent_id=event.text;return state;});
          this.onState(this.state);
        }
        if (event.type === 'command.nack') {
          const head=this.state.pending[0];
          if(event.connection_epoch!==this.connectionEpoch || !head || event.command_id!==head.command_id || event.command_id!==this.inflight){this.onError(new Error(`连接或控制消息被拒绝：${event.text}；待发命令未更改`));return;}
          clearTimeout(this.ackTimer);this.inflight=null;this.halted=true;this.expected=event.expected_client_seq;
          await this.change(s=>{if(s.pending[0]?.command_id===event.command_id)s.rejection={command_id:event.command_id,code:event.text,kind:rejectionKind(event.text),expected:event.expected_client_seq,epoch:event.connection_epoch,not_accepted:event.state?.not_accepted===true};return s;});
          if(ws!==this.ws)return;
          this.onState(this.state);this.onError(new Error(`命令被拒绝：${event.text}；原命令已保留，可重试或处理明确拒绝的命令`));return;
        }
        if (event.type === 'recovery.gap') {
          await this.change((s,tx) => {
            if (s.cursor > event.state.server_seq) return s;
            s.cursor = event.state.server_seq;delete s.channel_replay_until;
            const snapshot = event.state.runs.map(r => ({id:r.run_id,status:r.status,input:r.input_text,text:r.output_text,last_output_seq:r.output_seq || 0}));
            for(const run of snapshot)if(run.status==='CANCELLED')discardGenerationAudio(s,tx,run.id);
            s.runs = [...s.runs.filter(r => !snapshot.some(n => n.id === r.id) && (['COMPLETED','CANCELLED','FAILED','RECOVERY_REQUIRED'].includes(r.status) || s.audio_pending.some(a => a.generation === r.id))),...snapshot.reverse()];return s;
          });
          if(ws!==this.ws)return;
          this.ack();for(const id of Object.keys(this.state.discarded))this.discardAck(id);this.onState(this.state);this.onError(new Error('历史逐片输出已超出保留期，已恢复任务快照'));return;
        }
        if (event.server_seq > 0) {
          if (event.server_seq <= this.state.cursor) { this.ack(); return; }
          if (event.server_seq !== this.state.cursor + 1) throw sequenceGap('事件有缺口，重新连接补发');
          const replaying=this.state.channel_replay_until!==undefined;
          await this.change((s,tx) => {
            if (event.server_seq <= s.cursor) return s;
            if (event.server_seq !== s.cursor + 1) throw sequenceGap('事件事务游标有缺口');
            s.cursor = event.server_seq;
            let run = s.runs.find(r => r.id === event.run_id);
            if (!run && event.run_id) { run = {id:event.run_id,input:'',text:'',status:'CREATED'}; s.runs.push(run); }
            if (run) {
              if (event.output_seq > 0) { if (event.output_seq !== (run.last_output_seq || 0) + 1) throw sequenceGap('输出序号缺口'); run.last_output_seq = event.output_seq; }
              if (event.type === 'text.delta') run.partial_text = (run.partial_text || '') + event.text;
              if(event.source_channel)run.source_channel=event.source_channel;if(event.source_device)run.source_device=event.source_device;
              if (event.type === 'run.created') { run.input = event.text || s.pending.find(c => c.command_id === event.command_id)?.text || ''; }
              if (event.type === 'run.requeued') run.status = 'CREATED';
              if (event.type === 'generation.started') run.status = 'RUNNING';
              if (event.type === 'transcript.final') run.input = event.text;
              if (event.type === 'text.final') { run.text = event.text; run.partial_text = ''; }
              if (event.type === 'generation.completed') run.status = 'COMPLETED';
              if (event.type === 'generation.cancelled') run.status = 'CANCELLED';
              if (event.type === 'generation.failed') { run.status = 'FAILED'; run.error = event.text; }
              if (event.type === 'run.recovery_required') run.status = 'RECOVERY_REQUIRED';
            }
            // Cancellation, the replay cursor and PCM removal must commit together.
            // A disconnect after this commit can skip the UI callback permanently.
            if(event.type==='generation.cancelled')discardGenerationAudio(s,tx,event.generation_id || event.run_id);
            if(s.channel_replay_until!==undefined && event.server_seq>=s.channel_replay_until)delete s.channel_replay_until;
            s.runs = s.runs.filter((r,i) => i >= s.runs.length - 50 || s.audio_pending.some(a => a.generation === r.id)); return s;
          });
          if(ws!==this.ws)return;
          this.ack();this.onState(this.state);if(replaying && this.state.channel_replay_until===undefined)this.onStatus('已连接 · 历史已恢复');
          if(event.type==='generation.cancelled')this.discardAck(event.generation_id || event.run_id);
        }
        await this.onEvent(event);
      }).catch(async error => { if(ws===this.ws && !this.stopped){
        if(this.channelMode && error.code==='SEQUENCE_GAP'){
          try{await this.change(state=>{state.channel_replay_required=true;return state;},{sessionId});}
          catch(persistence){this.onError(persistence);this.reconnect(ws);return;}
          this.onError(Object.assign(new Error('会话输出正在重新同步，消息已保留'),{code:error.code,recovery:'connection'}));
        }else this.onError(error);
        this.reconnect(ws);
      } }).finally(() => { queuedEvents--;queuedBytes -= bytes;this.eventChains.delete(queued); });
      this.eventChains.add(queued);
    };
    ws.onclose = event => this.reconnect(ws,{renewIdentity:event.code===4401});
    ws.onerror = () => {if(ws===this.ws)this.onStatus('连接错误，等待重连');};
  }
  control(body) {
    if (this.ws?.readyState !== WebSocket.OPEN) return;
    try { this.send(this.ws,JSON.stringify(body)); } catch (error) { this.onError(error);this.reconnect(this.ws); }
  }
  ack() { this.control({type:'event.ack',server_seq:this.state.cursor}); }
  playAck(id,seq) { this.control({type:'playback.ack',generation_id:id,output_seq:seq}); }
  discardAck(id) { this.control({type:'playback.ack',generation_id:id,discarded:true}); }
  async receiveAudio(data,ws=this.ws) {
    const view = new DataView(data);
    if (data.byteLength < 72 || view.getUint8(0) !== 2 || view.getUint8(1) !== 2) throw new Error('需要 v2 音频协议');
    const uuid = offset => { const h = Array.from(new Uint8Array(data,offset,16),n => n.toString(16).padStart(2,'0')).join(''); return `${h.slice(0,8)}-${h.slice(8,12)}-${h.slice(12,16)}-${h.slice(16,20)}-${h.slice(20)}`; };
    const seq = Number(view.getBigUint64(40)), output = Number(view.getBigUint64(48)), length = view.getUint32(36), generation = uuid(4);
    if (!Number.isSafeInteger(seq) || !Number.isSafeInteger(output) || output < 1 || length === 0 || length > 4800 || length % 2 || data.byteLength !== length + 72) throw new Error('音频帧无效');
    if (seq <= this.state.cursor) { this.ack();return; }
    const sessionId=this.state.credentials.session_id;
    const meta = {session_id:sessionId,seq,output_seq:output,generation,event_id:uuid(56),length,pts_ms:Number(view.getBigUint64(28))};
    let replayed=false;
    await this.change((s,tx) => {
      if (seq <= s.cursor) return s;
      if (seq !== s.cursor + 1) throw sequenceGap('音频事件缺口');
      const run = s.runs.find(r => r.id === generation); if (!run || output !== (run.last_output_seq || 0) + 1) throw sequenceGap('音频输出序号缺口');
      replayed=s.channel_replay_until!==undefined && seq<=s.channel_replay_until;
      if (!replayed && s.audio_pending.reduce((n,a) => n+a.length,0)+length > 16_000_000) throw new Error('未播放音频缓存已满，请先播放或主动丢弃');
      if (!replayed && !s.discarded[generation]) tx.objectStore('audio').put({...meta,bytes:data.slice(72)},[sessionId,seq]);
      run.last_output_seq = output;s.cursor = seq;
      if (!replayed && !s.discarded[generation]) s.audio_pending.push(meta);if(s.channel_replay_until!==undefined && seq>=s.channel_replay_until)delete s.channel_replay_until;return s;
    });
    if(ws!==this.ws)return;
    this.ack();this.onState(this.state);if(replayed && this.state.channel_replay_until===undefined)this.onStatus('已连接 · 历史已恢复');if(!replayed)this.onAudio?.(meta);
  }
  audio(seq) {
    const sessionId=this.state?.credentials?.session_id;
    return new Promise((resolve,reject) => { const tx = this.db.transaction('audio','readonly');const request = tx.objectStore('audio').get([sessionId,seq]);request.onsuccess = () => resolve(request.result);request.onerror = () => reject(request.error); });
  }
  played(meta) {
    const sessionId=meta.session_id || this.state?.credentials?.session_id;
    if(sessionId!==this.state?.credentials?.session_id)return Promise.resolve();
    this.finished ||= new Set();this.finished.add(`${sessionId}:${meta.seq}`);
    this.playChain = (this.playChain || Promise.resolve()).then(async () => {
      if(sessionId!==this.state?.credentials?.session_id)return;
      const updates = {}, consumed = [];
      await this.change((s,tx) => {
        while (s.audio_pending.length && this.finished.has(`${sessionId}:${s.audio_pending[0].seq}`)) {
          const current = s.audio_pending.shift();consumed.push(current.seq);
          s.played[current.generation] = Math.max(s.played[current.generation] || 0,current.output_seq);
          updates[current.generation] = s.played[current.generation];tx.objectStore('audio').delete([sessionId,current.seq]);
        }return s;
      },{sessionId});
      for (const seq of consumed) this.finished.delete(`${sessionId}:${seq}`);
      if(sessionId!==this.state?.credentials?.session_id)return;
      for (const [id,seq] of Object.entries(updates)) this.playAck(id,seq);this.onState(this.state);
    }).catch(this.onError);
    return this.playChain;
  }
  async discardAudio(generation) {
    const sessionId=this.state?.credentials?.session_id;
    await this.change((s,tx) => { discardGenerationAudio(s,tx,generation);return s; },{sessionId});
    if(sessionId!==this.state?.credentials?.session_id)return;
    this.discardAck(generation);this.onState(this.state);
  }
  validateCommand(type,fields={}) {
    if(type==='text.submit') {
      if(typeof fields.text!=='string' || !fields.text.replace(/[\u001c-\u001f]/g,'').trim())throw new Error('请输入非空白文字');
      if(fields.text.length>4000)throw new Error('文字不能超过 4000 个字符');
    }else if(type==='audio.end') {
      if(!(fields.audio instanceof ArrayBuffer) || !fields.audio.byteLength || fields.audio.byteLength>960000 || fields.audio.byteLength%2)throw new Error('录音数据为空或超出允许范围');
    }else if(type==='run.retry' || type==='interrupt') {
      const id=type==='run.retry'?fields.run_id:fields.generation_id;
      if(typeof id!=='string' || !/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i.test(id))throw new Error('任务标识无效');
    }else throw new Error('不支持的命令');
  }
  command(type,fields,sequence) {
    this.validateCommand(type,fields);
    const command={type,...fields,command_id:uuid(),client_seq:sequence,delivery:'never_sent'};
    const {audio,delivery,...body}=command;
    if(encodedBytes(JSON.stringify(body))>this.transport.max_frame_bytes)throw new Error('文字消息过大');
    return command;
  }
  async enqueue(type, fields = {}) {
    if(this.state?.history_read_only && !this.channelMode)throw new Error('正在浏览历史，请先点击“在此设备继续”再发送消息');
    if(this.transitioning)throw new Error('正在切换对话，请稍候');
    this.validateCommand(type,fields);
    if (!this.db || !this.state?.credentials) throw new Error('会话尚未初始化');
    if (this.halted) throw new Error('请先重试或处理被拒绝的命令，原消息仍在本地');
    await this.change(s => {
      if (s.pending.length >= 64 || s.pending.reduce((n,c) => n + (c.audio?.byteLength || 0) + encodedBytes(JSON.stringify({...c,audio:undefined})),0) + (fields.audio?.byteLength || 0) + encodedBytes(JSON.stringify({...fields,audio:undefined})) > 5_000_000) throw new Error('本地未确认队列已满');
      s.pending.push(this.command(type,fields,s.next_seq));s.next_seq++;return s;
    });
    this.onState(this.state); this.flush();
  }
  canResolveRejected(state=this.state) {
    const rejected=state?.rejection,head=state?.pending[0];
    return Boolean(this.ready && this.ws?.readyState===WebSocket.OPEN && !this.inflight && rejected && head && rejected.kind!=='protocol' && rejected.not_accepted && rejected.command_id===head.command_id && rejected.expected===head.client_seq && rejected.expected===this.expected && rejected.epoch===this.connectionEpoch);
  }
  canDiscardRejected(){return this.canResolveRejected() && this.state.pending.slice(1).every(command=>command.delivery==='never_sent');}
  async retryPending({refreshIdentity=false}={}) {
    if(this.transitioning)throw new Error('正在切换对话，请稍候');
    if(this.historyEnabled && !this.channelMode && this.connectionBlocked && !this.state.pending.length)return this.continueConversation();
    if(this.inflight)throw new Error('命令正在等待确认，请稍后重试');
    await this.change(s=>{s.rejection=null;return s;});this.halted=false;this.onState(this.state);
    if(refreshIdentity || !this.ready)await this.connect({refreshIdentity});else this.flush();
  }
  async resolveRejected(text) {
    if(this.transitioning)throw new Error('正在切换对话，请稍候');
    await this.change(s=>{
      if(!this.canResolveRejected(s))throw new Error('需要当前连接再次确认拒绝后才能处理；原命令未更改');
      const head=s.pending[0],discard=text===undefined;
      if(discard && s.pending.slice(1).some(command=>command.delivery!=='never_sent'))throw new Error('后续命令的发送状态不确定，保留原队列并重试确认');
      if(!discard && head.type!=='text.submit')throw new Error('这条命令不能改为文字发送');
      const replacement=discard?null:this.command('text.submit',{text},head.client_seq);
      const record={command_id:head.command_id,client_seq:head.client_seq,type:head.type,text:head.text,code:s.rejection.code,action:discard?'discarded':'corrected',at:Date.now(),replacement_id:replacement?.command_id};
      s.pending.shift();
      if(replacement)s.pending.unshift(replacement);
      else {record.renumbered=s.pending.map(command=>({command_id:command.command_id,from:command.client_seq,to:command.client_seq-1}));for(const command of s.pending)command.client_seq--;s.next_seq--;}
      s.rejected_history.push(record);s.rejected_history=s.rejected_history.slice(-64);s.rejection=null;return s;
    });
    this.halted=false;this.onState(this.state);this.flush();
  }
  async flush() {
    if (this.transitioning || !this.ready || this.inflight || this.halted || !this.state.pending.length) return;
    const ws = this.ws, command = this.state.pending[0]; this.inflight = command.command_id;
    try {
      await this.change(s=>{if(s.pending[0]?.command_id!==command.command_id || s.rejection)throw new Error('待发队列已改变，保留原命令');s.pending[0].delivery='sent';return s;});
      if(ws!==this.ws || !this.ready || this.stopped)return;
      if (command.audio) {
        this.send(ws,'{"type":"audio.start"}');
        for (let i = 0; i < command.audio.byteLength; i += 640) {
          const deadline = Date.now() + 3000;
          while (ws.bufferedAmount > 32000) { if (Date.now() > deadline) throw new Error('音频上传积压'); await new Promise(r => setTimeout(r,10)); }
          if (ws !== this.ws || ws.readyState !== WebSocket.OPEN) throw new Error('音频上传已中断');
          this.send(ws,command.audio.slice(i,i+640));
        }
      }
      const {audio,delivery,...body} = command; this.send(ws,JSON.stringify(body));
      this.ackTimer = setTimeout(() => this.reconnect(ws),10000);
    } catch(error) { if(ws===this.ws && !this.stopped){this.onError(error);this.reconnect(ws);} }
  }
}
