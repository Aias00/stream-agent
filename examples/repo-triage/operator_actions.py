"""Business-owned task interactions; reuse durable intents and platform cancellation."""
import json
import re
import time
import triage
import integration

STOP_PREFIX='operator:stop:'
ACTIVE={'CREATED','QUEUED','RUNNING'}

def validate(body):
    if not isinstance(body,dict) or set(body)!={'key','text'} or not all(isinstance(x,str) for x in body.values()):
        raise ValueError('Expected key and text')
    if not re.fullmatch(r'[A-Za-z0-9_.:-]{1,80}',body['key']) or not body['text'].strip() or len(body['text'].encode('utf-16-le'))//2>500:
        raise ValueError('Invalid operator input')

def pending(store,event):
    return store.db.execute('SELECT * FROM operations WHERE path=? AND receipt IS NULL',(STOP_PREFIX+str(event),)).fetchone()

def supplement(store,row,body):
    validate(body)
    key='operator.'+triage.digest([row['repo'],row['number'],body['key']])
    prior=store.db.execute('SELECT payload FROM events WHERE event_key=?',(key,)).fetchone()
    if prior:
        if json.loads(prior['payload']).get('analysis_request')!=body['text']:raise ValueError('Operator key conflict')
        return {'state':'ACCEPTED','replayed':True}
    if pending(store,row['id']):raise triage.AdapterError('STOP_IN_PROGRESS')
    latest=store.db.execute('SELECT MAX(id) FROM events WHERE repo=? AND number=?',(row['repo'],row['number'])).fetchone()[0]
    if latest!=row['id']:raise triage.AdapterError('EVENT_SUPERSEDED')
    if json.loads(row['payload']).get('merged'):raise triage.AdapterError('PR_MERGED')
    return store.reanalyze(row['repo'],row['number'],body['key'],body['text'])

def stop(processor,row,body):
    validate(body)
    key='operator-stop.'+triage.digest([row['id'],body['key']])
    previous=processor.store.db.execute('SELECT * FROM operations WHERE op_key=?',(key,)).fetchone()
    if previous:
        if previous['path']!=STOP_PREFIX+str(row['id']) or json.loads(previous['body'])['text']!=body['text']:raise ValueError('Stop key conflict')
        return apply_stop(processor,previous)
    store=processor.store
    stopping=pending(store,row['id'])
    if stopping:
        if json.loads(stopping['body'])['text']!=body['text']:raise ValueError('Stop intent conflict')
        return apply_stop(processor,stopping)
    latest=store.db.execute('SELECT MAX(id) FROM events WHERE repo=? AND number=?',(row['repo'],row['number'])).fetchone()[0]
    if latest!=row['id']:raise triage.AdapterError('EVENT_SUPERSEDED')
    if row['state'] not in {'RUNNING','RECOVERING'}:raise triage.AdapterError('EXECUTION_NOT_STOPPABLE')
    # Do not replay an unacknowledged submission merely to find a task to cancel.
    for op in store.db.execute('SELECT path,op_key FROM operations WHERE receipt IS NULL'):
        if op['path'] in {'/api/v1/tasks','/api/v2/tasks','/api/v2/workflows/batches'} and op['op_key'].startswith(row['event_key']):
            raise triage.AdapterError('OPERATOR_CHECK_REQUIRED')
    ids=triage.event_task_ids(store,row['id']);workflow=None
    if store.db.execute("SELECT 1 FROM sqlite_master WHERE name='review_workflow_backend'").fetchone():
        backend=store.db.execute('SELECT workflow_id FROM review_workflow_backend WHERE event_id=? AND backend=?',(row['id'],'platform')).fetchone()
        if backend:
            workflow=backend['workflow_id']
            if not workflow:raise triage.AdapterError('OPERATOR_CHECK_REQUIRED')
    if not ids and not workflow:raise triage.AdapterError('TASK_NOT_READY')
    intent={'text':body['text'],'tasks':sorted(ids),'workflow':workflow}
    with store.db:
        store.db.execute('INSERT INTO operations VALUES(?,?,?,?,NULL)',(key,triage.digest(intent),STOP_PREFIX+str(row['id']),triage.encoded(intent)))
    return apply_stop(processor,store.db.execute('SELECT * FROM operations WHERE op_key=?',(key,)).fetchone())

