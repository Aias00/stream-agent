"""Bound accepted review tasks across repositories before their absolute deadline starts."""
import json
import os
import logging
import time
import triage
import integration


TERMINAL=('DONE','WAITING','FAILED','ANSWERED','SUPERSEDED','MERGED','RECOVERY_BLOCKED')
AMBIGUOUS={'REMOTE_TRANSPORT_FAILED','REMOTE_INVALID_JSON','REMOTE_RESPONSE_LIMIT','PROCESSING_FAILED','REQUEST_REJECTED'}
LIVE_EVENT_PREDICATE="state IN ('DISPATCHING','RUNNING','RECOVERING') AND input_id IS NOT NULL"
LIVE_NODE_PREDICATE="n.state='RUNNING' AND n.task_id IS NOT NULL"


def null_reservations(db,now):
    """Durable unresolved intents, including ambiguous POSTs; never reconcile here."""
    count,oldest=db.execute('SELECT COUNT(*),MIN(reserved_at) FROM review_dispatch_intents WHERE task_id IS NULL').fetchone()
    return count,max(0,int(now-oldest)) if oldest is not None else 0


def local_inflight(db,has_nodes):
    """Count distinct accepted reservation tasks still live in the local projection."""
    live='SELECT task_id FROM events WHERE '+LIVE_EVENT_PREDICATE+' AND task_id IS NOT NULL'
    if has_nodes:live+=' UNION SELECT n.task_id FROM review_nodes n JOIN events e ON n.event_id=e.id WHERE '+LIVE_NODE_PREDICATE
    return db.execute('SELECT COUNT(DISTINCT d.task_id) FROM review_dispatch_intents d JOIN ('+live+') live ON live.task_id=d.task_id').fetchone()[0]


def release(store,event_id,key=None):
    """Caller owns the transaction that records rejection/quarantine; never commits here."""
    db=store.db
    if not db.execute("SELECT 1 FROM sqlite_master WHERE name='review_dispatch_intents'").fetchone():return
    event=db.execute('SELECT event_key FROM events WHERE id=?',(event_id,)).fetchone()
    if not event:return
    prefix=event['event_key']+'.'
    keys=[r[0] for r in db.execute('SELECT op_key FROM review_dispatch_intents d WHERE task_id IS NULL AND (ambiguous=0 OR op_key=?) AND substr(op_key,1,?)=? AND NOT EXISTS (SELECT 1 FROM operations o WHERE o.op_key=d.op_key AND o.receipt IS NOT NULL)',(key,len(prefix),prefix)) if key is None or r[0]==key]
    for op in keys:
        db.execute('INSERT OR IGNORE INTO review_dispatch_rejections VALUES(?)',(op,))
        db.execute('DELETE FROM review_dispatch_intents WHERE op_key=? AND task_id IS NULL',(op,))


