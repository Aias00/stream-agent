import {adminNavigate} from "./browser-controls.js";
import {test,expect} from '@playwright/test';
import {spawn} from 'node:child_process';
import {mkdtempSync,openSync,closeSync,rmSync,mkdirSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {once} from 'node:events';
import {createHmac} from 'node:crypto';
import net from 'node:net';

const secret='capability-gaps-browser-secret-at-least-32-bytes';
const adminKey='capability-gaps-browser-admin-key-at-least-32-bytes';
const title='为这个需求起草 Agent';
const servers=[];
let enabled,disabled;
function token(){const a=Buffer.from(JSON.stringify({alg:'HS256',typ:'JWT'})).toString('base64url'),b=Buffer.from(JSON.stringify({iss:'gaps-browser',aud:'stream-agent',sub:'alice',tenant_id:'gaps-browser',scope:'runs:read runs:execute runs:cancel',exp:Math.floor(Date.now()/1000)+3600})).toString('base64url');return `${a}.${b}.${createHmac('sha256',secret).update(a+'.'+b).digest('base64url')}`;}
async function port(){const socket=net.createServer();await new Promise(r=>socket.listen(0,'127.0.0.1',r));const p=socket.address().port;await new Promise(r=>socket.close(r));return p;}
async function start(flag){
  const directory=mkdtempSync(join(tmpdir(),'sa-ci-g0-browser-')),p=await port(),origin=`http://127.0.0.1:${p}`,fd=openSync(join(directory,'server.log'),'a');
  const processHandle=spawn(join(process.env.JAVA_HOME,'bin/java'),['-jar',process.env.AGENT_TEST_JAR||'target/stream-agent-0.1.0-SNAPSHOT.jar',`--server.port=${p}`,'--agent.grpc.port=0','--agent.models.mode=fake','--agent.kafka.enabled=false','--agent.redis.enabled=false','--agent.auth.enabled=true','--agent.account.channels.enabled=true',`--agent.auth.jwt-secret=${secret}`,'--agent.auth.issuer=gaps-browser','--agent.auth.audience=stream-agent',`--agent.capability-gaps.enabled=${flag}`,'--agent.admin.console-enabled=true',`--agent.admin.key=${adminKey}`,'--agent.admin.cookie-secure=false','--spring.datasource.url=jdbc:h2:mem:gaps;MODE=MySQL;DB_CLOSE_DELAY=-1'],{stdio:['ignore',fd,fd]});closeSync(fd);
  servers.push({processHandle,directory});
  await expect.poll(async()=>{try{return(await fetch(origin+'/api/config')).status;}catch{return 0;}},{timeout:30000}).toBe(200);
  return origin;
}
test.beforeAll(async()=>{enabled=await start(true);disabled=await start(false);mkdirSync('/tmp/sa-gap-g0-shots',{recursive:true});});
test.afterAll(async()=>{for(const {processHandle,directory} of servers){if(processHandle.exitCode===null){const stopped=once(processHandle,'exit');processHandle.kill();await stopped;}rmSync(directory,{recursive:true,force:true});}});
async function login(page,origin){await page.goto(origin);await page.locator('#identity-token').fill(token());await page.locator('#identity-login button[type=submit]').click();await expect(page.locator('#status')).toContainText('已连接');}
async function clarify(page,source='NONE'){await page.route('**/api/account/tasks/route',route=>route.fulfill({json:{action:'CLARIFY',question:'请补充需求的目标',source,sessionId:'',agentId:'',runId:'',confidence:0,callId:''}}));}
async function submit(page,text){await page.locator('#text').fill(text);await page.locator('#send').click();await expect(page.getByText('请补充需求的目标',{exact:true})).toBeVisible();}

test('chat clarification records the original requirement once and preserves model source and session',async({page})=>{
  await clarify(page,'MODEL_CONFIG');await login(page,enabled);await submit(page,'聊天主输入的需求');
  const button=page.getByRole('button',{name:title});await expect(button).toBeVisible();
  let release;const held=new Promise(r=>release=r);let posts=0,body;
  await page.route('**/api/account/tasks/gaps',async route=>{if(route.request().method()==='POST'){posts++;body=route.request().postDataJSON();expect(route.request().headers().authorization).toMatch(/^Bearer /);await held;}await route.continue();});
  await button.click();await expect(page.getByRole('button',{name:'正在记录…'})).toBeDisabled();release();
  await expect(page.getByText('已记录，等待管理员配置',{exact:true})).toBeVisible();
  expect(posts).toBe(1);expect(body).toMatchObject({text:'聊天主输入的需求',source:'MODEL'});expect(body.sessionId).toMatch(/^[a-f0-9-]{36}$/);
  await expect(page.locator('#text')).toHaveValue('聊天主输入的需求');
  const rows=await page.request.get(enabled+'/api/account/tasks/gaps',{headers:{Authorization:'Bearer '+token()}});expect(rows.ok()).toBe(true);expect((await rows.json()).items.some(row=>row.requirementText==='聊天主输入的需求'&&row.occurrences===1)).toBe(true);
  await page.screenshot({path:'/tmp/sa-gap-g0-shots/chat-recorded.png',fullPage:true});
});

for(const source of ['DEFAULT']){
  test(`chat ${source} clarification records the unchanged source`,async({page})=>{
    const text=`聊天追问来源 ${source}`;
    await clarify(page,source);await login(page,enabled);await submit(page,text);
    const posted=page.waitForRequest(request=>request.url().endsWith('/api/account/tasks/gaps')&&request.method()==='POST');
    await page.getByRole('button',{name:title}).click();
    await expect(page.getByText('已记录，等待管理员配置',{exact:true})).toBeVisible();
    const body=(await posted).postDataJSON();expect(body).toMatchObject({text,source});expect(body.sessionId).toMatch(/^[a-f0-9-]{36}$/);
    const response=await page.request.get(enabled+'/api/account/tasks/gaps',{headers:{Authorization:'Bearer '+token()}});expect(response.ok()).toBe(true);
    expect((await response.json()).items.some(row=>row.requirementText===text&&row.source===source&&row.occurrences===1&&row.sessionId===body.sessionId)).toBe(true);
    await expect(page.locator('#text')).toHaveValue(text);
  });
}

for(const source of ['RULE','DEFAULT']){
  test(`personal tasks ${source} clarification offers the same recording action`,async({page})=>{
    const text=`我的任务中的需求 ${source}`;
    await clarify(page,source);await login(page,enabled);
    await page.getByRole('button',{name:'我的任务',exact:true}).click();await page.getByRole('tab',{name:'执行记录',exact:true}).click();
    await page.getByLabel('你想推进什么任务？').fill(text);await page.getByRole('button',{name:'匹配任务',exact:true}).click();
    await expect(page.getByText('请补充需求的目标',{exact:true})).toBeVisible();
    await page.getByRole('button',{name:title}).click();await expect(page.getByText('已记录，等待管理员配置',{exact:true})).toBeVisible();
    const response=await page.request.get(enabled+'/api/account/tasks/gaps',{headers:{Authorization:'Bearer '+token()}});expect((await response.json()).items.some(row=>row.requirementText===text&&row.source===source&&row.sessionId===null)).toBe(true);
    await page.screenshot({path:`/tmp/sa-gap-g0-shots/personal-${source}-recorded.png`,fullPage:true});
  });
}

test('disabled feature hides both buttons and both account endpoints return 404',async({page})=>{
  await clarify(page);await login(page,disabled);await submit(page,'关闭时仍保留追问');
  await expect(page.getByRole('button',{name:title})).toHaveCount(0);
  await page.getByRole('button',{name:'我的任务',exact:true}).click();await page.getByRole('tab',{name:'执行记录',exact:true}).click();
  await page.getByLabel('你想推进什么任务？').fill('关闭时的我的任务');await page.getByRole('button',{name:'匹配任务',exact:true}).click();
  await expect(page.getByRole('dialog').getByText('请补充需求的目标',{exact:true})).toBeVisible();await expect(page.getByRole('button',{name:title})).toHaveCount(0);
  const headers={Authorization:'Bearer '+token()};expect((await page.request.get(disabled+'/api/account/tasks/gaps',{headers})).status()).toBe(404);expect((await page.request.post(disabled+'/api/account/tasks/gaps',{headers,data:{text:'closed',source:'NONE'}})).status()).toBe(404);
});

test('recording failures remain visible and the button can retry',async({page})=>{
  await clarify(page);await login(page,enabled);await submit(page,'失败后重试需求');let attempts=0;
  await page.route('**/api/account/tasks/gaps',route=>{if(route.request().method()==='POST'&&++attempts===1)return route.fulfill({status:429,json:{error:'capability_gap_limit'}});return route.continue();});
  await page.getByRole('button',{name:title}).click();await expect(page.getByText('待处理需求已达上限，请稍后重试',{exact:true})).toBeVisible();
  await page.getByRole('button',{name:title}).click();await expect(page.getByText('已记录，等待管理员配置',{exact:true})).toBeVisible();expect(attempts).toBe(2);
});

test('admin capability tab displays original text and pending count with read-only requests',async({page})=>{
  const text='<img src=x onerror=alert(1)> 管理员可见需求';
  expect((await page.request.post(enabled+'/api/account/tasks/gaps',{headers:{Authorization:'Bearer '+token()},data:{text,source:'NONE'}})).ok()).toBe(true);
  await page.goto(enabled+'/admin/');await page.locator('#admin-login-key').fill(adminKey);await page.locator('#admin-login-submit').click();
  const reads=[];page.on('request',request=>{if(request.url().includes('/api/admin/console/capability-gaps'))reads.push(request.method());});
  await adminNavigate(page,'#admin-nav-capability-gaps');
  const region=page.getByRole('region',{name:'能力需求记录'});await expect(region.getByText(text,{exact:true})).toBeVisible();await expect(region.getByRole('region',{name:'需求概况'}).locator('strong')).toHaveText(/[1-9]/);
  await expect(region.locator('img')).toHaveCount(0);expect(reads).toEqual(['GET','GET']);
  await page.screenshot({path:'/tmp/sa-gap-g0-shots/admin-list.png',fullPage:true});
});

for(const source of ['MODEL_UNAVAILABLE','MODEL_TIMEOUT','MODEL_RATE_LIMIT','MODEL_INVALID','GOAL_STATE'])test(`chat ${source} offers manual recovery without claiming a capability gap`,async({page})=>{
 await clarify(page,source);await login(page,enabled);await submit(page,`recover ${source}`);
 await expect(page.locator('#routing-target')).toBeVisible();await expect(page.getByRole('button',{name:title})).toHaveCount(0);await expect(page.locator('#text')).toHaveValue(`recover ${source}`);
});

test('closed-goal clarification in personal tasks preserves intent and directs to manual recovery',async({page})=>{
 await clarify(page,'GOAL_STATE');await login(page,enabled);await page.getByRole('button',{name:'我的任务',exact:true}).click();await page.getByRole('tab',{name:'执行记录',exact:true}).click();
 await page.getByLabel('你想推进什么任务？').fill('closed goal original');await page.getByRole('button',{name:'匹配任务',exact:true}).click();await expect(page.getByRole('dialog').getByText('请补充需求的目标',{exact:true})).toBeVisible();await expect(page.getByRole('button',{name:title})).toHaveCount(0);await expect(page.getByLabel('你想推进什么任务？')).toHaveValue('closed goal original');
});
