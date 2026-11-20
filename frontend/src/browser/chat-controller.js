import {DurableClient} from './durable-client.js';

const initialConfig = Object.freeze({mode:'fake',server_tts:false});
const abortError = () => new DOMException('连接已停止','AbortError');
const conversationAbort = () => Object.assign(new DOMException('会话已切换，操作已取消','AbortError'),{conversationCancelled:true});

/** UI-independent owner of the existing durable protocol and audio lifecycle. */
export class ChatController {
  constructor({createClient = handlers => new DurableClient(handlers),confirmAction = message => globalThis.confirm(message)} = {}) {
    this._confirmAction=confirmAction;
    this._listeners = new Set();
    this._config = initialConfig;
    this._state = null;
    this._status = '正在初始化';
    this._errors = [];
    this._errorId = 0;
    this._started = false;
    this._stopped = false;
    this._attachments = 0;
    this._detachEpoch = 0;
    this._sessionEpoch = 0;
    this._conversations = Object.freeze([]);
    this._detailRequests = new Set();
    this._resumeSecrets = new Set();
    this._identitySecrets = new Set();
    this._switching = false;
    this._account = null;
    this._accountEpoch = 0;
    this._accountLoggedOut = false;
    this._playing = new Map();
    this._cancelled = new Set();
    this._playAt = 0;
    this._playbackEpoch = 0;
    this._pumping = false;
    this._canRecord = Boolean(globalThis.isSecureContext && globalThis.navigator?.mediaDevices?.getUserMedia && globalThis.AudioWorkletNode);
    this._client = createClient({
      onConfig:config => { this._config = Object.freeze({...config});this._publish(); },
      authenticate:signal => this._authenticate(signal),
      onAccount:(account,options) => this._setAccount(account,options),
      onLogout:info => this._beginServerLogout(info),
      onState:state => { if(this._stopped)return;this._state = this._publicState(state);this._publish(); },
      onConversations:conversations => { this._conversations = conversations || [];this._publish(); },
      onAgents:() => this._publish(),
      onError:error => this._report(error),
      onStatus:status => { this._status = status;if(this._client?.ready)this._errors=Object.freeze(this._errors.filter(error=>!['connection','takeover'].includes(error.recovery)));this._publish(); },
      onDisconnect:() => { this._clearPlayback();this._publish(); },
      onAudio:() => this._pumpPlayback(),
      onEvent:async event => {
        if(this._stopped || this._client.authRequired && !this._account)return;
        if (event.type === 'generation.cancelled') {
          this._cancelled.add(event.generation_id || event.run_id);
          this._clearPlayback();
        }
        if (event.type === 'error') this._report(new Error(event.text));
        this._pumpPlayback();
      }
    });
    this._onPageHide = () => this.stop();
    this._publish();
  }

  // Bound, stable references are safe to pass directly to useSyncExternalStore.
  subscribe = listener => {
    this._listeners.add(listener);
    return () => this._listeners.delete(listener);
  };
  getSnapshot = () => this._snapshot;

  _publicState(state) {
    if (!state) return null;
    // Resume credentials and raw microphone buffers never enter React state.
    const {credentials,restore_candidate,...safe} = state;
    if(restore_candidate?.resume_token)this._resumeSecrets.add(restore_candidate.resume_token);
    if (credentials?.resume_token) this._resumeSecrets.add(credentials.resume_token);
    return Object.freeze({...safe,
      runs:Object.freeze((state.runs || []).map(run => Object.freeze({...run}))),
      pending:Object.freeze((state.pending || []).map(command => {
        const {audio,...fields} = command;
        return Object.freeze({...fields,...(audio ? {audio_bytes:audio.byteLength} : {})});
      })),
      audio_pending:Object.freeze((state.audio_pending || []).map(meta => Object.freeze({...meta}))),
      rejection:state.rejection ? Object.freeze({...state.rejection}) : null
    });
  }

  _setAccount(account,{loggedOut=false}={}) {
    const verified=account && typeof account.tenant==='string' && typeof account.user==='string' && typeof account.accountKey==='string' ? Object.freeze({
      tenant:account.tenant,user:account.user,displayName:typeof account.displayName==='string'?account.displayName:account.user,
      expiresAt:Number(account.expiresAt) || 0,accountKey:account.accountKey,
    }):null;
    if(this._account?.accountKey!==verified?.accountKey || !verified) {
      this._accountEpoch++;
      this._sessionEpoch++;
      this._conversationChange?.abort();
      this._abortDetails();
      this._clearPlayback();
      this._state=null;
      this._conversations=Object.freeze([]);
      this._errors=Object.freeze([]);
      this._cancelled.clear();
      this._resumeSecrets.clear();
      if(!verified)this._identitySecrets.clear();
      clearTimeout(this._recordingTimer);
      this._recordingStart=null;
      const recording=this._recording;
      this._recording=null;
      if(recording)this._releaseRecording(recording).catch(()=>{});
    }
    this._account=verified;
    if(verified && this._config.user_login?.enabled)try{sessionStorage.setItem('stream-agent-login-expected',verified.accountKey);}catch{}
    if(loggedOut){this._accountLoggedOut=true;this._status='账户已退出';this.stop();}
    this._publish();
  }

