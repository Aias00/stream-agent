"""Finite retention of completed review evidence; conclusions and usage remain available."""
import json
import os
import time
import triage

SAFE = {'DONE','FAILED','ANSWERED','SUPERSEDED','MERGED'}


def expired(store,event_id):
    if not store.db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='review_evidence_expiry'").fetchone():return None
    row=store.db.execute('SELECT expired_at FROM review_evidence_expiry WHERE event_id=?',(event_id,)).fetchone()
    return row['expired_at'] if row else None


def cleanup(store,days=None,now=None,limit=8,merged_pairs=None,forgotten_resources=None):
    days=int(os.environ.get('REPO_TRIAGE_EVIDENCE_RETENTION_DAYS','30')) if days is None else days
    if type(days) is not int or not 1<=days<=365:raise ValueError('Evidence retention must be 1..365 days')
    now=time.time() if now is None else now
    with store.db:
        store.db.execute('CREATE TABLE IF NOT EXISTS review_evidence_expiry(event_id INTEGER PRIMARY KEY,expired_at REAL NOT NULL)')
    if not store.db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='context_archives'").fetchone():return 0
    events=store.db.execute('SELECT * FROM events ORDER BY id').fetchall()
    by_key={e['event_key']:e for e in events};operations={e['id']:[] for e in events};resources={e['id']:set() for e in events}
    for op in store.db.execute('SELECT op_key,path,receipt FROM operations'):
        owner=None;parts=op['op_key'].split('.')
        for end in range(1,len(parts)):
            if '.'.join(parts[:end]) in by_key:owner=by_key['.'.join(parts[:end])]
        if not owner:continue
        operations[owner['id']].append(op['op_key'])
        if op['path'] in ('/api/v1/context-resources','/api/v1/resource-snapshots') and op['receipt']:
            value=json.loads(op['receipt']);resource=value.get('context_ref',value).get('resource_id')
            if resource:resources[owner['id']].add(resource)
    archives={r['resource_id']:r['released_at'] for r in store.db.execute('SELECT resource_id,released_at FROM context_archives')}
    # Keep all evidence for a PR while it still has work, unanswered questions or uncertain delivery.
    protected={(e['repo'],e['number']) for e in events if e['state'] not in SAFE}
    if store.db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='github_review_deliveries'").fetchone():
        protected.update((r['repo'],r['number']) for r in store.db.execute("SELECT e.repo,e.number FROM github_review_deliveries d JOIN events e ON e.id=d.event_id WHERE d.state='SUBMITTING'"))
    merged_pairs=merged_pairs or set();forgotten_resources=forgotten_resources or set()
    eligible=set()
    for event in events:
        ids=resources[event['id']]
        if not ids or expired(store,event['id']) or (event['repo'],event['number']) in protected:continue
        if any(not archives.get(resource) for resource in ids):continue
        pair=(event['repo'],event['number'])
        if pair in merged_pairs:
            if ids<=forgotten_resources:eligible.add(event['id'])
        elif max(archives[resource] for resource in ids)+days*86400<=now:eligible.add(event['id'])
    owners={}
    for event_id,ids in resources.items():
        for resource in ids:owners.setdefault(resource,set()).add(event_id)
    by_id={e['id']:e for e in events};count=0;groups=0;handled=set()
    for event_id in sorted(eligible):
        if groups>=limit:break
        if event_id in handled:continue
        group={event_id};frontier=[event_id]
        while frontier:
            current=frontier.pop()
            for resource in resources[current]:
                for owner in owners[resource]:
                    if owner not in group:group.add(owner);frontier.append(owner)
        handled.update(group)
        # Shared archived input expires atomically with every eligible owner, never one at a time.
        if not group<=eligible:continue
        ids=set().union(*(resources[owner] for owner in group))
        with store.db:
            for owner in group:
                store.db.execute('INSERT INTO review_evidence_expiry VALUES(?,?)',(owner,now))
                intents=store.db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='review_dispatch_intents'").fetchone()
                for key in operations[owner]:
                    store.db.execute('DELETE FROM operations WHERE op_key=?',(key,))
                    if intents:store.db.execute('DELETE FROM review_dispatch_intents WHERE op_key=?',(key,))
                if intents:
                    prefix=by_id[owner]['event_key']+'.final.'
                    store.db.execute('DELETE FROM review_dispatch_intents WHERE substr(op_key,1,?)=?',(len(prefix),prefix))
                if store.db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='review_plans'").fetchone():
                    store.db.execute('DELETE FROM review_plans WHERE event_id=?',(owner,))
                    store.db.execute("UPDATE review_nodes SET document='{}' WHERE event_id=?",(owner,))
            for resource in ids:
                store.db.execute('DELETE FROM operations WHERE op_key=?',('context.release.'+triage.digest(resource),))
                store.db.execute('DELETE FROM context_archives WHERE resource_id=?',(resource,))
                if store.db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='context_history_forget'").fetchone():
                    store.db.execute('DELETE FROM context_history_forget WHERE resource_id=?',(resource,))
        count+=len(group);groups+=1
    return count
