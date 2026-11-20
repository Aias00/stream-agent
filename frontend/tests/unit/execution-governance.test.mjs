import {setChecked} from '../arco-select.mjs';
import test from 'node:test';
import assert from 'node:assert/strict';
import {fileURLToPath} from 'node:url';
import {createServer} from 'vite';
import react from '@vitejs/plugin-react';
import {chromium,expect} from '@playwright/test';

const draftA='11111111-1111-4111-8111-111111111111',draftB='22222222-2222-4222-8222-222222222222';
async function fixture(run){
  const root=fileURLToPath(new URL('../../',import.meta.url));
  const plugin={name:'execution-governance-fixture',configureServer(server){server.middlewares.use(async(req,res,next)=>{
    if(req.url!=='/fixture.html')return next();
    const html=await server.transformIndexHtml('/fixture.html',`<!doctype html><div id="root"></div><script type="module">
      import React from 'react';import {createRoot} from 'react-dom/client';
      import {ExecutionDraftsAdmin} from '/src/ExecutionDraftsAdmin.tsx';import {ExecutionBindingsAdmin} from '/src/ExecutionBindingsAdmin.tsx';import {AdminApiError} from '/src/admin-api.ts';
      const initial={id:'meal.plan',version:'2',mode:'SINGLE_AGENT',inputSchema:{type:'object'},resultSchema:{type:'object'},limits:{maxTokens:1000},single:{capability:{id:'text.generate',version:'1'}}};
      const draft=(id,publication,revision)=>({id,publication,revision,status:'DRAFT',publishedDefinitionHash:null,createdAt:1,updatedAt:1});
      const drafts=new Map([['${draftA}',draft('${draftA}',initial,3)],['${draftB}',draft('${draftB}',{...initial,id:'meal.review',version:'3'},7)]]);
      const binding=(clientId,name,revision,capabilityVersion)=>({clientId,name,revision,capabilityId:'meal.plan',capabilityVersion,enabled:true,createdAt:1,updatedAt:1});
      const bindings=new Map([['alpha/live',binding('alpha','live',4,'2')],['alpha/canary',binding('alpha','canary',1,'3')],['beta/live',binding('beta','live',8,'9')]]);
      const history=new Map([['alpha/live',[binding('alpha','live',4,'2'),binding('alpha','live',2,'1')]],['beta/live',[binding('beta','live',8,'9')]]]);
      window.calls=[];window.rules=[];window.pending=[];window.published=0;window.drafts=drafts;
      window.finish=(index,status=0)=>{const pending=window.pending[index];if(status)pending.reject(new AdminApiError(status,'REVISION_CONFLICT'));else pending.resolve();};
      const clone=value=>JSON.parse(JSON.stringify(value));
      function page(items,url){const next=url.searchParams.has('cursor');return{items:next?items.slice(1):items.slice(0,1),nextCursor:!next&&items.length>1?'next':null};}
      async function api(path,options={}){
        const method=options.method||'GET',value=options.body?JSON.parse(options.body):null,call={path,method,value,done:false};window.calls.push(call);
        const rule=window.rules.find(item=>!item.used&&(!item.method||item.method===method)&&path.includes(item.path));if(rule)rule.used=true;
        try{
          if(rule?.type==='hold')await new Promise((resolve,reject)=>window.pending.push({resolve,reject,path,method,value}));
          if(rule?.type==='reject')throw new AdminApiError(rule.status||409,'REVISION_CONFLICT');
          const result=perform(new URL(path,'http://fixture'),method,value);
          if(rule?.type==='lost')throw new TypeError('response lost after commit');
          return clone(result);
        }finally{call.done=true;}
      }
      function perform(url,method,value){
        const path=url.pathname,parts=path.split('/');
        if(path==='/integrations/execution-drafts')return page([...drafts.values()].map(({publication,...item})=>item),url);
        if(path.startsWith('/integrations/execution-drafts/')){
          const id=parts[3],operation=parts[4],saved=drafts.get(id);
          if(method==='PUT'){
            if((saved?.revision||0)!==value.expectedRevision)throw new AdminApiError(409,'REVISION_CONFLICT');
            const result={...draft(id,value.publication,(saved?.revision||0)+1),updatedAt:Date.now()};drafts.set(id,result);return result;
          }
          if(!saved)throw new AdminApiError(404,'DRAFT_NOT_FOUND');
          if(method==='POST'){
            if(saved.revision!==value.expectedRevision)throw new AdminApiError(409,'REVISION_CONFLICT');
            if(operation==='preflight'){
              if(!saved.publication.id||!saved.publication.version||!saved.publication.mode)throw new AdminApiError(400,'PUBLICATION_INVALID');
              return{draftId:id,revision:saved.revision,definitionHash:'hash-'+saved.revision,capabilityId:saved.publication.id,version:saved.publication.version,mode:saved.publication.mode};
            }
            if(operation==='publish'){
              if(value.definitionHash!=='hash-'+saved.revision)throw new AdminApiError(409,'HASH_CONFLICT');
              saved.status='PUBLISHED';saved.publishedDefinitionHash=value.definitionHash;saved.revision++;return saved;
            }
            if(operation==='archive'){saved.status='ARCHIVED';saved.revision++;return saved;}
          }
          if(operation==='diff')return{draftId:id,revision:saved.revision,baseVersion:url.searchParams.get('baseVersion'),changes:[{path:'/single/capability/version',kind:'replace',beforeHash:'before',afterHash:'after'}],truncated:true};
          return saved;
        }
        if(path.includes('/execution-bindings')){
          const clientId=parts[3],name=parts[5],key=clientId+'/'+name;
          if(!name)return page([...bindings.values()].filter(item=>item.clientId===clientId),url);
          const saved=bindings.get(key);
          if(method==='PUT'){
            if((saved?.revision||0)!==value.expectedRevision)throw new AdminApiError(409,'REVISION_CONFLICT');
            const result={clientId,name,revision:(saved?.revision||0)+1,capabilityId:value.capabilityId,capabilityVersion:value.capabilityVersion,enabled:value.enabled,createdAt:1,updatedAt:Date.now()};bindings.set(key,result);history.set(key,[result,...history.get(key)||[]]);return result;
          }
          if(!saved)throw new AdminApiError(404,'BINDING_NOT_FOUND');
          return parts[6]==='history'?page(history.get(key)||[],url):saved;
        }
        throw new Error('Unexpected request '+path);
      }
      function App(){const [client,setClient]=React.useState('alpha');return React.createElement(React.Fragment,null,React.createElement('button',{onClick:()=>setClient('beta')},'Choose Beta'),React.createElement(ExecutionDraftsAdmin,{api,initial,onPublished:()=>window.published++}),React.createElement(ExecutionBindingsAdmin,{key:client,api,clientId:client}));}
      createRoot(document.getElementById('root')).render(React.createElement(App));
    </script>`);res.writeHead(200,{'Content-Type':'text/html; charset=utf-8'});res.end(html);
  });}};
  const server=await createServer({configFile:false,root,plugins:[react(),plugin],server:{host:'127.0.0.1',port:0},appType:'custom'});let browser;
  try{await server.listen();browser=await chromium.launch({headless:true});const page=await browser.newPage(),errors=[];page.setDefaultTimeout(5000);page.on('pageerror',error=>errors.push(error.message));await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/fixture.html`);try{await run(page);}catch(error){if(errors.length)error.message+='; browser errors: '+errors.join('; ');throw error;}assert.deepEqual(errors,[]);}finally{await browser?.close();await server.close();}
}
const drafts=page=>page.getByRole('region',{name:'执行定义草稿',exact:true});
const bindings=page=>page.getByRole('region',{name:'应用活动绑定',exact:true});
const rule=(page,value)=>page.evaluate(value=>window.rules.push(value),value);
async function lastCall(page,method,suffix){return page.evaluate(({method,suffix})=>window.calls.filter(item=>item.method===method&&item.path.endsWith(suffix)).at(-1),{method,suffix});}
async function finish(page,index,status=0){await page.evaluate(({index,status})=>window.finish(index,status),{index,status});}
async function openDraft(page,id=draftA){await drafts(page).getByRole('button',{name:'打开草稿 '+id,exact:true}).click();await expect(drafts(page).getByLabel('执行草稿 JSON',{exact:true})).toBeVisible();}

test('drafts persist incomplete objects; publishing needs the saved revision and editing invalidates preflight',async()=>fixture(async page=>{
  const section=drafts(page),input=section.getByLabel('执行草稿 JSON',{exact:true});
  const publication=JSON.parse(await input.inputValue());
  await input.fill('{bad');await section.getByRole('button',{name:'保存执行草稿',exact:true}).click();await expect(section.getByRole('alert')).toHaveText('草稿不是有效 JSON。');
  assert.equal(await page.evaluate(()=>window.calls.filter(call=>call.method==='PUT').length),0);
  await input.fill('{}');await section.getByRole('button',{name:'保存执行草稿',exact:true}).click();await expect(section.getByRole('status')).toContainText('草稿已保存');
  const created=await page.evaluate(()=>window.calls.find(call=>call.method==='PUT'));assert.equal(created.value.expectedRevision,0);assert.deepEqual(created.value.publication,{});assert.match(created.path,/execution-drafts\/[a-f0-9-]{36}$/);
  await section.getByRole('button',{name:'预检已保存草稿',exact:true}).click();await expect(section.getByRole('alert')).toContainText('PUBLICATION_INVALID');await expect(section.getByRole('button',{name:'发布已预检草稿',exact:true})).toBeDisabled();
  await input.fill(JSON.stringify(publication));await section.getByRole('button',{name:'保存执行草稿',exact:true}).click();await expect(section.getByRole('status')).toContainText('草稿已保存');
  await section.getByRole('button',{name:'预检已保存草稿',exact:true}).click();await expect(section.getByRole('button',{name:'发布已预检草稿',exact:true})).toBeEnabled();
  await input.fill(JSON.stringify({...publication,version:'3'}));await expect(section.getByRole('button',{name:'发布已预检草稿',exact:true})).toBeDisabled();await expect(section.getByRole('button',{name:'预检已保存草稿',exact:true})).toBeDisabled();
  await section.getByRole('button',{name:'保存执行草稿',exact:true}).click();await expect(section.getByRole('status')).toContainText('草稿已保存');
  await section.getByRole('button',{name:'预检已保存草稿',exact:true}).click();await expect(section.getByRole('button',{name:'发布已预检草稿',exact:true})).toBeEnabled();
  await section.getByRole('button',{name:'发布已预检草稿',exact:true}).click();await expect(section.getByRole('status')).toHaveText('执行版本已发布。');
  assert.deepEqual((await lastCall(page,'POST','/publish')).value,{expectedRevision:3,definitionHash:'hash-3'});await expect(input).toBeDisabled();assert.equal(await page.evaluate(()=>window.published),1);
  await section.getByRole('button',{name:'复制当前定义为新草稿',exact:true}).click();await expect(input).toBeEnabled();assert.equal(JSON.parse(await input.inputValue()).version,'');await expect(section.getByRole('button',{name:'预检已保存草稿',exact:true})).toBeDisabled();
}));

test('draft CAS errors retain local JSON; diff uses the saved revision and archive makes it read-only',async()=>fixture(async page=>{
  await openDraft(page);const section=drafts(page),input=section.getByLabel('执行草稿 JSON',{exact:true});const edited='{"id":"meal.plan","version":"next","mode":"SINGLE_AGENT"}';
  await input.fill(edited);await rule(page,{method:'PUT',path:draftA,type:'reject',status:409});await section.getByRole('button',{name:'保存执行草稿',exact:true}).click();
  await expect(section.getByRole('alert')).toContainText('修改仍保留');await expect(input).toHaveValue(edited);
  await section.getByRole('button',{name:'读取服务器状态并保留本地编辑',exact:true}).click();await expect(section.getByRole('status')).toContainText('本地编辑已保留');await expect(input).toHaveValue(edited);
  await section.getByRole('button',{name:'保存执行草稿',exact:true}).click();await expect(section.getByRole('status')).toContainText('草稿已保存');
  await section.getByLabel('对比已发布版本',{exact:true}).fill('1-stable');await section.getByRole('button',{name:'比较已保存草稿',exact:true}).click();
  await expect(section.getByRole('cell',{name:'/single/capability/version',exact:true})).toBeVisible();await expect(section.getByText(/差异已截断/)).toBeVisible();
  assert.ok(await lastCall(page,'GET','/diff?baseVersion=1-stable'));
  await section.getByRole('button',{name:'归档执行草稿',exact:true}).click();await expect(input).toBeDisabled();assert.equal((await lastCall(page,'POST','/archive')).value.expectedRevision,4);
}));

test('lost publish response locks retries until reading the same draft confirms its committed publication',async()=>fixture(async page=>{
  await openDraft(page);const section=drafts(page);await section.getByRole('button',{name:'预检已保存草稿',exact:true}).click();await expect(section.getByRole('button',{name:'发布已预检草稿',exact:true})).toBeEnabled();
  await rule(page,{method:'POST',path:'/publish',type:'lost'});await section.getByRole('button',{name:'发布已预检草稿',exact:true}).click();await expect(section.getByRole('alert')).toContainText('操作结果未知');
  await expect(section.getByLabel('执行草稿 JSON',{exact:true})).toBeDisabled();await expect(section.getByRole('button',{name:'发布已预检草稿',exact:true})).toBeDisabled();
  await rule(page,{method:'GET',path:draftA,type:'reject',status:503});await section.getByRole('button',{name:'读取同一草稿确认结果',exact:true}).click();await expect(section.getByRole('alert')).toContainText('服务暂时不可用');await expect(section.getByLabel('执行草稿 JSON',{exact:true})).toBeDisabled();
  await section.getByRole('button',{name:'读取同一草稿确认结果',exact:true}).click();await expect(section.getByRole('status')).toContainText('PUBLISHED');
  assert.equal(await page.evaluate(()=>window.calls.filter(item=>item.path.endsWith('/publish')).length),1);assert.equal(await page.evaluate(()=>window.published),1);
}));

test('unknown draft creation keeps the UUID and local JSON while confirmation recovers its server revision',async()=>fixture(async page=>{
  const section=drafts(page),input=section.getByLabel('执行草稿 JSON',{exact:true});await input.fill('{"id":"draft-only"}');await rule(page,{method:'PUT',path:'/execution-drafts/',type:'lost'});
  await section.getByRole('button',{name:'保存执行草稿',exact:true}).click();await expect(section.getByRole('alert')).toContainText('操作结果未知');const sent=await page.evaluate(()=>window.calls.find(item=>item.method==='PUT'));
  await section.getByRole('button',{name:'读取同一草稿确认结果',exact:true}).click();await expect(section.getByRole('status')).toContainText('修订 1');await expect(input).toHaveValue('{"id":"draft-only"}');assert.ok(await lastCall(page,'GET',sent.path));
  // Whitespace is still local editing; saving remains a CAS update of the same UUID.
  await section.getByRole('button',{name:'保存执行草稿',exact:true}).click();await expect(section.getByRole('status')).toContainText('草稿已保存');assert.equal((await lastCall(page,'PUT',sent.path)).value.expectedRevision,1);
  assert.equal(await page.evaluate(()=>new Set(window.calls.filter(item=>item.method==='PUT').map(item=>item.path)).size),1);
}));

test('late draft preflight and save responses cannot overwrite a newly selected draft',async()=>fixture(async page=>{
  const section=drafts(page);await section.getByRole('button',{name:'加载更多执行草稿',exact:true}).click();await openDraft(page);
  await rule(page,{method:'POST',path:draftA+'/preflight',type:'hold'});await section.getByRole('button',{name:'预检已保存草稿',exact:true}).click();await expect.poll(()=>page.evaluate(()=>window.pending.length)).toBe(1);
  await openDraft(page,draftB);const input=section.getByLabel('执行草稿 JSON',{exact:true});await input.fill('{"id":"keep-this-local"}');await finish(page,0);
  await expect(input).toHaveValue('{"id":"keep-this-local"}');await expect(section.getByRole('button',{name:'发布已预检草稿',exact:true})).toBeDisabled();
  await rule(page,{method:'PUT',path:draftB,type:'hold'});await section.getByRole('button',{name:'保存执行草稿',exact:true}).click();await expect.poll(()=>page.evaluate(()=>window.pending.length)).toBe(2);
  await section.getByRole('button',{name:'新建执行草稿',exact:true}).click();await input.fill('{"id":"newer-local"}');await finish(page,1);await expect(input).toHaveValue('{"id":"newer-local"}');await expect(section.getByRole('button',{name:'预检已保存草稿',exact:true})).toBeDisabled();
}));

test('binding switch and explicit history rollback use current CAS revisions without touching grants',async()=>fixture(async page=>{
  const section=bindings(page);await section.getByRole('button',{name:'加载更多活动绑定',exact:true}).click();await expect(section.getByRole('button',{name:'编辑绑定 canary',exact:true})).toBeVisible();
  await section.getByRole('button',{name:'编辑绑定 live',exact:true}).click();const version=section.getByLabel('绑定目标能力版本',{exact:true});await expect(version).toHaveValue('2');await version.fill('3');await section.getByRole('button',{name:'保存活动绑定',exact:true}).click();
  await expect(section.getByRole('status')).toContainText('当前修订 5');assert.deepEqual((await lastCall(page,'PUT','/execution-bindings/live')).value,{expectedRevision:4,capabilityId:'meal.plan',capabilityVersion:'3',enabled:true});
  await section.getByRole('button',{name:'查看绑定历史',exact:true}).click();await section.getByRole('button',{name:'加载更多绑定历史',exact:true}).click();await section.getByRole('button',{name:'指回历史修订 2',exact:true}).click();
  await expect(section.getByRole('status')).toContainText('当前修订 6');await expect(version).toHaveValue('1');assert.deepEqual((await lastCall(page,'PUT','/execution-bindings/live')).value,{expectedRevision:5,capabilityId:'meal.plan',capabilityVersion:'1',enabled:true});
  await setChecked(section.getByLabel('启用活动绑定',{exact:true}),false);await section.getByRole('button',{name:'保存活动绑定',exact:true}).click();await expect(section.getByRole('status')).toContainText('当前修订 7');assert.equal((await lastCall(page,'PUT','/execution-bindings/live')).value.enabled,false);
  assert.equal(await page.evaluate(()=>window.calls.some(item=>item.path.includes('grants'))),false);
}));

test('binding conflict retains edits; a late application save cannot replace another application draft',async()=>fixture(async page=>{
  const section=bindings(page);await section.getByRole('button',{name:'编辑绑定 live',exact:true}).click();const version=section.getByLabel('绑定目标能力版本',{exact:true});await expect(version).toHaveValue('2');await version.fill('local-conflict');
  await rule(page,{method:'PUT',path:'/alpha/execution-bindings/live',type:'reject',status:409});await section.getByRole('button',{name:'保存活动绑定',exact:true}).click();await expect(section.getByRole('alert')).toContainText('修改仍保留');await expect(version).toHaveValue('local-conflict');
  await rule(page,{method:'PUT',path:'/alpha/execution-bindings/live',type:'hold'});await section.getByRole('button',{name:'保存活动绑定',exact:true}).click();await expect.poll(()=>page.evaluate(()=>window.pending.length)).toBe(1);
  await page.getByRole('button',{name:'Choose Beta',exact:true}).click();await section.getByRole('button',{name:'编辑绑定 live',exact:true}).click();await expect(version).toHaveValue('9');await version.fill('beta-local');await finish(page,0);await expect(version).toHaveValue('beta-local');
  await section.getByRole('button',{name:'保存活动绑定',exact:true}).click();await expect(section.getByRole('status')).toContainText('当前修订 9');assert.equal((await lastCall(page,'PUT','/beta/execution-bindings/live')).value.expectedRevision,8);
}));

test('unknown binding mutation stays locked until a same-name read and preserves local fields',async()=>fixture(async page=>{
  const section=bindings(page);await section.getByRole('button',{name:'编辑绑定 live',exact:true}).click();const version=section.getByLabel('绑定目标能力版本',{exact:true});await expect(version).toHaveValue('2');await version.fill('new-version');await rule(page,{method:'PUT',path:'/alpha/execution-bindings/live',type:'lost'});
  await section.getByRole('button',{name:'保存活动绑定',exact:true}).click();await expect(section.getByRole('alert')).toContainText('保存结果未知');await expect(version).toBeDisabled();
  await section.getByRole('button',{name:'读取同一绑定确认结果',exact:true}).click();await expect(section.getByRole('status')).toContainText('修订 5');await expect(version).toHaveValue('new-version');await expect(version).toBeEnabled();
  assert.equal(await page.evaluate(()=>window.calls.filter(item=>item.method==='PUT').length),1);
}));

test('new binding validates its stable name and creates only one revision-zero request',async()=>fixture(async page=>{
  const section=bindings(page),name=section.getByLabel('活动绑定名称',{exact:true});await name.fill('INVALID');await section.getByLabel('绑定目标能力 ID',{exact:true}).fill('meal.plan');await section.getByLabel('绑定目标能力版本',{exact:true}).fill('2');await section.getByRole('button',{name:'保存活动绑定',exact:true}).click();
  assert.equal(await page.evaluate(()=>window.calls.filter(item=>item.method==='PUT').length),0);
  await name.fill('meal.prod-1');await section.getByRole('button',{name:'保存活动绑定',exact:true}).click();await expect(section.getByRole('status')).toContainText('当前修订 1');
  assert.deepEqual((await lastCall(page,'PUT','/execution-bindings/meal.prod-1')).value,{expectedRevision:0,capabilityId:'meal.plan',capabilityVersion:'2',enabled:true});await expect(name).toHaveAttribute('readonly','');
}));