  _publish() {
    const client = this._client;
    const accountLocked=Boolean(client?.authRequired && !this._account);
    const sessionId = accountLocked?null:client?.state?.credentials?.session_id || null;
    const switching = this._switching || Boolean(client?.transitioning);
    const conversations = Object.freeze((accountLocked?[]:client?.conversations || this._conversations).map(conversation => Object.freeze({
      id:conversation.id,
      title:conversation.title || '新对话',
      updatedAt:conversation.updated_at || conversation.created_at || 0,
      runCount:conversation.run_count || 0,
      pendingCount:conversation.pending_count || 0,
      active:conversation.id === sessionId,
      ...(conversation.status ? {status:conversation.status} : {})
    })));
    this._snapshot = Object.freeze({
      state:accountLocked || this._switching ? null : this._state,
      account:this._account,
      accountLocked,
      accountEpoch:this._accountEpoch,
      accountLoggedOut:this._accountLoggedOut,
      logoutError:this._logoutError || null,
      logoutPending:Boolean(this._logoutPending),
      conversations,
      switching,
      routingSubmitting:Boolean(this._routingSubmit),
      routingDraft:this._routedRetry?.account===this._accountEpoch?this._routedRetry.text:this._routingTransfer?.account===this._accountEpoch?this._routingTransfer.text:null,
      status:this._status,
      historyEnabled:Boolean(client?.historyEnabled),
      historyReadOnly:Boolean(client?.state?.history_read_only),
      historySyncing:Boolean(client?.historySyncing),
      historyError:client?.historyError || null,
      hasMoreConversations:Boolean(client?.historyCursor),
      hasMoreMessages:Boolean(this._state?.history_before),
      config:this._config,
      errors:this._errors,
      authPrompt:Boolean(this._authentication),
      authCancellable:!accountLocked && Boolean(this._authentication && (this._switching || sessionId)),
      authRequired:Boolean(client?.authRequired),
      sessionId,
      agentId:accountLocked?'default':client?.state?.credentials?.agent_id || 'default',
      agents:Object.freeze((accountLocked?[]:client?.agents || []).map(({id,name})=>Object.freeze({id,name}))),
      connectionEpoch:accountLocked?null:client?.connectionEpoch || null,
      canRecord:this._canRecord,
      recording:Boolean(this._recording),
      recordingStarting:Boolean(this._recordingStart),
      playbackEnabled:this._playbackContext?.state === 'running',
      ready:!accountLocked && !switching && Boolean(client?.ready),
      halted:Boolean(client?.halted),
      connectionBlocked:Boolean(client?.connectionBlocked),
      started:this._started,
      stopped:this._stopped || Boolean(client?.stopped),
      canResolveRejected:Boolean(client?.canResolveRejected()),
      canDiscardRejected:Boolean(client?.canDiscardRejected())
    });
    for (const listener of this._listeners) listener();
  }

  _report(error) {
    if(this._accountLoggedOut || this._stopped && this._client?.authRequired)return;
    if (error?.name === 'AbortError' && (this._stopped || this._client?.stopped || error.conversationCancelled)) return;
    let message = error instanceof Error ? error.message : '操作失败，请重试';
    const resumeToken = this._client?.state?.credentials?.resume_token;
    for (const token of this._resumeSecrets) message = message.split(token).join('[已隐藏凭证]');
    for (const token of this._identitySecrets) message = message.split(token).join('[已隐藏凭证]');
    if (resumeToken) message = message.split(resumeToken).join('[已隐藏凭证]');
    message = message.replace(/Bearer\s+[^\s,;]+/gi,'Bearer [已隐藏凭证]');
    message = message.replace(/\beyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\b/g,'[已隐藏凭证]');
    const recovery=['connection','takeover'].includes(error?.recovery)?error.recovery:undefined;
    if(recovery)message='连接暂时中断，正在自动重试；消息已保留';
    if(recovery && this._errors.some(item=>item.message===message && item.recovery===recovery))return;
    this._errors = Object.freeze([...this._errors,Object.freeze({id:++this._errorId,message,...(error?.routingRecovery?{routingRecovery:Object.freeze({...error.routingRecovery})}:{}),...(error?.capabilityGap?{capabilityGap:Object.freeze({...error.capabilityGap})}:{}),...(recovery?{recovery}:{})})].slice(-8));
    this._publish();
  }

  dismissError(id) {
    this._errors = Object.freeze(this._errors.filter(error => error.id !== id));
    this._publish();
  }

  async _operation(operation, {duringTransition = false} = {}) {
    const accountEpoch=this._accountEpoch;
    try {
      if (this._stopped || this._client.stopped) throw new Error('连接已停止，请刷新页面恢复；未确认消息仍保留在本机');
      if (!duringTransition && (this._switching || this._client.transitioning)) throw new Error('会话正在切换，请稍候');
      if (!duringTransition && this._client.authRequired && !this._account) throw new Error('请先验证账户身份，再访问保存的对话');
      return await operation();
    } catch (error) {
      if(accountEpoch!==this._accountEpoch || this._accountLoggedOut)throw conversationAbort();
      this._report(error);
      throw error;
    } finally {
      this._publish();
    }
  }

  /** Starts once. DurableClient.start remains pending for its entire lifetime. */
  start() {
    if (this._started || this._stopped) return;
    this._started = true;
    globalThis.addEventListener?.('pagehide',this._onPageHide,{once:true});
    this._playbackTimer = setInterval(() => this._pumpPlayback(),100);
    this._publish();
    this._lifetime = Promise.resolve().then(() => {
      if (!this._stopped) return this._client.start();
    }).catch(error => { this._report(error);this.stop(); }).finally(() => {
      if (this._client.stopped) this.stop();
    });
  }

  /** React effects may acquire/release immediately during StrictMode replay. */
  attach() {
    this._attachments++;
    this._detachEpoch++;
    this.start();
    let attached = true;
    return () => {
      if (!attached) return;
      attached = false;
      this._attachments--;
      const epoch = ++this._detachEpoch;
      queueMicrotask(() => {
        if (!this._attachments && this._detachEpoch === epoch) this.stop();
      });
    };
  }

