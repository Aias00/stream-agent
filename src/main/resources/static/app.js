const log = document.querySelector('#log');
const status = document.querySelector('#status');
let ws, generation = '', reply, recording, recordingTimer;
const cancelled = new Set();
function line(text) { const p = document.createElement('p'); p.textContent = text; log.append(p); log.scrollTop = log.scrollHeight; return p; }
function send(data) { if (ws?.readyState !== WebSocket.OPEN) throw new Error('连接尚未就绪'); ws.send(JSON.stringify(data)); }
function interrupt() {
  window.speechSynthesis?.cancel();
  if (generation) { cancelled.add(generation); send({type:'interrupt', generation_id:generation}); }
}
function connect() {
  ws = new WebSocket(`${location.protocol === 'https:' ? 'wss:' : 'ws:'}//${location.host}/ws`);
  ws.onopen = () => { status.textContent = '已连接 · 模拟模型'; };
  ws.onmessage = ({data}) => {
    const e = JSON.parse(data);
    if (e.type === 'generation.started') { generation = e.generation_id; reply = line('Agent：'); }
    if (cancelled.has(e.generation_id) && e.type !== 'generation.cancelled') return;
    if (e.type === 'text.delta' && e.generation_id === generation) reply.textContent += e.text;
    if (e.type === 'transcript.final') line(e.text);
    if (e.type === 'error') line('错误：' + e.text);
    if (e.type === 'generation.cancelled') { if (e.generation_id === generation) { reply.textContent += ' [已打断]'; generation = ''; } }
    if (e.type === 'text.final' && document.querySelector('#speak').checked && window.speechSynthesis) {
      const speech = new SpeechSynthesisUtterance(e.text); speech.lang = 'zh-CN'; speechSynthesis.speak(speech);
    }
    if (e.type === 'generation.completed' && e.generation_id === generation) generation = '';
    log.scrollTop = log.scrollHeight;
  };
  ws.onclose = () => { status.textContent = '已断开，2 秒后重连（历史不恢复）'; stopRecording(false); window.speechSynthesis?.cancel(); generation = ''; setTimeout(connect, 2000); };
  ws.onerror = () => { status.textContent = '连接错误'; };
}
setInterval(() => { if (ws?.readyState === WebSocket.OPEN) send({type:'heartbeat'}); }, 15000);
document.querySelector('#chat').onsubmit = event => {
  event.preventDefault();
  try { interrupt(); const input = document.querySelector('#text'); send({type:'text.submit', request_id:crypto.randomUUID(), text:input.value}); line('你：' + input.value); input.value = ''; }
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
