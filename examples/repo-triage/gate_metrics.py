"""Bounded, read-only dispatch health snapshots for the business metrics socket."""
import contextlib
from http.server import BaseHTTPRequestHandler
from pathlib import Path
import sqlite3
import threading
import time

import backpressure
import dispatch_admission
import triage


STATES=('PENDING','DISPATCHING','RUNNING','RECOVERING','RECOVERY_BLOCKED','WAITING','FAILED','DONE','SUPERSEDED')
GAUGES={
    'dispatch_paused':'Whether the durable dispatch gate is paused.',
    'reservations_null':'Dispatch reservations without a known task.',
    'reservations_null_oldest_seconds':'Age of the oldest unresolved reservation.',
    'inflight':'Distinct accepted reservation tasks live in local event or review node state.',
    'report_dependency_blocked':'Active events with processing code REPORT_DEPENDENCY_BLOCKED.',
    'quarantined':'Active events (PENDING, DISPATCHING, RUNNING, RECOVERING, RECOVERY_BLOCKED) with no retry time; excludes terminal history.',
    'quarantined_oldest_seconds':'Age since enqueue of the oldest active quarantined event; zero when none.',
    'shadowed_events':'Selectable nonterminal events blocked by the selected quarantined event for the same item; excludes the blocker itself.',
    'oldest_pending_seconds':'Age since enqueue of the oldest actionable PENDING event, excluding human waits and quarantine.',
    'intake_paused':'Whether the durable intake gate is paused.',
    'metrics_scrape_timestamp_seconds':'Unix time of the last successful database snapshot.',
    'metrics_stale':'Whether this scrape could not refresh the database snapshot.',
}


class Snapshot:
    def __init__(self,database,clock=time.time):
        self.database=Path(database).expanduser().absolute()
        self.clock=clock
        self.lock=threading.Lock()
        self.last={name:0 for name in GAUGES}
        self.last['events']={state:0 for state in (*STATES,'other')}

    def read(self):
        now=self.clock()
        values={name:0 for name in GAUGES}
        values['events']={state:0 for state in (*STATES,'other')}
        # Never use Store/Control: their constructors initialize and reconcile.
        with contextlib.closing(sqlite3.connect(self.database.as_uri()+'?mode=ro',uri=True,timeout=0.1)) as db:
            deadline=time.monotonic()+0.25
            db.set_progress_handler(lambda:time.monotonic()>deadline,1000)
            db.execute('PRAGMA query_only=ON')
            db.execute('BEGIN')
            tables={r[0] for r in db.execute("SELECT name FROM sqlite_master WHERE type='table' AND name IN ('review_dispatch_intents','review_nodes')")}
            state=backpressure.read_state(db)
            values['dispatch_paused']=int(bool(state.get('dispatch_paused',False)))
            values['intake_paused']=int(bool(state.get('intake_paused',False)))
            if 'review_dispatch_intents' in tables:
                values['reservations_null'],values['reservations_null_oldest_seconds']=dispatch_admission.null_reservations(db,now)
                values['inflight']=dispatch_admission.local_inflight(db,'review_nodes' in tables)
            # Group by a fixed CASE expression, never by arbitrary source labels.
            marks=','.join('?' for _ in STATES)
            for state,count in db.execute("SELECT CASE WHEN state IN ("+marks+") THEN state ELSE 'other' END,COUNT(*) FROM events GROUP BY 1",STATES):
                values['events'][state]=count
            values['oldest_pending_seconds']=backpressure.oldest_pending_seconds(db,now)
            blocked,quarantined,oldest,shadowed=db.execute("""WITH candidates AS (
                SELECT id,repo,number,ROW_NUMBER() OVER (PARTITION BY repo,number ORDER BY (input_id IS NULL),id) AS position
                FROM events WHERE """+triage.SELECTABLE_EVENT_PREDICATE+""")
                SELECT COALESCE(SUM(p.code='REPORT_DEPENDENCY_BLOCKED'),0),
                COALESCE(SUM(p.retry_at IS NULL),0),MIN(CASE WHEN p.retry_at IS NULL THEN e.enqueued_at END),
                (SELECT COUNT(*) FROM candidates shadow JOIN candidates selected USING(repo,number)
                    JOIN event_processing p ON p.event_id=selected.id
                    WHERE shadow.position>1 AND selected.position=1 AND p.retry_at IS NULL)
                FROM event_processing p JOIN events e ON e.id=p.event_id
                WHERE e.state IN ('PENDING','DISPATCHING','RUNNING','RECOVERING','RECOVERY_BLOCKED')""").fetchone()
            values['report_dependency_blocked']=blocked
            values['quarantined']=quarantined
            values['quarantined_oldest_seconds']=max(0,int(now-oldest)) if oldest is not None else 0
            values['shadowed_events']=shadowed
        values['metrics_scrape_timestamp_seconds']=now
        return values

    def render(self):
        with self.lock:
            stale=0
            try:self.last=self.read()
            except (sqlite3.Error,OSError,ValueError,TypeError,AttributeError):stale=1
            values=self.last|{'metrics_stale':stale}
            lines=[]
            for name,help_text in GAUGES.items():
                metric='repo_triage_'+name
                lines.extend(('# HELP '+metric+' '+help_text,'# TYPE '+metric+' gauge',metric+' '+str(values[name])))
            lines.extend(('# HELP repo_triage_events Events by local state.','# TYPE repo_triage_events gauge'))
            lines.extend('repo_triage_events{state="'+state+'"} '+str(values['events'][state]) for state in (*STATES,'other'))
            return ('\n'.join(lines)+'\n').encode()


def handler(snapshot):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self,*args):pass

        def setup(self):
            super().setup()
            self.connection.settimeout(2)

        def reply(self,status,body=b''):
            self.send_response(status)
            self.send_header('Content-Length',str(len(body)))
            self.send_header('Content-Type','text/plain; version=0.0.4; charset=utf-8')
            self.send_header('Cache-Control','no-store')
            self.send_header('Connection','close')
            self.end_headers()
            self.close_connection=True
            if body:self.wfile.write(body)

        def reject(self):self.reply(404)

        def do_GET(self):
            # Reject bodies without reading them, and close to prevent pipelining.
            if self.path!='/metrics' or self.requestline.split()[1]!='/metrics' or self.headers.get_all('Content-Length',[]) not in ([],['0']) or self.headers.get('Transfer-Encoding') is not None:
                return self.reject()
            self.reply(200,snapshot.render())

        def __getattr__(self,name):
            if name.startswith('do_'):return self.reject
            raise AttributeError(name)

    return Handler
