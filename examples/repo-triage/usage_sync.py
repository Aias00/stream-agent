"""Bounded, restartable provider-usage collection; never creates model or GitHub writes."""
import json
import time
import triage
import integration

TERMINAL = {'COMPLETED', 'FAILED', 'CANCELLED', 'EXPIRED'}


def refresh(store, api, limit=32, clock=time.time):
    if not 1 <= limit <= 128:
        raise ValueError('Usage batch must be between 1 and 128')
    binding = store.db.execute('SELECT value FROM binding WHERE id=1').fetchone()
    scope = {'origin': api.origin, 'tenant': api.headers['X-Agent-Tenant'], 'subject': api.headers['X-Agent-Subject']}
    if not binding or any(json.loads(binding['value']).get(k) != v for k, v in scope.items()):
        raise ValueError('Usage credential scope differs from database binding')
    with store.db:
        store.db.execute('CREATE TABLE IF NOT EXISTS usage_sync(task_id TEXT PRIMARY KEY,checked_at REAL NOT NULL,final INTEGER NOT NULL,error_code TEXT)')
        columns={r['name'] for r in store.db.execute('PRAGMA table_info(usage_sync)')}
        for name,definition in [('next_check_at','REAL NOT NULL DEFAULT 0'),('incomplete_attempts','INTEGER NOT NULL DEFAULT 0')]:
            if name not in columns:store.db.execute('ALTER TABLE usage_sync ADD COLUMN '+name+' '+definition)
    tasks = set()
    for row in store.db.execute('SELECT id FROM events'):
        tasks.update(triage.event_task_ids(store, row['id']))
    synced = {r['task_id']: dict(r) for r in store.db.execute('SELECT * FROM usage_sync')}
    pending=[t for t in tasks if not synced.get(t, {}).get('final')]
    now=clock()
    candidates = sorted((t for t in pending if synced.get(t, {}).get('next_check_at',0)<=now), key=lambda t: (synced.get(t, {}).get('checked_at', 0), t))
    counts = {'refreshed': 0, 'finalized': 0, 'failed': 0, 'remaining': len(pending), 'deferred': len(pending)-len(candidates), 'waiting_usage': 0, 'retry_after': 0}
    for task in candidates[:limit]:
        final = False
        error = None
        throttled = False
        incomplete_attempts=0
        next_check=now
        try:
            view = api.request('GET', integration.task_path(store,task))
            if view.get('id') != task or not isinstance(view.get('status'), str):
                raise ValueError('Invalid task response')
            value = api.request('GET', integration.task_path(store,task) + '/usage')
            triage.validate_usage(value, task)
            final = view['status'] in TERMINAL and value['complete']
            if view['status'] in TERMINAL and not value['complete']:
                incomplete_attempts=synced.get(task,{}).get('incomplete_attempts',0)+1
                # Missing provider usage is not a running task or a fabricated zero cost.
                next_check=now+min(21600,300*2**min(7,incomplete_attempts-1))
                error='PROVIDER_USAGE_MISSING'
                counts['waiting_usage']+=1
            with store.db:
                store.db.execute('INSERT OR REPLACE INTO task_usage VALUES(?,?)', (task, triage.encoded(value)))
            counts['refreshed'] += 1
            counts['finalized'] += int(final)
        except (triage.RemoteError, triage.AdapterError, ValueError, OSError) as failure:
            # Retain the last valid snapshot; retry fairly without logging credentials or bodies.
            throttled = isinstance(failure, triage.RemoteError) and failure.status == 429
            error = 'RATE_LIMITED' if throttled else 'USAGE_REFRESH_FAILED'
            delay = failure.retry_after if isinstance(failure, triage.RemoteError) else None
            if type(delay) is int and 0 <= delay <= 10**12:
                counts['retry_after'] = max(counts['retry_after'], delay)
            counts['failed'] += 1
        with store.db:
            store.db.execute('INSERT OR REPLACE INTO usage_sync(task_id,checked_at,final,error_code,next_check_at,incomplete_attempts) VALUES(?,?,?,?,?,?)', (task, clock(), int(final), error, next_check, incomplete_attempts))
        if throttled:
            break
    counts['remaining'] -= counts['finalized']
    return counts
