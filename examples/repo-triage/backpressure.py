"""Durable intake/dispatch hysteresis and remote-capacity feedback; never drops events."""
import json
import os
import time

KEYS={'REPO_TRIAGE_BACKLOG_HIGH','REPO_TRIAGE_BACKLOG_LOW','REPO_TRIAGE_DISPATCH_HIGH','REPO_TRIAGE_DISPATCH_LOW','REPO_TRIAGE_RETRY_INFLIGHT','REPO_TRIAGE_CAPACITY_COOLDOWN_SECONDS'}

def number(name,default,low,high):
    raw=os.environ.get(name,str(default))
    if not raw.isascii() or not raw.isdigit() or not low<=int(raw)<=high:raise ValueError('Invalid '+name)
    return int(raw)

def read_state(db):
    """Read durable gate flags without initializing or advancing hysteresis."""
    if not db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='review_backpressure'").fetchone():return {}
    row=db.execute('SELECT document FROM review_backpressure WHERE id=1').fetchone()
    return json.loads(row[0]) if row else {}

def oldest_pending_seconds(db,now):
    """Age of actionable PENDING work; human waits and quarantine have other signals."""
    oldest=db.execute("""SELECT MIN(e.enqueued_at) FROM events e WHERE e.state='PENDING'
        AND NOT EXISTS (SELECT 1 FROM event_processing p WHERE p.event_id=e.id AND p.retry_at IS NULL)
        AND NOT EXISTS (SELECT 1 FROM event_diagnostics d WHERE d.event_id=e.id AND d.code='WAITING_INPUT')""").fetchone()[0]
    return max(0,int(now-oldest)) if oldest is not None else 0

class Control:
    def __init__(self,store,clock=time.time):
        self.store=store;self.db=store.db;self.clock=clock
        self.limit=number('REPO_TRIAGE_MAX_INFLIGHT',4,1,64)
        self.high=number('REPO_TRIAGE_DISPATCH_HIGH',self.limit,1,self.limit)
        self.low=number('REPO_TRIAGE_DISPATCH_LOW',self.high//2,0,self.high-1)
        self.queue_high=number('REPO_TRIAGE_BACKLOG_HIGH',64,1,4096)
        self.queue_low=number('REPO_TRIAGE_BACKLOG_LOW',self.queue_high//2,0,self.queue_high-1)
        self.retry_limit=number('REPO_TRIAGE_RETRY_INFLIGHT',1,1,max(1,self.limit-1))
        with self.db:
            self.db.execute('CREATE TABLE IF NOT EXISTS review_backpressure(id INTEGER PRIMARY KEY CHECK(id=1),document TEXT NOT NULL)')
            self.db.execute("INSERT OR IGNORE INTO review_backpressure VALUES(1,'{}')")
            self.db.execute('CREATE TABLE IF NOT EXISTS review_capacity_failures(task_id TEXT PRIMARY KEY)')
        from _sdk import PressureGate,PressurePolicy
        policy=PressurePolicy(self.queue_high,self.queue_low,self.high,self.low,self.retry_limit,number('REPO_TRIAGE_CAPACITY_COOLDOWN_SECONDS',30,1,300))
        self.pressure=PressureGate(self.state,self.save,policy,clock)
    def state(self):return read_state(self.db)
    def save(self,state):
        state['updated_at']=self.clock()
        with self.db:self.db.execute('UPDATE review_backpressure SET document=? WHERE id=1',(json.dumps(state,sort_keys=True),))
    def pending(self):
        return self.db.execute("SELECT COUNT(*) FROM events WHERE state IN ('PENDING','DISPATCHING','RUNNING','RECOVERING','RECOVERY_BLOCKED')").fetchone()[0]
    def intake(self):return self.pressure.intake(self.pending())
    def allow(self,occupied,retries=0,retry=False):return self.pressure.allow(occupied,retries,retry,pending=self.pending())
    def known_rejection(self,key):return self.pressure.known_rejection(key)
    def rejected(self,error,key=None):
        if getattr(error,'status',None) not in (429,503) or getattr(error,'_capacity_recorded',False) or getattr(error,'retryable',None) is False:return
        self.pressure.rejected(error.status,getattr(error,'code','CAPACITY_UNAVAILABLE'),getattr(error,'retry_after',None),key)
        error._capacity_recorded=True
    def failed_task(self,task,code):
        if code not in ('MODEL_RATE_LIMITED','MODEL_UPSTREAM_UNAVAILABLE'):return
        with self.db:
            fresh=self.db.execute('INSERT OR IGNORE INTO review_capacity_failures VALUES(?)',(task,)).rowcount
        if not fresh:return
        from types import SimpleNamespace
        self.rejected(SimpleNamespace(status=429 if code=='MODEL_RATE_LIMITED' else 503,code=code,retry_after=None))
    def accepted(self,key=None):self.pressure.accepted(key)

def is_retry(store,event):
    if not store.db.execute("SELECT 1 FROM sqlite_master WHERE name='event_execution_attempts'").fetchone():return False
    return bool(store.db.execute('SELECT 1 FROM event_execution_attempts WHERE event_id=? LIMIT 1',(event,)).fetchone())
