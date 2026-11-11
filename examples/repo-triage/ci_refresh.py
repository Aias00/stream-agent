"""Reuse a completed code review for CI-only refreshes; never infer a new verdict."""
import json
import re
import time
import triage

CI_COVERAGE={'Check runs truncated.','Checks unavailable (permission denied), not equivalent to passing CI.'}


def initialize(store):
    store.db.execute('''CREATE TABLE IF NOT EXISTS review_ci_refresh(
        event_id INTEGER PRIMARY KEY REFERENCES events(id), snapshot TEXT NOT NULL,
        fingerprint TEXT NOT NULL, checked_at REAL NOT NULL, evaluated_fingerprint TEXT)''')


def code_evidence(snapshot):
    value=triage.source_evidence(snapshot)
    value.pop('checks',None)
    if 'coverage' in value:value['coverage']=[x for x in value['coverage'] if x not in CI_COVERAGE]
    return value


def capture(store,baseline,snapshot):
    """Return True only for a pinned, completed recommendation on unchanged evidence."""
    previous=json.loads(baseline['payload'])
    if (snapshot.get('kind')!='PR' or snapshot.get('state')!='open' or snapshot.get('merged')
        or baseline['state']!='DONE' or not baseline['task_id'] or not baseline['result']
        or not all(isinstance(snapshot.get(k),str) and re.fullmatch(r'[a-f0-9]{40}|[a-f0-9]{64}',snapshot[k]) for k in ('head_sha','base_sha'))
        or triage.digest(code_evidence(previous))!=triage.digest(code_evidence(snapshot))):return False
    if store.db.execute('SELECT MAX(id) FROM events WHERE repo=? AND number=?',(baseline['repo'],baseline['number'])).fetchone()[0]!=baseline['id']:return False
    try:result=triage.validate_result(json.loads(baseline['result']))
    except (ValueError,TypeError):return False
    if result.get('decision')!='RECOMMENDATION' or result.get('reviewed_head')!=snapshot['head_sha'] or result.get('review_verdict') not in ('PASS','NEEDS_CHANGES','INCONCLUSIVE'):return False
    if not store.db.execute("SELECT 1 FROM sqlite_master WHERE name='review_integration_policy'").fetchone():return False
    frozen=store.db.execute('SELECT document FROM review_integration_policy WHERE event_id=?',(baseline['id'],)).fetchone()
    binding=store.db.execute('SELECT value FROM binding WHERE id=1').fetchone()
    if not frozen or not binding or json.loads(frozen[0]).get('_execution_version')!=json.loads(binding[0]).get('version'):return False
    import approval,review_history
    if review_history.expired(store,baseline['id']):return False
    if not approval.frozen_document(store,baseline):return False
    initialize(store)
    fingerprint=triage.digest(triage.source_evidence(snapshot))
    old=store.db.execute('SELECT fingerprint FROM review_ci_refresh WHERE event_id=?',(baseline['id'],)).fetchone()
    if not old and fingerprint==triage.digest(triage.source_evidence(previous)):return False
    if old and old[0]==fingerprint:return True
    store.db.execute('''INSERT INTO review_ci_refresh VALUES(?,?,?,?,NULL)
        ON CONFLICT(event_id) DO UPDATE SET snapshot=excluded.snapshot,fingerprint=excluded.fingerprint,
        checked_at=excluded.checked_at''',(baseline['id'],triage.encoded(snapshot),fingerprint,time.time()))
    return True


def pending(store,event):
    if not store.db.execute("SELECT 1 FROM sqlite_master WHERE name='review_ci_refresh'").fetchone():return None
    return store.db.execute('SELECT * FROM review_ci_refresh WHERE event_id=? AND (evaluated_fingerprint IS NULL OR evaluated_fingerprint!=fingerprint)',(event,)).fetchone()


def evaluated(store,event,fingerprint):
    with store.db:store.db.execute('UPDATE review_ci_refresh SET evaluated_fingerprint=? WHERE event_id=? AND fingerprint=?',(fingerprint,event,fingerprint))