  stop() {
    if (this._stopped) return;
    this._stopped = true;
    this._sessionEpoch++;
    this._conversationChange?.abort();
    this._abortDetails();
    clearInterval(this._playbackTimer);
    clearTimeout(this._recordingTimer);
    globalThis.removeEventListener?.('pagehide',this._onPageHide);
    this._authentication?.finish('');
    this._clearPlayback();
    const recording = this._recording;
    this._recording = null;
    if (recording) this._releaseRecording(recording).catch(error => this._report(error));
    this._client.stop();
    const context = this._playbackContext;
    this._playbackContext = null;
    if (context && context.state !== 'closed') context.close().catch(error => this._report(error));
    this._publish();
  }

  logoutAccount({broadcast=true}={}) {
    if(this._logoutPromise)return this._logoutPromise;
    if(!this._client.authRequired)return Promise.resolve();
    const release=this._client.logoutAccount?.({broadcast});
    if(!this._accountLoggedOut)this._setAccount(null,{loggedOut:true});
    return this._logoutPromise=Promise.all([release,this._serverLogoutPromise]).finally(()=>this._publish());
  }
  _beginServerLogout({token,expired}={}) {
    if(!this._config.user_login?.enabled || expired)return;
    try{sessionStorage.setItem('stream-agent-login-manual','1');sessionStorage.removeItem('stream-agent-login-expected');}catch{}
    if(!token?.startsWith('sa_') || !this._loginCsrf || this._serverLogoutRequest)return;
    const csrf=this._loginCsrf;this._loginCsrf=null;
    this._serverLogoutRequest=async()=>{
      const controller=new AbortController(),timer=setTimeout(()=>controller.abort(),5000);
      try{const response=await fetch('/api/login/logout',{method:'POST',credentials:'same-origin',headers:{'Content-Type':'application/json',Authorization:'Bearer '+token,'X-CSRF-Token':csrf},body:'{}',signal:controller.signal});if(!response.ok && response.status!==401)throw new Error('logout_failed');}
      finally{clearTimeout(timer);}
    };
    this._serverLogoutPromise=this._finishServerLogout();
    // Remote logout is initiated by the durable client; its owner observes the result on the next render.
    this._serverLogoutPromise.catch(()=>{});
  }
  async _finishServerLogout() {
    this._logoutPending=true;this._logoutError=null;this._publish();
    try{await this._serverLogoutRequest?.();this._serverLogoutRequest=null;}
    catch{this._logoutError='页面已退出，但服务器尚未确认退出。请重试，避免浏览器登录会话继续有效。';throw new Error(this._logoutError);}
    finally{this._logoutPending=false;this._publish();}
  }
  retryLogout(){this._serverLogoutPromise=this._finishServerLogout();return Promise.all([this._serverLogoutPromise,this._client.closed]);}

  _authenticate(signal) {
    this._authentication?.finish('');
    if (this._stopped || signal?.aborted) return Promise.resolve('');
    return new Promise(resolve => {
      const finish = token => {
        signal?.removeEventListener('abort',abort);
        if (this._authentication?.finish === finish) this._authentication = null;
        resolve(token);
        this._publish();
      };
      const abort = () => finish('');
      this._authentication = {finish};
      signal?.addEventListener('abort',abort,{once:true});
      this._status = '请提供登录凭证';
      this._publish();
    });
  }

  login(token,csrf) {
    return this._operation(() => {
      if (!this._authentication) throw new Error('当前没有待完成的登录请求');
      if (typeof token !== 'string' || !token.trim()) throw new Error('请输入登录凭证');
      const value=token.trim();
      if(value.startsWith('sa_') && (typeof csrf!=='string' || !/^[A-Za-z0-9_-]{43}$/.test(csrf)))throw new Error('请使用账号密码登录入口');
      this._loginCsrf=value.startsWith('sa_')?csrf:null;
      this._identitySecrets.add(value);
      this._identitySecrets.add(value.replace(/^Bearer\s+/i,''));
      this._authentication.finish(value);
    },{duringTransition:true});
  }
  renewLogin(token,csrf,signal) {
    return this._operation(async()=>{
      if(!this._account || !this._client.identityToken?.startsWith('sa_'))return;
      if(typeof token!=='string' || !token.startsWith('sa_') || !/^[A-Za-z0-9_-]{43}$/.test(csrf || ''))throw new Error('登录续期失败');
      await this._client.verifyAccount(token,signal,{sameOwner:true});
      this._loginCsrf=csrf;this._identitySecrets.add(token);await this._client.connect({renewIdentity:true});
    },{duringTransition:true});
  }

  cancelLogin() {
    return this._operation(() => {
      if (!this._authentication) throw new Error('当前没有待完成的登录请求');
      if (this._switching) {
        this._authentication.finish('');
        return;
      }
      if (!this._client.state?.credentials?.session_id) throw new Error('请完成登录以连接会话');
      // Invalidate the old attempt before resolving its login promise. Its
      // continuation must not reopen the socket or replace this status.
      this._client.connectController?.abort();
      this._authentication?.finish('');
      this._client.connectionBlocked = true;
      this._client.ready = false;
      this._status = '认证已取消，可切换其他对话或重新登录；未确认消息已保留';
    },{duringTransition:true});
  }

  _assertSession(epoch) {
    if (this._stopped || this._client.stopped) throw abortError();
    if (this._sessionEpoch !== epoch) throw conversationAbort();
  }

