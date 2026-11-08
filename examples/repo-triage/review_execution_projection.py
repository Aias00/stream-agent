"""Business read projection of platform-owned execution; never schedules a node.

Evidence documents belong to the review. Task identities, attempts and execution
states belong to the platform. Update the business cache atomically per revision.
"""
import hashlib
import json
import time
import triage


def local_node(node):
    if node.startswith('item-') and node[5:].isdigit():return 'part-'+node[5:]
    if node.startswith('reduce-') and len(node.split('-'))==3 and all(p.isdigit() for p in node.split('-')[1:]):return 'platform-'+node
    raise triage.AdapterError('REVIEW_PROJECTION_INVALID')


def validate(store,event,workflow,view):
    if not isinstance(view,dict) or view.get('id')!=workflow or type(view.get('revision')) is not int or view['revision']<0:raise triage.AdapterError('REVIEW_PROJECTION_INVALID')
    if view.get('status') not in ('QUEUED','RUNNING','COMPLETED','FAILED','CANCELLED','EXPIRED'):raise triage.AdapterError('REVIEW_PROJECTION_INVALID')
    binding=store.db.execute('SELECT * FROM review_workflow_backend WHERE event_id=?',(event,)).fetchone()
    if not binding or binding['backend']!='platform' or binding['workflow_id']!=workflow:raise triage.AdapterError('REVIEW_PROJECTION_OWNER_MISMATCH')
    leaves=store.db.execute('SELECT node FROM review_nodes WHERE event_id=? AND level=0 ORDER BY CAST(substr(node,6) AS INTEGER)',(event,)).fetchall()
    expected={'item-'+str(i) for i in range(len(leaves))}
    if not expected or {r['node'] for r in leaves}!={'part-'+str(i) for i in range(len(leaves))}:raise triage.AdapterError('REVIEW_PROJECTION_INVALID')
    nodes=view.get('nodes')
    if not isinstance(nodes,list) or not 2<=len(nodes)<=512 or any(not isinstance(n,dict) or not isinstance(n.get('id'),str) for n in nodes):raise triage.AdapterError('REVIEW_PROJECTION_INVALID')
    ids={n['id'] for n in nodes}
    if len(ids)!=len(nodes) or {n for n in ids if n.startswith('item-')}!=expected or view.get('result_node') not in ids or not view['result_node'].startswith('reduce-'):raise triage.AdapterError('REVIEW_PROJECTION_INVALID')
    # Coverage belongs to the review; DAG shape and dependency legality belong
    # to the platform. Do not recompile its reduction tree here.
    for node in ids:local_node(node)
    expected=ids
    for node in nodes:
        if node.get('status') not in ('WAITING','DISPATCHED','COMPLETED','FAILED','CANCELLED','EXPIRED','SKIPPED') or type(node.get('attempt',0)) is not int or not 0<=node.get('attempt',0)<=4:raise triage.AdapterError('REVIEW_PROJECTION_INVALID')
        if node['status'] in ('DISPATCHED','COMPLETED') and not node.get('task_id'):raise triage.AdapterError('REVIEW_PROJECTION_INVALID')
    attempts=view.get('attempts',[])
    if not isinstance(attempts,list) or len(attempts)>len(nodes)*5:raise triage.AdapterError('REVIEW_PROJECTION_INVALID')
    identities={};tasks=set()
    for attempt in attempts:
        if not isinstance(attempt,dict) or attempt.get('node_id') not in expected or type(attempt.get('attempt_no')) is not int or not 0<=attempt['attempt_no']<=4 or not isinstance(attempt.get('task_id'),str) or not attempt['task_id']:raise triage.AdapterError('REVIEW_PROJECTION_INVALID')
        pair=(attempt['node_id'],attempt['attempt_no'])
        if pair in identities or attempt['task_id'] in tasks:raise triage.AdapterError('REVIEW_PROJECTION_INVALID')
        identities[pair]=attempt['task_id'];tasks.add(attempt['task_id'])
    for node in nodes:
        if node.get('task_id') and identities.get((node['id'],node.get('attempt',0)))!=node['task_id']:raise triage.AdapterError('REVIEW_PROJECTION_INVALID')
    return binding


def fingerprint(view):
    nodes=[{k:n.get(k) for k in ('id','status','task_id','attempt','error')} for n in view['nodes']]
    identity={'status':view['status'],'result_node':view['result_node'],'nodes':sorted(nodes,key=lambda n:n['id']),'attempts':sorted((a['node_id'],a['attempt_no'],a['task_id']) for a in view.get('attempts',[]))}
    return hashlib.sha256(triage.encoded(identity).encode()).hexdigest()


def current(store,event,workflow,view):
    binding=validate(store,event,workflow,view)
    old=json.loads(binding['projection_json']) if binding['projection_json'] else None
    if old and view['revision']<old['revision']:return False
    if old and view['revision']==old['revision'] and fingerprint(view)!=old['fingerprint']:raise triage.AdapterError('REVIEW_PROJECTION_CONFLICT')
    return True


def apply(store,event,workflow,view,updates):
    with store.db:
        if not current(store,event,workflow,view):return False
        previous=store.db.execute('SELECT projection_json FROM review_workflow_backend WHERE event_id=?',(event,)).fetchone()[0]
        if previous and json.loads(previous)['revision']==view['revision']:return True
        if len(updates)!=len(view['nodes']) or {u['node'] for u in updates}!={local_node(n['id']) for n in view['nodes']}:raise triage.AdapterError('REVIEW_PROJECTION_INVALID')
        for attempt in view.get('attempts',[]):
            node=local_node(attempt['node_id']);number=attempt['attempt_no'];task=attempt['task_id']
            if type(number) is not int or not 0<=number<=4 or not task:raise triage.AdapterError('REVIEW_PROJECTION_INVALID')
            prior=store.db.execute('SELECT task_id FROM review_node_attempts WHERE event_id=? AND node=? AND attempt=?',(event,node,number)).fetchone()
            if prior and prior['task_id']!=task:raise triage.AdapterError('REVIEW_ATTEMPT_IDENTITY_CONFLICT')
            store.db.execute('INSERT OR IGNORE INTO review_node_attempts VALUES(?,?,?,?)',(event,node,number,task))
        for update in updates:
            store.db.execute('INSERT OR IGNORE INTO review_nodes(event_id,node,level,document) VALUES(?,?,?,?)',(event,update['node'],update['level'],update['document']))
            store.db.execute('UPDATE review_nodes SET task_id=?,state=?,result=?,retry=?,failure_code=? WHERE event_id=? AND node=?',(update['task_id'],update['state'],update['result'],update['retry'],update['failure_code'],event,update['node']))
        metadata={'format_version':1,'owner':'platform','workflow_id':workflow,'revision':view['revision'],'status':view['status'],'result_node':view['result_node'],'fingerprint':fingerprint(view),'observed_at':time.time()}
        store.db.execute('UPDATE review_workflow_backend SET projection_json=? WHERE event_id=?',(triage.encoded(metadata),event))
    return True
