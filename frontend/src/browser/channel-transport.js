/** WebSocket-shaped adapter over account-scoped commands + a demand-driven SSE journal. */
export class ConversationChannelSocket {
  constructor({sessionId,channel,device,token,pending,cursor,prepare,settled,connectTimeout=10000}) {
    Object.assign(this,{sessionId,channel,device,token,pending,cursor,prepare,settled,connectTimeout});
    this.readyState=0;this.bufferedAmount=0;this.controller=new AbortController();this.audio=[];this.audioBytes=0;this.lastAck=cursor();this.playback=new Map();
    this.base=`/api/account/conversations/${encodeURIComponent(sessionId)}/channels/${encodeURIComponent(channel)}/devices/${encodeURIComponent(device)}`;
    queueMicrotask(()=>{if(this.readyState===0){this.readyState=1;this.onopen?.();}});
  }
  async request(path,{method='POST',body,headers={}}={}) {
    const response=await fetch(this.base+path,{method,headers:{Authorization:'Bearer '+this.token(),...(body instanceof ArrayBuffer?{'Content-Type':'application/octet-stream'}:{'Content-Type':'application/json'}),...headers},body:body instanceof ArrayBuffer?body:body===undefined?undefined:JSON.stringify(body),signal:this.controller.signal,cache:'no-store'});
    if(!response.ok){let value;try{value=await response.json();}catch{}throw Object.assign(new Error('通道请求暂不可用'),{status:response.status,code:value?.error,expected:value?.expected_client_seq});}
    return response;
  }
  async emit(data) {if(this.readyState!==1)return;this.onmessage?.({data});await this.settled();}
  async start() {
    const response=await this.request('/open',{body:{pending_command_ids:this.pending().map(command=>command.command_id)}});const opened=await response.json();
    if(this.readyState!==1)return;this.epoch=opened.connection_epoch;this.expected=opened.expected_client_seq;await this.prepare(opened);
    if(this.readyState!==1 || this.controller.signal.aborted)return;
    this.lastAck=this.cursor();
    // /open has authenticated this device and reconciled its durable outbox.
    // Subscribe from the persisted cursor before releasing sending. Commands
    // remain fenced by that epoch; their HTTP ACKs do not depend on SSE headers.
    // Attach a rejection handler immediately while the ready event is persisted.
    this.journalTimer=setTimeout(()=>this.fail(new Error('事件流连接超时，正在重连；消息已保留')),this.connectTimeout);
    const subscribing=this.request(`/events?connection_epoch=${this.epoch}&after=${this.cursor()}`,{method:'GET',headers:{Accept:'text/event-stream'}}).then(stream=>({stream}),error=>({error})).finally(()=>clearTimeout(this.journalTimer));
    await this.emit(JSON.stringify({type:'session.ready',connection_epoch:this.epoch,expected_client_seq:this.expected,journal_connecting:true}));
    const result=await subscribing;
    if(result.error)throw result.error;
    const stream=result.stream;
    if(this.readyState!==1 || this.controller.signal.aborted)return;
    if(!stream.body)throw new Error('通道事件流不可用');
    await this.emit(JSON.stringify({type:'channel.connected'}));
    const reader=stream.body.getReader(),decoder=new TextDecoder();let buffered='';
    try{while(this.readyState===1){const {value,done}=await reader.read();if(done)break;buffered+=decoder.decode(value,{stream:true});buffered=buffered.replace(/\r\n/g,'\n');if(buffered.length>4194304)throw new Error('通道事件缓冲区已满');let boundary;
      while((boundary=buffered.indexOf('\n\n'))>=0){const frame=buffered.slice(0,boundary);buffered=buffered.slice(boundary+2);const data=frame.split('\n').filter(line=>line.startsWith('data:')).map(line=>line.slice(5).replace(/^ /,'')).join('\n');if(!data)continue;const event=JSON.parse(data);
        if(event.type==='channel.error'){if(event.retryable===false){await this.emit(JSON.stringify({type:'channel.blocked',text:'当前通道身份或连接已变化，请刷新页面重新验证'}));this.close();return;}throw new Error('通道暂时不可用，正在重连');}
        if(event.audio_base64)await this.emit(this.audioPacket(event));else await this.emit(JSON.stringify(event));
      }
    }}finally{reader.releaseLock();}
    if(this.readyState===1)throw new Error('通道事件流已断开');
  }
  audioPacket(event) {
    const bytes=Uint8Array.from(atob(event.audio_base64),char=>char.charCodeAt(0));if(bytes.length<2 || bytes.length>4800 || bytes.length%2)throw new Error('音频帧无效');
    const data=new ArrayBuffer(72+bytes.length),view=new DataView(data),uuid=(offset,id)=>{const hex=id.replaceAll('-','');if(!/^[a-f0-9]{32}$/i.test(hex))throw new Error('音频标识无效');for(let i=0;i<16;i++)view.setUint8(offset+i,parseInt(hex.slice(i*2,i*2+2),16));};
    view.setUint8(0,2);view.setUint8(1,2);uuid(4,event.generation_id || event.run_id);view.setUint32(20,event.segment_seq || 0);view.setUint32(24,event.chunk_seq || 0);view.setBigUint64(28,BigInt(event.pts_ms || 0));view.setUint32(36,bytes.length);view.setBigUint64(40,BigInt(event.server_seq));view.setBigUint64(48,BigInt(event.output_seq));uuid(56,event.event_id);new Uint8Array(data,72).set(bytes);return data;
  }
  send(value) {
    if(this.readyState!==1)throw new Error('通道已关闭');
    if(value instanceof ArrayBuffer){if(this.audioBytes+value.byteLength>960000)throw new Error('录音过长');this.audio.push(value.slice(0));this.audioBytes+=value.byteLength;return;}
    const command=JSON.parse(value);
    if(command.type==='session.resume'){this.start().catch(error=>this.fail(error));return;}
    if(command.type==='audio.start'){this.audio=[];this.audioBytes=0;return;}
    if(command.type==='event.ack'){this.lastAck=Math.max(this.lastAck,command.server_seq || 0);this.scheduleAck();return;}
    if(command.type==='playback.ack'){if(this.playback.size>=64 && !this.playback.has(command.generation_id))throw new Error('播放确认积压，正在重连恢复');this.playback.set(command.generation_id,command);this.scheduleAck();return;}
    if(command.type==='heartbeat'){this.acknowledge().then(()=>this.emit(JSON.stringify({type:'heartbeat.pong',request_id:command.request_id}))).catch(error=>this.fail(error));return;}
    this.submit(command).catch(error=>this.fail(error));
  }
  async submit(command) {
    let body,headers;
    if(command.type==='audio.end'){
      const pcm=new Uint8Array(this.audioBytes);let offset=0;for(const part of this.audio){pcm.set(new Uint8Array(part),offset);offset+=part.byteLength;}this.audio=[];this.audioBytes=0;body=pcm.buffer;headers={'X-Command-Id':command.command_id,'X-Client-Seq':String(command.client_seq),'X-Connection-Epoch':String(this.epoch)};
    }else body={...command,connection_epoch:this.epoch};
    try{const response=await this.request('/commands',{body,headers});const ack=await response.json();this.expected=ack.expected_client_seq;await this.emit(JSON.stringify(ack));}
    catch(error){if(error.status===400 || error.status===413 || error.status===409 && !['stale_channel_connection','channel_sequence_conflict'].includes(error.code)){
      await this.emit(JSON.stringify({type:'command.nack',command_id:command.command_id,connection_epoch:this.epoch,expected_client_seq:this.expected,text:error.code || 'input_too_large',state:{not_accepted:true}}));return;
    }throw error;}
  }
  scheduleAck(){if(this.ackTimer || this.readyState!==1)return;this.ackTimer=setTimeout(()=>{this.ackTimer=null;this.acknowledge().catch(error=>this.fail(error));},100);}
  async acknowledge(){
    if(this.readyState!==1)return;this.ackNeeded=true;if(this.ackPromise)return this.ackPromise;
    return this.ackPromise=(async()=>{while(this.ackNeeded && this.readyState===1){this.ackNeeded=false;await this.request('/ack',{body:{connection_epoch:this.epoch,server_seq:this.lastAck}});for(const [run,command] of [...this.playback]){await this.request('/ack',{body:{connection_epoch:this.epoch,server_seq:this.lastAck,run_id:run,output_seq:command.output_seq || 0,discarded:Boolean(command.discarded)}});if(this.playback.get(run)===command)this.playback.delete(run);}}})().finally(()=>{this.ackPromise=null;});
  }
  fail(error){if(this.readyState!==1 || this.controller.signal.aborted)return;this.onerror?.(error);this.close();}
  close(){if(this.readyState===3)return;this.readyState=3;clearTimeout(this.ackTimer);clearTimeout(this.journalTimer);this.controller.abort();this.audio=[];this.playback.clear();this.onclose?.({code:1000});}
}
