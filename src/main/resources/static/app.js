import {DurableClient} from './durable-client.js';
const log = document.querySelector('#log'), status = document.querySelector('#status');
let generation = '', playbackContext, playAt = 0, recording, recordingTimer;
let modelConfig = {mode:'fake', server_tts:false};
const playing = new Set(), cancelled = new Set(), partial = new Map(), rows = new Map();
function report(error) { const p = document.createElement('p'); p.textContent = error.message; log.append(p); }
async function enablePlayback() { if (!playbackContext) playbackContext = new AudioContext(); if (playbackContext.state !== 'running') await playbackContext.resume(); }
function clearPlayback() { for (const source of playing) { try { source.stop(); } catch (_) {} } playing.clear(); playAt = 0; }
function render(state) {
  generation = state.runs.findLast(r => r.status === 'RUNNING' && !cancelled.has(r.id))?.id || '';
  log.replaceChildren(); rows.clear();
  for (const run of state.runs) {
    const box = document.createElement('div'), input = document.createElement('p'), answer = document.createElement('p');
    input.textContent = `你：${run.input || '语音输入'}`;
    answer.textContent = `Agent：${run.text || partial.get(run.id) || ''} [${run.status}]`;
    box.append(input,answer); rows.set(run.id,answer);
    if (['RECOVERY_REQUIRED','FAILED','CANCELLED'].includes(run.status)) {
      const retry = document.createElement('button'); retry.textContent = '重新执行（新任务）';
      retry.onclick = () => client.enqueue('run.retry',{run_id:run.id}).catch(report); box.append(retry);
    }
    log.append(box);
  }
  document.querySelector('#pending').textContent = `本地未确认命令 ${state.pending.length} · 已恢复事件 ${state.cursor}`;
  log.scrollTop = log.scrollHeight;
}
function playPacket(data) {
  const view = new DataView(data);
  if (view.byteLength < 40 || view.getUint8(0) !== 1 || view.getUint8(1) !== 2) throw new Error('无效音频头');
  const hex = Array.from(new Uint8Array(data,4,16),n => n.toString(16).padStart(2,'0')).join('');
  const id = `${hex.slice(0,8)}-${hex.slice(8,12)}-${hex.slice(12,16)}-${hex.slice(16,20)}-${hex.slice(20)}`;
  if (id !== generation || cancelled.has(id) || !playbackContext || playbackContext.state !== 'running') return;
  const length = view.getUint32(36);
  if (length !== data.byteLength - 40 || length % 2) throw new Error('无效 PCM 数据');
  const start = Math.max(playbackContext.currentTime + 0.04,playAt);
  if (start - playbackContext.currentTime > 2) throw new Error('音频播放积压超过 2 秒');
  const buffer = playbackContext.createBuffer(1,length/2,24000), samples = buffer.getChannelData(0);
  for (let i = 0; i < samples.length; i++) samples[i] = view.getInt16(40+i*2,true)/32768;
  const source = playbackContext.createBufferSource(); source.buffer = buffer; source.connect(playbackContext.destination); playing.add(source);
  source.onended = () => { playing.delete(source); source.disconnect(); }; source.start(start); playAt = start+buffer.duration;
}
async function interrupt() {
  clearPlayback();
  if (generation) { cancelled.add(generation); if (cancelled.size > 256) cancelled.delete(cancelled.values().next().value); await client.enqueue('interrupt',{generation_id:generation}); }
}
const client = new DurableClient({
  onState:render, onError:report,
  onStatus:text => { status.textContent = `${text} · ${modelConfig.mode === 'fake' ? '模拟模式' : 'OpenAI 兼容模式'}`; },
  onDisconnect:() => { clearPlayback(); generation = ''; partial.clear(); },
  onAudio:data => { try { playPacket(data); } catch(error) { report(error); interrupt().catch(report); } },
  onEvent:e => {
    if (e.type === 'generation.started') { clearPlayback(); generation = e.generation_id; }
    if (cancelled.has(e.generation_id) && e.type === 'text.delta') return;
    if (e.type === 'text.delta') { const text = (partial.get(e.generation_id) || '') + e.text; partial.set(e.generation_id,text); const row = rows.get(e.generation_id); if (row) row.textContent = 'Agent：'+text+' [RUNNING]'; }
    if (['generation.completed','generation.cancelled','generation.failed','run.recovery_required'].includes(e.type)) { partial.delete(e.generation_id); if (generation === e.generation_id) generation = ''; if (e.type !== 'generation.completed') clearPlayback(); }
    if (e.type === 'error') report(new Error(e.text));
  }
});
document.querySelector('#chat').onsubmit = async event => {
  event.preventDefault();
  try { if (modelConfig.server_tts) await enablePlayback(); clearPlayback(); const input = document.querySelector('#text'); await client.enqueue('text.submit',{text:input.value}); input.value = ''; } catch(error) { report(error); }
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
fetch('/api/config').then(r => r.json()).then(config => { modelConfig = config; return client.start(); }).catch(report);
