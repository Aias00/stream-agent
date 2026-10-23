#!/usr/bin/env node
import {readFileSync,statSync} from 'node:fs';
import {pathToFileURL} from 'node:url';

function requireValue(condition){if(!condition)throw new Error('invalid_database_budget_plan');}
function object(value,keys){requireValue(value!==null && typeof value==='object' && !Array.isArray(value));requireValue(Object.keys(value).length===keys.length && keys.every(key=>Object.hasOwn(value,key)));}
function integer(value,min,max){requireValue(Number.isSafeInteger(value) && value>=min && value<=max);return value;}
/** Operator-declared deployment envelope, including terminating pods; no cluster or DB mutation. */
export function checkBudget(plan){
  object(plan,['maxConnections','reservedConnections','workloads']);
  const maximum=integer(plan.maxConnections,1,1000000),reserved=integer(plan.reservedConnections,0,maximum);
  requireValue(Array.isArray(plan.workloads) && plan.workloads.length>=1 && plan.workloads.length<=64);
  const names=new Set();
  const workloads=plan.workloads.map(workload=>{
    object(workload,['name','maxReplicas','poolMax','maxSurge','terminatingReplicas']);
    requireValue(typeof workload.name==='string' && /^[a-z][a-z0-9-]{0,62}$/.test(workload.name) && !names.has(workload.name));names.add(workload.name);
    const replicas=integer(workload.maxReplicas,0,10000),pool=integer(workload.poolMax,1,1024),terminating=integer(workload.terminatingReplicas,0,10000);
    let surge;
    if(typeof workload.maxSurge==='string'){
      requireValue(/^(0|[1-9][0-9]?|100)%$/.test(workload.maxSurge));
      surge=Math.ceil(replicas*Number(workload.maxSurge.slice(0,-1))/100);
    }else surge=integer(workload.maxSurge,0,10000);
    return {name:workload.name,steadyConnections:replicas*pool,rolloutConnections:(replicas+surge)*pool,terminatingConnections:terminating*pool,peakConnections:(replicas+surge+terminating)*pool};
  });
  const sum=key=>workloads.reduce((total,row)=>total+row[key],0);
  const required=sum('peakConnections')+reserved;
  return {format:1,status:required<=maximum?'within_budget':'over_budget',maxConnections:maximum,reservedConnections:reserved,steadyConnections:sum('steadyConnections'),rolloutConnections:sum('rolloutConnections'),terminatingConnections:sum('terminatingConnections'),requiredConnections:required,headroom:maximum-required,workloads};
}
export function main(args){
  try{
    requireValue(args.length===2 && args[0]==='--plan');
    requireValue(statSync(args[1]).isFile() && statSync(args[1]).size<=65536);
    const report=checkBudget(JSON.parse(readFileSync(args[1],'utf8')));
    process.stdout.write(JSON.stringify(report,null,2)+'\n');return report.status==='within_budget'?0:1;
  }catch{process.stderr.write('database_budget_failed: invalid_plan_or_unreadable_file\n');return 2;}
}
if(process.argv[1] && import.meta.url===pathToFileURL(process.argv[1]).href)process.exitCode=main(process.argv.slice(2));
