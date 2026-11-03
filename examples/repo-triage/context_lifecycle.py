"""Archive completed evidence before returning online storage to the shared pool."""
import hashlib
import json
import time
import triage

BATCH = 8
TERMINAL = {'DONE','FAILED','WAITING','ANSWERED','SUPERSEDED','MERGED'}


def initialize(store):
    with store.db:
        store.db.execute('''CREATE TABLE IF NOT EXISTS context_archives(
            resource_id TEXT PRIMARY KEY,sha256 TEXT NOT NULL,body_json TEXT,
            archived_at REAL,released_at REAL,checked_at REAL NOT NULL DEFAULT 0,last_error TEXT)''')


def candidates(store):
    events={e['event_key']:e for e in store.db.execute('SELECT event_key,state,id FROM events')}
    nodes={}
    if store.db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='review_nodes'").fetchone():
        for node in store.db.execute('SELECT event_id,node,state FROM review_nodes'):
            nodes[(node['event_id'],node['node'])]=node['state']
    result={}
    for operation in store.db.execute("SELECT op_key,path,receipt FROM operations WHERE path IN ('/api/v1/context-resources','/api/v1/resource-snapshots') AND receipt IS NOT NULL"):
        receipt=json.loads(operation['receipt']);ref=receipt.get('context_ref',receipt)
        resource_id=ref.get('resource_id');sha=ref.get('sha256')
        if not resource_id or not sha:continue
        parts=operation['op_key'].split('.')
        event=None
        for index in range(1,len(parts)):
            matched=events.get('.'.join(parts[:index]))
            if matched is not None:event=matched
        if not event:continue
        safe=event['state'] in TERMINAL
        if not safe:
            # A child result was durably saved. Future synthesis uses its result, not this body.
            prefix=event['event_key']+'.review.'
            if operation['op_key'].startswith(prefix):
                suffix=operation['op_key'][len(prefix):]
                node=suffix.split('.evidence',1)[0]
                safe=nodes.get((event['id'],node))=='DONE'
        # Never release an unbound attachment for a pending/uncertain task submission.
        if safe:result[resource_id]=sha
    return result


def maintain(processor, limit=BATCH):
    store=processor.store;initialize(store)
    archives={r['resource_id']:r for r in store.db.execute('SELECT resource_id,released_at,checked_at FROM context_archives')}
    eligible=[(resource_id,sha) for resource_id,sha in candidates(store).items()
              if resource_id not in archives or not archives[resource_id]['released_at']]
    eligible.sort(key=lambda item:archives[item[0]]['checked_at'] if item[0] in archives else 0)
    result={'released':0,'blocked':0,'failed':0}
    for resource_id,sha in eligible[:limit]:
        archive=store.db.execute('SELECT * FROM context_archives WHERE resource_id=?',(resource_id,)).fetchone();now=time.time()
        with store.db:
            store.db.execute('INSERT OR IGNORE INTO context_archives(resource_id,sha256) VALUES(?,?)',(resource_id,sha))
            store.db.execute('UPDATE context_archives SET checked_at=? WHERE resource_id=?',(now,resource_id))
        try:
            if not archive or not archive['body_json']:
                value=processor.api.request('GET','/api/v1/context-resources/'+resource_id+'/content')
                text=value.get('text')
                if not isinstance(text,str) or value.get('sha256')!=sha or hashlib.sha256(text.encode()).hexdigest()!=sha:
                    raise ValueError('Context archive checksum mismatch')
                with store.db:
                    store.db.execute('UPDATE context_archives SET body_json=?,archived_at=?,last_error=NULL WHERE resource_id=?',
                                     (triage.encoded(value),now,resource_id))
            else:
                value=json.loads(archive['body_json'])
                if archive['sha256']!=sha or hashlib.sha256(value['text'].encode()).hexdigest()!=sha:
                    raise ValueError('Stored context archive checksum mismatch')
            # FULL synchronous SQLite commit precedes retirement. POST is intrinsically idempotent.
            receipt=processor.mutation('context.release.'+triage.digest(resource_id),'/api/v1/context-resources/'+resource_id+'/release',{})
            if receipt.get('body_retained') is not False or receipt.get('sha256')!=sha:
                raise ValueError('Invalid context retirement receipt')
            with store.db:
                store.db.execute('UPDATE context_archives SET released_at=?,last_error=NULL WHERE resource_id=?',(now,resource_id))
            result['released']+=1
        except (triage.RemoteError,triage.AdapterError,ValueError) as error:
            code=getattr(error,'code','CONTEXT_ARCHIVE_INVALID')
            with store.db:store.db.execute('UPDATE context_archives SET last_error=? WHERE resource_id=?',(code,resource_id))
            if code=='CONTEXT_RESOURCE_IN_USE':result['blocked']+=1
            else:result['failed']+=1
            if isinstance(error,triage.RemoteError) and error.status in (429,503):break
    return result
