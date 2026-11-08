"""Read-only business delivery and token accounting over every recorded attempt.

No model calls, usage refresh, task retries or GitHub writes. This is a lifetime
snapshot of this adapter database, not a time-window report (cached usage has no
reliable completion timestamps).
"""
import argparse
import collections
import json
from pathlib import Path
import sqlite3

import triage


def report(db,repository=None):
    tables={r[0] for r in db.execute("SELECT name FROM sqlite_master WHERE type='table'")}
    events=db.execute('SELECT id,repo,number,state,task_id,payload,result FROM events'+(' WHERE repo=?' if repository else '')+' ORDER BY id',(repository,) if repository else ()).fetchall()
    cache={r['task_id']:json.loads(r['payload']) for r in db.execute('SELECT task_id,payload FROM task_usage')}
    backends={r['event_id']:r['backend'] for r in db.execute('SELECT event_id,backend FROM review_workflow_backend')} if 'review_workflow_backend' in tables else {}
    owners={};items={};retry_tasks=set();reused=set()
    for e in events:
        key=(e['repo'],e['number']);item=items.setdefault(key,{'repository':key[0],'number':key[1],'events':0,'latest_state':e['state'],'task_ids':set()})
        item['events']+=1;item['latest_state']=e['state']
        payload=json.loads(e['payload']);result=json.loads(e['result']) if e['result'] else {}
        item.update(orchestration_owner='platform' if backends.get(e['id'])=='platform' else 'business',kind=payload.get('kind'),head_sha=payload.get('head_sha'),latest_verdict=result.get('review_verdict'))
        if e['task_id']:item['task_ids'].add(e['task_id'])
        owners[e['id']]=item
    for table in ('review_node_attempts','event_execution_attempts'):
        if table not in tables:continue
        for r in db.execute('SELECT event_id,attempt,task_id FROM '+table):
            if r['event_id'] not in owners:continue
            owners[r['event_id']]['task_ids'].add(r['task_id'])
            if r['attempt']>0:retry_tasks.add(r['task_id'])
    if 'review_nodes' in tables:
        for r in db.execute('SELECT event_id,task_id,reused_from FROM review_nodes WHERE task_id IS NOT NULL'):
            if r['event_id'] in owners:owners[r['event_id']]['task_ids'].add(r['task_id'])
            if r['reused_from'] is not None:reused.add(r['task_id'])
    def usage(ids):
        values=[cache[t] for t in ids if t in cache]
        counts={k:sum(v.get(k,0) for v in values) for k in ('known_input_tokens','known_output_tokens','known_total_tokens','missing_usage_calls','model_calls')}
        complete=bool(ids) and len(values)==len(ids) and all(v.get('complete') is True for v in values)
        return counts|{'unique_tasks':len(ids),'cached_tasks':len(values),'uncached_tasks':len(ids)-len(values),'complete':complete,
                       'total_tokens':counts['known_total_tokens'] if complete else None}
    all_ids=set().union(*(i['task_ids'] for i in items.values())) if items else set()
    deliveries_by_item=collections.defaultdict(list)
    if 'github_review_deliveries' in tables:
        for r in db.execute('SELECT e.repo,e.number,d.state,d.action,d.review_id,d.commit_sha FROM github_review_deliveries d JOIN events e ON e.id=d.event_id'+(' WHERE e.repo=?' if repository else '')+' ORDER BY e.id',(repository,) if repository else ()):
            deliveries_by_item[(r['repo'],r['number'])].append({k:r[k] for k in ('state','action','review_id','commit_sha')})
    output=[]
    for item in items.values():
        ids=item.pop('task_ids');item['usage']=usage(ids);item['retry_usage']=usage(ids & retry_tasks)
        item['reused_unique_tasks']=len(ids & reused)
        if 'github_review_deliveries' in tables:
            item['deliveries']=deliveries_by_item[(item['repository'],item['number'])]
        current=[d for d in item.get('deliveries',[]) if item['kind']=='PR' and item['head_sha'] and d['commit_sha']==item['head_sha']]
        item['current_delivery']=current[-1] if current else None
        item['retry_tasks']=len(ids & retry_tasks)
        output.append(item)
    pending={}
    if 'review_nodes' in tables:
        pending=dict(db.execute('SELECT n.state,COUNT(*) FROM review_nodes n JOIN events e ON e.id=n.event_id'+(' WHERE e.repo=?' if repository else '')+' GROUP BY n.state',(repository,) if repository else ()).fetchall())
    return {'scope':'adapter_database_lifetime_snapshot','source':'read_only_cached_usage','usage_refreshed':False,
            'limitations':['Known token totals are lower bounds when usage is incomplete.','Retry scope includes recorded successor attempts, not hidden provider retries.','Token totals are not money; no price is invented.','Events and delivery receipts have separate states; DONE does not mean PUBLISHED.','Platform node states are cached projections; the owning workflow is authoritative.'],
            'repository':repository,'usage':usage(all_ids),'retry_usage':usage(all_ids & retry_tasks),
            'latest_item_states':dict(collections.Counter(i['latest_state'] for i in output)),
            'historical_node_states':pending,'items':output}


def main():
    parser=argparse.ArgumentParser(description=__doc__);parser.add_argument('--db',required=True);args=parser.parse_args()
    path=Path(args.db).expanduser().resolve()
    with sqlite3.connect(path.as_uri()+'?mode=ro',uri=True) as db:
        db.row_factory=sqlite3.Row;db.execute('BEGIN');value=report(db)
    print(json.dumps(value,ensure_ascii=False,sort_keys=True))


if __name__=='__main__':main()
