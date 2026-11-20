import {test,expect} from '@playwright/test';
import {spawn} from 'node:child_process';
import {mkdtempSync,openSync,closeSync,existsSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {once} from 'node:events';
import http from 'node:http';
import net from 'node:net';

let server,upstream,origin;
let failedOnce=false;
const java=process.env.JAVA_HOME?join(process.env.JAVA_HOME,'bin/java'):existsSync('/opt/homebrew/opt/openjdk@21/bin/java')?'/opt/homebrew/opt/openjdk@21/bin/java':'java';
const markdown=[
  '# 安全的 Markdown',
  '',
  '**加粗内容**与[文档链接](https://example.com/docs)。',
  '',
  '```javascript',
  'const message = "stream-agent";',
  '```',
  '',
  '<img src=x onerror="window.__markdownExecuted=true">',
  '<script>window.__markdownExecuted=true</script>',
  '[危险链接](javascript:window.__markdownExecuted=true)',
].join('\n');

async function unusedPort(){const socket=net.createServer();await new Promise(resolve=>socket.listen(0,'127.0.0.1',resolve));const port=socket.address().port;await new Promise(resolve=>socket.close(resolve));return port;}
async function submit(page,text){await page.locator('#text').fill(text);await page.locator('#send').click();}
async function completed(page){await expect(page.locator('[data-run-id]').last()).toHaveAttribute('data-run-status','COMPLETED');}

test.beforeAll(async()=>{
  upstream=http.createServer((request,response)=>{
    let body='';request.on('data',chunk=>body+=chunk);request.on('end',()=>{
      const input=JSON.parse(body).messages.filter(message=>message.role==='user').at(-1)?.content || '';
      if(input.includes('首次失败后重试') && !failedOnce){failedOnce=true;response.writeHead(503,{'Content-Type':'application/json'});response.end('{"error":{"message":"fixture private upstream detail"}}');return;}
      const answer=input.includes('纵向滚动检查')?Array.from({length:80},(_,i)=>`第 ${i+1} 段：消息区域应当可以独立滚动，输入框应当始终留在窗口内。`).join('\n\n'):input.includes('渲染安全检查')?markdown:input.includes('小屏检查')?'```text\n'+'long_content_'.repeat(80)+'\n```':'重试后的完整回复';
      response.writeHead(200,{'Content-Type':'text/event-stream'});
      const usage=input.includes('真实用量检查')?'data: '+JSON.stringify({choices:[],usage:{prompt_tokens:7,completion_tokens:11,total_tokens:18}})+'\n\n':'';
      response.end('data: '+JSON.stringify({choices:[{delta:{content:answer}}]})+'\n\n'+usage+'data: [DONE]\n\n');
    });
  });
  await new Promise(resolve=>upstream.listen(0,'127.0.0.1',resolve));
  const directory=mkdtempSync(join(tmpdir(),'stream-agent-ui-')),port=await unusedPort();origin=`http://127.0.0.1:${port}`;
  const fd=openSync(join(directory,'server.log'),'a');
  server=spawn(java,['-jar',(process.env.AGENT_TEST_JAR || 'target/stream-agent-0.1.0-SNAPSHOT.jar'),`--server.port=${port}`,'--agent.grpc.port=0','--agent.models.mode=compatible',`--agent.models.base-url=http://127.0.0.1:${upstream.address().port}/v1`,'--agent.models.chat-model=fixture','--agent.worker.model-turn-retries=0','--agent.models.tts-enabled=false','--agent.kafka.enabled=false',`--spring.datasource.url=jdbc:h2:file:${join(directory,'database')};MODE=MySQL;WRITE_DELAY=0;MAX_COMPACT_TIME=60000;DB_CLOSE_ON_EXIT=FALSE`],{stdio:['ignore',fd,fd]});closeSync(fd);
  await expect.poll(async()=>{try{return(await fetch(origin+'/api/config')).status;}catch{return 0;}},{timeout:25000}).toBe(200);
});
test.afterAll(async()=>{if(server && server.exitCode===null){const exited=once(server,'exit');server.kill('SIGTERM');await exited;}if(upstream){upstream.closeAllConnections();await new Promise(resolve=>upstream.close(resolve));}});

test('assistant messages render Markdown while raw HTML and script links stay inert',async({page})=>{
  await page.goto(origin);await expect(page.locator('#status')).toContainText('已连接');
  await submit(page,'渲染安全检查');await completed(page);
  const answer=page.locator('[data-run-id]').last();
  await expect(answer.getByRole('heading',{name:'安全的 Markdown'})).toBeVisible();
  await expect(answer.locator('strong')).toHaveText('加粗内容');
  await expect(answer.locator('pre')).toContainText('const message = "stream-agent";');
  await expect(answer.getByRole('button',{name:'复制代码',exact:true})).toBeVisible();
  await expect(answer.getByRole('link',{name:'文档链接'})).toHaveAttribute('href','https://example.com/docs');
  await expect(answer.locator('script,iframe,[onerror],a[href^="javascript:"]')).toHaveCount(0);
  expect(await page.evaluate(()=>window.__markdownExecuted)).toBeUndefined();
  // Durable state stores the original response, never rewritten into executable markup.
  await page.reload();await expect(page.locator('#status')).toContainText('已连接');
  await expect(page.locator('[data-run-id]')).toHaveCount(1);
  await expect(page.locator('[data-run-id] pre')).toContainText('const message = "stream-agent";');
  expect(await page.evaluate(()=>window.__markdownExecuted)).toBeUndefined();
});

test('failed output offers an explicit new task retry and preserves the failed run',async({page})=>{
  await page.goto(origin);await expect(page.locator('#status')).toContainText('已连接');
  await submit(page,'首次失败后重试');await expect(page.locator('[data-run-id]')).toHaveAttribute('data-run-status','FAILED');
  const original=await page.locator('[data-run-id]').getAttribute('data-run-id');
  await expect(page.locator('#log')).not.toContainText('fixture private upstream detail');
  await page.getByRole('button',{name:'重新执行（新任务）'}).click();await completed(page);
  await expect(page.locator('[data-run-id]')).toHaveCount(2);
  await expect(page.locator(`[data-run-id="${original}"]`)).toHaveAttribute('data-run-status','FAILED');
  expect(await page.locator('[data-run-id]').last().getAttribute('data-run-id')).not.toBe(original);
  await expect(page.locator('[data-run-id]').last()).toContainText('重试后的完整回复');
  await expect(page.locator('#pending')).toContainText('本地未确认命令 0');
});

test('a narrow viewport keeps long code inside the conversation and leaves the composer usable',async({page})=>{
  await page.setViewportSize({width:390,height:844});await page.goto(origin);await expect(page.locator('#status')).toContainText('已连接');
  await submit(page,'小屏检查');await completed(page);
  await expect(page.locator('[data-run-id] pre')).toBeVisible();
  expect(await page.evaluate(()=>document.documentElement.scrollWidth<=window.innerWidth+1)).toBe(true);
  await expect(page.locator('#text')).toBeVisible();await expect(page.locator('#send')).toBeEnabled();
  const bounds=await page.locator('#text').boundingBox();expect(bounds.x).toBeGreaterThanOrEqual(0);expect(bounds.x+bounds.width).toBeLessThanOrEqual(391);
  await submit(page,'小屏第二次提交');await completed(page);await expect(page.locator('[data-run-id]')).toHaveCount(2);
});

for(const viewport of [{width:1280,height:800},{width:1280,height:500},{width:390,height:664}]) {
  test(`long conversations keep the composer inside ${viewport.width}x${viewport.height} and scroll internally`,async({page})=>{
    await page.setViewportSize(viewport);await page.goto(origin);await expect(page.locator('#status')).toContainText('已连接');
    await submit(page,'纵向滚动检查');await completed(page);
    for(let i=1;i<20;i++){
      await submit(page,`任务历史 ${i}`);await expect(page.locator('[data-run-id]')).toHaveCount(i+1);await completed(page);
    }
    const layout=await page.evaluate(()=>{
      const workspace=document.querySelector('.conversation-page'),main=document.querySelector('.main-workspace'),log=document.querySelector('#log'),input=document.querySelector('#text');
      return {height:innerHeight,mainHeight:main.getBoundingClientRect().height,inputTop:input.getBoundingClientRect().top,inputBottom:input.getBoundingClientRect().bottom,workspaceScroll:workspace.scrollTop,logHeight:log.clientHeight,logContent:log.scrollHeight,pageHeight:document.documentElement.scrollHeight};
    });
    expect(layout.mainHeight).toBeLessThanOrEqual(layout.height+1);
    expect(layout.inputTop).toBeGreaterThanOrEqual(0);expect(layout.inputBottom).toBeLessThanOrEqual(layout.height);
    expect(layout.workspaceScroll).toBe(0);expect(layout.pageHeight).toBeLessThanOrEqual(layout.height+1);
    expect(layout.logHeight).toBeGreaterThan(0);expect(layout.logContent).toBeGreaterThan(layout.logHeight);
    // Verify real wheel scrolling rather than only checking overflow CSS.
    await page.locator('#log').evaluate(log=>{log.scrollTop=0;});
    await page.locator('#log').hover();await page.mouse.wheel(0,500);
    await expect.poll(()=>page.locator('#log').evaluate(log=>log.scrollTop)).toBeGreaterThan(0);
    await expect(page.getByRole('button',{name:'回到最新消息'})).toBeVisible();await page.getByRole('button',{name:'回到最新消息'}).click();await expect.poll(()=>page.locator('#log').evaluate(log=>log.scrollHeight-log.clientHeight-log.scrollTop)).toBeLessThan(15);
    const bounds=await page.locator('#text').boundingBox();expect(bounds.y+bounds.height).toBeLessThanOrEqual(viewport.height);
    if(viewport.width>=760){
      await page.getByRole('button',{name:'切换任务概览',exact:true}).click();
      expect(await page.locator('.main-workspace').evaluate(main=>main.getBoundingClientRect().height)).toBeLessThanOrEqual(viewport.height+1);
    }
  });
}


test('task insights show persisted model usage and actual steps without inventing sources or missing usage',async({page})=>{
  await page.goto(origin);await expect(page.locator('#status')).toContainText('已连接');
  await submit(page,'真实用量检查');await completed(page);
  const runId=await page.locator('[data-run-id]').last().getAttribute('data-run-id');
  const contextResponse=page.waitForResponse(response=>response.url().endsWith(`/runs/${runId}/context`) && response.status()===200);
  const stepsResponse=page.waitForResponse(response=>response.url().endsWith(`/runs/${runId}/steps`) && response.status()===200);
  await page.getByRole('button',{name:'切换任务概览',exact:true}).click();
  const insights=page.getByTestId('run-insights');
  await expect(insights.getByTestId('actual-input-tokens')).toHaveText('7');
  await expect(insights.getByTestId('actual-output-tokens')).toHaveText('11');
  await expect(insights.getByRole('region',{name:'召回来源'})).toContainText('本次未引用知识来源');
  await expect(insights.getByRole('region',{name:'工具调用'})).toContainText('本次没有工具调用');
  const steps=insights.getByRole('region',{name:'执行步骤'});
  await expect(steps).toContainText('LLM 生成');await expect(steps).toContainText('已完成');
  const context=await(await contextResponse).json();
  expect(context.model_usage.map(usage=>[usage.actual_input_tokens,usage.actual_output_tokens])).toEqual([[7,11]]);
  expect(context.provenance.knowledge).toEqual([]);
  expect(await(await stepsResponse).json()).toEqual(expect.arrayContaining([expect.objectContaining({step_key:'LLM',status:'COMPLETED'})]));
  // This fixture deliberately omits provider usage for other prompts. Null is unknown, never zero.
  await submit(page,'供应商不返回用量');await completed(page);
  await expect(page.locator('[data-run-id]')).toHaveCount(2);
  await expect(insights.getByTestId('actual-input-tokens')).toHaveText('未上报');
  await expect(insights.getByTestId('actual-output-tokens')).toHaveText('未上报');
  await expect(page.locator('#status')).toContainText('已连接');
});

test('a forbidden insight section degrades locally while text execution stays connected',async({page})=>{
  let forbiddenReads=0,connections=0;
  await page.routeWebSocket('**/ws',route=>{connections++;route.connectToServer();});
  await page.route('**/api/sessions/*/runs/*/context',route=>{
    forbiddenReads++;return route.fulfill({status:403,contentType:'application/json',body:'{}'});
  });
  await page.goto(origin);await expect(page.locator('#status')).toContainText('已连接');
  await submit(page,'详情权限隔离检查');await completed(page);
  const connected=connections;
  await page.getByRole('button',{name:'切换任务概览',exact:true}).click();
  const insights=page.getByTestId('run-insights');
  await expect(insights.getByRole('region',{name:'Token 用量'}).getByRole('status')).toContainText(/无权|权限/);
  await expect(insights.getByRole('region',{name:'执行步骤'})).toContainText('LLM 生成');
  await expect.poll(()=>forbiddenReads).toBeGreaterThan(0);
  await expect(page.locator('#status')).toContainText('已连接');await expect(page.locator('#identity-login')).toBeHidden();
  await submit(page,'详情被拒绝后继续文字');await completed(page);
  await expect(page.locator('[data-run-id]')).toHaveCount(2);
  await expect(page.locator('#pending')).toContainText('本地未确认命令 0');
  expect(connections).toBe(connected);
});


test('assistant-ui composer keeps multiline drafts and submits Enter exactly once',async({page})=>{
  await page.goto(origin);await expect(page.locator('#status')).toContainText('已连接');
  const input=page.locator('#text');await input.fill('第一行');await input.press('Shift+Enter');await input.pressSequentially('第二行');
  await expect(input).toHaveValue('第一行\n第二行');await expect(page.locator('[data-run-id]')).toHaveCount(0);
  await input.press('Enter');await completed(page);await expect(page.locator('[data-run-id]')).toHaveCount(1);await expect(input).toHaveValue('');
});

test('Doubao-style page renders conversation controls on desktop and mobile',async({page})=>{
 await page.goto(origin);await expect(page.locator('#status')).toContainText('已连接');
 await expect(page.locator('#send')).toHaveClass(/rt-Button/);
 await expect(page.locator('.radix-themes[data-is-root-theme="true"]')).toHaveAttribute('data-gray-color','slate');
 await expect(page.locator('.conversation-page')).toBeVisible();
 await expect(page.locator('.radix-themes[data-is-root-theme="true"]')).toHaveClass(/light/);
 await submit(page,'界面主题检查');await completed(page);
 await expect(page.locator('#send')).toHaveAttribute('data-ui-intent','primary');
 const nav=page.getByRole('link',{name:'工作台',exact:true});await expect(nav).toHaveAttribute('data-ui-intent','ghost');expect(await nav.evaluate(e=>getComputedStyle(e).color)).toBe(await page.locator('#new-conversation').evaluate(e=>getComputedStyle(e).color));
 const copy=page.getByRole('button',{name:'复制回复',exact:true}),download=page.getByRole('button',{name:'下载回复 Markdown',exact:true});
 await expect(copy).toHaveAttribute('data-ui-intent','ghost');await expect(download).toHaveAttribute('data-ui-intent','ghost');
 expect(await copy.evaluate(e=>getComputedStyle(e).color)).toBe(await download.evaluate(e=>getComputedStyle(e).color));
 expect(await copy.evaluate(e=>getComputedStyle(e).borderRadius)).toBe(await download.evaluate(e=>getComputedStyle(e).borderRadius));
 await page.context().grantPermissions(['clipboard-read','clipboard-write']);await copy.click();await expect(copy).toContainText('已复制');expect(await page.evaluate(()=>navigator.clipboard.readText())).toContain('重试后的完整回复');
 await page.screenshot({path:'/tmp/stream-agent-radix-conversation-desktop.png',fullPage:true});
 await expect(page.getByRole('button',{name:'打开导航'})).toBeHidden();
 await page.getByRole('button',{name:'收起导航',exact:true}).click();await expect(page.locator('.conversation-page')).toHaveAttribute('data-sidebar-collapsed','true');await expect(page.locator('#workspace-navigation')).toBeHidden();
 await page.getByRole('button',{name:'展开导航',exact:true}).click();await expect(page.locator('#workspace-navigation')).toBeVisible();
 expect(await page.locator('#chat .composer-utilities button').evaluateAll(xs=>xs.every(x=>x.type==='button'))).toBe(true);
 await page.setViewportSize({width:390,height:844});
 await expect.poll(async()=>Math.round((await page.locator('#workspace-navigation').boundingBox()).x+(await page.locator('#workspace-navigation').boundingBox()).width)).toBeLessThanOrEqual(0);
 await page.getByRole('button',{name:'打开导航'}).click();
 await expect(page.locator('#workspace-navigation')).toHaveAttribute('aria-modal','true');
 await page.getByRole('button',{name:'关闭侧栏'}).click();
 await expect(page.locator('#workspace-navigation')).toHaveAttribute('inert','');
 await expect.poll(async()=>Math.round((await page.locator('#workspace-navigation').boundingBox()).x+(await page.locator('#workspace-navigation').boundingBox()).width)).toBeLessThanOrEqual(0);
 expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);
 const sendBounds=await page.locator('#send').boundingBox(),composerBounds=await page.locator('#chat').boundingBox();
 expect(sendBounds.x+sendBounds.width).toBeGreaterThan(composerBounds.x+composerBounds.width-40);
 await page.screenshot({path:'/tmp/stream-agent-radix-conversation-mobile.png',fullPage:true});
});


test('routing flow reads persistent selected route and completion without leaking endpoints',async({page})=>{
 await page.goto(origin);await expect(page.locator('#status')).toContainText('已连接');
 await submit(page,'路由证据检查');await completed(page);
 const flow=page.locator('.routing-flow').last();await flow.locator('summary').click();
 await expect(flow.locator('[data-state=COMPLETED]')).toHaveCount(1);
 await expect(flow).toContainText('fixture');await expect(flow).toContainText('default');
 await expect(flow).not.toContainText('127.0.0.1');await expect(flow).toContainText('上游网关内部的供应商分派尚未回传');
 await page.screenshot({path:'/tmp/stream-agent-routing-completed.png',fullPage:true});
});