  _abortDetails() {
    for (const controller of this._detailRequests) controller.abort();
    this._detailRequests.clear();
  }

  async _changeConversation(operation) {
    return this._operation(async () => {
      if (this._switching || this._client.transitioning) throw new Error('会话正在切换，请稍候');
      if (this._recording || this._recordingSubmission) throw new Error('请先结束录音并等待提交，再切换对话');
      const previousSessionId = this._client.state?.credentials?.session_id;
      const previousStatus = this._status;
      this._switching = true;
      this._sessionEpoch++;
      this._recordingStart = null;
      this._abortDetails();
      this._clearPlayback();
      const transition = this._conversationChange = new AbortController();
      this._publish();
      try {
        return await operation(transition.signal);
      } catch (error) {
        if (error?.name === 'AbortError') throw conversationAbort();
        throw error;
      } finally {
        if (this._conversationChange === transition) this._conversationChange = null;
        this._switching = false;
        this._state = this._publicState(this._client.state);
        if (this._client.state?.credentials?.session_id === previousSessionId && this._status === '请提供登录凭证') this._status = previousStatus;
        this._publish();
        this._pumpPlayback();
      }
    },{duringTransition:true});
  }

  newConversation(agentId,{automatic=false}={}) { return this._changeConversation(signal => this._client.newConversation({signal,agentId,automatic})); }
  syncConversations(more=false) { return this._operation(() => this._client.syncConversations({more})); }
  loadOlderMessages() { return this._operation(() => this._client.loadOlderMessages()); }
  refreshAgents() { return this._operation(() => this._client.loadAgents()); }
  switchConversation(id) {
    if (id === this._client.state?.credentials?.session_id && !this._switching && !this._client.transitioning && !this._client.connectionBlocked) return this._operation(() => {});
    return this._changeConversation(() => this._client.switchConversation(id));
  }
  renameConversation(id, title) { return this._operation(() => this._client.renameConversation(id,title)); }

  connect(options = {}) {
    if(this._client.historyEnabled && !this._client.channelMode && this._client.connectionBlocked && !this._client.state?.pending.length)return this._changeConversation(() => this._client.continueConversation());
    return this._operation(() => this._client.connect(options));
  }
  retryPending(options = {}) { return this._operation(() => this._client.retryPending(options)); }
  resolveRejected(text) { return this._operation(() => this._client.resolveRejected(text)); }
  enqueue(type, fields = {}) { return this._operation(() => this._client.enqueue(type,fields)); }
  retryRun(runId) { return this.enqueue('run.retry',{run_id:runId}); }

  /** Tenant administration never uses Session capabilities or administration cookies. */
  async tenantAdminRequest(path, options = {}) {
    const epoch=this._accountEpoch,owner=this._account?.accountKey;
    const check=()=>{if(this._stopped || this._accountLoggedOut || !owner || epoch!==this._accountEpoch || owner!==this._account?.accountKey)throw conversationAbort();};
    check();
    const url=new URL('/api/tenant-admin'+path,location.origin),method=options.method || 'GET';
    if(typeof path!=='string' || !path.startsWith('/') || path.startsWith('//') || url.origin!==location.origin || !url.pathname.startsWith('/api/tenant-admin/') || url.hash || !['GET','PUT','POST','DELETE'].includes(method))throw new Error('租户管理请求无效');
    const token=this._client.identityToken;
    if(!token || this._account.expiresAt<=Date.now())throw new Error('登录已过期，请重新验证身份');
    const response=await fetch(url,{method,body:options.body,signal:options.signal,credentials:'omit',redirect:'error',cache:'no-store',headers:{Accept:'application/json','Content-Type':'application/json',Authorization:'Bearer '+token.replace(/^Bearer\s+/i,'')}});
    check();
    if(!response.ok){const error=new Error('租户管理请求失败');error.status=response.status;throw error;}
    const value=await response.json();check();return value;
  }

  async routeTask(text,{signal,sessionId} = {}) {
    const epoch=this._accountEpoch,owner=this._account?.accountKey;
    const check=()=>{if(this._stopped || this._accountLoggedOut || !owner || epoch!==this._accountEpoch || owner!==this._account?.accountKey)throw conversationAbort();};
    check();const token=this._client.identityToken;if(!token)throw new Error('请先登录账号');
    const response=await fetch('/api/account/tasks/route',{method:'POST',signal,credentials:'omit',redirect:'error',cache:'no-store',headers:{Accept:'application/json','Content-Type':'application/json',Authorization:'Bearer '+token.replace(/^Bearer\s+/i,'')},body:JSON.stringify({text,...(sessionId?{sessionId}:{})})});check();
    if(!response.ok)throw new Error(response.status===429?'任务分派过于频繁，请稍后重试':'暂时无法判断任务归属');
    const value=await response.json();check();if(!value || !['NEW_TASK','CONTINUE_TASK','STOP_TASK','CLARIFY'].includes(value.action))throw new Error('任务分派响应无效');return value;
  }

  async createCapabilityGap(text,source,sessionId) {
    const epoch=this._accountEpoch,owner=this._account?.accountKey;
    const check=()=>{if(this._stopped || this._accountLoggedOut || !owner || epoch!==this._accountEpoch || owner!==this._account?.accountKey)throw conversationAbort();};
    check();const token=this._client.identityToken;if(!token)throw new Error('请先登录账号');
    const response=await fetch('/api/account/tasks/gaps',{method:'POST',credentials:'omit',redirect:'error',cache:'no-store',headers:{Accept:'application/json','Content-Type':'application/json',Authorization:'Bearer '+token.replace(/^Bearer\s+/i,'')},body:JSON.stringify({text,source:source?.startsWith('MODEL')?'MODEL':source,...(sessionId?{sessionId}:{})})});check();
    if(!response.ok)throw new Error(response.status===429?'待处理需求已达上限，请稍后重试':response.status===404?'能力需求记录暂未开放':response.status===401?'请重新登录账号':response.status===400?'需求内容或来源无效，请重新匹配任务':'暂时无法记录需求，请稍后重试');
    const value=await response.json();check();return value;
  }

