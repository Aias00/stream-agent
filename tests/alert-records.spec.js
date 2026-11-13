import {test,expect} from '@playwright/test';
import {spawn} from 'node:child_process';
import {writeFileSync,rmSync,mkdirSync} from 'node:fs';
import net from 'node:net';
let server,origin;
const fixture='frontend/.alert-records-test.html';
test.beforeAll(async()=>{
  const socket=net.createServer();await new Promise(r=>socket.listen(0,'127.0.0.1',r));const port=socket.address().port;await new Promise(r=>socket.close(r));origin=`http://127.0.0.1:${port}`;
  writeFileSync(fixture,`<!doctype html><html lang="zh-CN"><meta name="viewport" content="width=device-width, initial-scale=1"><body><div id="root"></div><script type="module">
  import React from 'react';import {createRoot} from 'react-dom/client';import {AppProviders} from '/src/AppProviders.tsx';import Admin from '/src/Admin.tsx';
  const appearance=new URLSearchParams(location.search).get('theme')||'light';
  createRoot(document.getElementById('root')).render(React.createElement(AppProviders,{initialAppearance:appearance},React.createElement(Admin)));
  </script></body></html>`);
  server=spawn(process.execPath,['node_modules/vite/bin/vite.js','--config','frontend/vite.config.ts','--port',String(port),'--strictPort'],{stdio:'ignore'});
  await expect.poll(async()=>{try{return(await fetch(origin+'/.alert-records-test.html')).status;}catch{return 0;}}).toBe(200);
});
test.afterAll(()=>{server?.kill();rmSync(fixture,{force:true});});
const now=Date.now();
const makeEvent=(id,status,notify,name,zh,summary)=>({id:String(id),fingerprint:String(id).padStart(16,'0'),alertname:name,status,severity:notify==='human'?'critical':'warning',notify,summary,summaryZh:zh,description:'保留原始执行证据，确认实际恢复情况。',labels:{client_id:id===1?'repo-triage-development':'review-service'},startsAt:now-id*3600000,endsAt:status==='resolved'?now-id*3600000+1800000:null,receivedAt:now-id*1000,groupKey:'fixture'});
const events=[makeEvent(1,'firing','human','AgentScheduleExecutorOffline','周期任务执行器离线，需要人工检查连接。','Schedule executor is offline'),makeEvent(2,'firing','record','AgentConnectionReleaseFallback','连接租约释放降级，系统等待租约到期回收。','Connection release falls back to expiry'),makeEvent(3,'resolved','record','AgentAggregateStale','任务指标快照过期，系统会重新采集。','Task metric snapshot was stale'),makeEvent(4,'resolved','record','ExternalRuleWithoutChinese','','External rule summary fallback'),...Array.from({length:19},(_,i)=>makeEvent(i+5,'resolved',i%2?'record':'human','HistoricRule'+i,'历史告警已恢复，处理过程已记录。','Historic alert '+i))];
async function setup(page,{theme='light',empty=false,fail=false}={}){
  const requests=[],errors=[];page.on('pageerror',e=>errors.push(e.message));
  await page.route('**/api/admin/console/**',async route=>{
    const url=new URL(route.request().url());const path=url.pathname.replace('/api/admin/console','');requests.push({method:route.request().method(),path,query:url.searchParams.toString()});
    let value;
    if(path==='/session')value={authenticated:true,csrfToken:'fixture-csrf',expiresAt:now+3600000};
    else if(path==='/overview')value={authenticationEnabled:true,counts:{tenants:1,users:1,sessions:1,activeRuns:0},provider:{},deploymentTools:{},permissions:[]};
    else if(path==='/alerts/summary')value={items:empty?[]:[{alertname:'AgentScheduleExecutorOffline',last24h:8,last7d:23,currentlyFiring:2}]};
    else if(path==='/alerts'){
      if(fail)return route.fulfill({status:503,json:{error:'unavailable'}});
      let rows=empty?[]:events.filter(x=>(url.searchParams.get('notify')==='all'||x.notify===url.searchParams.get('notify'))&&(url.searchParams.get('status')==='all'||x.status===url.searchParams.get('status'))&&(!url.searchParams.get('alertname')||x.alertname===url.searchParams.get('alertname'))&&(!url.searchParams.get('since')||x.startsAt>=Date.parse(url.searchParams.get('since'))));
      const offset=Number(url.searchParams.get('cursor')||0),limit=Number(url.searchParams.get('limit')||20);value={items:rows.slice(offset,offset+limit),nextCursor:rows.length>offset+limit?String(offset+limit):null};
    } else value={items:[],nextCursor:null};
    return route.fulfill({json:value});
  });
  await page.goto(origin+'/.alert-records-test.html?theme='+theme);
  await page.getByRole('button',{name:'告警与自愈记录'}).click();
  return {requests,errors};
}
test('admin navigation opens records, filters and cursor pagination reset correctly',async({page})=>{
  const {requests,errors}=await setup(page);const timeline=page.getByRole('region',{name:'告警时间线'}),active=page.getByRole('region',{name:'当前进行中的告警'});
  await expect(active.getByRole('row').filter({has:page.getByRole('gridcell')})).toHaveCount(2);await expect(timeline.getByRole('row').filter({has:page.getByRole('gridcell')})).toHaveCount(20);
  await expect(timeline.getByRole('heading',{name:'External rule summary fallback'})).toBeVisible();
  await expect(timeline.getByText('repo-triage-development',{exact:true})).toBeVisible();
  await timeline.getByRole('button',{name:'下一页'}).click();await expect(timeline.getByText('第 2 页',{exact:true})).toBeVisible();await expect(timeline.getByRole('row').filter({has:page.getByRole('gridcell')})).toHaveCount(3);
  await page.getByRole('combobox',{name:'告警处理方式',exact:true}).click();await page.getByRole('listbox').getByText('自动处理',{exact:true}).click();await expect(timeline.getByText('第 1 页',{exact:true})).toBeVisible();await expect(timeline.getByText('需要处理',{exact:true})).toHaveCount(0);await expect(active.getByRole('row').filter({has:page.getByRole('gridcell')})).toHaveCount(1);
  await page.getByRole('combobox',{name:'告警状态',exact:true}).click();await page.getByRole('listbox').getByText('已恢复',{exact:true}).click();await expect(timeline.getByText('进行中',{exact:true})).toHaveCount(0);await expect(active.getByRole('row').filter({has:page.getByRole('gridcell')})).toHaveCount(1);
  await page.getByLabel('告警规则名称').fill('AgentAggregateStale');await page.getByRole('button',{name:'查询',exact:true}).click();await expect(timeline.getByRole('row').filter({has:page.getByRole('gridcell')})).toHaveCount(1);await expect(active.getByText('当前没有进行中的告警。')).toBeVisible();
  await page.getByRole('combobox',{name:'告警发生时间',exact:true}).click();await page.getByRole('listbox').getByText('近 24 小时',{exact:true}).click();await expect(timeline.getByRole('row').filter({has:page.getByRole('gridcell')})).toHaveCount(1);
  await page.getByRole('button',{name:'刷新告警记录'}).click();await expect(timeline.getByRole('row').filter({has:page.getByRole('gridcell')})).toHaveCount(1);
  expect(requests.every(x=>x.method==='GET')).toBe(true);expect(requests.some(x=>x.path==='/alerts/summary')).toBe(true);expect(errors).toEqual([]);
});
test('empty records explain both current and historical state',async({page})=>{
  await setup(page,{empty:true});await expect(page.getByText('当前没有进行中的告警。')).toBeVisible();await expect(page.getByText('尚无符合条件的告警记录。')).toBeVisible();await expect(page.getByRole('region',{name:'告警概况'}).locator('strong')).toHaveText(['0','0','0']);
});
test('failed reads offer refresh without presenting stale records as an empty success',async({page})=>{
  await setup(page,{fail:true});await expect(page.getByRole('region',{name:'告警时间线'}).getByRole('alert')).toBeVisible();await expect(page.getByText('尚无符合条件的告警记录。')).toHaveCount(0);await expect(page.getByRole('button',{name:'刷新告警记录'})).toBeEnabled();
});
for(const width of [1440,390])for(const theme of ['light','dark'])test(`records fit ${width}px in ${theme} theme`,async({page})=>{
  await page.setViewportSize({width,height:width===1440?900:844});const {errors}=await setup(page,{theme});
  await expect(page.getByRole('region',{name:'当前进行中的告警'}).getByRole('row').filter({has:page.getByRole('gridcell')})).toHaveCount(2);
  await expect(page.getByRole('region',{name:'告警时间线'}).getByRole('row').filter({has:page.getByRole('gridcell')})).toHaveCount(20);
  await expect(page.locator('.radix-themes').last()).toHaveClass(new RegExp(theme));
  expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);
  const colors=await page.getByRole('region',{name:'告警概况'}).locator('strong').first().evaluate(el=>({color:getComputedStyle(el).color,background:getComputedStyle(el.closest('.semi-card')).backgroundColor}));expect(colors.color).not.toBe(colors.background);
  mkdirSync('/tmp/semi-pilot-shots',{recursive:true});await page.screenshot({path:`/tmp/semi-pilot-shots/alerts-${width}-${theme}-full.png`,fullPage:true});await page.screenshot({path:`/tmp/semi-pilot-shots/alerts-${width}-${theme}.png`});expect(errors).toEqual([]);
});
