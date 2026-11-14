import {adminNavigate} from "./browser-controls.js";
import {test,expect} from '@playwright/test';
import {spawn} from 'node:child_process';
import {mkdirSync,writeFileSync} from 'node:fs';
import net from 'node:net';

let server,origin;
const shots='/tmp/semi-step2-shots',consoleLog=[];
const records=(region,width=1440)=>width<=768?region.getByRole('list',{name:'告警记录'}).getByRole('listitem'):region.getByRole('row').filter({has:region.page().getByRole('gridcell')});
const clock=Date.parse('2026-11-13T12:00:00Z');
const events=Array.from({length:7},(_,i)=>({id:String(i),fingerprint:String(i),alertname:'PilotRule'+i,status:i<6?'firing':'resolved',severity:i===0?'critical':'warning',notify:i===0?'human':i===6?'none':'record',summary:'Original monitoring evidence '+i,summaryZh:i===0?'周期任务执行器离线，需要人工检查连接。':'连接租约释放降级，系统等待租约到期回收。',description:'保留原始执行证据，确认实际恢复情况。',labels:{client_id:'review-service'},startsAt:clock-3600000,endsAt:i<6?null:clock-1800000,receivedAt:clock,groupKey:'pilot'}));

test.beforeAll(async()=>{
  mkdirSync(shots,{recursive:true});
  const socket=net.createServer();await new Promise(r=>socket.listen(0,'127.0.0.1',r));const port=socket.address().port;await new Promise(r=>socket.close(r));origin=`http://127.0.0.1:${port}`;
  server=spawn(process.execPath,['node_modules/vite/bin/vite.js','--config','frontend/vite.config.ts','--port',String(port),'--strictPort'],{stdio:'ignore'});
  await expect.poll(async()=>{try{return(await fetch(origin)).status;}catch{return 0;}}).toBe(200);
});
test.afterAll(()=>{server?.kill();mkdirSync('/tmp/sa-semi-step2-evidence',{recursive:true});writeFileSync('/tmp/sa-semi-step2-evidence/pilot-console.json',JSON.stringify(consoleLog,null,2));});

async function setup(page,state='data') {
  const messages=[],errors=[],requests=[];
  page.on('console',m=>{if(['warning','error'].includes(m.type()))messages.push({type:m.type(),text:m.text()});});
  page.on('pageerror',e=>errors.push(e.message));
  consoleLog.push({test:test.info().title,messages,errors});
  await page.clock.install({time:clock});
  await page.route('**/api/**',async route=>{
    const url=new URL(route.request().url()),path=url.pathname.replace('/api/admin/console','');
    requests.push({path,query:Object.fromEntries(url.searchParams),method:route.request().method()});
    let json={items:[],nextCursor:null};
    if((path==='/session'||path==='/session/status'))json={authenticated:true,csrfToken:'pilot-csrf',expiresAt:clock+3600000};
    else if(path==='/overview')json={authenticationEnabled:true,counts:{tenants:1,users:1,sessions:1,activeRuns:0},provider:{},deploymentTools:{},permissions:[]};
    else if(path==='/alerts/summary')json={items:state==='empty'?[]:[{alertname:'PilotRule',last24h:8,last7d:23,currentlyFiring:6}]};
    else if(path==='/alerts') {
      if(state==='hold')return;
      if(state==='error')return route.fulfill({status:503,json:{error:'unavailable'}});
      const rows=state==='empty'?[]:events.filter(e=>(url.searchParams.get('status')==='all'||e.status===url.searchParams.get('status'))&&(url.searchParams.get('notify')==='all'||e.notify===url.searchParams.get('notify'))&&(!url.searchParams.get('alertname')||e.alertname===url.searchParams.get('alertname')));
      const offset=Number(url.searchParams.get('cursor')||0),limit=Number(url.searchParams.get('limit'));
      json={items:rows.slice(offset,offset+limit),nextCursor:rows.length>offset+limit?String(offset+limit):null};
    }
    return route.fulfill({json});
  });
  await page.goto(origin+'/admin/');
  await adminNavigate(page,'#admin-nav-alerts');
  return {messages,errors,requests,setState:value=>{state=value;}};
}

