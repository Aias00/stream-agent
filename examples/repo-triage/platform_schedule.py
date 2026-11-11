"""Business executor for centrally owned schedules. No local scheduling fallback."""
import threading
import time
import uuid
import triage

TRANSIENT_HTTP={429,502,503,504}
def request(api,path,body,deadline=None,stop=None,clock=time.monotonic):
    for attempt in range(5):
        if stop is not None and stop.is_set():raise triage.AdapterError('SCHEDULE_EXECUTOR_STOPPED')
        if deadline is not None and clock()+getattr(api,'timeout',10)+1>=deadline():
            raise triage.AdapterError('SCHEDULE_LEASE_LOST')
        started=clock()
        try:
            value=api.request('POST',path,body)
            return {**value,'_observed_start':started}
        except (triage.AdapterError,triage.RemoteError) as error:
            retry=isinstance(error,triage.AdapterError) and error.code=='REMOTE_TRANSPORT_FAILED' or isinstance(error,triage.RemoteError) and error.status in TRANSIENT_HTTP
            if not retry or attempt==4:raise
            delay=min(attempt+1,3)
            if isinstance(error,triage.RemoteError):delay=max(delay,error.retry_after or 0)
            if deadline is not None and clock()+delay+getattr(api,'timeout',10)+1>=deadline():raise triage.AdapterError('SCHEDULE_LEASE_LOST') from None
            if stop is not None:
                if stop.wait(delay):raise triage.AdapterError('SCHEDULE_EXECUTOR_STOPPED') from None
            else:time.sleep(delay)

def lease_deadline(receipt):
    remaining=receipt.get('lease_remaining_ms')
    if type(remaining) is not int or not 0<remaining<=90000:
        # Compatibility with an older server; new servers return remaining duration to avoid wall-clock skew.
        until=receipt.get('lease_until')
        if type(until) is not int:raise triage.AdapterError('SCHEDULE_RECEIPT_INVALID')
        remaining=min(90000,until-int(time.time()*1000))
    if remaining<=5000:raise triage.AdapterError('SCHEDULE_LEASE_LOST')
    return receipt['_observed_start']+remaining/1000-5

def tick(api,jobs,stop,timeout,runner,log=print):
    commands={job:command for job,_,command in jobs}
    receipt=request(api,'/api/v1/schedules/claim',{'jobs':list(commands),'claim_token':str(uuid.uuid4())},stop=stop)
    if receipt.get('empty') is True:
        stop.wait(5)
        return 0
    job=receipt.get('job_key');run=receipt.get('run_id');lease=receipt.get('lease_token')
    if job not in commands or not isinstance(run,str) or not triage.re.fullmatch(r'[a-f0-9-]{36}',run) or not isinstance(lease,str):
        raise triage.AdapterError('SCHEDULE_RECEIPT_INVALID')
    safe_until=[lease_deadline(receipt)]
    path='/api/v1/schedules/runs/'+run
    done=threading.Event();cancelled=threading.Event();lost=[]
    def lose():
        if not lost:lost.append(True)
        cancelled.set()
    def renew():
        while not done.wait(20):
            if stop.is_set():cancelled.set();return
            try:
                value=request(api,path+'/heartbeat',{'lease_token':lease},deadline=lambda:safe_until[0],stop=done)
                safe_until[0]=lease_deadline(value)
            except Exception:
                if not done.is_set():lose()
                return
    def watch():
        while not done.wait(.25):
            if stop.is_set():cancelled.set();return
            if time.monotonic()>=safe_until[0]:lose();return
    threads=[threading.Thread(target=f,daemon=True) for f in (renew,watch)]
    for t in threads:t.start()
    try:
        try:result=runner(commands[job],cancelled,timeout)
        except OSError:result={'ok':False,'code':'CHILD_START_FAILED'}
        if lost:
            log(triage.encoded({'job':job,'run_id':run,'outcome':'SCHEDULE_LEASE_LOST'}),flush=True)
            return 2
        if result.get('code') in ('STOPPED','JOB_TIMEOUT'):
            log(triage.encoded({'job':job,'run_id':run,'outcome':'OUTCOME_UNCERTAIN'}),flush=True)
            return 2
        code=result.get('code','OK')
        request(api,path+'/complete',{'lease_token':lease,'success':result['ok'],'code':code},deadline=lambda:safe_until[0],stop=stop)
        log(triage.encoded({'job':job,'run_id':run,'outcome':code,'counts':result.get('counts',{})}),flush=True)
        return 0 if result['ok'] else 2
    finally:
        done.set()
        for t in threads:t.join(timeout=2)
