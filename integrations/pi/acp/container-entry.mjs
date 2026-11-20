import fs from 'node:fs/promises';
import { startContainerPi } from './native-container-entry.mjs';
import { attachAcp } from './adapter.mjs';
let bridge, runtime;
const pending=[];
try {
  const directory='/run/streamagent';
  // The channel path is deployment-owned. The native launcher still performs all path,
  // manifest, model/tool policy, private HOME and reporting-plugin setup and cleanup.
  const file=await fs.open(directory+'/manifest.json','r');
  let manifest;try{const data=Buffer.alloc(16385);const {bytesRead}=await file.read(data,0,data.length,0);if(bytesRead>16384)throw new Error('Manifest limit');manifest=JSON.parse(data.subarray(0,bytesRead).toString('utf8'));}finally{await file.close();}
  runtime=await startContainerPi(directory,undefined,record=>{if(bridge)bridge.status(record);else if(pending.length<8)pending.push(record);});
  bridge=attachAcp(runtime,{tools:manifest.tools?.names??[]});
  for(const record of pending)bridge.status(record);
  const stop=()=>{process.stdin.destroy();void bridge.close().finally(()=>process.exit(0));};
  process.on('SIGTERM',stop);process.on('SIGINT',stop);
  runtime.child.once('exit',(code,signal)=>{process.exitCode=signal?1:(code??1);});
} catch {
  process.stderr.write('ACP_PI_STARTUP_FAILED\n');
  if(runtime)await runtime.close();process.exitCode=1;
}
