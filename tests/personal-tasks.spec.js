import {test,expect} from '@playwright/test';import {spawn} from 'node:child_process';import {writeFileSync,rmSync} from 'node:fs';import net from 'node:net';
let server,origin;const fixture='frontend/.personal-tasks-test.html';
test.beforeAll(async()=>{const socket=net.createServer();await new Promise(r=>socket.listen(0,'127.0.0.1',r));const port=socket.address().port;await new Promise(r=>socket.close(r));origin=`http://127.0.0.1:${port}`;
writeFileSync(fixture,`<div id="root"></div><script type="module">import React from 'react';import {createRoot} from 'react-dom/client';import {PersonalTasks} from '/src/PersonalTasks.tsx';import {PersonalTaskDetail} from '/src/PersonalTaskDetail.tsx';import {AccountGoals} from '/src/AccountGoals.tsx';window.detailFixture={React,createRoot,PersonalTaskDetail,AccountGoals};window.actions=[];const controller={accountGoals:async()=>({items:[],next_cursor:''}),accountTasks:async options=>{window.actions.push(['read',options.status]);return {items:[{run_id:'run1',session_id:'session1',agent_id:'default',status:'RUNNING',title:'Existing task',created_at:Date.now(),result_preview:''}],next_cursor:'',scope:'ACCOUNT_CONVERSATIONS'};},routeTask:async text=>({action:'CONTINUE_TASK',agentId:'default',runId:'run1',sessionId:'session1',confidence:.95,question:'',source:'MODEL',callId:'call1'}),switchConversation:async id=>window.actions.push(['switch',id]),submitText:async text=>window.actions.push(['submit',text]),newConversation:async id=>window.actions.push(['new',id]),enqueue:async(type,body)=>window.actions.push([type,body])};createRoot(document.getElementById('root')).render(React.createElement(PersonalTasks,{controller}));</script>`);server=spawn(process.execPath,['node_modules/vite/bin/vite.js','--config','frontend/vite.config.ts','--port',String(port),'--strictPort'],{stdio:'ignore'});await expect.poll(async()=>{try{return(await fetch(origin+'/.personal-tasks-test.html')).status;}catch{return 0;}}).toBe(200);});
test.afterAll(()=>{server?.kill();rmSync(fixture,{force:true});});
test('personal tasks show real status and model advice has no side effects before confirmation',async({page})=>{
 await page.goto(origin+'/.personal-tasks-test.html');await page.getByRole('button',{name:'我的任务',exact:true}).click();await page.getByRole('button',{name:'执行记录',exact:true}).click();await expect(page.getByText('Existing task')).toBeVisible();
 await page.getByLabel('你想推进什么任务？').fill('continue this task');await page.getByRole('button',{name:'匹配任务',exact:true}).click();await expect(page.getByRole('button',{name:'确认并执行'})).toBeVisible();expect((await page.evaluate(()=>window.actions)).filter(x=>x[0]!=='read')).toEqual([]);
 await page.getByRole('button',{name:'确认并执行'}).click();expect((await page.evaluate(()=>window.actions)).filter(x=>x[0]!=='read')).toEqual([['switch','session1'],['submit','continue this task']]);await expect(page.getByRole('dialog')).not.toBeVisible();
});

test('task detail shows missing usage honestly and requires confirmation before retry',async({page})=>{
 await page.goto(origin+'/.personal-tasks-test.html');
 await expect.poll(()=>page.evaluate(()=>Boolean(window.detailFixture))).toBe(true);
 await page.evaluate(async()=>{
  // A separate component fixture keeps the original list test's controller independent.
  const {React,createRoot,PersonalTaskDetail}=window.detailFixture;
  window.detailActions=[];const controller={accountTaskDetails:async()=>({task:{data:{id:'run1',status:'FAILED',input:'task input',output:'saved answer',created_at:Date.now(),actions:['retry','supplement']}},steps:{data:[{step_key:'LLM',status:'FAILED',started_at:10,finished_at:30}]},context:{data:{model_usage:[{actual_input_tokens:null,actual_output_tokens:null}]}},tools:{data:[]},preflight:{data:{recorded:true,decision:{outcome:'SELECTED',source:'RULE',reasons:[]}}}}),accountTaskAction:async(...args)=>window.detailActions.push(args)};
  const container=document.createElement('div');document.body.appendChild(container);createRoot(container).render(React.createElement(PersonalTaskDetail,{controller,sessionId:'session1',runId:'run1',onClose:()=>{},onAction:()=>{}}));
 });
 await expect(page.getByText('task input',{exact:true})).toBeVisible();await expect(page.getByText(/不是零消耗/)).toBeVisible();
 page.once('dialog',dialog=>dialog.dismiss());await page.getByRole('button',{name:'重新执行（新任务）'}).click();expect(await page.evaluate(()=>window.detailActions)).toEqual([]);
 await page.getByLabel('补充要求').fill('additional requirement');await page.getByRole('button',{name:'提交补充，开始新一轮'}).click();expect(await page.evaluate(()=>window.detailActions)).toEqual([['session1','run1','supplement','additional requirement']]);
});

test('a completed Run leaves its goal open until explicit acceptance and timeline shows all attempts',async({page})=>{
 await page.goto(origin+'/.personal-tasks-test.html');await expect.poll(()=>page.evaluate(()=>Boolean(window.detailFixture))).toBe(true);
 await page.evaluate(()=>{const {React,createRoot,AccountGoals}=window.detailFixture;window.goalActions=[];
 let goal={id:'goal1',goal:'Prepare contribution report',status:'OPEN',stage:'IDLE',revision:3,session_id:'session1',deadline:Date.now()+100000,attempts:[{attempt_no:1,input_kind:'TURN',run_id:'run1',status:'FAILED',created_at:1},{attempt_no:2,input_kind:'RETRY',run_id:'run2',status:'COMPLETED',created_at:2}],usage:{calls:4,known_input_tokens:100,known_output_tokens:20,missing_calls:1},history:[]};
 const controller={accountGoals:async()=>({items:[goal],next_cursor:''}),accountGoalState:async(id,revision,action)=>{window.goalActions.push([id,revision,action]);goal={...goal,status:'ENDED',stage:'ENDED',revision:4};return goal;}};
 const container=document.createElement('div');document.body.appendChild(container);createRoot(container).render(React.createElement(AccountGoals,{controller,onContinue:()=>{}}));});
 await page.getByRole('button',{name:'查看长期目标'}).click();await expect(page.getByText('第 1 次 · 输入轮次 · 执行失败')).toBeVisible();await expect(page.getByText('第 2 次 · 失败后重试 · 执行成功')).toBeVisible();expect(await page.evaluate(()=>window.goalActions)).toEqual([]);
 page.once('dialog',dialog=>dialog.accept());await page.getByRole('button',{name:'确认目标完成'}).click();await expect(page.getByRole('button',{name:'重新打开目标'})).toBeVisible();expect(await page.evaluate(()=>window.goalActions)).toEqual([['goal1',3,'END']]);
});
