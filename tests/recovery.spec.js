import {test,expect} from '@playwright/test';
import {spawn} from 'node:child_process';
import {mkdtempSync,openSync,closeSync,existsSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {once} from 'node:events';
import net from 'node:net';

let processHandle, origin, directory, port;
const java = process.env.JAVA_HOME ? join(process.env.JAVA_HOME,'bin/java') : existsSync('/opt/homebrew/opt/openjdk@21/bin/java') ? '/opt/homebrew/opt/openjdk@21/bin/java' : 'java';
async function stop() {
  if (processHandle && processHandle.exitCode === null) { const exited = once(processHandle,'exit'); processHandle.kill('SIGKILL'); await exited; }
  processHandle = null;
}
async function start() {
  const fd = openSync(join(directory,`server-${Date.now()}.log`),'a');
  processHandle = spawn(java,['-jar','target/stream-agent-0.1.0-SNAPSHOT.jar',`--server.port=${port}`,'--agent.grpc.port=0','--agent.models.mode=fake','--agent.kafka.enabled=false','--agent.worker.lease-ms=1000','--agent.worker.renew-ms=200',`--spring.datasource.url=jdbc:h2:file:${join(directory,'database')};MODE=MySQL;WRITE_DELAY=0;DB_CLOSE_ON_EXIT=FALSE`],{stdio:['ignore',fd,fd]});
  closeSync(fd);
  await expect.poll(async () => { try { return (await fetch(origin+'/api/config')).status; } catch (_) { return 0; } },{timeout:25000}).toBe(200);
}
test.beforeAll(async () => {
  directory = mkdtempSync(join(tmpdir(),'stream-agent-browser-'));
  const socket = net.createServer(); await new Promise(resolve => socket.listen(0,'127.0.0.1',resolve)); port = socket.address().port; await new Promise(resolve => socket.close(resolve));
  origin = `http://127.0.0.1:${port}`; await start();
});
test.afterAll(stop);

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
  await page.locator('#text').fill('刷新后保留的第一轮');await page.locator('#chat button').click();
  await expect(page.locator('#log')).toContainText('COMPLETED');await expect(page.locator('#pending')).toContainText('本地未确认命令 0');
  await page.reload();await expect(page.locator('#status')).toContainText('已连接');await expect(page.locator('#log')).toContainText('刷新后保留的第一轮');
  expect(await page.locator('#log > div').count()).toBe(1);
  dropAck = true;
  await page.locator('#text').fill('ACK丢失然后强杀');await page.locator('#chat button').click();
  await expect(page.locator('#log')).toContainText('RUNNING');await expect(page.locator('#pending')).toContainText('本地未确认命令 1');
  await stop();await start();
  await expect(page.locator('#pending')).toContainText('本地未确认命令 0',{timeout:15000});
  await expect(page.locator('#log')).toContainText('RECOVERY_REQUIRED');expect(await page.locator('#log > div').count()).toBe(2);
  await page.getByRole('button',{name:'重新执行（新任务）'}).click();
  await expect(page.locator('#log > div').last()).toContainText('COMPLETED');expect(await page.locator('#log > div').count()).toBe(3);
  await stop();await expect(page.locator('#status')).toContainText('中断');
  await page.locator('#text').fill('服务离线时写入本地发件箱');await page.locator('#chat button').click();
  await expect(page.locator('#pending')).toContainText('本地未确认命令 1');
  await start();await page.reload();
  await expect(page.locator('#status')).toContainText('已连接',{timeout:15000});
  await expect(page.locator('#pending')).toContainText('本地未确认命令 0');
  await expect(page.locator('#log > div').last()).toContainText('COMPLETED');expect(await page.locator('#log > div').count()).toBe(4);
  const second = await context.newPage();await second.goto(origin);await expect(second.locator('#log')).toContainText('另一个标签页');await second.close();
  await page.reload();await expect(page.locator('#status')).toContainText('已连接');expect(await page.locator('#log > div').count()).toBe(4);
});