  accountGapRecovery(id) {
    if(!/^[a-f0-9-]{36}$/.test(id))throw new Error('需求标识无效');
    return this._accountGoalRequest('/api/account/tasks/gaps/'+id+'/recovery');
  }
  accountGaps() {return this._accountGoalRequest('/api/account/tasks/gaps');}

  async accountTaskDetails(sessionId,runId,{signal}={}) {
    if(!/^[a-f0-9-]{36}$/i.test(sessionId)||!/^[a-f0-9-]{36}$/i.test(runId))throw new Error('任务标识无效');
    const owner=this._account?.accountKey,epoch=this._accountEpoch;
    const check=()=>{if(!owner||this._stopped||this._accountLoggedOut||owner!==this._account?.accountKey||epoch!==this._accountEpoch)throw conversationAbort();};
    check();const token=this._client.identityToken;if(!token)throw new Error('请先登录');
    const section=async name=>{try{const response=await fetch(`/api/account/conversations/${sessionId}/runs/${runId}/${name}`,{signal,credentials:'omit',redirect:'error',cache:'no-store',headers:{Accept:'application/json',Authorization:'Bearer '+token.replace(/^Bearer\s+/i,'')}});check();if(!response.ok)return {data:null,error:response.status===404?'任务不可访问或记录不存在':'此项详情暂不可用'};const data=await response.json();check();return {data};}catch(error){if(signal?.aborted)throw error;check();return {data:null,error:'此项详情读取失败'};}};
    const names=['task','steps','context','tools','routing','preflight','history','recovery'];const parts=await Promise.all(names.map(section));check();return Object.fromEntries(names.map((name,index)=>[name,parts[index]]));
  }
  async accountTaskAction(sessionId,runId,action,text='') {
    if(!['stop','retry','supplement'].includes(action))throw new Error('任务操作无效');
    const epoch=this._accountEpoch,owner=this._account?.accountKey;
    const before=await this.accountTaskDetails(sessionId,runId);const task=before.task?.data;
    if(epoch!==this._accountEpoch||owner!==this._account?.accountKey)throw conversationAbort();
    if(!task||task.id!==runId||!Array.isArray(task.actions)||!task.actions.includes(action))throw new Error('任务状态或权限已变化，请刷新详情');
    await this.switchConversation(sessionId);
    if(epoch!==this._accountEpoch||owner!==this._account?.accountKey)throw conversationAbort();
    if(action==='stop')return this.enqueue('interrupt',{run_id:runId});
    if(action==='retry')return this.retryRun(runId);
    // Supplemental input is independent; it must not cancel another active channel's Run.
    this._client.validateCommand('text.submit',{text});this._routedRetry={text,account:epoch,sessionId};this._publish();await this.enqueue('text.submit',{text});this._routedRetry=null;
  }

  async accountGoals({signal,cursor=''}={}) {return this._accountGoalRequest('/api/account/work-items?limit=20&cursor='+encodeURIComponent(cursor),{signal});}
  async accountGoalState(id,revision,action){if(!/^[a-f0-9-]{36}$/i.test(id)||!['END','STOP','REOPEN'].includes(action))throw new Error('目标操作无效');return this._accountGoalRequest('/api/account/work-items/'+id+'/state',{method:'POST',body:JSON.stringify({revision,action})});}
  async _accountGoalRequest(path,options={}) {
    const epoch=this._accountEpoch,owner=this._account?.accountKey;const check=()=>{if(!owner||this._stopped||this._accountLoggedOut||epoch!==this._accountEpoch||owner!==this._account?.accountKey)throw conversationAbort();};check();const token=this._client.identityToken;if(!token)throw new Error('请先登录');
    const response=await fetch(path,{...options,credentials:'omit',cache:'no-store',redirect:'error',headers:{Authorization:'Bearer '+token.replace(/^Bearer\s+/i,''),Accept:'application/json','Content-Type':'application/json'}});check();
    if(!response.ok)throw new Error(response.status===409?'目标状态已变化、仍有执行未结束或存在未知操作结果，请刷新核对':'暂时无法读取或修改目标');const data=await response.json();check();return data;
  }

  async accountTasks({signal,cursor='',status='ALL'} = {}) {
    const epoch=this._accountEpoch,owner=this._account?.accountKey;
    const check=()=>{if(this._stopped || this._accountLoggedOut || !owner || epoch!==this._accountEpoch || owner!==this._account?.accountKey)throw conversationAbort();};
    check();const token=this._client.identityToken;
    if(!token)throw new Error('请先登录账号');
    const response=await fetch('/api/account/tasks?limit=30&cursor='+encodeURIComponent(cursor)+'&status='+encodeURIComponent(status),{signal,credentials:'omit',redirect:'error',cache:'no-store',headers:{Accept:'application/json',Authorization:'Bearer '+token.replace(/^Bearer\s+/i,'')}});
    check();if(!response.ok)throw new Error(response.status===401?'登录已失效，请重新登录':'暂时无法读取个人任务');
    const result=await response.json();check();if(!result || !Array.isArray(result.items) || typeof result.next_cursor!=='string')throw new Error('任务响应格式无效');return result;
  }

