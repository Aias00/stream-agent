"""Technical recovery policy owned by the business adapter, using generic WorkItem controls.

Only read-only review tasks are retried. Delivery writes have separate receipts and
reconciliation; this module never republishes a Review or answers human attention.
"""
import hashlib
import json
import time
import triage

DELAYS=(30,120,600,1800)
PERMANENT={'MODEL_AUTH_REJECTED','MODEL_REQUEST_REJECTED','MODEL_CONTENT_FILTERED','CONTEXT_RESOURCE_DELETED'}
CODES=PERMANENT|{'EXECUTION_FAILED','MODEL_UPSTREAM_ERROR','MODEL_RATE_LIMITED','MODEL_UPSTREAM_UNAVAILABLE','MODEL_OUTPUT_LIMIT','RESULT_SCHEMA_INVALID','TASK_DEADLINE_EXCEEDED','MODEL_FIRST_RESPONSE_TIMEOUT','MODEL_IDLE_TIMEOUT','MODEL_GENERATION_TIMEOUT'}


def retryable(task):
    # Expiry is a technical deadline, never an explicit user cancellation.
    return task['status']=='FAILED' or task['status']=='EXPIRED' and task.get('error')=='TASK_DEADLINE_EXCEEDED'


def code(task):
    return task.get('error') if task.get('error') in CODES else 'EXECUTION_FAILED'


def due(event,node,attempt,delays=None):
    jitter=int(hashlib.sha256((event+node+str(attempt)).encode()).hexdigest()[:4],16)%31
    return time.time()+(DELAYS if delays is None else delays)[attempt]+jitter


def initialize(store):
    with store.db:
        store.db.executescript('''
          CREATE TABLE IF NOT EXISTS event_recovery(event_id INTEGER PRIMARY KEY,status TEXT NOT NULL,error_code TEXT NOT NULL,retry_at REAL NOT NULL,attempt INTEGER NOT NULL,task_id TEXT NOT NULL);
          CREATE TABLE IF NOT EXISTS recovery_commands(command_key TEXT PRIMARY KEY,event_id INTEGER NOT NULL);
          CREATE TABLE IF NOT EXISTS event_task_requests(event_id INTEGER PRIMARY KEY,body TEXT NOT NULL);
          CREATE TABLE IF NOT EXISTS event_execution_attempts(event_id INTEGER NOT NULL,attempt INTEGER NOT NULL,task_id TEXT NOT NULL,input_id TEXT NOT NULL,attempt_id TEXT NOT NULL,PRIMARY KEY(event_id,attempt));
        ''')


def publish(processor,row,status,error,retry_at,attempt):
    path=triage.ROOT+'/'+row['work_id']
    view=processor.api.request('GET',path)
    values={'status':status,'error_code':error,'retry_at':int(retry_at*1000),'attempt_count':attempt}
    identity=triage.digest(values)
    # Same intent is replayed after response loss; no new report or attention per poll.
    legacy=row['event_key']+'.recovery.'+identity
    operation=legacy if len(legacy)<=128 and processor.store.db.execute('SELECT 1 FROM operations WHERE op_key=?',(legacy,)).fetchone() else 'recovery.'+triage.digest([row['event_key'],identity])
    processor.mutation(operation,path+'/recovery',{'expected_revision':view['revision'],**values})


def partition_state(processor,row):
    nodes=processor.store.db.execute('SELECT * FROM review_nodes WHERE event_id=?',(row['id'],)).fetchall()
    blocked=[n for n in nodes if n['state']=='RECOVERY_BLOCKED']
    pending=[n for n in nodes if not n['task_id'] and n['retry_at']>time.time()]
    if blocked:
        node=blocked[0];publish(processor,row,'BLOCKED',node['failure_code'],0,node['retry'])
        state='RECOVERY_BLOCKED';next_at=None;error=node['failure_code']
    elif pending:
        node=min(pending,key=lambda n:n['retry_at']);publish(processor,row,'RECOVERING',node['failure_code'],node['retry_at'],node['retry'])
        state='RECOVERING';next_at=node['retry_at'];error=node['failure_code']
    else:return None
    processor.store.update(row['id'],state=state)
    return {'state':state,'error_code':error,'retry_at':next_at,'item':f"{row['repo']}#{row['number']}",'work_id':row['work_id']}


