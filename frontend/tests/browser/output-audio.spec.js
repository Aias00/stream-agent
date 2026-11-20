import {test,expect} from '@playwright/test';
import {spawn} from 'node:child_process';
import {mkdtempSync,openSync,closeSync,existsSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {once} from 'node:events';
import http from 'node:http';
import net from 'node:net';

let processHandle, upstream, origin, directory, port;
const java = process.env.JAVA_HOME ? join(process.env.JAVA_HOME,'bin/java') : existsSync('/opt/homebrew/opt/openjdk@21/bin/java') ? '/opt/homebrew/opt/openjdk@21/bin/java' : 'java';
async function killApp() { if (processHandle?.exitCode === null) { const exited = once(processHandle,'exit');processHandle.kill('SIGKILL');await exited; } }
async function stop() { await killApp(); if (upstream) await new Promise(resolve => upstream.close(resolve)); }
async function startApp() {
  const fd = openSync(join(directory,'server.log'),'a');
  processHandle = spawn(java,['-jar',(process.env.AGENT_TEST_JAR || 'target/stream-agent-0.1.0-SNAPSHOT.jar'),`--server.port=${port}`,'--agent.grpc.port=0','--agent.models.mode=compatible',`--agent.models.base-url=http://127.0.0.1:${upstream.address().port}/v1`,'--agent.models.chat-model=fixture','--agent.models.tts-model=fixture','--agent.models.tts-enabled=true','--agent.kafka.enabled=false',`--agent.output.blob-dir=${join(directory,'audio')}`,`--spring.datasource.url=jdbc:h2:file:${join(directory,'database')};MODE=MySQL;WRITE_DELAY=0;MAX_COMPACT_TIME=60000;DB_CLOSE_ON_EXIT=FALSE`],{stdio:['ignore',fd,fd]});closeSync(fd);
  await expect.poll(async () => {try{return (await fetch(origin+'/api/config')).status;}catch(_){return 0;}},{timeout:25000}).toBe(200);
}
test.beforeAll(async () => {
  directory = mkdtempSync(join(tmpdir(),'stream-agent-audio-'));
  const socket = net.createServer();await new Promise(resolve => socket.listen(0,'127.0.0.1',resolve));port = socket.address().port;await new Promise(resolve => socket.close(resolve));origin = `http://127.0.0.1:${port}`;
  upstream = http.createServer((req,res) => {
    req.resume();req.on('end',() => {
      if (req.url === '/v1/chat/completions') { res.writeHead(200,{'Content-Type':'text/event-stream'});res.end('data: {"choices":[{"delta":{"content":"可靠语音输出"}}]}\n\ndata: [DONE]\n\n'); }
      else if (req.url === '/v1/audio/speech') { res.writeHead(200,{'Content-Type':'application/octet-stream'});res.end(Buffer.alloc(96000)); }
      else {res.writeHead(404);res.end();}
    });
  });
  await new Promise(resolve => upstream.listen(0,'127.0.0.1',resolve));
  await startApp();
});
test.afterAll(stop);
async function state(page) {return page.evaluate(() => new Promise((resolve,reject) => {const request = indexedDB.open('stream-agent-v2',2);request.onsuccess = () => {const db = request.result;const read = db.transaction('state').objectStore('state').get('session');read.onsuccess = () => {resolve(read.result);db.close();};read.onerror = () => reject(read.error);};}));}

test('duplicate PCM frames save once and unplayed audio survives refresh',async ({page,browser}) => {
  await page.routeWebSocket('**/ws',route => {const server = route.connectToServer();server.onMessage(message => {route.send(message);if (typeof message !== 'string' || JSON.parse(message).type === 'text.delta') route.send(message);});});
  await page.goto(origin);await expect(page.locator('#status')).toContainText('已连接');
  await page.locator('#text').fill('测试音频可靠恢复');await page.locator('#send').click();
  await expect.poll(async () => (await state(page)).runs[0]?.partial_text).toBe('可靠语音输出');await page.reload();
  await expect(page.locator('#status')).toContainText('已连接');await expect(page.locator('[data-run-id]').last()).toHaveAttribute('data-run-status','COMPLETED');
  const before = await state(page);expect(before.audio_pending.length).toBeGreaterThan(0);expect(new Set(before.audio_pending.map(a => a.seq)).size).toBe(before.audio_pending.length);
  await page.reload();await expect(page.locator('#status')).toContainText('已连接');
  const restored = await state(page);expect(restored.audio_pending).toEqual(before.audio_pending);
  await killApp();await startApp();await expect(page.locator('#status')).toContainText('已连接',{timeout:15000});expect((await state(page)).audio_pending).toEqual(before.audio_pending);
  await page.locator('details.voice-options > summary').click();await page.getByRole('button',{name:'启用语音播放'}).click();
  await expect.poll(async () => (await state(page)).audio_pending.length,{timeout:10000}).toBe(0);
  const played = await state(page);expect(Object.values(played.played).some(seq => seq > 0)).toBe(true);
  await expect.poll(async () => {
    const snapshot = await page.evaluate(async credentials => (await fetch('/api/sessions/'+credentials.session_id,{headers:{Authorization:'Bearer '+credentials.resume_token,'X-Client-Stream':credentials.client_stream_id}})).json(),played.credentials);
    return snapshot.runs[0].played_output_seq;
  }).toBe(Object.values(played.played)[0]);
  const cursor = played.cursor;await page.reload();await expect(page.locator('#status')).toContainText('已连接');expect((await state(page)).cursor).toBe(cursor);expect((await state(page)).audio_pending).toEqual([]);
  await page.close();
  const fresh = await browser.newContext();const reader = await fresh.newPage();await reader.goto(origin);
  const replay = await reader.evaluate(credentials => new Promise((resolve,reject) => {
    const ws = new WebSocket(`ws://${location.host}/ws`);ws.binaryType = 'arraybuffer';let bytes = 0, cursor = 0, text = '';
    const timer = setTimeout(() => {ws.close();reject(new Error('output replay timeout'));},15000);
    ws.onopen = () => ws.send(JSON.stringify({type:'session.resume',...credentials,last_server_seq:0}));
    ws.onmessage = ({data}) => {
      let seq;
      if (data instanceof ArrayBuffer) {const frame = new DataView(data);bytes += frame.getUint32(36);seq = Number(frame.getBigUint64(40));}
      else {const event = JSON.parse(data);if (event.type === 'session.ready') {clearTimeout(timer);ws.close();resolve({bytes,text});return;}seq = event.server_seq;if (event.type === 'text.delta') text += event.text;}
      if (seq > 0) {if (seq !== cursor+1) {reject(new Error('sequence gap'));ws.close();return;}cursor = seq;ws.send(JSON.stringify({type:'event.ack',server_seq:cursor}));}
    };
  }),played.credentials);
  expect(replay.bytes).toBe(96000);expect(replay.text).toBe('可靠语音输出');await fresh.close();
});