class Admission:
    def __init__(self,processor):
        self.processor=processor;self.store=processor.store
        self.limit=int(os.environ.get('REPO_TRIAGE_MAX_INFLIGHT','4'))
        if not 1<=self.limit<=64:raise ValueError('REPO_TRIAGE_MAX_INFLIGHT must be 1..64')
        import backpressure
        self.control=backpressure.Control(self.store)
        mode=os.environ.get('REPO_TRIAGE_ADMISSION_MODE','local')
        if mode not in ('local','platform'):raise ValueError('Invalid admission mode')
        self.platform=None
        if mode=='platform':
            from _sdk import CapacityGate
            self.platform=CapacityGate(processor.api.request)
        self.reservations={};self.live=set();self.retry_keys=set()
        with self.store.db:
            self.store.db.execute('CREATE TABLE IF NOT EXISTS review_dispatch_cursor(id INTEGER PRIMARY KEY CHECK(id=1),event_id INTEGER NOT NULL)')
            self.store.db.execute('CREATE TABLE IF NOT EXISTS review_dispatch_intents(op_key TEXT PRIMARY KEY,task_id TEXT)')
            if 'is_retry' not in {r[1] for r in self.store.db.execute('PRAGMA table_info(review_dispatch_intents)')}:
                self.store.db.execute('ALTER TABLE review_dispatch_intents ADD COLUMN is_retry INTEGER NOT NULL DEFAULT 0')
            if 'reserved_at' not in {r[1] for r in self.store.db.execute('PRAGMA table_info(review_dispatch_intents)')}:
                self.store.db.execute('ALTER TABLE review_dispatch_intents ADD COLUMN reserved_at REAL')
            if 'ambiguous' not in {r[1] for r in self.store.db.execute('PRAGMA table_info(review_dispatch_intents)')}:
                self.store.db.execute('ALTER TABLE review_dispatch_intents ADD COLUMN ambiguous INTEGER NOT NULL DEFAULT 0')
            self.store.db.execute('UPDATE review_dispatch_intents SET reserved_at=? WHERE reserved_at IS NULL',(time.time(),))
            self.store.db.execute('CREATE TABLE IF NOT EXISTS review_dispatch_rejections(op_key TEXT PRIMARY KEY)')
            before=self.store.db.execute('SELECT COUNT(*) FROM review_dispatch_intents WHERE task_id IS NULL').fetchone()[0]
            for event in self.store.db.execute("SELECT e.id,e.state,p.code,p.retry_at FROM events e LEFT JOIN event_processing p ON p.event_id=e.id").fetchall():
                if event['state'] in TERMINAL or event['code'] and event['retry_at'] is None:
                    if event['code'] not in AMBIGUOUS:release(self.store,event['id'])
            removed=before-self.store.db.execute('SELECT COUNT(*) FROM review_dispatch_intents WHERE task_id IS NULL').fetchone()[0]
        self.reconciled_null=removed
        logging.getLogger(__name__).info('Reconciled %d terminal/quarantined NULL dispatch reservations',removed)
        db=self.store.db
        if db.execute("SELECT 1 FROM sqlite_master WHERE name='review_nodes' AND type='table'").fetchone():
            for n in db.execute('SELECT e.event_key,n.* FROM review_nodes n JOIN events e ON n.event_id=e.id WHERE '+LIVE_NODE_PREDICATE):
                key=n['event_key']+'.review.'+n['node']+'.task.'+str(n['retry'])
                if n['retry']>0:self.retry_keys.add(key)
                self.remember(key,n['task_id'])
        for e in db.execute('SELECT * FROM events WHERE '+LIVE_EVENT_PREDICATE):
            key=self.final_key(e,e['input_id'])
            if e['task_id']:
                if backpressure.is_retry(self.store,e['id']):self.retry_keys.add(key)
                self.remember(key,e['task_id'])
        self.retry_keys.update(r[0] for r in db.execute('SELECT op_key FROM review_dispatch_intents WHERE is_retry=1'))
        for intent in db.execute('SELECT op_key FROM review_dispatch_intents WHERE task_id IS NULL'):
            receipt=db.execute('SELECT receipt FROM operations WHERE op_key=?',(intent['op_key'],)).fetchone()
            if receipt and receipt['receipt']:
                self.remember(intent['op_key'],json.loads(receipt['receipt'])['id'])
            else:self.reservations.setdefault(intent['op_key'],None)
        # A lost POST response is an occupied slot until idempotent replay resolves it.
        for op in db.execute("SELECT op_key FROM operations WHERE path='/api/v1/tasks' AND receipt IS NULL AND op_key NOT IN (SELECT op_key FROM review_dispatch_rejections)"):
            self.reservations.setdefault(op['op_key'],None)
            with db:db.execute('INSERT OR IGNORE INTO review_dispatch_intents(op_key,task_id,reserved_at,ambiguous) VALUES(?,NULL,?,1)',(op['op_key'],time.time()))

    def released(self):
        for key in list(self.reservations):
            if self.reservations[key] is None and self.store.db.execute('SELECT 1 FROM review_dispatch_rejections WHERE op_key=?',(key,)).fetchone():
                del self.reservations[key];self.retry_keys.discard(key)

    def counts(self):
        self.released()
        null=sum(v is None for v in self.reservations.values())
        retries=sum(k in self.retry_keys and (v is None or v in self.live) for k,v in self.reservations.items())
        self.control.allow(len(self.live)+null,retries)
        _,oldest_age=null_reservations(self.store.db,time.time())
        return {'reservations_null':null,'dispatch_paused':self.control.state().get('dispatch_paused',False),'reservations_null_oldest_age_seconds':oldest_age,'reservations_reconciled':self.reconciled_null}

    @staticmethod
    def final_key(row,input_id):return row['event_key']+'.final.'+input_id

    def remember(self,key,task_id):
        try:task=self.processor.api.request('GET',integration.task_path(self.store,task_id))
        except triage.RemoteError as error:
            if error.status not in (429,503):raise
            self.control.rejected(error);self.reservations[key]=task_id;self.live.add(task_id);return
        with self.store.db:
            self.store.db.execute('UPDATE review_dispatch_intents SET task_id=? WHERE op_key=? AND task_id IS NULL',(task_id,key))
        if task['status'] in ('QUEUED','RUNNING'):
            self.reservations[key]=task_id;self.live.add(task_id)

    def available(self,key,retry=False):
        self.released()
        # Accepted receipts and original unknown intents are reconciliation,
        # not fresh admission, even after the task has already completed.
        saved=self.store.db.execute('SELECT task_id FROM review_dispatch_intents WHERE op_key=?',(key,)).fetchone()
        receipt=self.store.db.execute('SELECT receipt FROM operations WHERE op_key=?',(key,)).fetchone()
        if saved and saved['task_id'] is not None or receipt and receipt['receipt'] is not None:return True
        occupied=len(self.live)+sum(value is None for value in self.reservations.values())
        retries=sum(k in self.retry_keys and (v is None or v in self.live) for k,v in self.reservations.items())
        if key in self.reservations and not self.control.known_rejection(key):return True
        if key in self.reservations and self.reservations[key] is None:occupied=max(0,occupied-1)
        allowed=self.control.allow(occupied,retries,retry)
        return occupied<self.limit and allowed and self.server_available()

    def server_available(self,kind='tasks',units=1):
        if self.platform is None:return True
        try:return self.platform.allow(kind,units)
        except triage.RemoteError as error:
            if error.status not in (429,503):raise
            self.control.rejected(error);return False
        except ValueError:
            self.control.rejected(triage.RemoteError(503,'CAPACITY_PROTOCOL_INVALID'));return False

    def accepted(self,key,task_id,event_id):
        self.reservations[key]=task_id;self.live.add(task_id)
        self.control.accepted(key)
        with self.store.db:
            self.store.db.execute('INSERT OR REPLACE INTO review_dispatch_intents(op_key,task_id,is_retry,reserved_at) VALUES(?,?,?,?)',(key,task_id,int(key in self.retry_keys),time.time()))
            self.store.db.execute('DELETE FROM review_dispatch_rejections WHERE op_key=?',(key,))
            self.store.db.execute('INSERT OR REPLACE INTO review_dispatch_cursor VALUES(1,?)',(event_id,))

    def reserve(self,key,retry=False):
        self.reservations.setdefault(key,None)
        if retry:self.retry_keys.add(key)
        if self.platform is not None:self.platform.reserve()
        with self.store.db:
            self.store.db.execute('DELETE FROM review_dispatch_rejections WHERE op_key=?',(key,))
            self.store.db.execute('INSERT INTO review_dispatch_intents(op_key,task_id,is_retry,reserved_at) VALUES(?,NULL,?,?) ON CONFLICT(op_key) DO UPDATE SET is_retry=MAX(is_retry,excluded.is_retry)',(key,int(retry),time.time()))

    def ordered(self,rows):
        saved=self.store.db.execute('SELECT event_id FROM review_dispatch_cursor WHERE id=1').fetchone()
        if not saved:return rows
        cursor=saved[0]
        return [r for r in rows if r['id']>cursor]+[r for r in rows if r['id']<=cursor]


