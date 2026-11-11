import {WriterLease,uuid} from './client-ownership.js';

export function openChatDatabase(name) {
  return new Promise((resolve,reject)=>{
    let abandoned=false;
    const request=indexedDB.open(name,2);
    request.onupgradeneeded=()=>{for(const name of ['state','audio'])if(!request.result.objectStoreNames.contains(name))request.result.createObjectStore(name);};
    request.onsuccess=()=>{const db=request.result;if(abandoned){db.close();return;}db.onversionchange=()=>db.close();resolve(db);};
    request.onerror=()=>reject(request.error);
    request.onblocked=()=>{abandoned=true;reject(new Error('本机会话数据库正在升级，请关闭其他旧页面后重试'));};
  });
}

function readAll(db) {
  return new Promise((resolve,reject)=>{
    const tx=db.transaction('state'),state=tx.objectStore('state');
    const keys=state.getAllKeys(),values=state.getAll();
    tx.oncomplete=()=>resolve({state:new Map(keys.result.map((key,index)=>[key,values.result[index]]))});
    tx.onabort=tx.onerror=()=>reject(tx.error || new Error('读取旧版会话失败'));
  });
}
function readOwnedAudio(db,owners,active) {
  return new Promise((resolve,reject)=>{
    const tx=db.transaction('audio'),store=tx.objectStore('audio'),cursor=store.openKeyCursor(),result=[];
    cursor.onsuccess=()=>{const entry=cursor.result;if(!entry)return;const key=entry.key,owner=Array.isArray(key)?key[0]:active;
      if(owners.has(owner)){const read=store.get(entry.primaryKey);read.onsuccess=()=>result.push({key,value:read.result});}entry.continue();};
    tx.oncomplete=()=>resolve(result);tx.onabort=tx.onerror=()=>reject(tx.error || new Error('读取旧版音频失败'));
  });
}

// The old Origin-wide store is never exposed to React. Every archive must first
// prove its owner to the server using BOTH the current identity and capability.
export async function migrateLegacyAccount(client,{metadata,normalizeState}) {
  if(typeof indexedDB.databases==='function' && !(await indexedDB.databases()).some(db=>db.name==='stream-agent-v2'))return;
  const migrate=async()=>{
    const legacy=await openChatDatabase('stream-agent-v2');
    const lease=new WriterLease(legacy);
    try {
      await lease.acquire({waitMs:0});
      if(client.stopped)return;
      const source=await readAll(legacy),active=source.state.get('session'),candidates=new Map();
      if(active?.credentials?.session_id)candidates.set(active.credentials.session_id,active);
      for(const [key,state] of source.state)if(typeof key==='string' && key.startsWith('conversation:') && state?.credentials?.session_id && !candidates.has(state.credentials.session_id))candidates.set(state.credentials.session_id,state);
      const verified=[];
      for(const [id,state] of candidates) {
        if(client.stopped)return;
        const c=state.credentials;
        if(typeof c.resume_token!=='string' || typeof c.client_stream_id!=='string')continue;
        const {response,data}=await client.request(`/api/sessions/${encodeURIComponent(id)}/owner`,{headers:{Authorization:'Bearer '+c.resume_token,'X-Client-Stream':c.client_stream_id}},true);
        if(response.ok && data?.accountKey===client.account?.accountKey && data.tenant===client.account.tenant && data.user===client.account.user){
          const safe=Object.fromEntries(['next_seq','cursor','pending','runs','audio_pending','played','discarded','rejected_history','conversation','rejection'].filter(key=>state[key]!==undefined).map(key=>[key,structuredClone(state[key])]));
          safe.credentials={session_id:c.session_id,resume_token:c.resume_token,client_stream_id:c.client_stream_id,...(typeof c.agent_id==='string'?{agent_id:c.agent_id}:{})};
          safe.pending=(safe.pending || []).map(command=>Object.fromEntries(['type','text','command_id','client_seq','delivery','audio','run_id','generation_id'].filter(key=>command[key]!==undefined).map(key=>[key,command[key]])));
          verified.push({id,state:normalizeState(safe)});
        }
        else if(response.status>=500)throw new Error('旧版会话归属验证暂不可用，数据仍保留在旧数据库');
      }
      if(!verified.length || client.stopped)return;
      source.audio=await readOwnedAudio(legacy,new Set(verified.map(entry=>entry.id)),active?.credentials?.session_id);
      const imported=await new Promise((resolve,reject)=>{
        const tx=client.db.transaction(['state','audio'],'readwrite'),store=tx.objectStore('state'),audio=tx.objectStore('audio');let failure,done=[];
        client.writer.assert(tx,()=>{
          const index=store.get('conversations'),current=store.get('session');
          const checks=verified.map(entry=>({entry,existing:store.get(`conversation:${entry.id}`),marker:store.get(`legacy-import:${entry.id}`)}));
          const last=checks.at(-1)?.marker;
          last.onsuccess=()=>{try {
            if(client.stopped || !client.writer.check())throw new DOMException('迁移已取消，旧版数据仍保留','AbortError');
            let catalogue=Array.isArray(index.result)?index.result:[],selected=current.result;
            for(const {entry,existing,marker} of checks) {
              if(marker.result){done.push(entry.id);continue;}
              // A pre-existing target without our atomic marker wins. Never
              // overwrite progressed pending commands or output cursors.
              if(existing.result)continue;
              const item=metadata(entry.state);store.put(entry.state,`conversation:${entry.id}`);
              catalogue=[...catalogue.filter(item=>item.id!==entry.id),item];
              for(const record of source.audio) {
                const owner=Array.isArray(record.key)?record.key[0]:active?.credentials?.session_id;
                const sequence=Array.isArray(record.key)?record.key[1]:record.key;
                if(owner===entry.id && typeof sequence==='number')audio.put({...record.value,session_id:entry.id},[entry.id,sequence]);
              }
              store.put({committed:true},`legacy-import:${entry.id}`);done.push(entry.id);
              selected ||= entry.state;
            }
            store.put(catalogue,'conversations');if(selected)store.put(selected,'session');
          }catch(error){failure=error;tx.abort();}};
        },error=>{failure=error;});
        tx.oncomplete=()=>resolve(done);tx.onabort=tx.onerror=()=>reject(failure || tx.error || new Error('保存迁移会话失败，旧版数据仍保留'));
      });
      if(!imported.length || client.stopped)return;
      // Only clean source bytes after the target transaction has committed.
      await new Promise((resolve,reject)=>{
        const tx=legacy.transaction(['state','audio'],'readwrite'),store=tx.objectStore('state'),audio=tx.objectStore('audio');let failure;
        lease.assert(tx,()=>{
          for(const id of imported)store.delete(`conversation:${id}`);
          if(imported.includes(active?.credentials?.session_id))store.delete('session');
          const catalogue=source.state.get('conversations');store.put((Array.isArray(catalogue)?catalogue:[]).filter(item=>!imported.includes(item.id)),'conversations');
          for(const record of source.audio)if(imported.includes(Array.isArray(record.key)?record.key[0]:active?.credentials?.session_id))audio.delete(record.key);
        },error=>{failure=error;});
        tx.oncomplete=resolve;tx.onabort=tx.onerror=()=>reject(failure || tx.error || new Error('迁移已保存，旧版数据清理将在下次登录重试'));
      });
    } finally {try{await lease.release();}finally{legacy.close();}}
  };
  if(navigator.locks?.request)return navigator.locks.request('stream-agent-session-writer',{ifAvailable:true},lock=>{if(!lock)throw new Error('旧版会话仍在其他标签页使用，请关闭旧页面后重试');return migrate();});
  return migrate();
}

