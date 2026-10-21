// Check receivers before any application JVM can cache a failed Collector lookup.
async function ready(label, request) {
  const end=Date.now()+60000;let last='not ready';
  while(Date.now()<end){
    try{const response=await request();if(response.ok)return;last=`HTTP ${response.status}`;}
    catch(error){last=error.message;}
    await new Promise(resolve=>setTimeout(resolve,1000));
  }
  throw new Error(`${label} did not become ready: ${last}`);
}
await ready('Tempo',()=>fetch('http://127.0.0.1:3200/ready',{signal:AbortSignal.timeout(3000)}));
await ready('Collector OTLP receiver',()=>fetch('http://127.0.0.1:4318/v1/traces',{
  method:'POST',headers:{'Content-Type':'application/json'},body:'{}',signal:AbortSignal.timeout(3000)
}));
console.log('Tempo and Collector ready before application startup');
