const fs=require('node:fs');
class RecoveryReporter {
 constructor(){this.tests=[];this.errors=[];}
 onTestEnd(test,result){this.tests.push({title:test.title,status:result.status,duration_ms:result.duration,error:result.error?.message});}
 onError(error){this.errors.push(error.message);}
 onEnd(result){fs.writeFileSync(process.env.ROUTER_BROWSER_REPORT,JSON.stringify({status:result.status,tests:this.tests,errors:this.errors},null,2));}
}
module.exports=RecoveryReporter;