for(const width of [1440,390])for(const theme of ['light','dark'])for(const state of ['data','empty','error'])test(`production entry ${width}px ${theme} ${state}`,async({page})=>{
  await page.setViewportSize({width,height:width===1440?900:844});const {messages,errors}=await setup(page,state);
  if(theme==='dark')await page.getByRole('button',{name:'切换暗色模式'}).click();
  const timeline=page.getByRole('region',{name:'告警时间线'});
  if(state==='data')await expect(records(timeline,width)).toHaveCount(7);
  else if(state==='empty')await expect(timeline.getByText('尚无符合条件的告警记录。')).toBeVisible();
  else await expect(timeline.getByRole('alert')).toContainText('无法读取告警');
  await expect(page.locator('body')).toHaveClass(new RegExp(theme));
  expect(await page.locator('body').getAttribute('theme-mode')).toBe(theme==='dark'?'dark':null);
  expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);
  await page.evaluate(()=>document.fonts.ready);
  await page.screenshot({animations:'disabled',path:`${shots}/alerts-${width}-${theme}-${state}.png`});
  await page.screenshot({animations:'disabled',path:`${shots}/alerts-${width}-${theme}-${state}-full.png`,fullPage:true});
  expect(errors).toEqual([]);
  expect(messages.filter(m=>/React|ref|findDOMNode|createRoot|key.*prop/i.test(m.text))).toEqual([]);
});

test('appearance switches live, including select portals, and preserves Semi input styles',async({page})=>{
  const {messages,errors}=await setup(page);
  const region=page.getByRole('region',{name:'告警与自愈记录'}),input=page.getByLabel('告警规则名称');
  await expect(region.getByRole('grid')).toHaveCount(2);
  const colors=()=>input.evaluate(el=>({color:getComputedStyle(el).color,background:getComputedStyle(el).backgroundColor,token:getComputedStyle(el).getPropertyValue('--semi-color-text-0').trim()}));
  const light=await colors();expect(light.background).toBe('rgba(0, 0, 0, 0)');
  await page.getByRole('button',{name:'切换暗色模式'}).click();
  const dark=await colors();expect(dark.color).not.toBe(light.color);expect(dark.token).not.toBe(light.token);
  await page.getByRole('combobox',{name:'告警处理方式',exact:true}).click();await expect(page.getByRole('listbox').getByText('自动处理',{exact:true})).toBeVisible();
  const popup=await page.getByRole('listbox').evaluate(el=>({theme:el.closest('body').getAttribute('theme-mode'),color:getComputedStyle(el).color}));expect(popup.theme).toBe('dark');
  await page.getByRole('listbox').getByText('自动处理',{exact:true}).click();
  await page.getByRole('button',{name:'切换亮色模式'}).click();expect(await colors()).toEqual(light);
  expect(errors).toEqual([]);expect(messages).toEqual([]);
});

for(const width of [1440,390])test(`loading, retry, independent active cursor and filter request contracts at ${width}px`,async({page})=>{
  await page.setViewportSize({width,height:900});
  const result=await setup(page,'hold'),active=page.getByRole('region',{name:'当前进行中的告警'}),timeline=page.getByRole('region',{name:'告警时间线'});
  await expect(active.getByRole('status')).toHaveText('正在读取告警记录…');await expect(timeline.getByRole('status')).toHaveText('正在读取告警记录…');
  await expect(timeline.getByRole('button',{name:'下一页'})).toBeDisabled();
  result.setState('error');await page.getByRole('button',{name:'刷新告警记录'}).click();await expect(timeline.getByRole('alert')).toBeVisible();
  result.setState('data');await timeline.getByRole('button',{name:'重试',exact:true}).click();await expect(records(timeline,width)).toHaveCount(7);
  await active.getByRole('button',{name:'重试',exact:true}).click();await expect(records(active,width)).toHaveCount(5);
  await active.getByRole('button',{name:'下一页'}).click();await expect(active.getByText('第 2 页',{exact:true})).toBeVisible();await expect(records(active,width)).toHaveCount(1);
  await expect(timeline.getByText('第 1 页',{exact:true})).toBeVisible();
  await page.getByRole('combobox',{name:'告警处理方式',exact:true}).click();await page.getByRole('listbox').getByText('自动处理',{exact:true}).click();
  await expect(records(active,width)).toHaveCount(5);await expect(active.getByRole('navigation')).toHaveCount(0);
  expect(result.requests.some(r=>r.path==='/alerts'&&r.query.status==='firing'&&r.query.cursor==='5'&&r.query.limit==='5')).toBe(true);
  expect(result.requests.filter(r=>r.path==='/alerts'&&r.query.notify==='record').map(r=>r.query)).toEqual(expect.arrayContaining([
    {notify:'record',alertname:'',since:'',status:'firing',limit:'5',cursor:''},
    {notify:'record',alertname:'',since:'',status:'all',limit:'20',cursor:''},
  ]));
  expect(result.requests.every(r=>r.method==='GET')).toBe(true);expect(result.errors).toEqual([]);
});

