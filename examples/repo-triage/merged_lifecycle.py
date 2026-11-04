"""GitHub merge is a business completion signal, never a platform entity."""
import json
import time
import triage

CHECK_INTERVAL = 3600
CHECK_BATCH = 4


def initialize(store):
    with store.db:
        store.db.execute('''CREATE TABLE IF NOT EXISTS github_pr_lifecycle(
            repo TEXT NOT NULL,number INTEGER NOT NULL,merged INTEGER NOT NULL DEFAULT 0,
            merged_at TEXT,checked_at REAL NOT NULL DEFAULT 0,last_error TEXT,work_closed_at REAL,
            PRIMARY KEY(repo,number))''')


def merged(store,repo,number):
    if not store.db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='github_pr_lifecycle'").fetchone():return False
    row=store.db.execute('SELECT merged FROM github_pr_lifecycle WHERE repo=? AND number=?',(repo,number)).fetchone()
    return bool(row and row['merged'])


def refresh(store,github,now=None):
    initialize(store);now=time.time() if now is None else now
    rows=store.db.execute('''SELECT i.repo,i.number,p.merged,p.checked_at FROM items i
        LEFT JOIN github_pr_lifecycle p ON p.repo=i.repo AND p.number=i.number WHERE i.kind='PR'
        AND (p.repo IS NULL OR (p.merged=0 AND p.checked_at<=?)) ORDER BY COALESCE(p.checked_at,0),i.repo,i.number LIMIT ?''',(now-CHECK_INTERVAL,CHECK_BATCH)).fetchall()
    for row in rows:
        try:
            live=github.request('GET',f"/repos/{row['repo']}/pulls/{row['number']}")
            if not isinstance(live,dict) or type(live.get('merged')) is not bool or type(live.get('number')) is not int or live['number']!=row['number']:raise triage.AdapterError('INVALID_MERGE_STATUS')
            confirmed=live['merged'] is True and live.get('state')=='closed' and isinstance(live.get('merged_at'),str) and bool(live['merged_at'])
            with store.db:
                store.db.execute('INSERT OR REPLACE INTO github_pr_lifecycle(repo,number,merged,merged_at,checked_at,last_error) VALUES(?,?,?,?,?,NULL)',(row['repo'],row['number'],int(confirmed),live.get('merged_at') if confirmed else None,now))
        except (triage.RemoteError,triage.AdapterError) as error:
            with store.db:
                store.db.execute('INSERT OR REPLACE INTO github_pr_lifecycle(repo,number,merged,merged_at,checked_at,last_error) VALUES(?,?,0,NULL,?,?)',(row['repo'],row['number'],now,error.code))
            if isinstance(error,triage.RemoteError) and error.status in (429,503):break


def close_work(processor,repo,number):
    store=processor.store;initialize(store)
    item=store.db.execute('SELECT * FROM items WHERE repo=? AND number=?',(repo,number)).fetchone()
    state=store.db.execute('SELECT work_closed_at FROM github_pr_lifecycle WHERE repo=? AND number=?',(repo,number)).fetchone()
    already_closed=bool(state and state['work_closed_at'])
    events=store.db.execute('SELECT e.*,i.kind FROM events e JOIN items i ON i.repo=e.repo AND i.number=e.number WHERE e.repo=? AND e.number=?',(repo,number)).fetchall()
    if item['work_id'] and not already_closed:
        path=triage.ROOT+'/'+item['work_id'];view=processor.api.request('GET',path)
        # Recover Task IDs from a lost dispatch receipt before retiring the local intent.
        for attempt in view.get('executions',[]):
            with store.db:
                store.db.execute('UPDATE events SET task_id=?,attempt_id=? WHERE repo=? AND number=? AND input_id=? AND task_id IS NULL',
                                 (attempt['task_id'],attempt['attempt_id'],repo,number,attempt['input_id']))
        if view['status']=='OPEN':
            processor.mutation('pr.merged.stop.'+triage.digest([repo,number,item['work_id']]),path+'/transitions',
                               {'expected_revision':view['revision'],'action':'STOP','reason':'GitHub PR merged; review work no longer required.'})
    import batched_review
    for event in events:
        if event['state'] not in ('DONE','FAILED','ANSWERED','SUPERSEDED','MERGED'):
            batched_review.cancel(processor,event)
    with store.db:
        store.db.execute('UPDATE github_pr_lifecycle SET work_closed_at=? WHERE repo=? AND number=?',(time.time(),repo,number))
        store.db.execute("UPDATE events SET state='MERGED' WHERE repo=? AND number=? AND state NOT IN ('DONE','FAILED','ANSWERED','SUPERSEDED','MERGED')",(repo,number))


