import {compileComponents} from '../compile-components.mjs';
import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdtemp,readFile,writeFile,rm,mkdir} from 'node:fs/promises';
import {resolve,join} from 'node:path';
import {pathToFileURL} from 'node:url';
import {createElement as h} from 'react';
import {renderToStaticMarkup as render} from 'react-dom/server';
import {transformWithOxc} from 'vite';

const compiled=await compileComponents('UserAccountLogin');
const auth=compiled.module;
await rm(compiled.directory,{recursive:true,force:true});
const snapshot={config:{user_login:{enabled:true}},account:null,stopped:false};
const controller=new Proxy({},{get(){throw Error('server render initiated an authentication action');}});
const login=props=>render(h(auth.UserAccountLogin,{controller,snapshot,visible:true,cancellable:false,creating:false,accountGate:true,...props}));

test('public login has one heading and labelled native credential fields without transport during render',()=>{
 const html=login();
 assert.match(html,/<h1>登录 Stream Agent<\/h1>/);assert.equal((html.match(/<h[123]>/g)||[]).length,1);
 assert.match(html,/<form[^>]+id="account-login"/);assert.match(html,/<label>账号/);assert.match(html,/<label>密码/);
 assert.match(html,/id="login-name"[^>]*required=""/);assert.match(html,/autoComplete="username"/i);
 assert.match(html,/id="login-password"[^>]*type="password"/);assert.match(html,/autoComplete="current-password"/i);
 assert.match(html,/type="submit"[^>]*id="account-login-submit"|id="account-login-submit"[^>]*type="submit"/);
});
test('hidden and cancellable renewal forms retain their native visibility and optional auth routes',()=>{
 const html=login({visible:false,accountGate:false,cancellable:true,snapshot:{...snapshot,config:{user_login:{enabled:true,oidc:true,externalJwt:true}}}});
 assert.match(html,/<form[^>]*hidden=""/);assert.match(html,/<h2>登录你的账户<\/h2>/);
 assert.match(html,/id="login-tenant"/);assert.match(html,/id="oidc-login"/);assert.match(html,/使用外部身份凭据/);assert.match(html,/id="cancel-identity"/);
});
test('account requests keep same-origin credentials and separate CSRF only on the supplied operation',async()=>{
 const original=globalThis.fetch,calls=[];
 globalThis.fetch=async(path,options)=>{calls.push({path,...options});return Response.json({authenticated:false});};
 try{
  await auth.loginRequest('/session');
  await auth.loginRequest('/password/change',{currentPassword:'synthetic-current',newPassword:'synthetic-next',accountKey:'fixture:alice'},'fixture-csrf');
  assert.deepEqual(calls.map(x=>[x.path,x.method,x.credentials,x.cache]),[['/api/login/session','GET','same-origin','no-store'],['/api/login/password/change','POST','same-origin','no-store']]);
  assert.equal(calls[0].headers['X-CSRF-Token'],undefined);assert.equal(calls[1].headers['X-CSRF-Token'],'fixture-csrf');
  assert.equal(JSON.parse(calls[1].body).accountKey,'fixture:alice');
 }finally{globalThis.fetch=original;}
});
test('service and identity errors keep actionable messages without exposing response contents',async()=>{
 const original=globalThis.fetch;
 try{
  globalThis.fetch=async()=>new Response('private upstream content',{status:503});
  await assert.rejects(()=>auth.loginRequest('/session'),error=>auth.loginError(error)==='登录服务暂时不可用，请稍后重试。');
  globalThis.fetch=async()=>Response.json({error:'login_account_changed'},{status:409});
  await assert.rejects(()=>auth.loginRequest('/session'),error=>auth.loginError(error)==='浏览器登录状态属于其他账户，请重新输入当前账户的登录信息。');
 }finally{globalThis.fetch=original;}
});
