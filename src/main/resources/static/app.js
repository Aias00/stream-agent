const log = document.querySelector('#log');
const status = document.querySelector('#status');
let ws, generation = '', reply, recording, recordingTimer;
const cancelled = new Set();
let modelConfig = {mode:'fake', server_tts:false};
let playbackContext, playAt = 0;
const playing = new Set();
async function enablePlayback() {
  if (!playbackContext) playbackContext = new AudioContext();
  if (playbackContext.state !== 'running') await playbackContext.resume();
}
function clearPlayback() {
  for (const source of playing) { try { source.stop(); } catch (_) {} }
  playing.clear(); playAt = 0;
}
function playPacket(data) {
  const view = new DataView(data);
  if (view.byteLength < 40 || view.getUint8(0) !== 1 || view.getUint8(1) !== 2) throw new Error('无效音频头');
  const hex = Array.from(new Uint8Array(data, 4, 16), n => n.toString(16).padStart(2,'0')).join('');
  const id = `${hex.slice(0,8)}-${hex.slice(8,12)}-${hex.slice(12,16)}-${hex.slice(16,20)}-${hex.slice(20)}`;
  if (id !== generation || cancelled.has(id)) return;
  const length = view.getUint32(36);
  if (length !== data.byteLength - 40 || length % 2) throw new Error('无效 PCM 数据');
  if (!playbackContext || playbackContext.state !== 'running') throw new Error('请先点击发送或录音以启用音频');
  const start = Math.max(playbackContext.currentTime + 0.04, playAt);
  if (start - playbackContext.currentTime > 2) throw new Error('音频播放积压超过 2 秒');
  const buffer = playbackContext.createBuffer(1, length / 2, 24000);
  const samples = buffer.getChannelData(0);
  for (let i = 0; i < samples.length; i++) samples[i] = view.getInt16(40 + i * 2, true) / 32768;
  const source = playbackContext.createBufferSource(); source.buffer = buffer;
  source.connect(playbackContext.destination); playing.add(source);
  source.onended = () => { playing.delete(source); source.disconnect(); };
  source.start(start); playAt = start + buffer.duration;
}
function line(text) { const p = document.createElement('p'); p.textContent = text; log.append(p); log.scrollTop = log.scrollHeight; return p; }
function send(data) { if (ws?.readyState !== WebSocket.OPEN) throw new Error('连接尚未就绪'); ws.send(JSON.stringify(data)); }
function interrupt() {
  window.speechSynthesis?.cancel(); clearPlayback();
  if (generation) { cancelled.add(generation); if (cancelled.size > 256) cancelled.delete(cancelled.values().next().value); send({type:'interrupt', generation_id:generation}); }
}
function connect() {
  ws = new WebSocket(`${location.protocol === 'https:' ? 'wss:' : 'ws:'}//${location.host}/ws`);
  ws.binaryType = 'arraybuffer';
  ws.onopen = async () => {
    try { modelConfig = await fetch('/api/config').then(r => r.json()); } catch (_) {}
    status.textContent = `已连接 · ${modelConfig.mode === 'fake' ? '模拟模型' : 'OpenAI 兼容接口'}${modelConfig.server_tts ? ' · 服务端语音' : ''}`;
    document.querySelector('#speak').disabled = modelConfig.server_tts;
  };
  ws.onmessage = ({data}) => {
    if (data instanceof ArrayBuffer) {
      try { playPacket(data); } catch (error) { line('播放失败：' + error.message); interrupt(); }
      return;
    }
    const e = JSON.parse(data);
    if (e.type === 'generation.started') { clearPlayback(); generation = e.generation_id; reply = line('Agent：'); }
    if (cancelled.has(e.generation_id) && e.type !== 'generation.cancelled') return;
    if (e.type === 'text.delta' && e.generation_id === generation) reply.textContent += e.text;
    if (e.type === 'transcript.final') line(e.text);
    if (e.type === 'error') line('错误：' + e.text);
    if (e.type === 'generation.failed') { line('生成失败：' + e.text); clearPlayback(); generation = ''; }
    if (e.type === 'generation.cancelled') { if (e.generation_id === generation) { reply.textContent += ' [已打断]'; generation = ''; } }
    if (e.type === 'text.final' && !modelConfig.server_tts && document.querySelector('#speak').checked && window.speechSynthesis) {
      const speech = new SpeechSynthesisUtterance(e.text); speech.lang = 'zh-CN'; speechSynthesis.speak(speech);
    }
    if (e.type === 'generation.completed' && e.generation_id === generation) generation = '';
    log.scrollTop = log.scrollHeight;
  };
  ws.onclose = () => { status.textContent = '已断开，2 秒后重连（历史不恢复）'; stopRecording(false); window.speechSynthesis?.cancel(); clearPlayback(); generation = ''; setTimeout(connect, 2000); };
  ws.onerror = () => { status.textContent = '连接错误'; };
}
setInterval(() => { if (ws?.readyState === WebSocket.OPEN) send({type:'heartbeat'}); }, 15000);
document.querySelector('#chat').onsubmit = async event => {
  event.preventDefault();
  try { if (modelConfig.server_tts) await enablePlayback(); interrupt(); const input = document.querySelector('#text'); send({type:'text.submit', request_id:crypto.randomUUID(), text:input.value}); line('你：' + input.value); input.value = ''; }
  catch (error) { line(error.message); }
};
document.querySelector('#stop').onclick = () => { try { interrupt(); } catch (error) { line(error.message); } };
async function stopRecording(submit = true) {
  if (!recording) return;
  clearTimeout(recordingTimer);
  const current = recording; recording = null;
  current.source.disconnect(); current.worklet.disconnect();
  current.stream.getTracks().forEach(track => track.stop());
  await current.context.close();
  document.querySelector('#record').textContent = '开始录音';
  if (submit && ws?.readyState === WebSocket.OPEN) send({type:'audio.end'});
}
document.querySelector('#record').onclick = async () => {
  if (recording) { await stopRecording(); return; }
  let stream, context;
  try {
    if (modelConfig.server_tts) await enablePlayback();
    interrupt();
    if (ws?.readyState !== WebSocket.OPEN) throw new Error('连接尚未就绪');
    stream = await navigator.mediaDevices.getUserMedia({audio:{echoCancellation:true, noiseSuppression:true},video:false});
    context = new AudioContext({sampleRate:16000});
    if (context.sampleRate !== 16000) throw new Error('当前浏览器不支持 16 kHz AudioContext');
    await context.audioWorklet.addModule('/pcm-worklet.js');
    const source = context.createMediaStreamSource(stream);
    const worklet = new AudioWorkletNode(context, 'pcm-capture');
    recording = {stream, context, source, worklet};
    worklet.port.onmessage = ({data}) => {
      if (!recording) return;
      if (ws.readyState !== WebSocket.OPEN || ws.bufferedAmount > 32000) { line('音频上行积压，已停止录音'); stopRecording(); return; }
      ws.send(data);
    };
    source.connect(worklet); worklet.connect(context.destination);
    await context.resume(); document.querySelector('#record').textContent = '结束录音并发送';
    recordingTimer = setTimeout(() => stopRecording(), 29000);
  } catch (error) { line('录音失败：' + error.message); if (recording) await stopRecording(false); else { stream?.getTracks().forEach(track => track.stop()); await context?.close(); } }
};
connect();