def maintain(processor):
    from reviews import github_from_env,Publisher
    initialize(processor.store);github=github_from_env();refresh(processor.store,github)
    pending=processor.store.db.execute('SELECT repo,number FROM github_pr_lifecycle WHERE merged=1').fetchall()
    if not pending:return set()
    publisher=Publisher(processor.store,github);ready=set()
    for row in pending:
        pair=(row['repo'],row['number'])
        try:
            close_work(processor,*pair)
            resolved=publisher.reconcile_closed(*pair)
            if resolved:ready.add(pair)
            with processor.store.db:
                processor.store.db.execute('UPDATE github_pr_lifecycle SET last_error=? WHERE repo=? AND number=?',(None if resolved else 'REVIEW_RECEIPT_UNCERTAIN',*pair))
        except (triage.RemoteError,triage.AdapterError,ValueError) as error:
            with processor.store.db:
                processor.store.db.execute('UPDATE github_pr_lifecycle SET last_error=? WHERE repo=? AND number=?',
                                           (getattr(error,'code','MERGE_CLEANUP_REQUIRED'),*pair))
    return ready


def forget_archived(processor,pairs,limit=8):
    """Persist remote deletion confirmation before allowing the local archive to disappear."""
    if not pairs:return set()
    store=processor.store
    with store.db:store.db.execute('CREATE TABLE IF NOT EXISTS context_history_forget(resource_id TEXT PRIMARY KEY,confirmed_at REAL NOT NULL)')
    confirmed={r['resource_id'] for r in store.db.execute('SELECT resource_id FROM context_history_forget')}
    events={e['event_key']:(e['repo'],e['number']) for e in store.db.execute('SELECT event_key,repo,number FROM events')}
    owners={}
    for op in store.db.execute("SELECT op_key,receipt FROM operations WHERE path IN ('/api/v1/context-resources','/api/v1/resource-snapshots') AND receipt IS NOT NULL"):
        owner=None;parts=op['op_key'].split('.')
        for end in range(1,len(parts)):
            if '.'.join(parts[:end]) in events:owner=events['.'.join(parts[:end])]
        if owner is None:continue
        value=json.loads(op['receipt']);ref=value.get('context_ref',value)
        if ref.get('resource_id'):owners.setdefault(ref['resource_id'],set()).add(owner)
    ids={resource for resource,pair_owners in owners.items() if pair_owners<=pairs}
    released={r['resource_id'] for r in store.db.execute('SELECT resource_id FROM context_archives WHERE released_at IS NOT NULL')}
    for resource in sorted((ids & released)-confirmed)[:limit]:
        try:
            receipt=processor.api.request('DELETE','/api/v1/context-resources/'+resource+'/history')
            if receipt.get('history_expired') is not True:raise triage.AdapterError('INVALID_HISTORY_DELETION_RECEIPT')
        except triage.RemoteError as error:
            if error.status!=404 or error.code!='CONTEXT_RESOURCE_NOT_FOUND':
                if error.status in (429,503):break
                continue
        except triage.AdapterError:continue
        with store.db:store.db.execute('INSERT OR IGNORE INTO context_history_forget VALUES(?,?)',(resource,time.time()))
        confirmed.add(resource)
    return confirmed
