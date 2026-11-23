import {test} from 'node:test';
import assert from 'node:assert/strict';
import {EMPTY_REVIEW_FILTERS,REVIEW_STATES,SUPERSESSION_CHOICES,PREPARATION_CHOICES,RECONCILIATION_CHOICES,CONTINUATION_CHOICES,continuationLabels,reviewListPath,createReviewReadGate,preparationLabel,preparationFailureLabel,reconciliationLabel,supersessionLabel} from '../../src/review-readonly-status.ts';
import {reviewStatusLabel} from '../../src/review-execution.ts';
test('fixed choices cover all projected states independently of loaded page',()=>{
 assert.ok(REVIEW_STATES.includes('SUPERSEDED'));assert.ok(REVIEW_STATES.includes('PREPARATION_HELD'));
 assert.deepEqual(SUPERSESSION_CHOICES.map(([v])=>v),['NEWER_EVIDENCE','SOURCE_CLOSED','SOURCE_MERGED','OTHER']);
 assert.deepEqual(PREPARATION_CHOICES.map(([v])=>v),['RETRY','HELD','READY']);
 assert.deepEqual(CONTINUATION_CHOICES.map(([v])=>v),['OPEN']);
 assert.deepEqual(RECONCILIATION_CHOICES.map(([v])=>v),['PENDING','HELD','EXHAUSTED','RECONCILED']);
});
test('server query retains every selected filter on pagination and encodes scope',()=>{
 const filters={state:'SUPERSEDED',supersession:'NEWER_EVIDENCE',preparation:'READY',reconciliation:'HELD',continuation:'OPEN'};
 const url=new URL(reviewListPath('scope + /','owner/repo',filters,123),'https://fixture.test');
 assert.equal(url.searchParams.get('scope'),'scope + /');assert.equal(url.searchParams.get('before'),'123');
 for(const [key,value] of Object.entries(filters))assert.equal(url.searchParams.get(key),value);
 const plain=new URL(reviewListPath('s','r',EMPTY_REVIEW_FILTERS),'https://fixture.test');for(const key of Object.keys(filters))assert.equal(plain.searchParams.has(key),false);assert.equal(plain.searchParams.has('before'),false);
});
test('request fences reject late pages and initial loads even when transport ignores abort',async()=>{
 const gate=createReviewReadGate();const old=gate.begin(),page=gate.begin();assert.equal(old.signal.aborted,true);assert.equal(gate.current(old),false);assert.equal(gate.current(page),true);
 gate.cancel();assert.equal(gate.current(page),false);assert.equal(page.signal.aborted,true);
 const fresh=gate.begin();assert.equal(gate.current(fresh),true);await Promise.resolve();assert.equal(gate.current(old),false);gate.cancel();
});
test('safe presentation distinguishes history and never echoes unknown raw codes',()=>{
 const secret='secret/path/body';assert.match(preparationLabel({status:'RETRY',active:true}),/等待重试/);assert.match(preparationLabel({status:'HELD',active:true}),/关注/);assert.match(preparationLabel({status:'READY',active:false}),/已恢复/);assert.match(preparationLabel({status:'RETRY',active:false}),/历史/);
 assert.match(supersessionLabel('NEWER_EVIDENCE'),/更新/);assert.match(reconciliationLabel('EXHAUSTED'),/耗尽/);assert.match(reconciliationLabel('RECONCILED'),/已核实/);assert.match(reconciliationLabel(),/暂无/);
 for(const label of [supersessionLabel(secret),preparationLabel({status:secret,code:secret,active:true}),reconciliationLabel(secret)])assert.equal(label.includes(secret),false);
});
test('allowlisted failure classes explain causes while unknown codes remain fixed and private',()=>{
 assert.match(preparationFailureLabel('REVIEW_CONTEXT_BUDGET_EXCEEDED'),/超过安全预算/);
 assert.match(preparationFailureLabel('REVIEW_SOURCE_FETCH_TIMEOUT'),/读取暂时不可用/);
 assert.match(preparationFailureLabel('REVIEW_SOURCE_PATH_UNSAFE'),/未通过安全校验/);
 for(const code of ['secret/path/body','toString',undefined])assert.equal(preparationFailureLabel(code),'暂无可公开的失败原因说明。');
 assert.equal(reconciliationLabel('secret/path/body'),'回执核实状态待确认');
 assert.equal(reviewStatusLabel('SUPERSEDED'),'已被取代');assert.equal(reviewStatusLabel('PREPARATION_HELD'),'准备需要关注');
});

test('continuation shows source, CI and exhaustion separately and never echoes unknown values',()=>{
 const source=continuationLabels({status:'ACTION_REQUIRED',cause:'CODE_RESOURCE_BLOCKED',action:'VERIFY_RUNTIME_SOURCE_READINESS'});
 assert.match(source.cause,/资源读取失败/);
 assert.match(source.action,/执行角色/);
 const ci=continuationLabels({status:'COOLDOWN',cause:'CI_EVIDENCE_PENDING',action:'WAIT_FOR_COOLDOWN'});
 assert.match(ci.state,/冷却/);
 assert.match(ci.cause,/CI/);
 const exhausted=continuationLabels({status:'EXHAUSTED',action:'REVIEW_MANUALLY'});
 assert.match(exhausted.state,/用尽/);
 assert.match(exhausted.action,/人工/);
 for(const label of Object.values(continuationLabels({status:'toString',cause:'secret',action:'__proto__'})))assert.doesNotMatch(label,/secret|toString|__proto__/);
});
