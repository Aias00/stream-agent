// getRandomValues is available on HTTP origins too; randomUUID and Web Locks
// require a secure context in current browsers.
export function uuid() {
  if (typeof crypto.randomUUID === 'function') return crypto.randomUUID();
  const bytes = crypto.getRandomValues(new Uint8Array(16));
  bytes[6] = (bytes[6] & 0x0f) | 0x40;
  bytes[8] = (bytes[8] & 0x3f) | 0x80;
  const hex = Array.from(bytes, value => value.toString(16).padStart(2,'0')).join('');
  return `${hex.slice(0,8)}-${hex.slice(8,12)}-${hex.slice(12,16)}-${hex.slice(16,20)}-${hex.slice(20)}`;
}

export class WriterOwnershipError extends Error {
  constructor() { super('当前页面的会话写入权已失效，请刷新页面；未确认消息仍保留');this.name = 'WriterOwnershipError'; }
}

// The owner record shares the state store so each state/audio transaction can
// fence an expired page before it changes the durable outbox or replay cursor.
export class WriterLease {
  constructor(db, {ttl=15000,renewEvery=2000,onLost} = {}) {
    this.db=db;this.ttl=ttl;this.renewEvery=renewEvery;this.onLost=onLost;this.namespace=db.name==='stream-agent-v2'?'':db.name;
    this.owner=uuid();this.epoch=0;this.closed=false;this.held=false;
  }
  matches(record) { return record?.owner===this.owner && record.epoch===this.epoch; }
  proofKey(record) { return `stream-agent-writer-stopped:${this.namespace?this.namespace+':':''}${record.owner}:${record.epoch}`; }
  wasReleased(record) {
    try { return Boolean(record?.owner && localStorage.getItem(this.proofKey(record))==='stopped'); }
    catch { return false; }
  }
  clearProof(record) {
    try { localStorage.removeItem(this.proofKey(record)); } catch { /* The lease remains authoritative. */ }
  }
  check() {
    if(this.closed || !this.held)return false;
    // A backwards wall-clock change must not revive an already expired page.
    if(Date.now()>=this.expiresAt || performance.now()>=this.deadline) { this.lose();return false; }
    return true;
  }
  lose() {
    if(this.closed)return;
    this.closed=true;this.held=false;clearTimeout(this.timer);
    this.error ||= new WriterOwnershipError();this.onLost?.(this.error);
  }
  async acquire({waitMs=600} = {}) {
    const deadline=performance.now()+waitMs;
    while(!this.closed) {
      const acquired=await new Promise((resolve,reject) => {
        const tx=this.db.transaction('state','readwrite'),store=tx.objectStore('state');let result=null,previous;
        const read=store.get('writer-lock');
        read.onsuccess=()=>{
          if(this.closed)return;
          const current=read.result,now=Date.now();
          if(current?.owner && current.expiresAt>now && !this.wasReleased(current))return;
          previous=current;
          result={owner:this.owner,epoch:(current?.epoch || 0)+1,expiresAt:now+this.ttl};
          // pagehide can run after the put but before its completion callback.
          // Record the epoch now so its synchronous stop proof matches the put.
          this.epoch=result.epoch;
          result.deadline=performance.now()+this.ttl;
          const {deadline:_,...record}=result;store.put(record,'writer-lock');
        };
        tx.oncomplete=()=>{if(result && previous?.owner)this.clearProof(previous);resolve(result);};tx.onabort=tx.onerror=()=>reject(tx.error || new Error('获取会话写入权失败'));
      });
      if(acquired) {
        this.epoch=acquired.epoch;this.expiresAt=acquired.expiresAt;this.deadline=acquired.deadline;
        if(this.closed) { await this.releaseOwned();throw new DOMException('连接已停止','AbortError'); }
        this.held=true;
        if(!this.check())throw this.error;
        this.scheduleRenewal();return;
      }
      if(performance.now()>=deadline)break;
      await new Promise(resolve=>setTimeout(resolve,50));
    }
    if(this.closed)throw new DOMException('连接已停止','AbortError');
    throw Object.assign(new Error('当前会话已在另一个标签页打开，请只保留一个写入页面'),{code:'WRITER_BUSY'});
  }
  // callback runs inside the IndexedDB request event, while its transaction is
  // active. Awaiting an unrelated promise before writing would lose atomicity.
  assert(tx, callback, onError) {
    const read=tx.objectStore('state').get('writer-lock');
    read.onsuccess=()=>{
      try {
        if(!this.check() || !this.matches(read.result) || read.result.expiresAt<=Date.now()) {
          this.lose();throw this.error || new WriterOwnershipError();
        }
        callback();
      } catch(error) {
        onError?.(error);tx.abort();
      }
    };
  }
  scheduleRenewal() {
    if(this.closed)return;
    this.timer=setTimeout(()=>this.renew().catch(()=>this.lose()),this.renewEvery);
  }
  async renew() {
    if(!this.check())return;
    const result=await new Promise((resolve,reject)=>{
      const tx=this.db.transaction('state','readwrite'),store=tx.objectStore('state');let next;
      this.assert(tx,()=>{
        next={expiresAt:Date.now()+this.ttl,deadline:performance.now()+this.ttl};
        store.put({owner:this.owner,epoch:this.epoch,expiresAt:next.expiresAt},'writer-lock');
      },reject);
      tx.oncomplete=()=>resolve(next);tx.onabort=tx.onerror=()=>reject(tx.error || this.error || new Error('续期会话写入权失败'));
    });
    if(this.closed)return;
    this.expiresAt=result.expiresAt;this.deadline=result.deadline;
    if(this.check())this.scheduleRenewal();
  }
  releaseOwned() {
    return new Promise((resolve,reject)=>{
      const tx=this.db.transaction('state','readwrite'),store=tx.objectStore('state'),read=store.get('writer-lock');let released=false;
      read.onsuccess=()=>{if(this.matches(read.result)){store.put({owner:null,epoch:this.epoch,expiresAt:0},'writer-lock');released=true;}};
      tx.oncomplete=()=>{if(released)this.clearProof(this);resolve();};tx.onabort=tx.onerror=()=>reject(tx.error || new Error('释放会话写入权失败'));
    });
  }
  release() {
    this.closed=true;this.held=false;clearTimeout(this.timer);
    if(this.releasing)return this.releasing;
    // Page destruction may abort asynchronous IndexedDB cleanup. This marker
    // proves that this exact owner has permanently stopped. It is not a lock:
    // takeover still compares owner/epoch and updates the IDB record atomically.
    if(this.epoch>0)try { localStorage.setItem(this.proofKey(this),'stopped'); } catch { /* Fall back to lease expiry if storage is blocked. */ }
    // Enqueue the transaction synchronously from pagehide, before its caller
    // yields, so a normal refresh can acquire without waiting for expiration.
    return this.releasing ||= this.releaseOwned();
  }
}