// Each account-channel page owns an independent durable outbox and device ID.
// Reuse inactive partitions, including their unconfirmed commands, after a tab closes.
// The shared directory contains references only; never copy another page's outbox.
export function preferredPagePartition(base) {
  try{return sessionStorage.getItem('stream-agent-page:'+base) || '';}catch{return '';}
}
export async function openParallelPage(base,options) {
  const directory=await openChatDatabase(base);
  const read=key=>new Promise((resolve,reject)=>{
    const tx=directory.transaction('state'),request=tx.objectStore('state').get(key);
    tx.oncomplete=()=>resolve(request.result);tx.onabort=tx.onerror=()=>reject(tx.error);
  });
  try{
    const valid=id=>typeof id==='string' && /^[a-f0-9-]{36}$/.test(id);
    const saved=await read('page-partitions');
    const candidates=[...new Set([preferredPagePartition(base),...(Array.isArray(saved)?saved:[])].filter(valid))];
    const seedSessionId=(await read('session'))?.credentials?.session_id;
    for(let attempt=0;attempt<=candidates.length;attempt++){
      const id=candidates[attempt] || uuid();
      if(attempt===candidates.length){
        await new Promise((resolve,reject)=>{
          const tx=directory.transaction('state','readwrite'),store=tx.objectStore('state'),request=store.get('page-partitions');let failure;
          request.onsuccess=()=>{const ids=Array.isArray(request.result)?request.result.filter(valid):[];
            if(ids.length>=64){failure=new Error('本机页面存储暂时繁忙，请关闭不用的页面后重试');tx.abort();return;}
            store.put([...new Set([...ids,id])],'page-partitions');};
          tx.oncomplete=resolve;tx.onabort=tx.onerror=()=>reject(failure || tx.error);
        });
      }
      const db=await openChatDatabase(base+':page:'+id),writer=new WriterLease(db,options);
      try{await writer.acquire({waitMs:0});}
      catch(error){db.close();if(error.code==='WRITER_BUSY')continue;throw error;}
      try{sessionStorage.setItem('stream-agent-page:'+base,id);}catch{
        // The directory remains durable even when sessionStorage is unavailable.
      }
      return {db,writer,seedSessionId};
    }
    throw new Error('本机页面存储暂时繁忙，请重试');
  }finally{directory.close();}
}
