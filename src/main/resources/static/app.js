import {DurableClient} from './durable-client.js';
const log = document.querySelector('#log'), status = document.querySelector('#status');
let generation = '', playbackContext, playAt = 0, recording, recordingTimer;
let modelConfig = {mode:'fake', server_tts:false};
const playing = new Map(), cancelled = new Set(), rows = new Map();
let pumping = false, playbackEpoch = 0;
function report(error) { const p = document.createElement('p'); p.textContent = error.message; log.append(p); }
async function enablePlayback() { if (!playbackContext) playbackContext = new AudioContext(); if (playbackContext.state !== 'running') await playbackContext.resume(); }
function clearPlayback() { playbackEpoch++;for (const {source} of playing.values()) { source.stopped = true;try { source.stop(); } catch (_) {} } playing.clear();playAt = 0; }
function render(state) {
  generation = state.runs.findLast(r => r.status === 'RUNNING' && !cancelled.has(r.id))?.id || '';
  document.querySelector('#reconnect-session').hidden=!client.connectionBlocked;
  document.querySelector('#retry-pending').hidden=!(state.pending.length && client.halted);
  const rejected=state.rejection,head=state.pending[0],panel=document.querySelector('#rejected-command');
  panel.hidden=!(rejected && head && client.halted);
  if(!panel.hidden){
    const safe=client.canResolveRejected();
    document.querySelector('#rejection-message').textContent={input:'这条输入被拒绝，可修正或丢弃后继续。',permission:'当前权限不足，可重新登录更新权限，再重试原消息。',quota:'当前配额不足，可在额度恢复后重试原消息。',protocol:'命令状态存在冲突，原消息已保留，不能直接修改或丢弃。'}[rejected.kind]+(safe?'':' 请先重试，以确认当前连接中的命令状态。');
    const editor=document.querySelector('#rejected-text');editor.hidden=head.type!=='text.submit' || rejected.kind==='protocol';
    if(panel.dataset.command!==head.command_id){editor.value=head.text || '';panel.dataset.command=head.command_id;}
    document.querySelector('#correct-rejected').hidden=editor.hidden;document.querySelector('#correct-rejected').disabled=!safe;
    document.querySelector('#discard-rejected').disabled=!client.canDiscardRejected();
    document.querySelector('#refresh-identity').hidden=!(client.authRequired && rejected.kind==='permission');
  }
  log.replaceChildren(); rows.clear();
  for (const run of state.runs) {
    const box = document.createElement('div'), input = document.createElement('p'), answer = document.createElement('p');
    input.textContent = `你：${run.input || '语音输入'}`;
    answer.textContent = `Agent：${run.text || run.partial_text || ''} [${run.status}]`;
    box.append(input,answer); rows.set(run.id,answer);
    if (['RECOVERY_REQUIRED','FAILED','CANCELLED'].includes(run.status)) {
      const retry = document.createElement('button'); retry.textContent = '重新执行（新任务）';
      retry.onclick = () => client.enqueue('run.retry',{run_id:run.id}).catch(report); box.append(retry);
    }
    log.append(box);
  }
  document.querySelector('#pending').textContent = `本地未确认命令 ${state.pending.length} · 已恢复事件 ${state.cursor} · 待播放片段 ${state.audio_pending?.length || 0}`;
  log.scrollTop = log.scrollHeight;
}
async function pumpPlayback() {
  if (client.stopped || pumping || !playbackContext || playbackContext.state !== 'running' || !client.state) return;
  pumping = true;const epoch = playbackEpoch;
  try {
    for (const meta of client.state.audio_pending) {
      if (playing.has(meta.seq) || cancelled.has(meta.generation)) continue;
      if (playAt - playbackContext.currentTime > 1) break;
      const record = await client.audio(meta.seq);if (!record) throw new Error('本机音频缓存缺失，不能跳过播放游标');
      const view = new DataView(record.bytes), buffer = playbackContext.createBuffer(1,record.length/2,24000), samples = buffer.getChannelData(0);
      for (let i = 0; i < samples.length; i++) samples[i] = view.getInt16(i*2,true)/32768;
      if (epoch !== playbackEpoch) return;
      if (cancelled.has(meta.generation) || !client.state.audio_pending.some(a => a.seq === meta.seq)) continue;
      const source = playbackContext.createBufferSource();source.buffer = buffer;source.connect(playbackContext.destination);
      playing.set(meta.seq,{source,meta});
      source.onended = () => { source.disconnect();if (source.stopped) playing.delete(meta.seq);else client.played(meta).catch(report).finally(() => playing.delete(meta.seq)); };
      const start = Math.max(playbackContext.currentTime+0.04,playAt);source.start(start);playAt = start+buffer.duration;
    }
  } catch(error) { report(error);clearPlayback(); } finally { pumping = false; }
}
setInterval(pumpPlayback,100);
async function interrupt(sendCommand=true) {
  const ids = new Set([...(client.state?.audio_pending || []).map(a => a.generation),...[...playing.values()].map(p => p.meta.generation)]);if (generation) ids.add(generation);clearPlayback();
  for (const id of ids) { cancelled.add(id);await client.discardAudio(id);if (sendCommand && client.state.runs.find(r => r.id === id)?.status === 'RUNNING') await client.enqueue('interrupt',{generation_id:id}); }
}
const client = new DurableClient({
  onConfig:config => { modelConfig=config; },
  authenticate:signal => new Promise(resolve => {
    const form=document.querySelector('#identity-login');form.hidden=false;
    status.textContent='请提供登录凭证';
    const finish=token=>{signal?.removeEventListener('abort',abort);form.onsubmit=null;form.hidden=true;document.querySelector('#identity-token').value='';resolve(token);};
    const abort=()=>finish('');signal?.addEventListener('abort',abort,{once:true});
    form.onsubmit=event=>{event.preventDefault();finish(document.querySelector('#identity-token').value.trim());};
  }),
  onState:render, onError:report,
  onStatus:text => { status.textContent = `${text} · ${modelConfig.mode === 'fake' ? '模拟模式' : 'OpenAI 兼容模式'}`; },
  onDisconnect:() => { clearPlayback(); generation = ''; },
  onAudio:() => pumpPlayback(),
  onEvent:async e => {
    if (e.type === 'generation.cancelled') {
      cancelled.add(e.generation_id);clearPlayback();await client.discardAudio(e.generation_id);
    }
    if (e.type === 'error') report(new Error(e.text));
    pumpPlayback();
  }
});
const canRecord = Boolean(window.isSecureContext && navigator.mediaDevices?.getUserMedia && window.AudioWorkletNode);
if (!canRecord) {
  document.querySelector('#record').disabled = true;
  document.querySelector('#record').title = '录音需要 HTTPS 或本机地址';
  document.querySelector('#recording-support').textContent = '当前地址支持文字聊天；录音需要 HTTPS 或本机地址。';
}
document.querySelector('#reconnect-session').onclick=()=>client.connect();
document.querySelector('#retry-pending').onclick=()=>client.retryPending().catch(report);
document.querySelector('#refresh-identity').onclick=()=>client.retryPending({refreshIdentity:true}).catch(report);
document.querySelector('#correct-rejected').onclick=()=>client.resolveRejected(document.querySelector('#rejected-text').value).catch(report);
document.querySelector('#discard-rejected').onclick=()=>client.resolveRejected().catch(report);
document.querySelector('#chat').onsubmit = async event => {
  event.preventDefault();
  try { const input=document.querySelector('#text');client.validateCommand('text.submit',{text:input.value});if (modelConfig.server_tts) await enablePlayback(); await interrupt(false); await client.enqueue('text.submit',{text:input.value}); input.value = ''; } catch(error) { report(error); }
};
document.querySelector('#stop').onclick = () => interrupt().catch(report);
document.querySelector('#enable-audio').onclick = () => enablePlayback().catch(report);
async function stopRecording() {
  if (!recording) return;
  clearTimeout(recordingTimer); const current = recording; recording = null;
  current.source.disconnect(); current.worklet.disconnect(); current.stream.getTracks().forEach(track => track.stop()); await current.context.close();
  document.querySelector('#record').textContent = '开始录音';
  if (!current.size) return;
  const audio = new Uint8Array(current.size); let offset = 0;
  for (const part of current.chunks) { audio.set(new Uint8Array(part),offset); offset += part.byteLength; }
  await client.enqueue('audio.end',{audio:audio.buffer});
}
document.querySelector('#record').onclick = async () => {
  if (!canRecord) { report(new Error('录音需要 HTTPS 或本机地址，当前可使用文字聊天')); return; }
  if (recording) { await stopRecording().catch(report); return; }
  let stream, context;
  try {
    if (modelConfig.server_tts) await enablePlayback(); await interrupt();
    stream = await navigator.mediaDevices.getUserMedia({audio:{echoCancellation:true,noiseSuppression:true},video:false});
    context = new AudioContext({sampleRate:16000}); if (context.sampleRate !== 16000) throw new Error('不支持 16 kHz 采集');
    await context.audioWorklet.addModule('/pcm-worklet.js');
    const source = context.createMediaStreamSource(stream), worklet = new AudioWorkletNode(context,'pcm-capture');
    recording = {stream,context,source,worklet,chunks:[],size:0};
    worklet.port.onmessage = ({data}) => {
      if (!recording) return;
      if (recording.size+data.byteLength > 960000) { stopRecording().catch(report); return; }
      recording.chunks.push(data); recording.size += data.byteLength;
    };
    source.connect(worklet); worklet.connect(context.destination); await context.resume();
    document.querySelector('#record').textContent = '结束录音并可靠提交'; recordingTimer = setTimeout(() => stopRecording().catch(report),29000);
  } catch(error) { report(error); stream?.getTracks().forEach(t => t.stop()); await context?.close(); recording = null; }
};
client.start().catch(error=>{if(!client.stopped || error.name!=='AbortError')report(error);});
window.addEventListener('pageshow',event=>{if(event.persisted)location.reload();});
