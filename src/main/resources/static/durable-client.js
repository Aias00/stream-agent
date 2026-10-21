import {uuid,WriterLease,WriterOwnershipError} from './client-ownership.js';

export function reconnectDelay(attempt, random = Math.random) {
  const ceiling = Math.min(30000,1000 * 2 ** Math.min(attempt,5));
  return Math.floor(ceiling / 2 + random() * ceiling / 2);
}
const rejectedInputCodes=new Set(['empty_input','input_too_large','invalid_command_type','invalid_command','audio_discarded','run_not_retryable']);
const rejectedPermissionCodes=new Set(['unauthorized','forbidden','permission_denied']);
const rejectionKind=code=>rejectedInputCodes.has(code)?'input':rejectedPermissionCodes.has(code)?'permission':code==='tenant_quota_exceeded'?'quota':'protocol';
const encodedBytes = value => typeof value === 'string' ? new TextEncoder().encode(value).byteLength : value.byteLength;
// A single IndexedDB transaction persists each command or applied event and its cursor.
export class DurableClient {
  constructor(handlers) { Object.assign(this, handlers); this.ready = false; this.inflight = null; this.halted = false; this.retryAttempt = 0;
    this.httpControllers = new Set();
    this.transport = {heartbeat_interval_ms:15000,heartbeat_timeout_ms:45000,connect_timeout_ms:10000,max_frame_bytes:32768,queue_events:128,queue_bytes:4194304};
  }
  async start() {
    const stopped = new Promise(resolve => { this.resolveStopped=resolve; });
    window.addEventListener('pagehide',() => this.stop(),{once:true});
    const run=async()=>{
      try {
      this.db = await new Promise((resolve,reject) => {
        const request = indexedDB.open('stream-agent-v2',2);
        request.onupgradeneeded = () => { if (!request.result.objectStoreNames.contains('state')) request.result.createObjectStore('state'); if (!request.result.objectStoreNames.contains('audio')) request.result.createObjectStore('audio'); };
        request.onsuccess = () => resolve(request.result); request.onerror = () => reject(request.error);
      });
      if(this.stopped)return;
      this.writer=new WriterLease(this.db,{onLost:error=>{this.onError?.(error);this.onStatus?.('会话写入权已失效，请刷新页面；消息已保留');this.stop();}});
      await this.writer.acquire();if(this.stopped)return;
      const {response:config,data:configuration} = await this.request('/api/config',{},true);
      if (!config.ok) throw new Error('读取连接配置失败');
      this.authRequired=configuration.auth_required;
      Object.assign(this.transport,configuration.transport || {});this.onConfig?.(configuration);
      await this.change(s => s);this.halted=Boolean(this.state.rejection);if(this.stopped)return;
      if (!this.state.credentials) {
        const headers={'Content-Type':'application/json'};
        if(configuration.auth_required){
          this.loginController=new AbortController();const token=await this.authenticate?.(this.loginController.signal);
          if(this.stopped)return;if(!token)throw new Error('需要登录凭证才能创建会话');headers.Authorization='Bearer '+token;
        }
        const {response,data:credentials} = await this.request('/api/sessions',{method:'POST',headers,body:JSON.stringify({client_stream_id:uuid()})},true);
        if (!response.ok) throw new Error('创建会话失败');
        await this.change(s => { s.credentials = credentials; return s; });
      }
      if(this.stopped)return;this.onState(this.state); this.connect();
      await stopped;
      }catch(error){this.stop();throw error;}
      finally {try {await this.writer?.release();} finally {this.db?.close();}}
    };
    if(navigator.locks?.request) {
      return navigator.locks.request('stream-agent-session-writer',{ifAvailable:true},lock=>{
        if(!lock)throw new Error('当前会话已在另一个标签页打开，请只保留一个写入页面');
        return run();
      });
    }
    return run();
  }
  ownsWriter() {
    if(this.stopped)return false;
    return !this.writer || this.writer.check();
  }
  change(update) {
    if(this.stopped)return Promise.reject(new DOMException('连接已停止','AbortError'));
    if(!this.writer?.check())return Promise.reject(this.writer?.error || new WriterOwnershipError());
    return new Promise((resolve,reject) => {
      const tx = this.db.transaction(['state','audio'],'readwrite'); const store = tx.objectStore('state');
      let result,failure;
      this.writer.assert(tx,()=>{
        const read = store.get('session');
        read.onsuccess = () => { try { if(!this.writer.check())throw this.writer.error || new WriterOwnershipError();const current = read.result || {next_seq:1,cursor:0,pending:[],runs:[]}; current.audio_pending ||= []; current.played ||= {}; current.discarded ||= {}; current.rejected_history ||= []; result = update(current,tx); store.put(result,'session'); } catch(error) { failure=error;tx.abort(); } };
      },error=>{failure=error;});
      tx.oncomplete = () => { this.state = result; resolve(result); };
      tx.onerror = () => reject(failure || tx.error); tx.onabort = () => reject(failure || tx.error || new Error('本地持久化失败'));
    });
  }
  clearTimers() {
    clearInterval(this.heartbeat);clearTimeout(this.connectTimer);clearTimeout(this.stableTimer);clearTimeout(this.retryTimer);clearTimeout(this.ackTimer);
  }
  reconnect(ws) {
    if (ws !== this.ws || !this.ownsWriter()) return;
    this.ws = null;this.ready = false;this.clearTimers();ws.close();
    this.onDisconnect();this.onStatus('连接中断，任务继续执行；正在恢复');
    this.retryTimer = setTimeout(() => this.connect(),reconnectDelay(this.retryAttempt++));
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
    const timeout=setTimeout(()=>controller.abort(new DOMException('请求超时，正在恢复连接','TimeoutError')),this.transport.connect_timeout_ms);
    try {
      const response=await fetch(url,{...options,signal:controller.signal});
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
    this.stopped=true;this.connectController?.abort();this.loginController?.abort();
    for(const controller of this.httpControllers)controller.abort();
    this.clearTimers();const ws=this.ws;this.ws=null;this.ready=false;ws?.close();this.onDisconnect?.();this.resolveStopped?.();
    this.writer?.release().catch(error=>this.onError?.(error));
  }
  async connect({refreshIdentity=false}={}) {
    if(!this.ownsWriter())return;
    this.connectController?.abort();const attempt=this.connectController=new AbortController();
    const current=()=>this.ownsWriter() && this.connectController===attempt && !attempt.signal.aborted;
    this.clearTimers();this.connectionBlocked=false;
    const previous=this.ws;this.ws=null;this.ready=false;previous?.close();if(previous)this.onDisconnect?.();
    if(this.authRequired){
      this.identityCheck=true;
      try {
        const c=this.state.credentials;
        const {response}=await this.request(`/api/sessions/${c.session_id}`,{headers:{Authorization:'Bearer '+c.resume_token,'X-Client-Stream':c.client_stream_id}},false,attempt.signal);
        if(!current())return;
        if(response.status===401 || refreshIdentity){
          this.onStatus('登录已过期，请重新认证；未确认消息仍保留');
          const token=await this.authenticate?.(attempt.signal);if(!current())return;
          if(!token){this.connectionBlocked=true;throw new Error('重新认证未完成，消息已保留');}
          const {response:refreshed}=await this.request(`/api/sessions/${c.session_id}/identity`,{method:'POST',headers:{Authorization:'Bearer '+token,'X-Session-Token':c.resume_token,'X-Client-Stream':c.client_stream_id}},false,attempt.signal);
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
        this.onError(error);this.onState(this.state);
        if(!this.connectionBlocked){
          this.onStatus('连接中断，正在重试身份验证；消息已保留');
          this.retryTimer=setTimeout(()=>{if(current())this.connect();},reconnectDelay(this.retryAttempt++));
        }
        return;
      }finally{if(this.connectController===attempt)this.identityCheck=false;}
    }
    if(current())this.openSocket();
  }
  openSocket() {
    if (!this.ownsWriter()) return;
    this.clearTimers();
    const ws = this.ws = new WebSocket(`${location.protocol === 'https:' ? 'wss:' : 'ws:'}//${location.host}/ws`);
    ws.binaryType = 'arraybuffer';
    let queuedEvents = 0, queuedBytes = 0, ping = null;
    this.connectTimer = setTimeout(() => this.reconnect(ws),this.transport.connect_timeout_ms); this.ready = false; this.inflight = null; this.chain = Promise.resolve();
    ws.onopen = async () => {
      // A connection may finish after this page was suspended and another page
      // took its lease. Fence it before it can replace the server connection.
      try { await this.change(s=>s);if(ws!==this.ws || !this.ownsWriter())return; }
      catch(error){if(!this.stopped)this.onError(error);this.reconnect(ws);return;}
      try { this.send(ws,JSON.stringify({type:'session.resume',...this.state.credentials,last_server_seq:this.state.cursor})); }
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
        if (event?.type === 'heartbeat.pong') { if (ping && event.request_id === ping.id) ping = null;return; }
      } catch (error) { this.onError(error);this.reconnect(ws);return; }
      const bytes = encodedBytes(data);queuedEvents++;queuedBytes += bytes;
      if (queuedEvents > this.transport.queue_events || queuedBytes > this.transport.queue_bytes) { this.onError(new Error('接收队列已满，重连后补发'));this.reconnect(ws);return; }
      this.chain = this.chain.then(async () => {
        if (ws !== this.ws) return;
        if (data instanceof ArrayBuffer) { await this.receiveAudio(data); return; }

        if (event.type === 'session.ready') {
          this.expected = event.expected_client_seq;this.connectionEpoch=event.connection_epoch;this.halted=Boolean(this.state.rejection); this.ready = true;clearTimeout(this.connectTimer);
          this.stableTimer = setTimeout(() => { this.retryAttempt = 0; },30000); this.onState(this.state); this.onStatus('已连接 · 历史已恢复'); this.ack(); for (const [id,seq] of Object.entries(this.state.played)) this.playAck(id,seq); for (const id of Object.keys(this.state.discarded)) this.discardAck(id); this.flush(); return;
        }
        if (event.type === 'command.ack') {
          if(event.connection_epoch!==this.connectionEpoch || event.command_id!==this.inflight || event.command_id!==this.state.pending[0]?.command_id)return;
          await this.change(s => { if(s.pending[0]?.command_id===event.command_id){s.pending.shift();s.rejection=null;} return s; });
          this.expected=event.expected_client_seq;
          if (this.inflight === event.command_id) this.inflight = null;
          clearTimeout(this.ackTimer); this.onState(this.state); this.flush(); return;
        }
        if (event.type === 'recovery.error') { this.onError(new Error(event.text));this.reconnect(ws);return; }
        if (event.type === 'command.nack') {
          const head=this.state.pending[0];
          if(event.connection_epoch!==this.connectionEpoch || !head || event.command_id!==head.command_id || event.command_id!==this.inflight){this.onError(new Error(`连接或控制消息被拒绝：${event.text}；待发命令未更改`));return;}
          clearTimeout(this.ackTimer);this.inflight=null;this.halted=true;this.expected=event.expected_client_seq;
          await this.change(s=>{if(s.pending[0]?.command_id===event.command_id)s.rejection={command_id:event.command_id,code:event.text,kind:rejectionKind(event.text),expected:event.expected_client_seq,epoch:event.connection_epoch,not_accepted:event.state?.not_accepted===true};return s;});
          this.onState(this.state);this.onError(new Error(`命令被拒绝：${event.text}；原命令已保留，可重试或处理明确拒绝的命令`));return;
        }
        if (event.type === 'recovery.gap') {
          await this.change(s => {
            if (s.cursor > event.state.server_seq) return s;
            s.cursor = event.state.server_seq;
            const snapshot = event.state.runs.map(r => ({id:r.run_id,status:r.status,input:r.input_text,text:r.output_text,last_output_seq:r.output_seq || 0}));
            s.runs = [...s.runs.filter(r => !snapshot.some(n => n.id === r.id) && s.audio_pending.some(a => a.generation === r.id)),...snapshot.reverse()];return s;
          });
          this.ack();this.onState(this.state);this.onError(new Error('历史逐片输出已超出保留期，已恢复任务快照'));return;
        }
        if (event.server_seq > 0) {
          if (event.server_seq <= this.state.cursor) { this.ack(); return; }
          if (event.server_seq !== this.state.cursor + 1) throw new Error('事件有缺口，重新连接补发');
          await this.change(s => {
            if (event.server_seq <= s.cursor) return s;
            if (event.server_seq !== s.cursor + 1) throw new Error('事件事务游标有缺口');
            s.cursor = event.server_seq;
            let run = s.runs.find(r => r.id === event.run_id);
            if (!run && event.run_id) { run = {id:event.run_id,input:'',text:'',status:'CREATED'}; s.runs.push(run); }
            if (run) {
              if (event.output_seq > 0) { if (event.output_seq !== (run.last_output_seq || 0) + 1) throw new Error('输出序号缺口'); run.last_output_seq = event.output_seq; }
              if (event.type === 'text.delta') run.partial_text = (run.partial_text || '') + event.text;
              if (event.type === 'run.created') { run.input = event.text || s.pending.find(c => c.command_id === event.command_id)?.text || ''; }
              if (event.type === 'generation.started') run.status = 'RUNNING';
              if (event.type === 'transcript.final') run.input = event.text;
              if (event.type === 'text.final') { run.text = event.text; run.partial_text = ''; }
              if (event.type === 'generation.completed') run.status = 'COMPLETED';
              if (event.type === 'generation.cancelled') run.status = 'CANCELLED';
              if (event.type === 'generation.failed') { run.status = 'FAILED'; run.error = event.text; }
              if (event.type === 'run.recovery_required') run.status = 'RECOVERY_REQUIRED';
            }
            s.runs = s.runs.filter((r,i) => i >= s.runs.length - 50 || s.audio_pending.some(a => a.generation === r.id)); return s;
          });
          this.ack();this.onState(this.state);
        }
        await this.onEvent(event);
      }).catch(error => { this.onError(error); this.reconnect(ws); }).finally(() => { queuedEvents--;queuedBytes -= bytes; });
    };
    ws.onclose = () => this.reconnect(ws);
    ws.onerror = () => this.onStatus('连接错误，等待重连');
  }
  control(body) {
    if (this.ws?.readyState !== WebSocket.OPEN) return;
    try { this.send(this.ws,JSON.stringify(body)); } catch (error) { this.onError(error);this.reconnect(this.ws); }
  }
  ack() { this.control({type:'event.ack',server_seq:this.state.cursor}); }
  playAck(id,seq) { this.control({type:'playback.ack',generation_id:id,output_seq:seq}); }
  discardAck(id) { this.control({type:'playback.ack',generation_id:id,discarded:true}); }
  async receiveAudio(data) {
    const view = new DataView(data);
    if (data.byteLength < 72 || view.getUint8(0) !== 2 || view.getUint8(1) !== 2) throw new Error('需要 v2 音频协议');
    const uuid = offset => { const h = Array.from(new Uint8Array(data,offset,16),n => n.toString(16).padStart(2,'0')).join(''); return `${h.slice(0,8)}-${h.slice(8,12)}-${h.slice(12,16)}-${h.slice(16,20)}-${h.slice(20)}`; };
    const seq = Number(view.getBigUint64(40)), output = Number(view.getBigUint64(48)), length = view.getUint32(36), generation = uuid(4);
    if (!Number.isSafeInteger(seq) || !Number.isSafeInteger(output) || output < 1 || length === 0 || length > 4800 || length % 2 || data.byteLength !== length + 72) throw new Error('音频帧无效');
    if (seq <= this.state.cursor) { this.ack();return; }
    const meta = {seq,output_seq:output,generation,event_id:uuid(56),length,pts_ms:Number(view.getBigUint64(28))};
    await this.change((s,tx) => {
      if (seq <= s.cursor) return s;
      if (seq !== s.cursor + 1) throw new Error('音频事件缺口');
      const run = s.runs.find(r => r.id === generation); if (!run || output !== (run.last_output_seq || 0) + 1) throw new Error('音频输出序号缺口');
      if (s.audio_pending.reduce((n,a) => n+a.length,0)+length > 16_000_000) throw new Error('未播放音频缓存已满，请先播放或主动丢弃');
      if (!s.discarded[generation]) tx.objectStore('audio').put({...meta,bytes:data.slice(72)},seq);
      run.last_output_seq = output;s.cursor = seq;
      if (!s.discarded[generation]) s.audio_pending.push(meta);return s;
    });
    this.ack();this.onState(this.state);this.onAudio?.(meta);
  }
  audio(seq) {
    return new Promise((resolve,reject) => { const tx = this.db.transaction('audio','readonly');const request = tx.objectStore('audio').get(seq);request.onsuccess = () => resolve(request.result);request.onerror = () => reject(request.error); });
  }
  played(meta) {
    this.finished ||= new Set();this.finished.add(meta.seq);
    this.playChain = (this.playChain || Promise.resolve()).then(async () => {
      const updates = {}, consumed = [];
      await this.change((s,tx) => {
        while (s.audio_pending.length && this.finished.has(s.audio_pending[0].seq)) {
          const current = s.audio_pending.shift();consumed.push(current.seq);
          s.played[current.generation] = Math.max(s.played[current.generation] || 0,current.output_seq);
          updates[current.generation] = s.played[current.generation];tx.objectStore('audio').delete(current.seq);
        }return s;
      });
      for (const seq of consumed) this.finished.delete(seq);
      for (const [id,seq] of Object.entries(updates)) this.playAck(id,seq);this.onState(this.state);
    }).catch(this.onError);
    return this.playChain;
  }
  async discardAudio(generation) {
    await this.change((s,tx) => { for (const a of s.audio_pending.filter(a => a.generation === generation)) tx.objectStore('audio').delete(a.seq);s.audio_pending = s.audio_pending.filter(a => a.generation !== generation);s.discarded[generation] = true;return s; });this.discardAck(generation);this.onState(this.state);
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
    if(this.inflight)throw new Error('命令正在等待确认，请稍后重试');
    await this.change(s=>{s.rejection=null;return s;});this.halted=false;this.onState(this.state);
    if(refreshIdentity || !this.ready)await this.connect({refreshIdentity});else this.flush();
  }
  async resolveRejected(text) {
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
    if (!this.ready || this.inflight || this.halted || !this.state.pending.length) return;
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
    } catch(error) { this.onError(error); this.reconnect(ws); }
  }
}