def remember(processor,row):
    initialize(processor.store)
    prior=processor.store.db.execute('SELECT COALESCE(MAX(attempt),-1) FROM event_execution_attempts WHERE event_id=?',(row['id'],)).fetchone()[0]
    exists=processor.store.db.execute('SELECT 1 FROM event_execution_attempts WHERE event_id=? AND task_id=?',(row['id'],row['task_id'])).fetchone()
    if not exists:
        with processor.store.db:
            processor.store.db.execute('INSERT INTO event_execution_attempts VALUES(?,?,?,?,?)',(row['id'],prior+1,row['task_id'],row['input_id'],row['attempt_id']))


def failed_report_key(store,row):
    key=row['event_key']+'.close-failed-attempt'
    saved=store.db.execute('SELECT body FROM operations WHERE op_key=?',(key,)).fetchone()
    legacy=store.db.execute('SELECT body FROM operations WHERE op_key=?',(row['event_key']+'.report',)).fetchone()
    if not saved and legacy:
        body=json.loads(legacy['body'])
        if body.get('kind')=='FAILED' and body.get('attempt_id')==row['attempt_id']:return row['event_key']+'.report'
    # Explicit operator recovery can create a successor after this event was settled.
    if saved and json.loads(saved['body'])['attempt_id']!=row['attempt_id']:return row['attempt_id']+'.close-failed-attempt'
    return key


def settle_failed(processor,row,task):
    """Close only the current terminal attempt, preserving the exact report intent on replay."""
    if not row['task_id'] or not row['attempt_id'] or not row['input_id']:return False
    if task['status'] not in ('COMPLETED','FAILED','EXPIRED','CANCELLED'):return False
    path=triage.ROOT+'/'+row['work_id'];store=processor.store
    view=processor.api.request('GET',path)
    if view['status']!='OPEN' or view['stage']=='EXPIRED' or view.get('deadline',float('inf'))<=time.time()*1000:return False
    latest=(view.get('executions') or [{}])[-1]
    if any(latest.get(k)!=row[k] for k in ('attempt_id','input_id','task_id')):return False
    source=next((i for i in view.get('inputs',[]) if i['input_id']==row['input_id']),None)
    if source is None or source.get('task_id')!=row['task_id']:return False
    key=failed_report_key(store,row)
    saved=store.db.execute('SELECT * FROM operations WHERE op_key=?',(key,)).fetchone()
    finals=[r for r in view.get('reports',[]) if r['attempt_id']==row['attempt_id'] and r['kind']!='PROGRESS']
    if finals:
        final=finals[-1]
        if len(finals)!=1 or source['state']!='PROCESSED' or not final.get('report_id'):raise triage.AdapterError('REPORT_SETTLEMENT_MISMATCH')
        body=json.loads(saved['body']) if saved else {'expected_revision':view['revision'],'attempt_id':row['attempt_id'],'kind':final['kind'],'summary':final['summary']}
        if any(body[k]!=final[k] for k in ('attempt_id','kind','summary')):raise triage.AdapterError('REPORT_SETTLEMENT_MISMATCH')
        receipt={'report_id':final['report_id'],'kind':final['kind'],'attention_id':final['report_id'] if final['kind']=='WAITING_INPUT' else ''}
        if saved and (saved['path']!=path+'/reports' or saved['receipt'] and json.loads(saved['receipt']).get('report_id')!=final['report_id']):raise triage.AdapterError('REPORT_SETTLEMENT_MISMATCH')
        with store.db:
            store.db.execute('INSERT INTO operations VALUES(?,?,?,?,?) ON CONFLICT(op_key) DO UPDATE SET receipt=excluded.receipt',(key,triage.digest({k:v for k,v in body.items() if k!='expected_revision'}),path+'/reports',triage.encoded(body),triage.encoded(receipt)))
            store.db.execute('UPDATE events SET report_body=? WHERE id=?',(triage.encoded(body),row['id']))
        return True
    if source['state']!='DISPATCHED':return False
    body=json.loads(saved['body']) if saved else {'expected_revision':view['revision'],'attempt_id':row['attempt_id'],'kind':'FAILED','summary':'Technical execution ended without a deliverable result. Preserve failure evidence; later repository events may proceed.'}
    if body['attempt_id']!=row['attempt_id'] or body['kind']!='FAILED':raise triage.AdapterError('REPORT_SETTLEMENT_MISMATCH')
    with store.db:
        store.db.execute('UPDATE events SET report_body=? WHERE id=?',(triage.encoded(body),row['id']))
        store.db.execute('INSERT OR IGNORE INTO operations VALUES(?,?,?,?,NULL)',(key,triage.digest({k:v for k,v in body.items() if k!='expected_revision'}),path+'/reports',triage.encoded(body)))
    processor.mutation(key,path+'/reports',body)
    return True


