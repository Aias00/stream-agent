import {compileComponents} from '../compile-components.mjs';
import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdtemp,readFile,writeFile,rm,mkdir} from 'node:fs/promises';
import {resolve,join} from 'node:path';
import {pathToFileURL} from 'node:url';
import {createElement as h} from 'react';
import {renderToStaticMarkup as render} from 'react-dom/server';
import {transformWithOxc} from 'vite';

// Compile the real components without opening a socket or touching shared dependencies.
const compiled=await compileComponents('WorkspaceContent');
const ui=compiled.module;
await rm(compiled.directory,{recursive:true,force:true});
test('shared forms retain native validation, submission, field disabling and legends',()=>{
 const submitted=()=>{throw Error('render submitted a form');};
 const html=render(h(ui.WorkspaceForm,{onSubmit:submitted,'aria-label':'配置',method:'post'},h(ui.WorkspaceFieldGroup,{disabled:true},h('legend',null,'权限范围'),h('input',{name:'revision',required:true,type:'number',min:1,defaultValue:3}),h('button',{type:'submit'},'保存'))));
 assert.ok(html.startsWith('<form '));assert.ok(html.includes('method="post"'));
 assert.ok(html.includes('<fieldset disabled=""'));assert.ok(html.includes('<legend>权限范围</legend>'));
 assert.ok(html.includes('name="revision"'));assert.ok(html.includes('required=""'));assert.ok(html.includes('min="1"'));
});
test('shared Arco dialogs accept controlled open state and cancellation without render side effects',()=>{
 const cancel=()=>{throw Error('render cancelled dialog');};
 assert.doesNotThrow(()=>render(h(ui.WorkspaceDialog,{open:true,onCancel:cancel,'aria-label':'发送邮件'},'需要确认')));
 assert.doesNotThrow(()=>render(h(ui.WorkspaceDialog,{open:false,onCancel:cancel,'aria-label':'发送邮件'},'需要确认')));
 // Focus trapping, Escape, draft retention and cancellation are exercised against the mounted Arco Modal in browser regression.
});
test('table and detail primitives preserve actual data, headings and accessible identity',()=>{
 const html=render(h(ui.WorkspaceSection,{title:'发送记录'},h(ui.WorkspaceTable,{'aria-label':'回执'},h('thead',null,h('tr',null,h('th',null,'状态'))),h('tbody',null,h('tr',null,h('td',null,'结果未知')))),h(ui.WorkspaceDetail,{'aria-label':'记录详情'},'仍需核对')));
 assert.ok(html.includes('<h2>发送记录</h2>'));assert.ok(html.includes('aria-label="回执"'));
 assert.ok(/class="[^"]*arco-table[^"]*"/.test(html)&&html.includes('结果未知'));assert.ok(html.includes('<section aria-label="记录详情"'));
});
test('rendering navigation, feedback and records has no transport side effects',()=>{
 const previous=globalThis.fetch;globalThis.fetch=()=>{throw Error('render started transport');};
 try{
  const html=render(h(ui.WorkspacePage,null,h(ui.WorkspaceSectionNav,{label:'管理功能',value:'roles',items:[{id:'roles',name:'角色'},{id:'members',name:'成员'}],onChange:()=>{throw Error('render changed navigation');}}),h(ui.WorkspaceState,{role:'alert'},'版本冲突，保留草稿'),h(ui.WorkspaceRecord,null,'原始来源')));
  assert.ok(html.includes('aria-pressed="true"'));assert.ok(html.includes('role="alert"'));assert.ok(html.includes('版本冲突，保留草稿'));assert.ok(html.includes('<article '));
 }finally{globalThis.fetch=previous;}
});
