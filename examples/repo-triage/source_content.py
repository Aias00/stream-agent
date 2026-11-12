"""Bounded resource-snapshot dependencies, separate from processing failures."""
import re
import time

import triage


CODE='SOURCE_CONTENT_UNAVAILABLE'
LIMIT=12


def valid_request(body):
    # The legacy 422 also covers invalid versions/paths. Never retry those.
    if set(body)!={'source_id','version','paths'}:return False
    if not isinstance(body['source_id'],str) or not re.fullmatch(r'[a-z][a-z0-9-]{0,63}',body['source_id']):return False
    if not isinstance(body['version'],str) or not re.fullmatch(r'[a-f0-9]{40}|[a-f0-9]{64}',body['version']):return False
    paths=body['paths']
    if not isinstance(paths,list) or len(paths)>5 or any(not isinstance(p,str) for p in paths) or len(set(paths))!=len(paths):return False
    return all(p.strip() and len(p.encode('utf-16-le'))//2<=512 and not p.startswith('/') and not any(c in p for c in ('\\',':'))
        and not any(ord(c)<32 or 127<=ord(c)<=159 for c in p)
        and all(part and part not in ('.','..') and part.lower()!='.git' for part in p.split('/')) for p in paths)


def classify(error,body):
    """Only the snapshot endpoint's content rejection gets a dependency budget."""
    if not isinstance(error,triage.RemoteError):return
    error.source_content_unavailable=error.status==422 and error.code=='RESOURCE_VERSION_OR_CONTENT_UNAVAILABLE' and valid_request(body)
    error.invalid_resource_snapshot=400<=error.status<500 and error.status not in (401,408,429) and not error.source_content_unavailable


def defer(processor,row,delayed,error):
    import dispatch_admission
    store=processor.store;now=time.time()
    # The append-only ledger survives success, coalescing and explicit resume.
    # A removed processing row starts a new bounded retry episode.
    with store.db:
        store.db.execute('''CREATE TABLE IF NOT EXISTS event_source_content_attempts(
            id INTEGER PRIMARY KEY,event_id INTEGER NOT NULL REFERENCES events(id),
            attempt INTEGER NOT NULL,checked_at REAL NOT NULL,code TEXT NOT NULL)''')
        store.db.execute('CREATE INDEX IF NOT EXISTS source_content_event_attempts ON event_source_content_attempts(event_id,id)')
        previous=store.db.execute('SELECT attempt FROM event_source_content_attempts WHERE event_id=? ORDER BY id DESC LIMIT 1',(row['id'],)).fetchone()
        attempt=previous[0]+1 if delayed and previous else 1
        store.db.execute('INSERT INTO event_source_content_attempts(event_id,attempt,checked_at,code) VALUES(?,?,?,?)',(row['id'],attempt,now,error.code))
        due=now+min(3600,30*2**min(attempt-1,7)) if attempt<LIMIT else None
        generic_attempts=delayed['attempts'] if delayed else 0
        store.db.execute('INSERT OR REPLACE INTO event_processing VALUES(?,?,?,?)',(row['id'],generic_attempts,due,CODE))
        if due is None:dispatch_admission.release(store,row['id'])
    store.diagnose(row['id'],CODE)
    return {'event_id':row['id'],'item':f"{row['repo']}#{row['number']}",
        'state':'RETRY_REQUIRED' if due is not None else 'OPERATOR_REQUIRED',
        'error_code':CODE,'source_error_code':error.code,'dependency_attempts':attempt,
        'retry_after':None if due is None else due-now,'isolated':True}