def root(processor,row,task,allow_retry=True):
    """Return a recovery outcome for terminal technical failure; never manufacture a business result."""
    import integration
    policy=integration.frozen(processor,row)
    __import__('backpressure').Control(processor.store).failed_task(row['task_id'],code(task))
    remember(processor,row)
    store=processor.store
    attempt=store.db.execute('SELECT MAX(attempt) FROM event_execution_attempts WHERE event_id=?',(row['id'],)).fetchone()[0]
    saved=store.db.execute('SELECT * FROM event_recovery WHERE event_id=?',(row['id'],)).fetchone()
    if saved and saved['status']=='BLOCKED' and task['status']=='EXPIRED' and code(task)=='TASK_DEADLINE_EXCEEDED' and attempt<len(policy['retry_delays']):
        with store.db:store.db.execute('DELETE FROM event_recovery WHERE event_id=?',(row['id'],))
        saved=None
    if not saved or saved['task_id']!=row['task_id']:
        error=code(task);blocked=error in PERMANENT or attempt>=len(policy['retry_delays']) or not retryable(task)
        status='BLOCKED' if blocked else 'RECOVERING';retry_at=0 if blocked else due(row['event_key'],'final',attempt,policy['retry_delays'])
        with store.db:store.db.execute('INSERT OR REPLACE INTO event_recovery VALUES(?,?,?,?,?,?)',(row['id'],status,error,retry_at,attempt,row['task_id']))
        saved=store.db.execute('SELECT * FROM event_recovery WHERE event_id=?',(row['id'],)).fetchone()
    status=saved['status'];retry_at=saved['retry_at']
    if allow_retry and status=='RECOVERING' and retry_at<=time.time():
        path=triage.ROOT+'/'+row['work_id'];view=processor.api.request('GET',path)
        receipt=processor.mutation(row['event_key']+'.retry-input.'+str(attempt),path+'/inputs/'+row['input_id']+'/retry',{'expected_revision':view['revision']})
        # Execute the same immutable task request/context snapshot on a successor input.
        with store.db:
            store.db.execute("UPDATE events SET input_id=?,task_id=NULL,attempt_id=NULL,state='DISPATCHING' WHERE id=?",(receipt['input_id'],row['id']))
        return {'item':f"{row['repo']}#{row['number']}",'state':'RECOVERING','work_id':row['work_id'],'retry_at':None}
    state='RECOVERY_BLOCKED' if status=='BLOCKED' else 'RECOVERING'
    if not allow_retry:store.update(row['id'],state=state)
    if status=='BLOCKED':
        store.update(row['id'],state=state)
        settle_failed(processor,row,task)
    publish(processor,row,status,saved['error_code'],retry_at,attempt)
    store.update(row['id'],state=state)
    return {'item':f"{row['repo']}#{row['number']}",'state':state,'error_code':saved['error_code'],'retry_at':retry_at or None,'work_id':row['work_id']}


def freeze_task(store,row,body):
    initialize(store)
    with store.db:store.db.execute('INSERT OR IGNORE INTO event_task_requests VALUES(?,?)',(row['id'],triage.encoded(body)))
    return json.loads(store.db.execute('SELECT body FROM event_task_requests WHERE event_id=?',(row['id'],)).fetchone()['body'])


def clear(processor,row):
    view=processor.api.request('GET',triage.ROOT+'/'+row['work_id'])
    if (view.get('recovery') or {}).get('status') in ('RECOVERING','BLOCKED'):
        publish(processor,row,'RESOLVED','NONE',0,0)
    with processor.store.db:
        processor.store.db.execute("UPDATE event_recovery SET status='RESOLVED',error_code='NONE',retry_at=0 WHERE event_id=?",(row['id'],))


