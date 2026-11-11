"""Business-owned CI followups over the generic persistent WorkItem wakeup API."""
import json
import time
import triage

BATCH = 4
TERMINAL = {'CANCELLED', 'SUPERSEDED', 'BLOCKED'}


def initialize(store):
    with store.db:
        store.db.execute('''CREATE TABLE IF NOT EXISTS ci_followups(
            event_id INTEGER PRIMARY KEY REFERENCES events(id), state TEXT NOT NULL,
            wakeup_id TEXT, due_at INTEGER, snapshot TEXT, last_error TEXT,
            checked_at REAL NOT NULL DEFAULT 0)''')
        store.db.execute('CREATE TABLE IF NOT EXISTS ci_followup_activation(id INTEGER PRIMARY KEY CHECK(id=1), activated_at REAL NOT NULL)')
        if not store.db.execute('SELECT 1 FROM ci_followup_activation').fetchone():
            # Enabling the feature must not retrospectively schedule historical results.
            store.db.execute("INSERT INTO ci_followups(event_id,state) SELECT e.id,'BEFORE_ENABLE' FROM events e JOIN items i ON i.repo=e.repo AND i.number=e.number WHERE i.kind='PR' AND e.state IN ('DONE','FAILED','WAITING','ANSWERED','SUPERSEDED','MERGED')")
            store.db.execute('INSERT INTO ci_followup_activation VALUES(1,?)', (time.time(),))


def waiting_ci(snapshot):
    return (snapshot.get('kind') == 'PR' and snapshot.get('state') == 'open'
            and not snapshot.get('merged') and any(c.get('status') in ('queued', 'in_progress', 'waiting', 'pending', 'requested') for c in snapshot.get('checks', [])))


def update(store, event, state, **fields):
    fields.update(state=state, checked_at=time.time())
    with store.db:
        store.db.execute('UPDATE ci_followups SET '+','.join(k+'=?' for k in fields)+' WHERE event_id=?', (*fields.values(), event))


def ignore(processor, row, view, input_id, reason):
    processor.mutation('ci.ignore.'+str(row['event_id']), triage.ROOT+'/'+row['work_id']+'/inputs/'+input_id+'/disposition',
                       {'expected_revision':view['revision'], 'action':'IGNORE', 'reason':reason})


def one(processor, row, github):
    store = processor.store
    path = triage.ROOT+'/'+row['work_id']
    view = processor.api.request('GET', path)
    latest = store.db.execute('SELECT id FROM events WHERE repo=? AND number=? ORDER BY id DESC LIMIT 1', (row['repo'], row['number'])).fetchone()[0]
    obsolete = latest != row['event_id']
    if view['status'] != 'OPEN' or view['stage'] == 'EXPIRED':
        update(store, row['event_id'], 'WORK_CLOSED')
        return 'WORK_CLOSED'
    timer = next((t for t in view.get('wakeups', []) if t['wakeup_id'] == row['wakeup_id']), None)
    if not timer:
        # Intent was committed locally before network I/O; replay its exact body on restart.
        if obsolete and not store.db.execute('SELECT 1 FROM operations WHERE op_key=?', ('ci.schedule.'+str(row['event_id']),)).fetchone():
            update(store, row['event_id'], 'SUPERSEDED')
            return 'SUPERSEDED'
        if row['due_at'] >= view.get('deadline', row['due_at']+1):
            update(store, row['event_id'], 'DEADLINE_LIMITED')
            return 'DEADLINE_LIMITED'
        receipt = processor.mutation('ci.schedule.'+str(row['event_id']), path+'/wakeups',
                  {'expected_revision':view['revision'], 'key':'ci.'+triage.digest(row['event_key'])[:40],
                   'source_input_id':row['input_id'], 'due_at':row['due_at'], 'about':'Refresh GitHub evidence after pending CI; execute only when evidence changes.'})
        update(store, row['event_id'], 'SCHEDULED', wakeup_id=receipt['wakeup_id'], last_error=None)
        return 'SCHEDULED'
    if timer['status'] in TERMINAL:
        update(store, row['event_id'], timer['status'], last_error=timer.get('last_error'))
        return timer['status']
    if timer['status'] == 'SCHEDULED':
        if obsolete:
            processor.mutation('ci.cancel.'+str(row['event_id']), path+'/wakeups/'+timer['wakeup_key']+'/cancel',
                               {'expected_revision':view['revision'], 'reason':'Newer repository evidence already collected.'})
            update(store, row['event_id'], 'SUPERSEDED')
            return 'SUPERSEDED'
        update(store, row['event_id'], 'SCHEDULED', last_error=timer.get('last_error'))
        return 'WAITING_EVENT'
    if timer['status'] != 'FIRED':
        raise triage.AdapterError('INVALID_CI_WAKEUP_STATE')
    input_id = timer['input_id']
    if store.db.execute('SELECT 1 FROM events WHERE event_key=? AND input_id=?', ('wakeup.'+timer['wakeup_id'], input_id)).fetchone():
        update(store, row['event_id'], 'ENQUEUED', last_error=None)
        return 'ENQUEUED'
    if obsolete:
        ignore(processor, row, view, input_id, 'Newer repository event already owns followup processing.')
        update(store, row['event_id'], 'SUPERSEDED')
        return 'SUPERSEDED'
    if row['snapshot']:
        snapshot = json.loads(row['snapshot'])
    else:
        issue = github.get(f"/repos/{row['repo']}/issues/{row['number']}")
        snapshot = github.snapshot(row['repo'], issue)
        # Freeze once so a crash never reuses the same event key with changed facts.
        update(store, row['event_id'], 'REFRESHED', snapshot=triage.encoded(snapshot))
    baseline = json.loads(row['payload'])
    import ci_refresh
    baseline_row=store.db.execute('SELECT * FROM events WHERE id=?',(row['event_id'],)).fetchone()
    with store.db:reused=ci_refresh.capture(store,baseline_row,snapshot)
    if reused:
        ignore(processor,row,view,input_id,'CI-only refresh reuses the completed code review; no new Agent task.')
        update(store,row['event_id'],'CI_REFRESHED',last_error=None)
        return 'CI_REFRESHED'
    if (snapshot.get('state') != 'open' or snapshot.get('merged')
            or triage.digest(triage.source_evidence(snapshot)) == triage.digest(triage.source_evidence(baseline))):
        ignore(processor, row, view, input_id, 'No new actionable evidence; periodic collection continues without model execution.')
        update(store, row['event_id'], 'UNCHANGED', last_error=None)
        return 'UNCHANGED'
    with store.db:
        # enqueue commits its own transaction; the stable key also covers a crash before update.
        store.enqueue(snapshot, 'wakeup.'+timer['wakeup_id'], input_id, source='WAKEUP')
        update(store, row['event_id'], 'ENQUEUED', last_error=None)
    return 'ENQUEUED'


