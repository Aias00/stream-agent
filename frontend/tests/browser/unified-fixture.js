import {workspaceSourceFingerprint} from '../../scripts/unified-workspace-fingerprint.mjs';
import {populatedAdmin,populatedTenant} from '../../test-fixtures/populated-admin.mjs';
import {expect} from '@playwright/test';
import {mkdir,readFile,writeFile} from 'node:fs/promises';
import {createHash} from 'node:crypto';
import {resolve} from 'node:path';
export const artifactDirectory=resolve('../docs/evidence/arco-unification/screenshots');
export async function capture(page,name){
 // Reset document scroll before a full-page capture so sticky navigation is recorded at the page origin.
 // Nested panels/dialogs remain open; the full document still includes their content.
 await page.evaluate(()=>window.scrollTo({top:0,left:0,behavior:'instant'}));
 await mkdir(artifactDirectory,{recursive:true});const path=resolve(artifactDirectory,name+'.png');const buffer=await page.screenshot({path,fullPage:true,animations:'disabled'});
 const tokens=await page.evaluate(()=>{const b=getComputedStyle(document.body),canvas=document.querySelector('.console-body');return {theme:document.body.getAttribute('arco-theme'),background:b.backgroundColor,color:b.color,canvas:canvas?getComputedStyle(canvas).backgroundColor:null,bg2:b.getPropertyValue('--color-bg-2'),fill2:b.getPropertyValue('--color-fill-2')};});
 const file=resolve(artifactDirectory,'screenshots.json');let manifest={};try{manifest=JSON.parse(await readFile(file,'utf8'));}catch(error){if(error.code!=='ENOENT')throw error;}
 const url=new URL(page.url());const served=await page.request.get(page.url());expect(served.ok()).toBe(true);const servedHtml=await served.body();const fixture=!url.pathname.endsWith('invite.html')&&servedHtml.includes(Buffer.from('fixture-'));manifest[name]={path,sha256:createHash('sha256').update(buffer).digest('hex'),route:url.pathname+url.search,viewport:page.viewportSize(),source:'isolated-synthetic-fixture',direction:'arco-pro',sourceSha256:await workspaceSourceFingerprint(),servedHtmlSha256:createHash('sha256').update(servedHtml).digest('hex'),fixtureBuild:fixture,fixtureManifestSha256:fixture?createHash('sha256').update(await readFile(resolve('dist-fixture/.vite/manifest.json'))).digest('hex'):null,buildIndexSha256:createHash('sha256').update(await readFile(resolve('dist/index.html'))).digest('hex'),tokens,capturedAt:new Date().toISOString()};await writeFile(file,JSON.stringify(manifest,null,2)+'\n');
}
export async function contained(page){expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1)).toBe(true);}
export async function openNavigation(page){const button=page.getByRole('button',{name:'打开导航',exact:true});if(await button.isVisible())await button.click();}
export async function fixtureRoutes(page,{admin=true,account=true,tasks='data',mail='data',business='data',populated=false}={}){
 const writes=[],reads=[],unhandled=[],errors=[],plans=[];let releaseLoading;const loadingGate=new Promise(resolve=>{releaseLoading=resolve;});
 const review={repo:'fixture/repository',number:12,title:'审阅待确认的接口变更',state:'WAITING',kind:'PR',github_url:'https://github.com/fixture/repository/pull/12',event_count:1,latest:{id:1,state:'WAITING',result:{summary:'需要确认兼容行为'}},history:[],interaction:{version:1,target:{id:'1'},state:'READY',actions:[{id:'answer',enabled:true,input:{maxLength:700,reference:'fixture-attention',question:'请确认接口兼容范围。'}}]}};
 page.on('pageerror',e=>errors.push(e.message));
 await page.route('**/*',async route=>{
   const request=route.request(),url=new URL(request.url()),p=url.pathname;
   if(!p.startsWith('/api/')&&!p.startsWith('/business-apps/'))return route.continue();
   if(p.match(/^\/api\/admin\/console\/(platform-authority|repository-mappings)\/plan$/)&&request.method()==='POST'){const body=request.postDataJSON();expect(body).toMatchObject({tenant:'fixture-org',user:'alice',accountRevision:1,enabled:true,authoritySource:'合成授权来源'});expect(body.operationId).toMatch(/^[a-f0-9-]{36}$/);expect(body.expectedRevision).toBe(p.includes('platform-authority')?4:0);plans.push({path:p,body});return route.fulfill({json:{planned:true}});}
   if(request.method()!=='GET'){writes.push({path:p,method:request.method()});return route.fulfill({status:409,json:{error:'fixture_writes_forbidden',code:'FIXTURE_WRITES_FORBIDDEN'}});}
   reads.push(p);let value;
   const populatedResult=populated&&(p.startsWith('/api/admin/console/')?populatedAdmin(request.url()):p.startsWith('/api/tenant-admin/')?populatedTenant(request.url()):null);
   if(populatedResult)return route.fulfill({json:populatedResult.value});
   if(p==='/api/login/session')value={authenticated:account,unifiedLogin:true,uiRole:admin?'administrator':'ordinary-user',capabilities:{platformManagement:admin,businessWorkspace:account},accountKey:account?'fixture-org:alice':undefined,displayName:'林溪 · Fixture',hasPassword:true,csrfToken:'fixture-account-proof',enabled:true};
   else if(p==='/api/login/sessions')value={items:[],nextCursor:''};
   else if(p==='/api/admin/console/session/status')value={authenticated:admin,csrfToken:'fixture-admin-proof',expiresAt:1893456000000,authenticationEnabled:true};
   else if(p==='/api/admin/console/overview')value={authenticationEnabled:true,userLoginEnabled:true,provider:{mode:'fixture'},deploymentTools:{enabled:false,allowWrites:false,allowed:[]},counts:{tenants:0,users:0,sessions:0,activeRuns:0},permissions:[]};
   else if(p==='/api/account/tasks'){
     if(tasks==='loading')await loadingGate;
     if(tasks==='error')return route.fulfill({status:503,json:{error:'fixture_unavailable'}});
     value={scope:'ACCOUNT_CONVERSATIONS',items:tasks==='empty'?[]:[{run_id:'fixture-run',session_id:'fixture-session',agent_id:'default',status:'RUNNING',title:tasks==='long'?'项目执行证据与审阅进展'.repeat(60):'整理本周项目进展',result_preview:'已保存上下文，等待进一步输入。',created_at:1794787200000}],next_cursor:''};
   }
   else if(p==='/api/account/work-items')value={items:populated?[{id:'fixture-goal',goal:'完成项目进展梳理与审阅',session_id:'fixture-session',stage:'IDLE',status:'OPEN',revision:1,deadline:1893456000000,attempts:[{run_id:'fixture-run',attempt_no:1,input_kind:'TURN',status:'COMPLETED',created_at:1794787200000}],usage:{calls:2,known_input_tokens:120,known_output_tokens:80,missing_calls:1},history:[]}]:[],next_cursor:''};
   else if(p==='/api/account/tasks/gaps')value={items:[{gapId:'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',status:'CONFIGURING',source:'MODEL',requirementText:'需要汇总审阅证据'}]};
   else if(p==='/api/account/tasks/gaps/aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa/recovery')value={gapId:'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',revision:1,status:'CONFIGURING',requirementText:'需要汇总审阅证据',sessionId:'fixture-session',usable:false,reasonCode:'REQUESTER_REVALIDATION_REQUIRED',resolution:null,choices:[]};
   else if(p==='/api/login/google/status')value={enabled:true,connected:true};
   else if(p==='/api/login/google/preferences')value={defaultSender:'',revision:2,stale:false};
   else if(p==='/api/login/google/senders')value={items:[{email:'alice@example.test',primary:true,defaultSender:true}],requiresAuthorization:false};
   else if(p==='/api/login/google/deliveries'){
     if(mail==='error')return route.fulfill({status:503,json:{error:'gmail_service_unavailable'}});
     value={items:mail==='empty'?[]:[{operationId:'fixture-unconfirmed-operation',status:'UNKNOWN',createdAt:1794787200000}]};
   }
   else if(p==='/api/business/reviews/execution')value={enabled:false,ready:false};
   else if(p==='/api/business/reviews'){
     if(business==='denied')return route.fulfill({json:{repositories:[]}});
     value={repositories:business==='empty'?[]:[{scope_key:'fixture-scope',repository:business==='long'?'fixture/'+('repository-with-a-long-name-'.repeat(20)):'fixture/repository',client_id:'fixture',business_tenant:'fixture-org',business_subject:'alice',owner:'fixture-owner',epoch:1}]};
   }
   else if(p==='/api/business/reviews/events')value={items:[{event_id:'fixture-event',legacy_id:12,item_number:12,kind:'PR',head_sha:'fixture-head',state:'WAITING',task_id:'fixture-task-'+('long-agent-name-'.repeat(20)),work_id:'fixture-work',revision:1,paused:false}],next_before:0};
   else if(p==='/api/business/reviews/events/fixture-event')value={event_id:'fixture-event',legacy_id:12,item_number:12,kind:'PR',state:'WAITING',work_id:'fixture-work',snapshot_json:'{"title":"合成审阅事项"}',result_json:'{"summary":"等待确认执行结果"}',deliveries:[{delivery_id:'fixture-delivery',state:'UNKNOWN',action:'REVIEW',quarantined:true,url:''}],runtime_policy:[],historical_rows:[],audit:[],work:[]};
   else if(p==='/business-apps/repo-triage/api/session'){
     if(business==='denied')return route.fulfill({status:401,json:{code:'SESSION_REQUIRED'}});
     value={csrf:'fixture-business-proof'};
   }
   else if(p==='/business-apps/repo-triage/api/analytics')value={generated_at:1700000000,items_count:0,current_head_published_items:0,latest_item_states:{},usage:{known_total_tokens:0,missing_usage_calls:0,uncached_tasks:0,complete:true},retry_usage:{known_total_tokens:0},repositories:[],failures:[],rankings:[]};
   else if(p==='/business-apps/repo-triage/api/items'){
     if(business==='error')return route.fulfill({status:503,json:{code:'UPSTREAM_REJECTED'}});
     value={items:populated?[review]:[],automatic_reviews:false};
   }
   else if(p==='/business-apps/repo-triage/api/items/1')value=review;
   // Explicit collection fixtures only. Unlisted endpoints fail and are reported.
   else if(['/api/admin/console/integrations/clients','/api/admin/console/tenants','/api/admin/console/agents','/api/admin/console/agent-presets','/api/admin/console/tools','/api/admin/console/execution-processors','/api/admin/console/providers','/api/admin/console/provider-bindings','/api/admin/console/model-bindings','/api/admin/console/model-routes','/api/admin/console/integrations/capabilities','/api/admin/console/integrations/agent-capabilities','/api/admin/console/integrations/execution-definitions','/api/admin/console/integrations/execution-drafts','/api/admin/console/integrations/model-bindings','/api/admin/console/integrations/execution-profiles','/api/admin/console/integrations/model-routes'].includes(p))value={items:[],nextCursor:null};
   else if(p==='/api/admin/console/alerts')value={items:[],nextCursor:null};
   else if(p==='/api/admin/console/alerts/summary')value={items:[]};
   else if(p==='/api/admin/console/capability-gaps')value={items:[],nextCursor:null};
   else if(p==='/api/admin/console/capability-gaps/summary')value={pending:0,pendingCount:0};
   else if(p==='/api/admin/console/audit')value={items:[],hasMore:false,nextCursor:null};
   else if(p==='/api/admin/console/agents/limits')value={};
   else if(p==='/api/admin/console/platform-authority')value={revision:0,items:[]};
   else if(p==='/api/admin/console/repository-mappings')value={repositories:[],grants:[]};
   else {unhandled.push(p);return route.fulfill({status:501,json:{error:'unhandled_fixture_read',code:'UNHANDLED_FIXTURE_READ'}});}
   return route.fulfill({json:value});
 });
 return {writes,reads,unhandled,errors,releaseLoading,plans};
}
