"""Retire verified closed GitHub sources without deleting execution evidence."""
import time
import triage

CHECK_INTERVAL = 3600
CHECK_BATCH = 4


def initialize(store):
    with store.db:
        store.db.execute("""CREATE TABLE IF NOT EXISTS github_source_lifecycle(
            repo TEXT NOT NULL,number INTEGER NOT NULL,state TEXT NOT NULL,
            checked_at REAL NOT NULL,archived_at REAL,last_error TEXT,
            PRIMARY KEY(repo,number))""")


def maintain(processor, github, now=None, work_ids=None):
    store=processor.store;initialize(store);now=time.time() if now is None else now
    selected=tuple(work_ids or ())
    if len(selected)>128:raise ValueError("Maintenance target batch exceeds 128")
    restriction=(" AND i.work_id IN ("+",".join("?" for _ in selected)+")") if selected else ""
    rows=store.db.execute("""SELECT i.*,l.archived_at FROM items i
        LEFT JOIN github_source_lifecycle l ON i.repo=l.repo AND i.number=l.number
        WHERE i.work_id IS NOT NULL AND (l.checked_at IS NULL OR l.checked_at<=?)
        """+restriction+" ORDER BY COALESCE(l.checked_at,0),i.repo,i.number LIMIT ?",(now-CHECK_INTERVAL,*selected,CHECK_BATCH)).fetchall()
    outcomes=[]
    for item in rows:
        try:
            endpoint='pulls' if item['kind']=='PR' else 'issues'
            live=github.request('GET',f"/repos/{item['repo']}/{endpoint}/{item['number']}")
            if not isinstance(live,dict) or type(live.get('number')) is not int or live['number']!=item['number'] or live.get('state') not in ('open','closed'):
                raise triage.AdapterError('INVALID_SOURCE_STATUS')
            if item['kind']=='PR' and type(live.get('merged')) is not bool:
                raise triage.AdapterError('INVALID_SOURCE_STATUS')
            state=live['state'];archived=item['archived_at']
            # Merged PRs retain their dedicated delivery/receipt cleanup path.
            if state=='closed' and not (item['kind']=='PR' and live.get('merged') is True):
                if store.db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='github_review_deliveries'").fetchone() and store.db.execute("SELECT 1 FROM github_review_deliveries d JOIN events e ON e.id=d.event_id WHERE e.repo=? AND e.number=? AND d.state<>'PUBLISHED' LIMIT 1",(item['repo'],item['number'])).fetchone():
                    raise triage.AdapterError('REVIEW_RECEIPT_UNCERTAIN')
                path=triage.ROOT+'/'+item['work_id'];view=processor.api.request('GET',path)
                if view['status']=='OPEN':
                    processor.mutation('source.archive.'+triage.digest([item['work_id'],view['revision']]),path+'/transitions',
                        {'expected_revision':view['revision'],'action':'ARCHIVE','reason':'GitHub source verified CLOSED; retain history and allow later reopen.'})
                archived=now
                import batched_review
                events=store.db.execute("SELECT * FROM events WHERE repo=? AND number=? AND state NOT IN ('DONE','FAILED','ANSWERED','SUPERSEDED','MERGED')",(item['repo'],item['number'])).fetchall()
                for event in events:batched_review.cancel(processor,event)
                # Keep all old terminal records; retire only outstanding read-only intents.
                with store.db:
                    store.db.execute("UPDATE events SET state='SUPERSEDED' WHERE repo=? AND number=? AND state NOT IN ('DONE','FAILED','ANSWERED','SUPERSEDED','MERGED')",(item['repo'],item['number']))
                outcomes.append({'item':f"{item['repo']}#{item['number']}",'state':'SOURCE_CLOSED'})
            with store.db:
                store.db.execute('INSERT OR REPLACE INTO github_source_lifecycle VALUES(?,?,?,?,?,NULL)',(item['repo'],item['number'],state,now,archived))
        except (triage.RemoteError,triage.AdapterError) as error:
            # Failed lookups never imply closure. Retry on a later bounded cycle.
            with store.db:
                store.db.execute("INSERT INTO github_source_lifecycle VALUES(?,?,'UNKNOWN',?,NULL,?) ON CONFLICT(repo,number) DO UPDATE SET checked_at=excluded.checked_at,last_error=excluded.last_error",(item['repo'],item['number'],now,error.code))
            if isinstance(error,triage.RemoteError) and error.status in (429,503):break
    return outcomes


def verified_closed(store,repo,number):
    if not store.db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='github_source_lifecycle'").fetchone():return False
    row=store.db.execute('SELECT state FROM github_source_lifecycle WHERE repo=? AND number=?',(repo,number)).fetchone()
    return bool(row and row['state']=='closed')
