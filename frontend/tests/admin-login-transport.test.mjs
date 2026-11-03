import test from 'node:test';
import assert from 'node:assert/strict';
import {fileURLToPath} from 'node:url';
import {createServer} from 'vite';
import {chromium} from '@playwright/test';

async function fixture(run) {
 const server=await createServer({configFile:false,root:fileURLToPath(new URL('../',import.meta.url)),server:{host:'127.0.0.1',port:0},appType:'custom',plugins:[{name:'login-transport-fixture',configureServer(server){server.middlewares.use(async(req,res,next)=>{
  if(req.url!='/fixture.html')return next();
  const html=await server.transformIndexHtml('/fixture.html',`<!doctype html><script type="module">
   import {loginAdmin,adminError,createAdminApi} from '/src/admin-api.ts';
   window.login=async()=>{try{return {session:await loginAdmin('fixture-private-key')}}catch(e){return {error:adminError(e),kind:e.kind,code:e.code}}};
   window.ready=true;
  </script>`);res.writeHead(200,{'Content-Type':'text/html'});res.end(html);
 });}}]});
 let browser;
 try {await server.listen();browser=await chromium.launch({headless:true});const page=await browser.newPage();await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/fixture.html`);await page.waitForFunction(()=>window.ready);await run(page);}
 finally {await browser?.close();await server.close();}
}
const session={authenticated:true,csrfToken:'fixture-csrf',expiresAt:Date.now()+100000,authenticationEnabled:true};

test('lost login response recovers session without resubmitting credentials',()=>fixture(async page=>{
 let posts=0,reads=0;
 await page.route('**/api/admin/console/**',async route=>{
  if(route.request().method()==='POST'){posts++;return route.abort('connectionreset');}
  reads++;return route.fulfill({json:session});
 });
 assert.deepEqual(await page.evaluate(()=>window.login()),{session});assert.equal(posts,1);assert.equal(reads,1);
}));

test('invalid key keeps authorization error and does not attempt session recovery',()=>fixture(async page=>{
 let reads=0;
 await page.route('**/api/admin/console/**',route=>{if(route.request().method()==='GET')reads++;return route.fulfill({status:401,json:{error:'invalid_admin_key'}});});
 assert.equal((await page.evaluate(()=>window.login())).code,'invalid_admin_key');assert.equal(reads,0);
}));

test('proxy HTML identifies response status and Ray without exposing content',()=>fixture(async page=>{
 await page.route('**/api/admin/console/**',route=>route.request().method()==='POST'
  ?route.fulfill({status:403,headers:{'content-type':'text/html','cf-ray':'abc123-LAX'},body:'<html>private proxy body</html>'})
  :route.fulfill({status:401,json:{error:'admin_session_required'}}));
 const result=await page.evaluate(()=>window.login());assert.equal(result.kind,'proxy_response');assert.match(result.error,/HTTP 403/);assert.match(result.error,/abc123-LAX/);assert.doesNotMatch(result.error,/private proxy body|fixture-private-key/);
}));

test('network failure is distinguished and malformed success is not accepted as login',()=>fixture(async page=>{
 await page.route('**/api/admin/console/**',route=>route.abort('connectionreset'));
 assert.equal((await page.evaluate(()=>window.login())).kind,'network');
 await page.unrouteAll();
 await page.route('**/api/admin/console/**',route=>route.fulfill({json:{unexpected:true}}));
 assert.equal((await page.evaluate(()=>window.login())).kind,'invalid_response');
}));
