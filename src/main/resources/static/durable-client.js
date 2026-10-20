// A single IndexedDB transaction persists each command or applied event and its cursor.
export class DurableClient {
  constructor(handlers) { Object.assign(this, handlers); this.ready = false; this.inflight = null; this.halted = false; }
  async start() {
    if (!navigator.locks) throw new Error('恢复协议需要支持 Web Locks 的浏览器');
    return navigator.locks.request('stream-agent-session-writer', {ifAvailable:true}, async lock => {
      if (!lock) throw new Error('当前会话已在另一个标签页打开，请只保留一个写入页面');
      this.db = await new Promise((resolve,reject) => {
        const request = indexedDB.open('stream-agent-v2',1);
        request.onupgradeneeded = () => request.result.createObjectStore('state');
        request.onsuccess = () => resolve(request.result); request.onerror = () => reject(request.error);
      });
      await this.change(s => s);
      if (!this.state.credentials) {
        const response = await fetch('/api/sessions',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({client_stream_id:crypto.randomUUID()})});
        if (!response.ok) throw new Error('创建会话失败');
        const credentials = await response.json();
        await this.change(s => { s.credentials = credentials; return s; });
      }
      this.onState(this.state); this.connect();
      await new Promise(resolve => { window.addEventListener('pagehide',() => { this.stopped = true; this.ws?.close(); clearInterval(this.heartbeat); resolve(); },{once:true}); });
    });
  }
  change(update) {
    return new Promise((resolve,reject) => {
      const tx = this.db.transaction('state','readwrite'); const store = tx.objectStore('state');
      const read = store.get('session'); let result;
      read.onsuccess = () => { try { result = update(read.result || {next_seq:1,cursor:0,pending:[],runs:[]}); store.put(result,'session'); } catch(error) { tx.abort(); reject(error); } };
      tx.oncomplete = () => { this.state = result; resolve(result); };
      tx.onerror = () => reject(tx.error); tx.onabort = () => reject(tx.error || new Error('本地持久化失败'));
    });
  }
  connect() {
    const ws = this.ws = new WebSocket(`${location.protocol === 'https:' ? 'wss:' : 'ws:'}//${location.host}/ws`);
    ws.binaryType = 'arraybuffer'; this.ready = false; this.inflight = null; this.chain = Promise.resolve();
    ws.onopen = () => {
      ws.send(JSON.stringify({type:'session.resume',...this.state.credentials,last_server_seq:this.state.cursor}));
      clearInterval(this.heartbeat); this.heartbeat = setInterval(() => { if (ws.readyState === WebSocket.OPEN) ws.send('{"type":"heartbeat"}'); },15000);
    };
    ws.onmessage = ({data}) => {
      this.chain = this.chain.then(async () => {
        if (ws !== this.ws) return;
        if (data instanceof ArrayBuffer) { this.onAudio(data); return; }
        const event = JSON.parse(data);
        if (event.type === 'session.ready') {
          this.expected = event.expected_client_seq; this.ready = true; this.onState(this.state); this.onStatus('已连接 · 历史已恢复'); this.flush(); return;
        }
        if (event.type === 'command.ack') {
          await this.change(s => { s.pending = s.pending.filter(c => c.command_id !== event.command_id); return s; });
          if (this.inflight === event.command_id) this.inflight = null;
          clearTimeout(this.ackTimer); this.onState(this.state); this.flush(); return;
        }
        if (event.type === 'command.nack') { this.halted = true; this.onError(new Error(`命令被拒绝：${event.text}，服务端期望序号 ${event.expected_client_seq}；未确认命令已保留`)); return; }
        if (event.server_seq > 0) {
          if (event.server_seq <= this.state.cursor) return;
          if (event.server_seq !== this.state.cursor + 1) throw new Error('事件有缺口，重新连接补发');
          await this.change(s => {
            s.cursor = event.server_seq;
            let run = s.runs.find(r => r.id === event.run_id);
            if (!run && event.run_id) { run = {id:event.run_id,input:'',text:'',status:'CREATED'}; s.runs.push(run); }
            if (run) {
              if (event.type === 'run.created') { run.input = event.text || s.pending.find(c => c.command_id === event.command_id)?.text || ''; }
              if (event.type === 'generation.started') run.status = 'RUNNING';
              if (event.type === 'transcript.final') run.input = event.text;
              if (event.type === 'text.final') run.text = event.text;
              if (event.type === 'generation.completed') run.status = 'COMPLETED';
              if (event.type === 'generation.cancelled') run.status = 'CANCELLED';
              if (event.type === 'generation.failed') { run.status = 'FAILED'; run.error = event.text; }
              if (event.type === 'run.recovery_required') run.status = 'RECOVERY_REQUIRED';
            }
            s.runs = s.runs.slice(-50); return s;
          });
          this.onState(this.state);
        }
        this.onEvent(event);
      }).catch(error => { this.onError(error); ws.close(); });
    };
    ws.onclose = () => { if (ws !== this.ws || this.stopped) return; this.ready = false; clearTimeout(this.ackTimer); this.onDisconnect(); this.onStatus('连接中断，任务继续执行；正在恢复'); setTimeout(() => this.connect(),1500); };
    ws.onerror = () => this.onStatus('连接错误，等待重连');
  }
  async enqueue(type, fields = {}) {
    if (!this.db || !this.state?.credentials) throw new Error('会话尚未初始化');
    if (this.halted) throw new Error('命令冲突尚未处理，请保留本地数据');
    await this.change(s => {
      if (s.pending.length >= 64 || s.pending.reduce((n,c) => n + (c.audio?.byteLength || 0),0) + (fields.audio?.byteLength || 0) > 5_000_000) throw new Error('本地未确认队列已满');
      s.pending.push({type,...fields,command_id:crypto.randomUUID(),client_seq:s.next_seq++}); return s;
    });
    this.onState(this.state); this.flush();
  }
  async flush() {
    if (!this.ready || this.inflight || this.halted || !this.state.pending.length) return;
    const ws = this.ws, command = this.state.pending[0]; this.inflight = command.command_id;
    try {
      if (command.audio) {
        ws.send('{"type":"audio.start"}');
        for (let i = 0; i < command.audio.byteLength; i += 640) {
          const deadline = Date.now() + 3000;
          while (ws.bufferedAmount > 32000) { if (Date.now() > deadline) throw new Error('音频上传积压'); await new Promise(r => setTimeout(r,10)); }
          if (ws !== this.ws || ws.readyState !== WebSocket.OPEN) throw new Error('音频上传已中断');
          ws.send(command.audio.slice(i,i+640));
        }
      }
      const {audio,...body} = command; ws.send(JSON.stringify(body));
      this.ackTimer = setTimeout(() => ws.close(),10000);
    } catch(error) { this.onError(error); ws.close(); }
  }
}
