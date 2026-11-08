"""Bound accepted review tasks across repositories before their absolute deadline starts."""
import json
import os
import triage
import integration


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
        db=self.store.db
        if db.execute("SELECT 1 FROM sqlite_master WHERE name='review_nodes' AND type='table'").fetchone():
            for n in db.execute("SELECT e.event_key,n.* FROM review_nodes n JOIN events e ON n.event_id=e.id WHERE n.state='RUNNING' AND n.task_id IS NOT NULL"):
                key=n['event_key']+'.review.'+n['node']+'.task.'+str(n['retry'])
                if n['retry']>0:self.retry_keys.add(key)
                self.remember(key,n['task_id'])
        for e in db.execute("SELECT * FROM events WHERE state IN ('DISPATCHING','RUNNING','RECOVERING') AND input_id IS NOT NULL"):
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
        for op in db.execute("SELECT op_key FROM operations WHERE path='/api/v1/tasks' AND receipt IS NULL"):
            self.reservations.setdefault(op['op_key'],None)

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
            self.store.db.execute('INSERT OR REPLACE INTO review_dispatch_intents(op_key,task_id,is_retry) VALUES(?,?,?)',(key,task_id,int(key in self.retry_keys)))
            self.store.db.execute('INSERT OR REPLACE INTO review_dispatch_cursor VALUES(1,?)',(event_id,))

    def reserve(self,key,retry=False):
        self.reservations.setdefault(key,None)
        if retry:self.retry_keys.add(key)
        if self.platform is not None:self.platform.reserve()
        with self.store.db:self.store.db.execute('INSERT INTO review_dispatch_intents(op_key,task_id,is_retry) VALUES(?,NULL,?) ON CONFLICT(op_key) DO UPDATE SET is_retry=MAX(is_retry,excluded.is_retry)',(key,int(retry)))

    def ordered(self,rows):
        saved=self.store.db.execute('SELECT event_id FROM review_dispatch_cursor WHERE id=1').fetchone()
        if not saved:return rows
        cursor=saved[0]
        return [r for r in rows if r['id']>cursor]+[r for r in rows if r['id']<=cursor]


def reconcile_blocked(processor):
    """Poll accepted siblings and recover only technical expiry within the existing retry cap."""
    import batched_review,recovery
    db=processor.store.db
    outcomes=[]
    if not db.execute("SELECT 1 FROM sqlite_master WHERE name='review_plans' AND type='table'").fetchone():return outcomes
    rows=db.execute("SELECT e.*,i.work_id,p.document FROM events e JOIN items i USING(repo,number) JOIN review_plans p ON p.event_id=e.id WHERE e.state='RECOVERY_BLOCKED'").fetchall()
    for row in rows:
        if not row['work_id']:continue
        blocked=db.execute('SELECT code FROM event_processing WHERE event_id=? AND retry_at IS NULL',(row['id'],)).fetchone()
        if blocked and blocked['code']!='TASK_NOT_FOUND':continue
        try:
            view=processor.api.request('GET',triage.ROOT+'/'+row['work_id'])
            newer=db.execute('SELECT 1 FROM events WHERE repo=? AND number=? AND id>? LIMIT 1',(row['repo'],row['number'],row['id'])).fetchone()
            resume=not newer and view['status']=='OPEN' and view['stage']!='EXPIRED'
            nodes=batched_review.reconcile(processor,row,json.loads(row['document']),allow_retry=resume)
            if row['task_id']:
                task=processor.api.request('GET',integration.task_path(processor.store,row['task_id']))
                if blocked and blocked['code']=='TASK_NOT_FOUND':
                    with db:db.execute('DELETE FROM event_processing WHERE event_id=?',(row['id'],))
                if view['status']=='OPEN' and task['status']=='COMPLETED':
                    processor.store.update(row['id'],state='RUNNING');processor.store.diagnose(row['id'],'RESULT_READY')
                    outcomes.append({'state':'RUNNING','event_id':row['id'],'reconciled':True,'isolated':True});continue
                if resume and task['status']=='EXPIRED' and task.get('error')=='TASK_DEADLINE_EXCEEDED':
                    recovery.root(processor,row,task);continue
                if view['status']=='OPEN' and task['status'] in ('FAILED','EXPIRED','CANCELLED') and view.get('executions') and view['executions'][-1]['task_id']==row['task_id'] and not row['report_body']:
                    summary='Technical execution ended without a deliverable result. Preserve failure evidence; later PR events may proceed.'
                    body={'expected_revision':view['revision'],'attempt_id':row['attempt_id'],'kind':'FAILED','summary':summary}
                    processor.mutation(row['event_key']+'.close-failed-attempt',triage.ROOT+'/'+row['work_id']+'/reports',body)
                    with db:
                        db.execute("UPDATE events SET state=?,report_body=? WHERE id=?",('FAILED' if newer else 'RECOVERY_BLOCKED',triage.encoded(body),row['id']))
                        db.execute("DELETE FROM event_processing WHERE event_id IN (SELECT id FROM events WHERE repo=? AND number=? AND id>?) AND code='WORK_REPORT_REQUIRED'",(row['repo'],row['number'],row['id']))
                    processor.store.diagnose(row['id'],'TASK_FAILED')
                    outcomes.append({'state':'FAILED' if newer else 'RECOVERY_BLOCKED','event_id':row['id'],'reconciled':True,'isolated':True})
                    continue
                if not resume:continue
                if task['status']=='EXPIRED' and task.get('error')=='TASK_DEADLINE_EXCEEDED':
                    recovery.root(processor,row,task)
                continue
            if not resume:continue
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
