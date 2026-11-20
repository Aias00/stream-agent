import test from 'node:test';
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {stripTypeScriptTypes} from 'node:module';
async function source(name){const js=stripTypeScriptTypes(await readFile(new URL(`../../src/${name}.ts`,import.meta.url),'utf8'),{mode:'transform'});return import(`data:text/javascript;base64,${Buffer.from(js).toString('base64')}`);}
const {workspaceModules,workspaceModule,registerWorkspaceModule,adminSection,adminSections}=await source('workspace-modules');
const url=value=>new URL(value,'https://workspace.test');
test('all current primary entry points resolve to their registered business identity',()=>{
  for(const module of workspaceModules){assert.equal(workspaceModule(url(module.href)),module.id);assert.ok(['account','business','admin'].includes(module.identity));}
  assert.equal(workspaceModule(url('/reviews/')),'reviews');
  assert.equal(workspaceModule(url('/admin/')),'reviews'); // existing workbench default is business
  assert.equal(workspaceModule(url('/settings/mail/?gmail=connected')),'mail');
});
test('admin sections and old hash links restore safely without treating business identity as account auth',()=>{
  for(const section of adminSections){assert.equal(adminSection(url(`/admin/?section=${section}`)),section);assert.equal(adminSection(url(`/admin/#admin-${section}`)),section);}
  assert.equal(adminSection(url('/admin/?section=__proto__')),'workbench');
  assert.equal(workspaceModule(url('/admin/?section=accounts&view=business')),'admin');
  assert.equal(workspaceModules.find(x=>x.id==='reviews').identity,'business');
  assert.equal(workspaceModules.find(x=>x.id==='admin').identity,'admin');
});
test('registering a future business is additive, same-origin and does not mutate existing modules',()=>{
  const before=structuredClone(workspaceModules),module={id:'invoices',label:'发票',href:'/?workspace=invoices',group:'business',identity:'business',description:'Invoice adapter'};
  const next=registerWorkspaceModule(workspaceModules,module);
  assert.equal(next.length,before.length+1);assert.deepEqual(workspaceModules,before);assert.deepEqual(next.at(-1),module);assert.equal(workspaceModule(url(module.href),next),'invoices');assert.equal(workspaceModule(url('/?workspace=unknown'),next),'conversation');
  assert.throws(()=>registerWorkspaceModule(next,module),/unique/);
  for(const href of ['https://external.test/','//external.test/','javascript:alert(1)','/\\external.test/'])assert.throws(()=>registerWorkspaceModule(workspaceModules,{...module,href}),/workspace/);
});
test('pure navigation and registration cannot initiate any fetch or business mutation',()=>{
  const old=globalThis.fetch;globalThis.fetch=()=>{throw Error('navigation performed a request');};
  try{for(const module of workspaceModules)workspaceModule(url(module.href));registerWorkspaceModule(workspaceModules,{id:'future',label:'Future',href:'/?workspace=future',group:'business',identity:'business',description:''});}
  finally{globalThis.fetch=old;}
});
test('mail reads verify the current account and never use an admin CSRF token',async()=>{
  const {gmailRequest}=await source('gmail-api'),old=globalThis.fetch,requests=[];
  globalThis.fetch=async(path,options)=>{requests.push({path,...options});return Response.json(path==='/api/login/session'?{authenticated:true,accountKey:'tenant:alice',csrfToken:'account-csrf'}:{items:[]});};
  try{
    await gmailRequest('deliveries',undefined,'tenant:alice');
    assert.deepEqual(requests.map(x=>[x.path,x.method||'GET']),[['/api/login/session','GET'],['/api/login/google/deliveries','GET']]);
    assert.equal(requests[1].headers['X-CSRF-Token'],'account-csrf');assert.equal(requests[1].headers['X-Mail-Account'],'tenant:alice');
    requests.length=0;await assert.rejects(()=>gmailRequest('preferences',undefined,'tenant:bob'),/login_account_changed/);assert.equal(requests.length,1);
  }finally{globalThis.fetch=old;}
});
test('the admin API expires only its own identity and read-only navigation does not attach a write proof',async()=>{
  const {createAdminApi}=await source('admin-api'),old=globalThis.fetch,requests=[];let expired=0;
  globalThis.fetch=async(path,options)=>{requests.push({path,...options});return path.endsWith('/overview')?Response.json({counts:{}}):Response.json({error:'admin_session_required'},{status:401});};
  try{const api=createAdminApi('admin-csrf',()=>expired++);await api('/overview');assert.equal(requests[0].method||'GET','GET');assert.equal(requests[0].headers.get('X-CSRF-Token'),null);await assert.rejects(()=>api('/session'));assert.equal(expired,1);assert.ok(requests.every(x=>!x.body));}
  finally{globalThis.fetch=old;}
});
