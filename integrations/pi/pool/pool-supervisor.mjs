// One active process group. Unix-only, no Docker access, no configurable executable/path.
import fs from 'node:fs/promises';
import net from 'node:net';
import { spawn } from 'node:child_process';
import { startPoolPi } from './pool-launch.mjs';
import { diagnosticOutput } from './diagnostic-output.mjs';
const ROOT='/slot', SOCKET=ROOT+'/control.sock';
process.umask(0o077);
let active=null, last=null, highest=0n, poisoned=false, starting=false;
const sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function groups(group) {
  const found=[];
  for(const name of await fs.readdir('/proc')) if(/^\d+$/.test(name)) {
    try { const s=await fs.readFile('/proc/'+name+'/stat','utf8');
      const f=s.slice(s.lastIndexOf(')')+2).split(' ');
      if(Number(f[2])===group) found.push(Number(name));
    }catch(e){if(e.code!=='ENOENT'&&e.code!=='ESRCH')throw e;}
  }
  return found;
}
async function receipt(value) {
  await fs.writeFile(ROOT+'/receipt.new', JSON.stringify(value), {mode:0o600});
  await fs.rename(ROOT+'/receipt.new',ROOT+'/receipt.json');
}
async function stop(a) {
  if(a.stopping)return a.stopping;
  a.stopping=(async()=>{
    try {
      try{process.kill(-a.pid,'SIGTERM');}catch(e){if(e.code!=='ESRCH')throw e;}
      for(let i=0;i<10 && (await groups(a.pid)).length;i++)await sleep(50);
      try{process.kill(-a.pid,'SIGKILL');}catch(e){if(e.code!=='ESRCH')throw e;}
      for(let i=0;i<40 && (await groups(a.pid)).length;i++)await sleep(50);
      if((await groups(a.pid)).length)throw new Error('group remains');
      await a.runtime.close();
      // Group escape is not a security boundary. Any unexplained process poisons the container.
      // Only docker-init and this fixed supervisor may survive task cleanup.
      for(const name of await fs.readdir('/proc')) if(/^\d+$/.test(name)) {
        let cmd;try{cmd=await fs.readFile('/proc/'+name+'/cmdline','utf8');}catch(e){if(e.code==='ENOENT')continue;throw e;}
        if(!cmd || Number(name)===process.pid || Number(name)===1)continue;
        throw new Error('unexpected process');
      }
      // Task mount removed by Java AFTER channels/grants/observations settle.
      last={v:1,physical:a.physical,generation:a.generation,pid:a.pid,clean:true};
      await receipt(last);active=null;
      a.socket.end();
      return last;
    }catch{poisoned=true;last={v:1,physical:a.physical,generation:a.generation,clean:false,startupError:a.startupError??null};await receipt(last);a.socket.destroy();return last;}
  })();return a.stopping;
}
async function request(socket, data, initial) {
  const m=JSON.parse(data);
  if(!m || Object.keys(m).sort().join(',')!=='generation,op,physical,v' || m.v!==1
      || !['start','stop','status'].includes(m.op) || typeof m.physical!=='string' || !/^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/.test(m.physical)
      || typeof m.generation!=='string' || !/^[1-9][0-9]{0,15}$/.test(m.generation))throw new Error('protocol');
  if(m.op!=='start'&&initial.length)throw new Error('protocol');
  if(m.op==='status') {socket.end(JSON.stringify({v:1,healthy:!poisoned&&!starting,active:active?.physical??null,last})+'\n');return;}
  if(m.op==='stop') {
    if(active && active.physical===m.physical && active.generation===m.generation) socket.end(JSON.stringify(await stop(active))+'\n');
    else socket.end(JSON.stringify(last?.physical===m.physical && last?.generation===m.generation ? last : {v:1,stale:true})+'\n');
    return;
  }
  if(active || starting || poisoned || BigInt(m.generation)<=highest)throw new Error('fenced');
  starting=true;
  try {
  const dir=await fs.lstat(ROOT+'/task');
  if(!dir.isDirectory()||dir.isSymbolicLink()||(dir.mode&0o777)!==0o700||dir.uid!==995)throw new Error('task path');
  const tmp=await fs.lstat(ROOT+'/task/tmp');
  if(!tmp.isDirectory()||tmp.isSymbolicLink()||(tmp.mode&0o777)!==0o700||tmp.uid!==995)throw new Error('tmp path');
  // Image-owned fixed scripts. Digests checked by Java image selection and image build verifier.
  highest=BigInt(m.generation);
  let output;
  const runtime=await startPoolPi(r=>output?.status(r));
  const child=runtime.child;
  const a={...m,child,pid:child.pid,socket,runtime};active=a;
  await receipt({v:1,physical:a.physical,generation:a.generation,pid:a.pid,piPid:a.pid,sessionDir:runtime.home,clean:false});
  output=diagnosticOutput(socket);
  child.stdin.on('error',()=>{});
  // Explicitly forward coalesced post-header RPC bytes before resuming the socket.
  // unshift() from inside a socket data callback can otherwise lose the first get_state.
  if(initial.length)child.stdin.write(initial);socket.pipe(child.stdin);
  child.stdout.on('data',b=>{output.data(b);if(socket.writableNeedDrain)child.stdout.pause();});
  socket.on('drain',()=>child.stdout.resume());child.stderr.resume();
  socket.on('close',()=>{void stop(a);});socket.on('end',()=>{void stop(a);});
  child.on('error',()=>{void stop(a);});child.on('exit',()=>{void stop(a);});
  if(socket.destroyed||socket.readableEnded)void stop(a);
  }catch(e){poisoned=true;throw e;}finally{starting=false;}
}
const root=await fs.lstat(ROOT);
if(!root.isDirectory()||root.isSymbolicLink()||root.uid!==995||(root.mode&0o777)!==0o700)throw new Error('slot boundary');
const server=net.createServer({allowHalfOpen:true,highWaterMark:16384},socket=>{
  let pending=Buffer.alloc(0);const timer=setTimeout(()=>socket.destroy(),3000);
  function frame(b){pending=Buffer.concat([pending,b]);const i=pending.indexOf(10);
    if(i<0){if(pending.length>512)socket.destroy();return;}
    clearTimeout(timer);socket.pause();socket.removeListener('data',frame);
    const rest=pending.subarray(i+1);
    if(i>512){socket.destroy();return;}
    void request(socket,pending.subarray(0,i).toString('utf8'),rest).catch(e=>{const reasons=new Set(['protocol','fenced','task path','tmp path']);process.stderr.write('pool_request_failure:'+ (reasons.has(e.message)?e.message:(e.code==='ENOENT'?'missing_path':'internal'))+'\n');socket.destroy();});
  }
  socket.on('data',frame);socket.on('error',()=>{});socket.on('close',()=>clearTimeout(timer));
});
server.listen(SOCKET,()=>{void fs.chmod(SOCKET,0o600);});
process.on('SIGTERM',()=>{void (active?stop(active):Promise.resolve()).finally(()=>process.exit(0));});
