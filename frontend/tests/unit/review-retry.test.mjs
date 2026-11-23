import {test} from 'node:test';
import assert from 'node:assert/strict';
import {transformWithOxc} from 'vite';
import {readFileSync} from 'node:fs';
const source=readFileSync(new URL('../../src/admin-api.ts',import.meta.url),'utf8');
const {code:js}=await transformWithOxc(source,'admin-api.ts');
const {adminError,AdminApiError}=await import('data:text/javascript;base64,'+Buffer.from(js).toString('base64'));
test('business retry errors explain the actual gate without requesting administrator credentials',()=>{
 for(const [status,code,text] of [[503,'REVIEW_EXISTING_CREDENTIAL_UNAVAILABLE','现有业务执行凭据'],[409,'REVIEW_NOT_TECHNICALLY_RETRYABLE','技术重试条件'],[409,'REVIEW_DELIVERY_RECONCILIATION_REQUIRED','核实投递'],[409,'WORK_RETRY_OUTCOME_UNKNOWN','外部操作结果待核实'],[409,'REVIEW_SUPERSEDED','最新事件'],[401,'login_session_required','重新登录'],[403,'invalid_login_csrf','刷新登录状态']]){
 const message=adminError(new AdminApiError(status,code));assert.ok(message.includes(text));assert.ok(!message.includes('管理员'));
 }
});