def reconcile_blocked(processor):
    """Poll accepted siblings and recover only technical expiry within the existing retry cap."""
    import batched_review,recovery
    db=processor.store.db
    outcomes=[{'state':'SUPERSEDED','event_id':event,'reconciled':True,'isolated':True} for event in processor.store.supersede_blocked()]
    recovery.initialize(processor.store)
    plans=bool(db.execute("SELECT 1 FROM sqlite_master WHERE name='review_plans' AND type='table'").fetchone())
    rows=db.execute("SELECT e.*,i.work_id FROM events e JOIN items i USING(repo,number) WHERE e.state='RECOVERY_BLOCKED'").fetchall()
    for row in rows:
        if not row['work_id']:continue
        blocked=db.execute('SELECT code FROM event_processing WHERE event_id=? AND retry_at IS NULL',(row['id'],)).fetchone()
        try:
            view=processor.api.request('GET',triage.ROOT+'/'+row['work_id'])
            newer=db.execute('SELECT 1 FROM events WHERE repo=? AND number=? AND id>? LIMIT 1',(row['repo'],row['number'],row['id'])).fetchone()
            resume=not newer and view['status']=='OPEN' and view['stage']!='EXPIRED'
            plan=db.execute('SELECT document FROM review_plans WHERE event_id=?',(row['id'],)).fetchone() if plans else None
            nodes=batched_review.reconcile(processor,row,json.loads(plan['document']),allow_retry=resume) if plan and (not blocked or blocked['code']=='TASK_NOT_FOUND') else []
            if row['task_id']:
                task=processor.api.request('GET',integration.task_path(processor.store,row['task_id']))
                technical=db.execute("SELECT 1 FROM event_recovery WHERE event_id=? AND task_id=? AND status='BLOCKED'",(row['id'],row['task_id'])).fetchone()
                if blocked and blocked['code']=='TASK_NOT_FOUND':
                    with db:db.execute('DELETE FROM event_processing WHERE event_id=?',(row['id'],))
                if view['status']=='OPEN' and view['stage']!='EXPIRED' and task['status']=='COMPLETED' and not technical and not row['report_body']:
                    processor.store.update(row['id'],state='RUNNING');processor.store.diagnose(row['id'],'RESULT_READY')
                    outcomes.append({'state':'RUNNING','event_id':row['id'],'reconciled':True,'isolated':True});continue
                if view['status']=='OPEN' and view['stage']!='EXPIRED' and (task['status'] in ('FAILED','EXPIRED','CANCELLED') or task['status']=='COMPLETED' and technical):
                    latest=(view.get('executions') or [{}])[-1]
                    if all(latest.get(k)==row[k] for k in ('task_id','attempt_id','input_id')):
                        outcomes.append(recovery.root(processor,row,task,allow_retry=resume)|{'event_id':row['id'],'reconciled':True,'isolated':True})
                continue
            if not resume or not plan or blocked and blocked['code']!='TASK_NOT_FOUND':continue
            state=recovery.partition_state(processor,row)
            if state is None and not any(n['state']=='RECOVERY_BLOCKED' for n in nodes):
                processor.store.update(row['id'],state='DISPATCHING')
        except (RuntimeError,ValueError) as error:
            if isinstance(error,triage.RemoteError) and error.status in (401,403,429,503):raise
            code=error.code if isinstance(error,(triage.RemoteError,triage.AdapterError)) else 'INVALID_LOCAL_STATE'
            processor.store.diagnose(row['id'],code)
            with db:db.execute('INSERT OR REPLACE INTO event_processing VALUES(?,?,?,?)',(row['id'],1,None,code))
            outcomes.append({'state':'OPERATOR_REQUIRED','event_id':row['id'],'error_code':code,'isolated':True})
    return outcomes
