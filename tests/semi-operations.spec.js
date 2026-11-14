import {test,expect} from '@playwright/test';
import {adminNavigate} from './browser-controls.js';
import {spawn} from 'node:child_process';
import {mkdirSync} from 'node:fs';
import net from 'node:net';
let server,origin;
const shots='/tmp/semi-handoff-shots';
test.beforeAll(async()=>{
 mkdirSync(shots,{recursive:true});const socket=net.createServer();await new Promise(r=>socket.listen(0,'127.0.0.1',r));const port=socket.address().port;await new Promise(r=>socket.close(r));origin=`http://127.0.0.1:${port}`;
 server=spawn(process.execPath,['node_modules/vite/bin/vite.js','--config','frontend/vite.config.ts','--port',String(port),'--strictPort'],{stdio:'ignore'});
 await expect.poll(async()=>{try{return(await fetch(origin)).status;}catch{return 0;}}).toBe(200);
});
test.afterAll(()=>server?.kill());
async function setup(page,state='data'){
 const errors=[],messages=[],writes=[];
 page.on('pageerror',e=>errors.push(e.message));page.on('console',m=>{if(/warning|error/.test(m.type()))messages.push(m.text());});
 await page.route('**/api/admin/console/**',route=>{
  const path=new URL(route.request().url()).pathname.replace('/api/admin/console','');
  if(route.request().method()!=='GET')writes.push(path);
  let json={items:[],nextCursor:null};
  if(path==='/session/status')json={authenticated:true,csrfToken:'fixture',expiresAt:Date.now()+3600000};
  else if(path==='/overview')json={authenticationEnabled:true,counts:{tenants:1,users:1,sessions:1,activeRuns:0},provider:{},deploymentTools:{},permissions:[]};
  else if(path==='/integrations/clients')json={items:[{id:'alpha',name:'PR reviews',enabled:true}]};
  else if(path.endsWith('/schedules')){
   if(state==='error')return route.fulfill({status:503,json:{error:'temporarily_unavailable'}});
   json={items:state==='empty'?[]:[{schedule_id:'review',revision:1,job_key:'review:apache/shenyu',business_tenant:'engineering',business_subject:'bot',enabled:true,interval_seconds:3600,next_run_at:Date.now()+3600000,active_run:'known-run',failures:1,on_unknown:'BLOCK'}]};
  }
  return route.fulfill({json});
 });
 await page.goto(origin+'/admin/?view=schedules');await adminNavigate(page,'#admin-nav-workbench');
 return {errors,messages,writes};
}
for(const width of [1440,390])for(const theme of ['light','dark'])for(const state of ['data','empty','error'])test(`schedules ${width}px ${theme} ${state}`,async({page})=>{
 await page.setViewportSize({width,height:width===1440?900:844});const result=await setup(page,state);
 if(theme==='dark')await page.getByRole('button',{name:'切换暗色模式'}).click();
 const region=page.getByRole('region',{name:'周期任务',exact:true});
 if(state==='data'){
  await expect(region.getByRole('heading',{name:'review:apache/shenyu'})).toBeVisible();
  const interval=region.getByLabel('执行间隔（秒）');await interval.fill('30.5');await expect(region.getByRole('button',{name:'保存周期',exact:true})).toBeDisabled();
  await interval.fill('3600');await expect(region.getByRole('button',{name:'保存周期',exact:true})).toBeEnabled();
 }else if(state==='empty')await expect(region.getByText('该应用尚未登记周期任务。')).toBeVisible();
 else await expect(region.getByRole('alert')).toBeVisible();
 expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);
 await page.screenshot({path:`${shots}/schedules-${width}-${theme}-${state}.png`,fullPage:true});
 expect(result.errors).toEqual([]);expect(result.messages.filter(x=>/React|ref|findDOMNode|createRoot|key.*prop/i.test(x))).toEqual([]);expect(result.writes).toEqual([]);
});

test('normal logged-out discovery uses a successful status request, without fetching protected data',async({page})=>{
 const calls=[],errors=[];page.on('console',m=>{if(m.type()==='error')errors.push(m.text());});page.on('pageerror',e=>errors.push(e.message));
 await page.route('**/api/admin/console/**',route=>{calls.push(new URL(route.request().url()).pathname);return route.fulfill({json:{authenticated:false}});});
 await page.goto(origin+'/admin/');await expect(page.locator('input[type=password]')).toBeVisible();
 expect(calls.length).toBeGreaterThan(0);expect([...new Set(calls)]).toEqual(['/api/admin/console/session/status']);expect(errors).toEqual([]);
});
