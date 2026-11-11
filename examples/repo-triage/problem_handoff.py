"""Durable bounded outbox from real PR-review failures to the platform Router."""
import json
import re
import time
import triage


def initialize(store):
    with store.db:store.db.execute('''CREATE TABLE IF NOT EXISTS problem_handoffs(
        event_key TEXT PRIMARY KEY,event_id INTEGER NOT NULL,body TEXT NOT NULL,
        state TEXT NOT NULL,incident_id TEXT,attempts INTEGER NOT NULL DEFAULT 0,
        retry_at REAL NOT NULL DEFAULT 0,error_code TEXT)''')


def record(store,event_id,body):
    initialize(store)
    if store.db.execute("SELECT COUNT(*) FROM problem_handoffs").fetchone()[0]>=10000:return
    with store.db:store.db.execute("INSERT OR IGNORE INTO problem_handoffs(event_key,event_id,body,state) VALUES(?,?,?,'PENDING')",(body['event_key'],event_id,triage.encoded(body)))


def observe_ci(processor,row,ci):
    """Only invoked while reviewing a PR; no independent GitHub polling job."""
    for check in ci.get('failed_checks',[]):
        run=check.get('run_id');attempt=check.get('run_attempt')
        if type(run) is not int or run<1 or type(attempt) is not int or attempt<1:continue
        repo=row['repo'];key='ci.'+triage.digest([repo,run,attempt])
        # GitHub check metadata only. Do not ingest raw logs containing credentials.
        evidence={'repository':repo,'run_id':run,'run_attempt':attempt,'head_sha':check.get('head_sha'),
            'failed_check':check.get('name'),'conclusion':check.get('conclusion'),'source':'GITHUB_CHECK_METADATA','logs_collected':False}
        record(processor.store,row['id'],{'event_key':key,'task_type':'ci.failure','code':'CI_FAILED',
            'evidence_ref':f'https://github.com/{repo}/actions/runs/{run}/attempts/{attempt}','evidence':triage.encoded(evidence)})


def observe_error(processor,row,code):
    if not isinstance(code,str) or not re.fullmatch('[A-Z][A-Z0-9_]{0,63}',code):return
    if code in {'WAITING_CAPACITY','INTAKE_BACKPRESSURE','QUEUE_LIMITED','RATE_LIMITED','REQUEST_LIMITED'}:return
    record(processor.store,row['id'],{'event_key':'adapter.'+triage.digest([row['event_key'],code]),'task_type':'service.failure','code':code,
        'evidence_ref':'/reviews/','evidence':triage.encoded({'event_id':row['id'],'repository':row['repo'],'number':row['number'],'source':'ADAPTER_DIAGNOSTIC_CODE','code':code})})


def observe_recovery(processor,row,ci):
    if ci.get('passed') is not True or ci.get('complete') is not True:return
    initialize(processor.store)
    for prior in processor.store.db.execute("SELECT h.*,e.payload FROM problem_handoffs h JOIN events e ON e.id=h.event_id WHERE e.repo=? AND e.number=? AND h.state='DELIVERED'",(row['repo'],row['number'])).fetchall():
        body=json.loads(prior['body'])
        if body['task_type']!='ci.failure':continue
        before=json.loads(prior['payload']);current=json.loads(row['payload'])
        if before.get('head_sha')!=current.get('head_sha'):continue
        # The source adapter has just observed complete passing CI on the same head.
        # Keep the original incident/run reference, never promote an LLM verdict.
        with processor.store.db:processor.store.db.execute("UPDATE problem_handoffs SET state='VERIFY_PENDING',retry_at=0,attempts=0 WHERE event_key=?",(prior['event_key'],))


def flush(processor):
    initialize(processor.store)
    for row in processor.store.db.execute("SELECT * FROM problem_handoffs WHERE state IN ('PENDING','VERIFY_PENDING') AND retry_at<=? ORDER BY retry_at,event_key LIMIT 4",(time.time(),)).fetchall():
        try:
            if row['state']=='VERIFY_PENDING':
                processor.api.request('POST','/api/v3/incidents/'+row['incident_id']+'/recovered',{'evidence_ref':json.loads(row['body'])['evidence_ref']},row['event_key']+'.recovered')
                with processor.store.db:processor.store.db.execute("UPDATE problem_handoffs SET state='RESOLVED',error_code=NULL WHERE event_key=?",(row['event_key'],))
                continue
            result=processor.api.request('POST','/api/v3/incidents',json.loads(row['body']),row['event_key'])
            id=result.get('incident_id')
            if not isinstance(id,str):raise triage.AdapterError('INCIDENT_RECEIPT_INVALID')
            with processor.store.db:processor.store.db.execute("UPDATE problem_handoffs SET state='DELIVERED',incident_id=?,error_code=NULL WHERE event_key=?",(id,row['event_key']))
        except (triage.RemoteError,triage.AdapterError) as error:
            attempts=row['attempts']+1;blocked=attempts>=5 or isinstance(error,triage.RemoteError) and error.status in (400,401,403,404)
            with processor.store.db:processor.store.db.execute('UPDATE problem_handoffs SET state=?,attempts=?,retry_at=?,error_code=? WHERE event_key=?',('BLOCKED' if blocked else row['state'],attempts,time.time()+min(1800,30*2**attempts),error.code,row['event_key']))
