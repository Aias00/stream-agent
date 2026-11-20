import {choose as chooseArco,options as selectOptions} from '../arco-select.mjs';
import test from 'node:test';
import assert from 'node:assert/strict';
import {fileURLToPath} from 'node:url';
import {createServer} from 'vite';
import react from '@vitejs/plugin-react';
import {chromium,expect} from '@playwright/test';

async function withDefinitions(run){
  const root=fileURLToPath(new URL('../../',import.meta.url));
  const fixture={name:'execution-definitions-fixture',configureServer(server){server.middlewares.use(async(req,res,next)=>{
    if(req.url!=='/fixture.html')return next();
    const html=await server.transformIndexHtml('/fixture.html',`<!doctype html><div id="root"></div><script type="module">
      import React from 'react';import {createRoot} from 'react-dom/client';
      import {ExecutionDefinitionsAdmin,ExecutionGrantsEditor} from '/src/ExecutionDefinitionsAdmin.tsx';
      import {AdminApiError} from '/src/admin-api.ts';
      const schema={type:'object',properties:{text:{type:'string'}},required:['text'],additionalProperties:false};
      const entries=['alpha','beta'].map(id=>({enabled:true,definition:{definitionHash:'fixture',publication:{id,version:'1',mode:'SINGLE_AGENT',inputSchema:schema,resultSchema:schema,limits:{maxTokens:64000,deadlineSeconds:120,maxParallel:1,maxSteps:1},single:{capability:{id:'text.generate',version:'1'}}}}}));
      window.pending=[];window.calls=[];window.finished=[];
      window.finish=(index,fail=false)=>{const item=window.pending[index];if(fail)item.reject(new AdminApiError(409,'REVISION_CONFLICT'));else item.resolve();};
      async function api(path,options={}){
        const value=options.body?JSON.parse(options.body):null;window.calls.push({path,method:options.method||'GET',value});
        if(options.method==='POST'){
          const index=window.pending.length;await new Promise((resolve,reject)=>window.pending.push({path,value,resolve,reject}));
          const definition={publication:value,definitionHash:'new'};entries.push({definition,enabled:true});window.finished.push(index);return definition;
        }
        if(options.method==='PUT'&&path.endsWith('/execution-grants')){
          const index=window.pending.length;try{await new Promise((resolve,reject)=>window.pending.push({path,value,resolve,reject}));return{clientId:path.split('/')[3],revision:value.expectedRevision+1,grants:value.grants};}finally{window.finished.push(index);}
        }
        if(options.method==='PUT'){
          const entry=entries.find(item=>path.includes('/'+item.definition.publication.id+'/versions/'));entry.enabled=value.enabled;return{enabled:value.enabled};
        }
        if(path.includes('/execution-drafts')||path.includes('/execution-bindings'))return{items:[],nextCursor:null};
        if(path.includes('/execution-definitions'))return{items:entries.slice(path.includes('?')?1:0,path.includes('?')?undefined:1),nextCursor:path.includes('?')?null:'page2'};
        if(path.endsWith('/execution-grants'))return{clientId:path.split('/')[3],revision:path.includes('/alpha/')?3:7,grants:[path.includes('/alpha/')?'alpha@1':'beta@1']};
        throw new Error('Unexpected fixture request '+path);
      }
      function App(){const [client,setClient]=React.useState('alpha');return React.createElement(React.Fragment,null,React.createElement('button',{onClick:()=>setClient('alpha')},'Choose Alpha'),React.createElement('button',{onClick:()=>setClient('beta')},'Choose Beta'),React.createElement(ExecutionGrantsEditor,{key:client,api,clientId:client}),React.createElement(ExecutionDefinitionsAdmin,{api}));}
      createRoot(document.getElementById('root')).render(React.createElement(App));
    </script>`);res.writeHead(200,{'Content-Type':'text/html; charset=utf-8'});res.end(html);
  });}};
  const server=await createServer({configFile:false,root,plugins:[react(),fixture],server:{host:'127.0.0.1',port:0},appType:'custom'});let browser;
  try{await server.listen();browser=await chromium.launch({headless:true});const page=await browser.newPage(),errors=[];page.on('pageerror',e=>errors.push(e.message));await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/fixture.html`);await page.getByText('兼容入口：直接发布统一执行版本',{exact:true}).click();await run(page);assert.deepEqual(errors,[]);}finally{await browser?.close();await server.close();}
}
const form=page=>page.locator('form').filter({has:page.getByLabel('统一能力 ID',{exact:true})});
const grantForm=page=>page.locator('form').filter({has:page.getByLabel('统一能力授权（id@version，逗号分隔）',{exact:true})});
async function finish(page,index,fail=false){await page.evaluate(({index,fail})=>window.finish(index,fail),{index,fail});await expect.poll(()=>page.evaluate(index=>window.finished.includes(index),index)).toBe(true);}

test('publication validates JSON/schema and emits only the selected mode configuration',async()=>withDefinitions(async page=>{
  const editor=form(page);await editor.getByLabel('统一能力 ID',{exact:true}).fill('published');
  await editor.getByLabel('统一输入 JSON Schema',{exact:true}).fill('{bad');await editor.getByRole('button',{name:'发布统一执行能力',exact:true}).click();
  await expect(editor.getByRole('alert')).toHaveText('输入 Schema不是有效 JSON。');assert.equal(await page.evaluate(()=>window.pending.length),0);
  await editor.getByLabel('统一输入 JSON Schema',{exact:true}).fill('[]');await editor.getByRole('button',{name:'发布统一执行能力',exact:true}).click();await expect(editor.getByRole('alert')).toContainText('必须是 JSON 对象');
  await editor.getByLabel('统一输入 JSON Schema',{exact:true}).fill('{"type":"object"}');
  for(const [index,mode,field] of [[0,'SINGLE_AGENT','single'],[1,'WORKFLOW','workflow'],[2,'MULTI_AGENT','multiAgent']]){
    await editor.getByLabel('统一能力 ID',{exact:true}).fill('published-'+index);await chooseArco(editor.getByLabel('执行模式',{exact:true}),mode);await editor.getByRole('button',{name:'发布统一执行能力',exact:true}).click();
    await expect.poll(()=>page.evaluate(()=>window.pending.length)).toBe(index+1);
    const value=await page.evaluate(index=>window.pending[index].value,index);assert.equal(value.mode,mode);assert.ok(value[field]);assert.deepEqual(['single','workflow','multiAgent'].filter(key=>key in value),[field]);
    if(mode==='WORKFLOW'){assert.equal(value.workflow.template.resultNode,'review');assert.equal(value.workflow.inputBindings[0].nodeId,'draft');}
    await finish(page,index);await expect(editor.getByRole('button',{name:'发布统一执行能力',exact:true})).toBeEnabled();
  }
}));

test('late publication refreshes paginated catalog without overwriting a copied draft',async()=>withDefinitions(async page=>{
  const editor=form(page);await page.getByRole('button',{name:'加载更多统一执行能力',exact:true}).click();await page.getByRole('button',{name:'复制 alpha@1 为新版本',exact:true}).click();
  await expect(editor.getByLabel('统一能力版本',{exact:true})).toHaveValue('');await editor.getByLabel('统一能力版本',{exact:true}).fill('2');await editor.getByRole('button',{name:'发布统一执行能力',exact:true}).click();
  await page.getByRole('button',{name:'复制 beta@1 为新版本',exact:true}).click();await editor.getByLabel('统一能力版本',{exact:true}).fill('beta-draft');await finish(page,0);
  await expect(editor.getByLabel('统一能力 ID',{exact:true})).toHaveValue('beta');await expect(editor.getByLabel('统一能力版本',{exact:true})).toHaveValue('beta-draft');await expect(editor.getByRole('button',{name:'发布统一执行能力',exact:true})).toBeEnabled();
  await page.getByRole('button',{name:'加载更多统一执行能力',exact:true}).click();await expect(page.getByRole('button',{name:'复制 alpha@2 为新版本',exact:true})).toBeVisible();
  await page.getByRole('button',{name:'停用 beta@1',exact:true}).click();await page.getByRole('button',{name:'加载更多统一执行能力',exact:true}).click();await expect(page.getByRole('button',{name:'启用 beta@1',exact:true})).toBeVisible();
}));

test('independent grants use CAS and late application responses cannot replace another draft',async()=>withDefinitions(async page=>{
  const editor=grantForm(page),input=editor.getByLabel('统一能力授权（id@version，逗号分隔）',{exact:true});
  await expect(input).toHaveValue('alpha@1');await input.fill('alpha@2');await editor.getByRole('button',{name:'保存统一执行授权',exact:true}).click();
  assert.deepEqual(await page.evaluate(()=>window.pending[0].value),{expectedRevision:3,grants:['alpha@2']});
  await page.getByRole('button',{name:'Choose Beta',exact:true}).click();await expect(input).toHaveValue('beta@1');await input.fill('beta@draft');await finish(page,0);
  await expect(input).toHaveValue('beta@draft');await editor.getByRole('button',{name:'保存统一执行授权',exact:true}).click();
  assert.deepEqual(await page.evaluate(()=>window.pending[1].value),{expectedRevision:7,grants:['beta@draft']});await finish(page,1,true);
  await expect(input).toHaveValue('beta@draft');await expect(editor.getByRole('alert')).toContainText('配置已被其他管理员修改');
}));
