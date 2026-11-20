import {test,expect} from '@playwright/test';
import {spawn} from 'node:child_process';
import {mkdtempSync,openSync,closeSync,existsSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {once} from 'node:events';
import net from 'node:net';
import http from 'node:http';

let processHandle, origin, directory, port, upstream, releaseCrash=false, crashRequests=0;
const java = process.env.JAVA_HOME ? join(process.env.JAVA_HOME,'bin/java') : existsSync('/opt/homebrew/opt/openjdk@21/bin/java') ? '/opt/homebrew/opt/openjdk@21/bin/java' : 'java';
async function stop() {
  if (processHandle && processHandle.exitCode === null) { const exited = once(processHandle,'exit'); processHandle.kill('SIGKILL'); await exited; }
  processHandle = null;
}
async function start() {
  const fd = openSync(join(directory,`server-${Date.now()}.log`),'a');
  processHandle = spawn(java,['-jar',(process.env.AGENT_TEST_JAR || 'target/stream-agent-0.1.0-SNAPSHOT.jar'),`--server.port=${port}`,'--agent.grpc.port=0','--agent.models.mode=compatible',`--agent.models.base-url=http://127.0.0.1:${upstream.address().port}/v1`,'--agent.models.chat-model=recovery-fixture','--agent.models.tts-enabled=false','--agent.kafka.enabled=false','--agent.worker.lease-ms=1000','--agent.worker.renew-ms=200',`--spring.datasource.url=jdbc:h2:file:${join(directory,'database')};MODE=MySQL;WRITE_DELAY=0;MAX_COMPACT_TIME=60000;DB_CLOSE_ON_EXIT=FALSE`],{stdio:['ignore',fd,fd]});
  closeSync(fd);
  await expect.poll(async () => { try { return (await fetch(origin+'/api/config')).status; } catch (_) { return 0; } },{timeout:25000}).toBe(200);
}
test.beforeAll(async () => {
  upstream=http.createServer((request,response)=>{
    let body='';request.on('data',chunk=>body+=chunk);request.on('end',()=>{
      const input=JSON.parse(body),text=input.messages.filter(message=>message.role==='user').at(-1).content;
      if(text==='ACK丢失然后强杀'){crashRequests++;if(!releaseCrash)return;}
      response.writeHead(200,{'Content-Type':'text/event-stream'});
      response.end('data: '+JSON.stringify({choices:[{delta:{content:'已收到：'+text},finish_reason:null}]})+'\n\ndata: [DONE]\n\n');
    });
  });await new Promise(resolve=>upstream.listen(0,'127.0.0.1',resolve));
  directory = mkdtempSync(join(tmpdir(),'stream-agent-browser-'));
  const socket = net.createServer(); await new Promise(resolve => socket.listen(0,'127.0.0.1',resolve)); port = socket.address().port; await new Promise(resolve => socket.close(resolve));
  origin = `http://127.0.0.1:${port}`; await start();
});
test.afterAll(async()=>{await stop();upstream?.closeAllConnections();await new Promise(resolve=>upstream.close(resolve));});

test('IndexedDB outbox, lost ACK, browser reload and server hard restart',async ({page,context}) => {
  let dropAck = false;
  await page.routeWebSocket('**/ws',route => {
    const server = route.connectToServer();
    server.onMessage(message => {
      if (typeof message === 'string') {
        const event = JSON.parse(message);
        if (dropAck && event.type === 'command.ack') { dropAck = false; return; }
      }
      route.send(message);
    });
  });
  await page.goto(origin); await expect(page.locator('#status')).toContainText('已连接');
  await page.locator('#text').fill('刷新后保留的第一轮');await page.locator('#send').click();
  await expect(page.locator('[data-run-id]').last()).toHaveAttribute('data-run-status','COMPLETED');await expect(page.locator('#pending')).toContainText('本地未确认命令 0');
  await page.reload();await expect(page.locator('#status')).toContainText('已连接');await expect(page.locator('#log')).toContainText('刷新后保留的第一轮');
  expect(await page.locator('[data-run-id]').count()).toBe(1);
  dropAck = true;
  await page.locator('#text').fill('ACK丢失然后强杀');await page.locator('#send').click();
  await expect(page.locator('[data-run-id]').last()).toHaveAttribute('data-run-status','RUNNING');await expect(page.locator('#pending')).toContainText('本地未确认命令 1');
  await expect.poll(()=>crashRequests).toBe(1);
  await stop();await start();
  await expect(page.locator('#pending')).toContainText('本地未确认命令 0',{timeout:15000});
  await expect(page.locator('[data-run-id]').last()).toHaveAttribute('data-run-status','RECOVERY_REQUIRED');expect(await page.locator('[data-run-id]').count()).toBe(2);
  expect(crashRequests).toBe(1);releaseCrash=true;
  await page.getByRole('button',{name:'重新执行（新任务）'}).click();
  await expect(page.locator('[data-run-id]').last()).toHaveAttribute('data-run-status','COMPLETED');expect(await page.locator('[data-run-id]').count()).toBe(3);
  await stop();await expect(page.locator('#status')).toContainText('中断');
  await page.locator('#text').fill('服务离线时写入本地发件箱');await page.locator('#send').click();
  await expect(page.locator('#pending')).toContainText('本地未确认命令 1');
  await start();await page.reload();
  await expect(page.locator('#status')).toContainText('已连接',{timeout:15000});
  await expect(page.locator('#pending')).toContainText('本地未确认命令 0');
  await expect(page.locator('[data-run-id]').last()).toHaveAttribute('data-run-status','COMPLETED');expect(await page.locator('[data-run-id]').count()).toBe(4);
  const second = await context.newPage();await second.goto(origin);await expect(second.locator('#log')).toContainText('另一个标签页');await second.close();
  await page.reload();await expect(page.locator('#status')).toContainText('已连接');expect(await page.locator('[data-run-id]').count()).toBe(4);
});

test('heartbeat detects an open but silent connection and replays text without duplicate commands',async ({page}) => {
  let connections = 0, blackhole = false, pongs = 0;
  await page.route('**/api/config',async route => {
    const response = await route.fetch();const config = await response.json();
    config.transport = {...config.transport,heartbeat_interval_ms:200,heartbeat_timeout_ms:800,connect_timeout_ms:5000};
    await route.fulfill({response,json:config});
  });
  await page.routeWebSocket('**/ws',route => {
    connections++;
    if (connections > 1) blackhole = false;
    const server = route.connectToServer();
    server.onMessage(message => {
      if (typeof message === 'string' && JSON.parse(message).type === 'heartbeat.pong') pongs++;
      if (!blackhole) route.send(message);
    });
  });
  await page.goto(origin);await expect(page.locator('#status')).toContainText('已连接');
  await expect.poll(() => pongs).toBeGreaterThan(0);
  blackhole = true;
  await page.locator('#text').fill('半开连接后补回的文字');await page.locator('#send').click();
  await expect.poll(() => connections,{timeout:10000}).toBeGreaterThan(1);
  await expect(page.locator('#pending')).toContainText('本地未确认命令 0');
  await expect(page.locator('[data-run-id]').last()).toHaveAttribute('data-run-status','COMPLETED');
  expect(await page.locator('[data-run-id]').count()).toBe(1);
  await expect(page.locator('#log')).toContainText('半开连接后补回的文字');
  const delays = await page.evaluate(async () => {
    const {reconnectDelay} = await import('/durable-client.js');
    return [reconnectDelay(0,() => 0),reconnectDelay(1,() => 1),reconnectDelay(100,() => 0),reconnectDelay(100,() => 1)];
  });
  expect(delays).toEqual([500,2000,15000,30000]);
});

test('server probes keep a background page connected with its heartbeat timer suspended',async ({page,context}) => {
  test.setTimeout(90000);
  let connections=0,probes=0,replies=0;
  await page.addInitScript(()=>{
    const interval=window.setInterval.bind(window);
    // Deterministically model background throttling without depending on Chrome's grace period.
    window.setInterval=(callback,delay,...args)=>interval(delay===1000?()=>{}:callback,delay,...args);
  });
  await page.routeWebSocket('**/ws',route=>{
    connections++;
    const server=route.connectToServer();
    server.onMessage(message=>{
      if(typeof message==='string' && JSON.parse(message).type==='heartbeat.ping')probes++;
      route.send(message);
    });
    route.onMessage(message=>{
      if(typeof message==='string' && JSON.parse(message).type==='heartbeat')replies++;
      server.send(message);
    });
  });
  await page.goto(origin);await expect(page.locator('#status')).toContainText('已连接');
  const foreground=await context.newPage();await foreground.goto('about:blank');await foreground.bringToFront();
  // Four server probes span 60 seconds, beyond the unchanged 45-second idle deadline.
  await expect.poll(()=>replies,{timeout:70000,intervals:[1000]}).toBeGreaterThanOrEqual(4);
  expect(probes).toBeGreaterThanOrEqual(4);expect(connections).toBe(1);
  await expect(page.locator('#status')).toContainText('已连接');
  await expect(page.locator('#pending')).toContainText('本地未确认命令 0');
  expect(await page.locator('[data-run-id]').count()).toBe(0);
  await foreground.close();
});