def maintain(processor, github, delay_seconds=3600):
    if not processor.policy['evidence'] or type(delay_seconds) is not int or not 60 <= delay_seconds <= 86400:
        raise ValueError('CI followups require capability v4/v5/v6/v7 and delay between 60 and 86400 seconds')
    store = processor.store
    initialize(store)
    candidates = store.db.execute('''SELECT e.* FROM events e JOIN items i ON i.repo=e.repo AND i.number=e.number
        WHERE i.kind='PR' AND i.work_id IS NOT NULL AND e.state='DONE' AND e.source IN ('GITHUB','WAKEUP') AND e.input_id IS NOT NULL
        AND NOT EXISTS(SELECT 1 FROM events n WHERE n.repo=e.repo AND n.number=e.number AND n.id>e.id)
        AND NOT EXISTS(SELECT 1 FROM ci_followups f WHERE f.event_id=e.id) ORDER BY e.id LIMIT ?''', (BATCH,)).fetchall()
    for event in candidates:
        state = 'PLANNED' if waiting_ci(json.loads(event['payload'])) else 'NOT_NEEDED'
        with store.db:
            store.db.execute('INSERT OR IGNORE INTO ci_followups(event_id,state,due_at) VALUES(?,?,?)', (event['id'], state, int(time.time()*1000)+delay_seconds*1000))
    rows = store.db.execute('''SELECT f.*,e.repo,e.number,e.payload,e.event_key,e.input_id,i.work_id FROM ci_followups f
        JOIN events e ON e.id=f.event_id JOIN items i ON i.repo=e.repo AND i.number=e.number
        WHERE f.state IN ('PLANNED','SCHEDULED','REFRESHED') ORDER BY f.checked_at,f.event_id LIMIT ?''', (BATCH,)).fetchall()
    outcomes = []
    for row in rows:
        try:
            state = one(processor, row, github)
            outcomes.append({'item':f"{row['repo']}#{row['number']}", 'state':state})
        except (triage.RemoteError, triage.AdapterError) as error:
            code = error.code
            permanent = isinstance(error, triage.RemoteError) and code in ('INVALID_WAKEUP_TIME','WORK_LINEAGE_LIMITED','WORK_ATTEMPT_LIMITED','WORK_WAKEUP_LIMITED','WORK_DEADLINE_EXCEEDED','WORK_NOT_OPEN')
            update(store, row['event_id'], 'LIMITED' if permanent else row['state'], last_error=code)
            outcomes.append({'item':f"{row['repo']}#{row['number']}", 'state':'RETRY_REQUIRED', 'error_code':code,
                             'retry_after':getattr(error, 'retry_after', None)})
            if isinstance(error, triage.RemoteError) and error.status in (429,503):
                break
    return outcomes