def resume(processor,repo,number,key,event_id=None):
    """Explicit operations action after configuration repair; one additional attempt, idempotent."""
    initialize(processor.store);store=processor.store
    if not isinstance(key,str) or not __import__('re').fullmatch(r'[A-Za-z0-9_.:-]{1,80}',key):raise ValueError('Invalid recovery command key')
    if event_id is not None and (type(event_id) is not int or event_id<1):raise ValueError('Invalid recovery event id')
    command=triage.digest([repo,number,key] if event_id is None else [repo,number,key,event_id])
    prior=store.db.execute('SELECT event_id FROM recovery_commands WHERE command_key=?',(command,)).fetchone()
    if prior:return {'state':'ACCEPTED','event_id':prior['event_id'],'replayed':True}
    if event_id is None:
        row=store.db.execute("SELECT e.*,i.work_id FROM events e JOIN items i USING(repo,number) WHERE repo=? AND number=? AND e.state='RECOVERY_BLOCKED' ORDER BY e.id DESC LIMIT 1",(repo,number)).fetchone()
    else:
        row=store.db.execute("SELECT e.*,i.work_id FROM events e JOIN items i USING(repo,number) WHERE repo=? AND number=? AND e.id=?",(repo,number,event_id)).fetchone()
    if not row or row['state']!='RECOVERY_BLOCKED':raise ValueError('No blocked technical execution to resume')
    view=processor.api.request('GET',triage.ROOT+'/'+row['work_id'])
    if view['status']!='OPEN' or view['stage']=='EXPIRED' or any(a['state']=='OPEN' for a in view['attention']):raise ValueError('Work stopped, expired or requires real business input')
    blocked=[]
    if store.db.execute("SELECT 1 FROM sqlite_master WHERE name='review_nodes'").fetchone():
        blocked=store.db.execute("SELECT node FROM review_nodes WHERE event_id=? AND state='RECOVERY_BLOCKED'",(row['id'],)).fetchall()
    next_input=None
    if not blocked:
        if not row['task_id'] or not row['input_id']:raise ValueError('Repair missing submission evidence before retry')
        receipt=processor.mutation('resume.'+command,triage.ROOT+'/'+row['work_id']+'/inputs/'+row['input_id']+'/retry',{'expected_revision':view['revision']})
        next_input=receipt['input_id']
    with store.db:
        if blocked:
            store.db.execute("UPDATE review_nodes SET state='PENDING',task_id=NULL,retry=retry+1,retry_at=0 WHERE event_id=? AND state='RECOVERY_BLOCKED'",(row['id'],))
            store.db.execute("UPDATE events SET state='DISPATCHING' WHERE id=?",(row['id'],))
        else:store.db.execute("UPDATE events SET state='DISPATCHING',input_id=?,task_id=NULL,attempt_id=NULL,report_body=NULL WHERE id=?",(next_input,row['id']))
        store.db.execute('DELETE FROM event_processing WHERE event_id=?',(row['id'],))
        store.db.execute('INSERT INTO recovery_commands VALUES(?,?)',(command,row['id']))
    return {'state':'ACCEPTED','event_id':row['id'],'replayed':False}


if __name__=='__main__':
    import argparse,contextlib
    parser=argparse.ArgumentParser(description='Resume one blocked read-only review execution after operational repair; no human answers or direct GitHub writes.')
    parser.add_argument('--db',required=True);parser.add_argument('--env-file');parser.add_argument('--repo',required=True);parser.add_argument('--number',type=int,required=True);parser.add_argument('--key',required=True);parser.add_argument('--event-id',type=int,help='Exact blocked event to resume; defaults to latest blocked event')
    args=parser.parse_args();triage.load_environment(args.env_file)
    with contextlib.closing(triage.Store(args.db)) as store:
        binding=json.loads(store.db.execute('SELECT value FROM binding WHERE id=1').fetchone()['value'])
        print(triage.encoded(resume(triage.Processor(store,triage.api_from_env(),version=binding['version']),args.repo,args.number,args.key,args.event_id)))


def reconcile_terminals(processor):
    """Settle accepted single-task failures before intake; never submit or publish."""
    import integration
    initialize(processor.store)
    outcomes=[]
    rows=processor.store.db.execute("SELECT e.*,i.work_id FROM events e JOIN items i USING(repo,number) WHERE e.task_id IS NOT NULL AND e.state='RUNNING' ORDER BY e.id").fetchall()
    for row in rows:
        if __import__("operator_actions").pending(processor.store,row["id"]):continue
        try:
            task=processor.api.request('GET',integration.task_path(processor.store,row['task_id']))
            if task['status'] in ('FAILED','EXPIRED','CANCELLED'):
                outcomes.append(root(processor,row,task,allow_retry=False))
        except (RuntimeError,ValueError) as error:
            outcomes.append({'state':'RECONCILIATION_PENDING','event_id':row['id'],'error_code':getattr(error,'code','RECONCILIATION_FAILED')})
    return outcomes