  /** Independent read-only sections never alter the durable command queue. */
  async getRunRouting(runId, options = {}) {
    const result = await this.getRunDetails(runId, {...options, routingOnly:true});
    return result.routing;
  }

  async getRunDetails(runId, {signal:callerSignal, routingOnly=false} = {}) {
    const epoch = this._sessionEpoch;
    const request = new AbortController(), signal = request.signal;
    const cancelled = () => signal.aborted || this._stopped || this._client.stopped || epoch !== this._sessionEpoch;
    const abort = () => new DOMException('任务详情读取已取消','AbortError');
    if (callerSignal?.aborted || this._switching || this._client.transitioning || this._client.authRequired && !this._account) throw abort();
    if (this._stopped || this._client.stopped) throw new Error('连接已停止，请刷新页面后读取任务详情');
    const credentials = this._client.state?.credentials;
    if (!credentials?.session_id || !credentials.resume_token || !credentials.client_stream_id) throw new Error('会话尚未初始化，请等待连接后读取任务详情');
    if (typeof runId !== 'string' || !/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i.test(runId)) throw new Error('任务标识无效');
    const cancel = () => request.abort();
    callerSignal?.addEventListener('abort',cancel,{once:true});
    this._detailRequests.add(request);
    const sessionPath = this._client.channelMode?`/api/account/conversations/${encodeURIComponent(credentials.session_id)}`:`/api/sessions/${encodeURIComponent(credentials.session_id)}`;
    const runPath = `${sessionPath}/runs/${encodeURIComponent(runId)}`;
    const headers = this._client.channelMode?{Authorization:'Bearer '+this._client.identityToken}:{Authorization:`Bearer ${credentials.resume_token}`,'X-Client-Stream':credentials.client_stream_id};
    const failure = status => status === 401 ? '会话凭证已失效，请重新连接或登录后查看详情' :
      status === 403 ? '当前身份无权查看此项任务详情' :
      status === 404 ? '此项任务详情暂不可用，可能尚未生成或服务未提供此接口' :
      status === 429 ? '详情读取过于频繁，请稍后重试' :
      status >= 500 ? '服务暂时无法提供此项任务详情，请稍后重试' : `任务详情读取失败（HTTP ${status}）`;
    const object = value => Boolean(value && typeof value === 'object' && !Array.isArray(value));
    const section = async (path, valid) => {
      try {
        const {response,data} = await this._client.request(path,{method:'GET',headers},true,signal);
        if (cancelled()) throw abort();
        // Error response bodies can contain upstream/internal diagnostics. They
        // are deliberately neither read nor passed into the presentation layer.
        if (!response.ok) return Object.freeze({data:null,error:failure(response.status)});
        if (!valid(data)) return Object.freeze({data:null,error:'任务详情响应格式无效，请稍后重试'});
        return Object.freeze({data});
      } catch (error) {
        if (cancelled()) throw abort();
        const message = error?.name === 'TimeoutError' ? '任务详情读取超时，请稍后重试' :
          error?.name === 'SyntaxError' ? '任务详情响应格式无效，请稍后重试' : '暂时无法读取此项任务详情，请稍后重试';
        return Object.freeze({data:null,error:message});
      }
    };
    try {
      if (routingOnly) {
        const routing = await section(`${runPath}/routing`, data => object(data) && data.run_id === runId && Array.isArray(data.calls) && data.calls.every(call => object(call) && typeof call.call_id === 'string' && ['DISPATCHED','COMPLETED','FAILED','CANCELLED','UNKNOWN'].includes(call.state)));
        if (cancelled()) throw abort();
        return Object.freeze({runId,routing});
      }
      const [metrics,context,tools,steps] = await Promise.all([
        section(`${sessionPath}/metrics`,data => object(data) && object(data.summary) && Array.isArray(data.runs)),
        section(`${runPath}/context`,data => object(data) && Array.isArray(data.model_usage)),
        section(`${runPath}/tools`,Array.isArray),
        section(`${runPath}/steps`,Array.isArray),
      ]);
      if (cancelled()) throw abort();
      return Object.freeze({runId,metrics,context,tools,steps});
    } finally {
      callerSignal?.removeEventListener('abort',cancel);
      this._detailRequests.delete(request);
    }
  }