def apply_stop(processor,operation):
    if operation['receipt']:return json.loads(operation['receipt'])
    store=processor.store;intent=json.loads(operation['body']);event=int(operation['path'][len(STOP_PREFIX):])
    if intent['workflow']:
        path='/api/v2/workflows/'+intent['workflow'];view=processor.api.request('GET',path)
        if view['status'] in ACTIVE:
            processor.api.request('POST',path+'/cancel',{'expected_revision':view['revision']},operation['op_key']+'.workflow.'+str(view['revision']))
    for task in intent['tasks']:
        path=integration.task_path(store,task);view=processor.api.request('GET',path)
        if view['status'] in ACTIVE:processor.api.request('POST',path+'/cancel',{},operation['op_key']+'.'+task)
    receipt={'state':'STOPPED','event_id':event,'observed_tasks':len(intent['tasks'])}
    with store.db:
        store.db.execute("UPDATE events SET state='FAILED' WHERE id=?",(event,))
        store.db.execute('DELETE FROM event_processing WHERE event_id=?',(event,))
        store.db.execute('INSERT OR REPLACE INTO event_diagnostics VALUES(?,?,?)',(event,'OPERATOR_STOPPED',time.time()))
        store.db.execute('UPDATE operations SET receipt=? WHERE op_key=?',(triage.encoded(receipt),operation['op_key']))
        if store.db.execute("SELECT 1 FROM sqlite_master WHERE name='event_recovery'").fetchone():
            store.db.execute("UPDATE event_recovery SET status='RESOLVED',retry_at=0 WHERE event_id=?",(event,))
        if store.db.execute("SELECT 1 FROM sqlite_master WHERE name='review_nodes'").fetchone():
            store.db.execute("UPDATE review_nodes SET state='CANCELLED' WHERE event_id=? AND state!='DONE'",(event,))
    return receipt


def describe(event):
    """Versioned presentation hints from business state, never an authorization grant."""
    state=event.get('display_state',event['state']);stopping=event.get('stop_pending',False)
    question=event.get('blocking_question') or (event.get('question') if event['state']=='WAITING' else None)
    attention=(question or {}).get('attention_id') or event.get('attention_id')
    question_text=(question or {}).get('question') or (event.get('result') or {}).get('question')
    answer=bool(attention and question_text and not stopping and state not in {'MERGED','STOPPED','SUPERSEDED'})
    supplement=not stopping and state not in {'MERGED','SUPERSEDED'} and not answer
    actions=[{'id':'supplement','enabled':supplement,'input':{'maxLength':500}}]
    if not supplement:actions[0]['reason']='STOP_IN_PROGRESS' if stopping else 'ANSWER_REQUIRED' if answer else 'ITEM_CLOSED'
    if answer:actions.append({'id':'answer','enabled':True,'input':{'maxLength':700,'reference':attention,'question':question_text}})
    retry=event['state']=='RECOVERY_BLOCKED' and not stopping and state not in {'MERGED','STOPPED','SUPERSEDED'}
    actions.append({'id':'retry','enabled':retry,**({} if retry else {'reason':'RECOVERY_NOT_BLOCKED'})})
    stop=stopping or event['state'] in {'RUNNING','RECOVERING'} and state!='MERGED'
    actions.append({'id':'stop','enabled':stop,**({} if stop else {'reason':'EXECUTION_NOT_STOPPABLE'})})
    return {'version':1,'target':{'id':str(event['id'])},'state':'STOPPING' if stopping else 'READY','actions':actions}
