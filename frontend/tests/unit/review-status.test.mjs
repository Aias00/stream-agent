import {test} from 'node:test';
import assert from 'node:assert/strict';
import {reviewStatusLabel,executionStatusLabel} from '../../src/review-execution.ts';
test('completed execution does not fabricate completed or published business',()=>{
 const execution=Object.freeze({run_status:'COMPLETED'});
 for(const state of ['RUNNING','PENDING','RECOVERING'])assert.equal(reviewStatusLabel(state,execution),'待汇总审阅结果');
 assert.equal(reviewStatusLabel('DONE',execution),'审阅完成');
 assert.equal(reviewStatusLabel('UNKNOWN',execution),'结果待核实');
 assert.equal(reviewStatusLabel('SUBMITTING',execution),'正在提交');
 assert.equal(execution.run_status,'COMPLETED');
});
test('unfinished, failed and cancelled projections remain distinct',()=>{
 assert.equal(reviewStatusLabel('RUNNING',{run_status:'RUNNING'}),'审阅处理中');
 assert.equal(reviewStatusLabel('PENDING',{}),'待调度');
 assert.equal(reviewStatusLabel('RUNNING',{run_status:'FAILED'}),'执行失败，业务待同步');
 assert.equal(reviewStatusLabel('RUNNING',{run_status:'CANCELLED'}),'执行取消，业务待同步');
 assert.equal(executionStatusLabel('COMPLETED'),'已完成');
 assert.equal(executionStatusLabel(),'尚无执行记录');
});
