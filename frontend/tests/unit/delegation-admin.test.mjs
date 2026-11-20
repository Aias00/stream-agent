import {setChecked} from '../arco-select.mjs';
import {choose as chooseArco,options as selectOptions} from '../arco-select.mjs';
import test from "node:test";
import assert from "node:assert/strict";
import { fileURLToPath } from "node:url";
import { createServer } from "vite";
import react from "@vitejs/plugin-react";
import { chromium, expect } from "@playwright/test";

async function withPanel(run) {
  const root=fileURLToPath(new URL("../../",import.meta.url));
  const fixture={name:"delegation-admin-fixture",configureServer(server){server.middlewares.use(async(request,response,next)=>{
    if(request.url!=="/fixture.html")return next();
    const html=await server.transformIndexHtml("/fixture.html",`<!doctype html><div id="root"></div><script type="module">
      import React,{useState} from "react";
      import {createRoot} from "react-dom/client";
      import {DelegationAdmin} from "/src/DelegationAdmin.tsx";
      import {AdminApiError} from "/src/admin-api.ts";
      const clone=value=>JSON.parse(JSON.stringify(value));
      const client=id=>({id,name:id==="alpha"?"Alpha":"Beta",enabled:true});
      const policy=clientId=>({clientId,enabled:false,revision:0,maxTtlSeconds:300,capabilities:[],scopes:[],resources:[],connectionIds:[]});
      const connection=(clientId,id)=>({clientId,id,name:id,enabled:true,revision:1,connectorRef:"food-read",credentialRef:"food-service",operations:["menus:read"],resources:["household:42"]});
      window.policies={alpha:policy("alpha"),beta:policy("beta")};
      window.connections={alpha:[connection("alpha","menus"),connection("alpha","recipes")],beta:[]};
      window.connectors=[{id:"food-read",operations:["menus:read","recipes:read"],credentialRefs:["food-service","food-next"]}];
      window.requests=[];window.pending=[];window.deferWrites=false;window.rejectStatus=0;
      window.complete=(index,fail=false)=>{const pending=window.pending[index];if(fail)pending.reject(new AdminApiError(409,"REVISION_CONFLICT"));else pending.resolve(pending.commit());};
      async function api(path,options={}){
        const method=options.method||"GET",body=options.body?JSON.parse(options.body):null;
        window.requests.push({path,method,body});
        if(path==="/integrations/connection-connectors")return {items:clone(window.connectors)};
        const match=/^\\/integrations\\/clients\\/(alpha|beta)\\/(delegation-policy|connections)(?:\\/([^/]+))?$/.exec(path);
        if(!match)throw new Error("Unexpected request "+path);
        const [,id,kind,connectionId]=match;
        if(method==="GET")return clone(kind==="delegation-policy"?window.policies[id]:{items:window.connections[id]});
        const commit=()=>{
          const result={...body,revision:body.revision+1};
          if(kind==="delegation-policy")window.policies[id]=clone(result);
          else{const existing=window.connections[id].findIndex(item=>item.id===connectionId);if(existing<0)window.connections[id].push(clone(result));else window.connections[id][existing]=clone(result);}
          return result;
        };
        if(window.rejectStatus)throw new AdminApiError(window.rejectStatus,"REVISION_CONFLICT");
        if(window.deferWrites)return await new Promise((resolve,reject)=>window.pending.push({resolve,reject,commit}));
        return commit();
      }
      function App(){const [id,setId]=useState("alpha");return React.createElement(React.Fragment,null,
        React.createElement("button",{onClick:()=>setId("alpha")},"选择 Alpha"),
        React.createElement("button",{onClick:()=>setId("beta")},"选择 Beta"),
        React.createElement(DelegationAdmin,{key:id,api,client:client(id)}));}
      createRoot(document.getElementById("root")).render(React.createElement(App));
    </script>`);
    response.writeHead(200,{"Content-Type":"text/html; charset=utf-8"});response.end(html);
  });}};
  const server=await createServer({configFile:false,root,plugins:[react(),fixture],server:{host:"127.0.0.1",port:0},appType:"custom"});let browser;
  try {
    await server.listen();browser=await chromium.launch({headless:true});const page=await browser.newPage(),errors=[];
    page.on("pageerror",error=>errors.push(error.message));
    await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/fixture.html`);
    await run(page);assert.deepEqual(errors,[]);
  }finally{await browser?.close();await server.close();}
}
const policy=page=>page.getByRole("form",{name:"委派签发策略",exact:true});
const connection=page=>page.getByRole("form",{name:"应用连接配置",exact:true});
const open=page=>page.getByRole("button",{name:"管理委派与连接",exact:true}).click();

test("delegation policy is lazy and disabled by default, and saves exact explicit authority",async()=>withPanel(async page=>{
  assert.deepEqual(await page.evaluate(()=>window.requests),[]);
  await open(page);
  const form=policy(page);
  await expect(form.getByLabel("信任应用后台签发用户委派",{exact:true})).not.toBeChecked();
  await expect(form.getByLabel("允许委派创建任务",{exact:true})).not.toBeChecked();
  await expect(form.getByLabel("允许委派回答人工输入",{exact:true})).not.toBeChecked();
  await setChecked(form.getByLabel("信任应用后台签发用户委派",{exact:true}),true);
  await expect(form.getByRole("button",{name:"保存委派策略",exact:true})).toBeDisabled();
  await form.getByLabel("可委派执行能力（id@version，逗号分隔）",{exact:true}).fill("menu.generate@1,menu.generate@1");
  await form.getByLabel("可委派资源（如 household:42，逗号分隔）",{exact:true}).fill("household:42");
  await setChecked(form.getByLabel("允许委派回答人工输入",{exact:true}),true);
  await expect(form.getByRole("button",{name:"保存委派策略",exact:true})).toBeDisabled();
  await expect(form.getByText("启用委派策略必须允许创建任务，人工回答只能作为附加权限。",{exact:true})).toBeVisible();
  await setChecked(form.getByLabel("允许委派创建任务",{exact:true}),true);
  await expect(form.getByRole("button",{name:"保存委派策略",exact:true})).toBeEnabled();
  await setChecked(form.getByLabel("允许委派回答人工输入",{exact:true}),false);
  await setChecked(form.getByLabel("menus",{exact:true}),true);
  await form.getByLabel("委派最长有效期（秒）",{exact:true}).fill("3600");
  await form.getByRole("button",{name:"保存委派策略",exact:true}).click();
  await expect(form.getByText("委派策略已保存。",{exact:true})).toBeVisible();
  const writes=await page.evaluate(()=>window.requests.filter(request=>request.method==="PUT"));
  assert.deepEqual(writes,[{path:"/integrations/clients/alpha/delegation-policy",method:"PUT",body:{clientId:"alpha",enabled:true,revision:0,maxTtlSeconds:3600,capabilities:["menu.generate@1"],scopes:["tasks:create"],resources:["household:42"],connectionIds:["menus"]}}]);
  assert.equal(await page.evaluate(()=>localStorage.length),0);
}));

test("connection form accepts only catalog refs and can disable a retired connector",async()=>withPanel(async page=>{
  await open(page);const form=connection(page);
  await form.getByLabel("连接 ID",{exact:true}).fill("new-menus");
  await form.getByLabel("连接名称",{exact:true}).fill("New menus");
  await chooseArco(form.getByLabel("预置连接器",{exact:true}),"food-read");
  await expect(form.getByRole("combobox",{name:"预置凭据引用",exact:true})).toHaveAttribute("data-value","food-service");
  await setChecked(form.getByLabel("menus:read",{exact:true}),true);
  await form.getByLabel("连接资源范围（精确引用，逗号分隔）",{exact:true}).fill("household:42");
  await setChecked(form.getByLabel("允许使用此连接",{exact:true}),true);
  await form.getByRole("button",{name:"保存应用连接",exact:true}).click();
  await expect(page.getByRole("button",{name:"New menus · 启用",exact:true})).toBeVisible();
  const saved=await page.evaluate(()=>window.requests.find(request=>request.method==="PUT").body);
  assert.deepEqual(saved,{clientId:"alpha",id:"new-menus",name:"New menus",enabled:true,revision:0,connectorRef:"food-read",credentialRef:"food-service",operations:["menus:read"],resources:["household:42"]});
  await page.evaluate(()=>{window.connectors=[];});
  await page.getByRole("button",{name:"刷新连接目录",exact:true}).click();
  await expect(form.getByRole("button",{name:"保存应用连接",exact:true})).toBeDisabled();
  await setChecked(form.getByLabel("允许使用此连接",{exact:true}),false);
  await form.getByRole("button",{name:"保存应用连接",exact:true}).click();
  await expect(page.getByRole("button",{name:"New menus · 停用",exact:true})).toBeVisible();
  const final=await page.evaluate(()=>window.requests.filter(request=>request.method==="PUT").at(-1).body);
  assert.equal(final.revision,1);assert.equal(final.enabled,false);
}));

test("policy conflicts retain the draft and require explicit reload before another save",async()=>withPanel(async page=>{
  await open(page);const form=policy(page);
  await form.getByLabel("委派最长有效期（秒）",{exact:true}).fill("1234");
  await page.evaluate(()=>{window.rejectStatus=409;window.policies.alpha={...window.policies.alpha,revision:1,maxTtlSeconds:600};});
  await form.getByRole("button",{name:"保存委派策略",exact:true}).click();
  await expect(form.getByRole("alert")).toContainText("当前草稿已保留");
  await expect(form.getByLabel("委派最长有效期（秒）",{exact:true})).toHaveValue("1234");
  await expect(form.getByRole("button",{name:"保存委派策略",exact:true})).toBeDisabled();
  await page.evaluate(()=>{window.rejectStatus=0;});
  await form.getByRole("button",{name:"重新加载委派策略（丢弃草稿）",exact:true}).click();
  await expect(form.getByLabel("委派最长有效期（秒）",{exact:true})).toHaveValue("600");
  await form.getByRole("button",{name:"保存委派策略",exact:true}).click();
  await expect(form.getByText("委派策略已保存。",{exact:true})).toBeVisible();
  assert.equal(await page.evaluate(()=>window.requests.filter(request=>request.method==="PUT").at(-1).body.revision),1);
}));

test("late connection or application saves cannot replace a newer draft",async()=>withPanel(async page=>{
  await open(page);await page.evaluate(()=>{window.deferWrites=true;});
  await page.getByRole("button",{name:"menus · 启用",exact:true}).click();
  const form=connection(page);
  await form.getByLabel("连接名称",{exact:true}).fill("Saved menus");
  await form.getByRole("button",{name:"保存应用连接",exact:true}).click();
  await page.getByRole("button",{name:"recipes · 启用",exact:true}).click();
  await form.getByLabel("连接名称",{exact:true}).fill("Unsaved recipes");
  await page.evaluate(()=>window.complete(0));
  await expect(form.getByLabel("连接名称",{exact:true})).toHaveValue("Unsaved recipes");
  await expect(form.getByRole("button",{name:"保存应用连接",exact:true})).toBeEnabled();

  const strategy=policy(page);
  await strategy.getByLabel("委派最长有效期（秒）",{exact:true}).fill("1234");
  await strategy.getByRole("button",{name:"保存委派策略",exact:true}).click();
  await page.getByRole("button",{name:"选择 Beta",exact:true}).click();await open(page);
  await strategy.getByLabel("委派最长有效期（秒）",{exact:true}).fill("5678");
  await page.evaluate(()=>window.complete(1));
  await expect(strategy.getByLabel("委派最长有效期（秒）",{exact:true})).toHaveValue("5678");
  await expect(strategy.getByRole("button",{name:"保存委派策略",exact:true})).toBeEnabled();
  await expect(strategy.getByRole("status")).toHaveCount(0);
}));
