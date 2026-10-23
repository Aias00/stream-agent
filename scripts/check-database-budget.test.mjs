import {test} from 'node:test';
import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {mkdtempSync,writeFileSync,rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {checkBudget} from './check-database-budget.mjs';
const sample=()=>({maxConnections:256,reservedConnections:32,workloads:['gateway','runtime','worker'].map(name=>({name,maxReplicas:2,poolMax:12,maxSurge:'25%',terminatingReplicas:2}))});
test('accounts for every role, percentage surge rounding and terminating pools',()=>{
 const result=checkBudget(sample());assert.equal(result.steadyConnections,72);assert.equal(result.rolloutConnections,108);assert.equal(result.terminatingConnections,72);assert.equal(result.requiredConnections,212);assert.equal(result.headroom,44);assert.equal(result.status,'within_budget');
});
test('rejects capacity that fits steady traffic but not a concurrent rollout',()=>{
 const plan=sample();plan.maxConnections=151;const result=checkBudget(plan);assert.equal(result.status,'over_budget');assert.equal(result.headroom,-61);
 plan.maxConnections=212;assert.equal(checkBudget(plan).headroom,0);
});
test('scaling and absolute surge are included for each workload',()=>{
 const plan=sample();plan.workloads[0].maxReplicas=10;plan.workloads[0].maxSurge=2;plan.workloads[0].terminatingReplicas=10;
 assert.equal(checkBudget(plan).workloads[0].peakConnections,264);assert.equal(checkBudget(plan).status,'over_budget');
});
test('missing allowances, unknown fields, duplicate names and malformed bounds fail closed',()=>{
 for(const change of [p=>delete p.workloads[0].terminatingReplicas,p=>p.workloads[0].maxReplicas=true,p=>p.workloads[0].poolMax=0,p=>p.workloads[0].maxSurge='25.5%',p=>p.workloads[0].maxSurge='101%',p=>p.workloads[0].maxSurge=-1,p=>p.workloads[0].terminatingReplicas=-1,p=>p.workloads.push(p.workloads[0]),p=>p.reservedConnections=257,p=>p.extra=1,p=>p.workloads=[]]){
  const plan=sample();change(plan);assert.throws(()=>checkBudget(plan));
 }
});
test('CLI uses separate success, insufficient capacity and invalid input exits',()=>{
 const root=mkdtempSync(join(tmpdir(),'database-budget-'));
 try{
  const path=join(root,'plan.json');const plan=sample();
  for(const [maximum,code] of [[256,0],[151,1]]){
   plan.maxConnections=maximum;writeFileSync(path,JSON.stringify(plan));const child=spawnSync(process.execPath,['scripts/check-database-budget.mjs','--plan',path],{encoding:'utf8'});assert.equal(child.status,code);assert.equal(child.stderr,'');assert.equal(JSON.parse(child.stdout).requiredConnections,212);
  }
  writeFileSync(path,'sensitive invalid content');const child=spawnSync(process.execPath,['scripts/check-database-budget.mjs','--plan',path],{encoding:'utf8'});assert.equal(child.status,2);assert.equal(child.stdout,'');assert.ok(!child.stderr.includes('sensitive'));
 }finally{rmSync(root,{recursive:true,force:true});}
});