  async submitRoutedText(text, target = null) {
    // One in-flight submission owns routing, conversation creation, and durable enqueue.
    if(this._routingSubmit)throw new Error('上一条消息正在提交，输入已保留');
    if(target?.action!=='STOP_TASK' && this._client.state?.pending?.some(c=>c.type==='text.submit' && c.text===text))return;
    this._routingSubmit=true;this._publish();
    const epoch=this._sessionEpoch,account=this._accountEpoch,startSession=this._client.state?.credentials?.session_id;
    let selectedAgent=null;
    const request=new AbortController();this._detailRequests.add(request);
    try {
      if(this._client.channelMode && !this._client.ready && this._client.connectionEpoch==null)throw new Error('发送通道正在验证，请稍后发送；输入已保留');
      this._client.validateCommand('text.submit',{text});
      const retry=target?.action!=='STOP_TASK' && this._routedRetry?.account===account && this._routedRetry.text===text?this._routedRetry:null;
      if(retry){
        if(this._client.state?.credentials?.session_id!==retry.sessionId)throw new Error('请返回原对话重试，输入已保留');
        await this.submitText(text);this._routedRetry=null;this._routingTransfer=null;return;
      }
      if(target) {
        if(target.action==='CONTINUE_TASK' || target.action==='STOP_TASK') {
          if(!target.sessionId || !target.runId)throw new Error('请选择具体任务');
          if(target.action==='STOP_TASK' && !await this._confirmAction('停止所选任务？已发生的业务操作不会撤销。'))throw new Error('尚未停止任务，输入已保留');
          await this.accountTaskAction(target.sessionId,target.runId,target.action==='STOP_TASK'?'stop':'supplement',text);
          return;
        }
        if(target.action==='CURRENT') {
          if(!this._client.state?.credentials?.session_id)throw new Error('当前对话不可用');
        } else if(target.action==='NEW_TASK' && this._client.agents?.some(a=>a.id===target.agentId)) {
          selectedAgent=target.agentId;this._routingTransfer={text,account};
          await this.newConversation(target.agentId,{automatic:false});
        } else throw new Error('请选择已授权且启用的 Agent');
      } else if(this._account && this._client.historyEnabled && this._client.channelMode && !this._client.state?.pending?.length) {
        const decision=await this.routeTask(text,{signal:request.signal,sessionId:this._client.state?.credentials?.session_id});
        this._assertSession(epoch);if(account!==this._accountEpoch)throw conversationAbort();
        if(decision.action==='CLARIFY') {
          const recovery={text,source:decision.source,reasonCode:decision.reasonCode || (decision.source==='NONE'?'NO_AUTHORIZED_TARGET':'AMBIGUOUS'),sessionId:this._client.state?.credentials?.session_id};
          const configRequest=!['MODEL_UNAVAILABLE','MODEL_TIMEOUT','MODEL_RATE_LIMIT','MODEL_INVALID','GOAL_STATE'].includes(decision.source);
          throw Object.assign(new Error(decision.question || '请明确要继续的任务或新的任务目标'),{routingRecovery:recovery,...(configRequest?{capabilityGap:recovery}:{})});
        }
        if(decision.action==='STOP_TASK') {
          if(!await this._confirmAction('停止所选任务？已发生的业务操作不会撤销。'))throw new Error('尚未停止任务，输入已保留');
          await this.accountTaskAction(decision.sessionId,decision.runId,'stop');return;
        }
        if(decision.action==='NEW_TASK'){selectedAgent=decision.agentId;this._routingTransfer={text,account};await this.newConversation(decision.agentId,{automatic:true});}
        else if(decision.sessionId && decision.sessionId!==this._client.state?.credentials?.session_id)await this.switchConversation(decision.sessionId);
      }
      if(account!==this._accountEpoch)throw conversationAbort();
      this._routedRetry={text,account,sessionId:this._client.state?.credentials?.session_id};this._publish();
      await this.submitText(text);this._routedRetry=null;this._routingTransfer=null;
    }catch(error){
      const credentials=this._client.state?.credentials;
      if(selectedAgent && account===this._accountEpoch && credentials?.session_id!==startSession && credentials?.agent_id===selectedAgent)
        this._routedRetry={text,account,sessionId:credentials.session_id};
      this._report(error);throw error;
    }
    finally{this._routingSubmit=false;request.abort();this._detailRequests.delete(request);this._publish();}
  }

  submitText(text) {
    return this._operation(async () => {
      const epoch = this._sessionEpoch;
      this._client.validateCommand('text.submit',{text});
      if (this._config.server_tts) {
        try { await this._enablePlayback(); }
        catch (error) {
          if (this._stopped || this._client.stopped) throw error;
          this._report(error);
        }
      }
      this._assertSession(epoch);
      await this._interrupt(false);
      this._assertSession(epoch);
      await this._client.enqueue('text.submit',{text});
    });
  }

  enablePlayback() { return this._operation(() => this._enablePlayback()); }
  async _enablePlayback() {
    if (!globalThis.AudioContext) throw new Error('当前浏览器不支持音频播放，可继续使用文字聊天');
    if (!this._playbackContext) this._playbackContext = new AudioContext();
    const context = this._playbackContext;
    if (context.state !== 'running') await context.resume();
    if (this._stopped) throw abortError();
    this._publish();
    this._pumpPlayback();
  }

  _clearPlayback() {
    this._playbackEpoch++;
    for (const {source} of this._playing.values()) {
      source.stopped = true;
      try { source.stop(); } catch (_) { /* A source can already have ended. */ }
    }
    this._playing.clear();
    this._playAt = 0;
  }

  _audioCancelled(generation) {
    const state=this._client.state;
    return this._cancelled.has(generation) || state?.discarded?.[generation] || state?.runs?.some(run=>run.id===generation && run.status==='CANCELLED');
  }

  async _pumpPlayback() {
    const client = this._client, context = this._playbackContext;
    if (this._stopped || client.stopped || this._switching || client.transitioning || client.authRequired && !this._account || this._pumping || context?.state !== 'running' || !client.state) return;
    this._pumping = true;
    const epoch = this._playbackEpoch;
    try {
      for (const meta of client.state.audio_pending) {
        if (this._playing.has(meta.seq) || this._audioCancelled(meta.generation)) continue;
        if (this._playAt - context.currentTime > 1) break;
        const record = await client.audio(meta.seq);
        if (epoch !== this._playbackEpoch || this._stopped) return;
        if (this._audioCancelled(meta.generation) || !client.state.audio_pending.some(audio => audio.seq === meta.seq)) continue;
        if (!record) throw new Error('本机音频缓存缺失，不能跳过播放游标');
        const view = new DataView(record.bytes), buffer = context.createBuffer(1,record.length/2,24000), samples = buffer.getChannelData(0);
        for (let i = 0; i < samples.length; i++) samples[i] = view.getInt16(i*2,true)/32768;
        const source = context.createBufferSource();
        source.buffer = buffer;
        source.connect(context.destination);
        this._playing.set(meta.seq,{source,meta});
        source.onended = () => {
          source.disconnect();
          const remove = () => {
            if (this._playing.get(meta.seq)?.source === source) this._playing.delete(meta.seq);
          };
          if (source.stopped || this._stopped || epoch !== this._playbackEpoch) remove();
          else client.played(meta).catch(error => this._report(error)).finally(remove);
        };
        const start = Math.max(context.currentTime+0.04,this._playAt);
        source.start(start);
        this._playAt = start+buffer.duration;
      }
    } catch (error) {
      this._report(error);
      this._clearPlayback();
    } finally {
      this._pumping = false;
    }
  }