// Validate the actual layout and preserved content, including the inclusive breakpoint.
for(const theme of ['light','dark'])test(`full-width tables and complete cards across the breakpoint in ${theme}`,async({page})=>{
  await page.setViewportSize({width:1440,height:900});
  await setup(page);
  if(theme==='dark')await page.getByRole('button',{name:'切换暗色模式'}).click();
  const active=page.getByRole('region',{name:'当前进行中的告警'}),timeline=page.getByRole('region',{name:'告警时间线'});
  await expect(records(active)).toHaveCount(5);
  for(const region of [active,timeline]){
    const geometry=await region.evaluate(el=>{
      const table=el.querySelector('table').getBoundingClientRect(),section=el.getBoundingClientRect(),hint=el.querySelector('.alert-section-heading>span').getBoundingClientRect();
      return {left:table.left-section.left,right:table.right-section.right,hint:hint.right-table.right,widths:[...el.querySelectorAll('th')].map(th=>th.getBoundingClientRect().width)};
    });
    expect(Math.abs(geometry.left)).toBeLessThan(1);expect(Math.abs(geometry.right)).toBeLessThan(1);expect(Math.abs(geometry.hint)).toBeLessThan(1);
    expect(geometry.widths[0]).toBeGreaterThan(Math.max(...geometry.widths.slice(1)));
  }
  const headingGap=await page.locator('.alert-page-heading').evaluate(el=>el.getBoundingClientRect().top-document.querySelector('.semi-admin-header').getBoundingClientRect().bottom);
  expect(headingGap).toBeGreaterThanOrEqual(24);
  const iconGap=await page.locator('.alert-section-title').evaluate(el=>parseFloat(getComputedStyle(el).gap));expect(iconGap).toBeGreaterThanOrEqual(8);
  await expect(page.getByRole('button',{name:'刷新告警记录'}).locator('.semi-button-content>.semi-button-content-right')).toHaveCount(1);
  const desktopText=await records(active).first().innerText();
  const code=active.locator('.alert-rule-name code').first();expect(await code.evaluate(el=>getComputedStyle(el).fontFamily)).toContain('ui-monospace');
  await page.setViewportSize({width:769,height:900});await expect(active.getByRole('grid')).toHaveCount(1);
  await page.setViewportSize({width:768,height:900});await expect(active.getByRole('grid')).toHaveCount(0);await expect(records(active,768)).toHaveCount(5);
  await expect(page.locator('.alert-filters')).toHaveCSS('display','grid');
  await page.setViewportSize({width:390,height:844});await expect(records(timeline,390)).toHaveCount(7);
  const card=records(active,390).first();
  for(const text of ['需要处理','严重','进行中','开始时间：','恢复时间：等待恢复','持续时长：1 小时 0 分钟','review-service']){
    expect(desktopText).toContain(text);await expect(card.getByText(text,{exact:!text.endsWith('：')})).toBeVisible();
  }
  const bounds=await card.evaluate(el=>[...el.querySelectorAll('.semi-tag,time,dd')].map(node=>({left:node.getBoundingClientRect().left,right:node.getBoundingClientRect().right})));
  expect(bounds.every(b=>b.left>=0&&b.right<=390)).toBe(true);
  await card.getByText('查看说明',{exact:true}).click();await expect(card.getByText(events[0].description)).toBeVisible();
  await page.setViewportSize({width:1440,height:900});await expect(records(active)).toHaveCount(5);await expect(active.getByRole('list',{name:'告警记录'})).toHaveCount(0);
});

for(const width of [1440,390])test(`long alert titles use two lines and reveal their full text at ${width}px`,async({page})=>{
  await page.setViewportSize({width,height:900});
  const longTitle='连接租约释放降级，系统等待租约到期回收。'.repeat(12);
  await setup(page);
  await page.route('**/api/admin/console/alerts?**',route=>route.fulfill({json:{items:[{...events[0],summaryZh:longTitle}],nextCursor:null}}));
  await page.getByRole('button',{name:'刷新告警记录'}).click();
  const title=page.getByRole('region',{name:'当前进行中的告警'}).locator('.alert-record-title');
  await expect(title).toHaveText(longTitle);
  await expect(title).toHaveCSS('font-size','14px');
  // Semi replaces its measurement node while clamping; capture metrics only from a connected, styled node.
  let metrics;
  await expect.poll(async()=>{
    metrics=await title.evaluate(el=>({connected:el.isConnected,height:el.getBoundingClientRect().height,lineHeight:parseFloat(getComputedStyle(el).lineHeight),fontSize:parseFloat(getComputedStyle(el).fontSize),clamp:getComputedStyle(el).webkitLineClamp,overflow:el.scrollHeight>el.clientHeight}));
    return metrics.connected && Number.isFinite(metrics.fontSize) && Number.isFinite(metrics.lineHeight);
  }).toBe(true);
  expect(metrics.fontSize).toBeGreaterThanOrEqual(14);expect(metrics.fontSize).toBeLessThanOrEqual(15);
  expect(metrics.clamp).toBe('2');expect(metrics.height).toBeLessThanOrEqual(metrics.lineHeight*2+1);expect(metrics.overflow).toBe(true);
  await title.hover();await expect(page.getByRole('tooltip')).toHaveText(longTitle);
});