  interrupt(sendCommand = true) { return this._operation(() => this._interrupt(sendCommand)); }
  async _interrupt(sendCommand) {
    const client = this._client;
    const epoch = this._sessionEpoch;
    const ids = new Set([...(client.state?.audio_pending || []).map(audio => audio.generation),...[...this._playing.values()].map(part => part.meta.generation)]);
    // Audio may already have been discarded before a replacement command is
    // accepted. A running server task must remain explicitly interruptible.
    const generation = client.state?.runs.findLast(run => run.status === 'RUNNING' && (sendCommand || !this._cancelled.has(run.id)))?.id;
    if (generation && (sendCommand || !client.channelMode)) ids.add(generation);
    this._clearPlayback();
    for (const id of ids) {
      this._assertSession(epoch);
      if(sendCommand || !client.channelMode)this._cancelled.add(id);
      await client.discardAudio(id);
      this._assertSession(epoch);
      if (sendCommand && client.state.runs.find(run => run.id === id)?.status === 'RUNNING') await client.enqueue('interrupt',{generation_id:id});
    }
  }

  async _releaseRecording(recording) {
    recording.releasePromise ||= (async () => {
      recording.worklet.port.onmessage = null;
      recording.source.disconnect();
      recording.worklet.disconnect();
      recording.stream.getTracks().forEach(track => track.stop());
      if (recording.context.state !== 'closed') await recording.context.close();
    })();
    return recording.releasePromise;
  }

  stopRecording() { return this._operation(() => this._stopRecording()); }
  async _stopRecording() {
    const current = this._recording;
    if (!current) return;
    const epoch = this._sessionEpoch;
    clearTimeout(this._recordingTimer);
    this._recording = null;
    this._recordingSubmission = current;
    this._publish();
    try {
      await this._releaseRecording(current);
      if (this._stopped || !current.size) return;
      this._assertSession(epoch);
      const audio = new Uint8Array(current.size);
      let offset = 0;
      for (const part of current.chunks) {
        audio.set(new Uint8Array(part),offset);
        offset += part.byteLength;
      }
      await this._client.enqueue('audio.end',{audio:audio.buffer});
    } finally {
      if (this._recordingSubmission === current) this._recordingSubmission = null;
      this._publish();
    }
  }

  toggleRecording() {
    return this._operation(async () => {
      if (!this._canRecord) throw new Error('录音需要 HTTPS 或本机地址，当前可使用文字聊天');
      if (this._recording) return this._stopRecording();
      if (this._recordingSubmission) throw new Error('录音正在提交，请稍候');
      if (this._recordingStart) throw new Error('录音正在初始化，请稍候');
      const starting = this._recordingStart = this._startRecording();
      this._publish();
      try { await starting; }
      finally { if (this._recordingStart === starting) this._recordingStart = null;this._publish(); }
    });
  }

  async _startRecording() {
    let stream, context, current;
    const epoch = this._sessionEpoch;
    try {
      if (this._config.server_tts) await this._enablePlayback();
      this._assertSession(epoch);
      await this._interrupt(!this._client.channelMode || Boolean(this._client.state?.runs.some(run=>run.status==='RUNNING' && run.source_channel===this._client.channelId && run.source_device===this._client.channelDeviceId)));
      this._assertSession(epoch);
      stream = await navigator.mediaDevices.getUserMedia({audio:{echoCancellation:true,noiseSuppression:true},video:false});
      this._assertSession(epoch);
      context = new AudioContext({sampleRate:16000});
      if (context.sampleRate !== 16000) throw new Error('不支持 16 kHz 采集');
      await context.audioWorklet.addModule('/pcm-worklet.js');
      this._assertSession(epoch);
      const source = context.createMediaStreamSource(stream), worklet = new AudioWorkletNode(context,'pcm-capture');
      current = {stream,context,source,worklet,chunks:[],size:0};
      this._recording = current;
      worklet.port.onmessage = ({data}) => {
        if (this._recording !== current) return;
        if (current.size+data.byteLength > 960000) {
          this.stopRecording().catch(() => { /* _operation already reported. */ });
          return;
        }
        current.chunks.push(data);
        current.size += data.byteLength;
      };
      source.connect(worklet);
      worklet.connect(context.destination);
      await context.resume();
      this._assertSession(epoch);
      this._recordingTimer = setTimeout(() => this.stopRecording().catch(() => { /* _operation already reported. */ }),29000);
      this._publish();
    } catch (error) {
      if (this._recording === current) this._recording = null;
      if (current) await this._releaseRecording(current);
      else {
        stream?.getTracks().forEach(track => track.stop());
        if (context && context.state !== 'closed') await context.close();
      }
      throw error;
    }
  }
}

export function createChatController(options) { return new ChatController(options); }
