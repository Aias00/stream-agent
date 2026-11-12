import contextlib
import http.client
from pathlib import Path
import sqlite3
import sys
import tempfile
import time
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import backpressure
import batched_review
import dispatch_admission
import gate_metrics
import triage
import web
from test_web import fixture


NOW=20000


def samples(body):
    return {key:float(value) for key,value in (line.split() for line in body.decode().splitlines() if not line.startswith('#'))}


def request(port,path='/metrics',method='GET',headers=None):
    with contextlib.closing(http.client.HTTPConnection('127.0.0.1',port,timeout=2)) as client:
        client.putrequest(method,path)
        for name,value in (headers or {}).items():client.putheader(name,value)
        client.endheaders()  # Deliberately never send a request body.
        response=client.getresponse()
        return response.status,response.read(),dict(response.getheaders())


class MetricsTest(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory()
        self.database=Path(self.temp.name)/'inbox.sqlite'
        self.store=triage.Store(self.database)
        for number,state in enumerate((*(state for state in gate_metrics.STATES if state!='SUPERSEDED'),'PENDING','SUPERSEDED','MERGED','UNRECOGNIZED'),1):
            with patch('triage.time.time',return_value=NOW-3000-number):
                self.store.enqueue({'repository':'private/project','kind':'PR','number':number,'state':'open','title':'fixture'})
            self.store.update(number,state=state)
        batched_review.initialize(self.store)
        dispatch_admission.Admission(SimpleNamespace(store=self.store))
        backpressure.Control(self.store).save({'dispatch_paused':True,'intake_paused':True})
        with self.store.db:
            for event_id in (2,3,4,5,6,7,8):
                task='event-'+str(event_id)
                self.store.db.execute('UPDATE events SET task_id=?,input_id=? WHERE id=?',(task,'input',event_id))
                self.store.db.execute('INSERT INTO review_dispatch_intents(op_key,task_id,reserved_at) VALUES(?,?,?)',('intent-'+task,task,NOW-100))
            self.store.db.executemany('INSERT INTO review_dispatch_intents(op_key,task_id,reserved_at) VALUES(?,?,?)',[
                ('leaked',None,NOW-2000),('fresh',None,NOW-100),
                ('node','node-live',NOW-100),('alias','event-3',NOW-100),
                ('finished-node','node-done',NOW-100),('no-input','unaccepted',NOW-100)])
            self.store.db.execute("UPDATE events SET task_id='unaccepted' WHERE id=9")
            self.store.db.executemany('INSERT INTO review_nodes(event_id,node,level,document,task_id,state) VALUES(?,?,0,?,?,?)',[
                (5,'sibling','{}','node-live','RUNNING'),(5,'done','{}','node-done','DONE'),
                (5,'no-reservation','{}','unreserved','RUNNING')])
            self.store.db.executemany('INSERT INTO event_processing VALUES(?,1,?,?)',[
                (5,None,'REPORT_DEPENDENCY_BLOCKED'),(6,NOW+100,'REPORT_DEPENDENCY_BLOCKED'),(7,None,'INVALID_RESULT')])
        self.snapshot=gate_metrics.Snapshot(self.database,clock=lambda:NOW)

    def tearDown(self):
        if self.store:self.store.close()
        self.temp.cleanup()

    def test_exact_snapshot_and_fixed_state_labels_are_read_only(self):
        expected={
            'repo_triage_dispatch_paused':1,'repo_triage_intake_paused':1,
            'repo_triage_reservations_null':2,'repo_triage_reservations_null_oldest_seconds':2000,
            'repo_triage_inflight':4,'repo_triage_report_dependency_blocked':1,
            'repo_triage_quarantined':1,'repo_triage_quarantined_oldest_seconds':3005,
            'repo_triage_shadowed_events':0,'repo_triage_oldest_pending_seconds':3009,
            'repo_triage_metrics_scrape_timestamp_seconds':NOW,'repo_triage_metrics_stale':0,
        }
        expected.update({'repo_triage_events{state="'+state+'"}':2 if state=='PENDING' else 1 for state in gate_metrics.STATES})
        expected['repo_triage_events{state="other"}']=2
        before=self.database.read_bytes()
        body=self.snapshot.render()
        self.assertEqual(expected,samples(body))
        self.assertEqual(before,self.database.read_bytes())
        self.assertNotIn(b'private/project',body)
        self.assertEqual(len(gate_metrics.GAUGES)+1,body.count(b'# TYPE '))

    def test_gate_changes_and_empty_reservations_refresh_each_scrape(self):
        self.snapshot.render()
        backpressure.Control(self.store).save({'dispatch_paused':False})
        with self.store.db:
            self.store.db.execute('DELETE FROM review_dispatch_intents')
            self.store.db.execute("UPDATE events SET state='DONE'")
            self.store.db.execute('DELETE FROM event_processing')
        values=samples(self.snapshot.render())
        for name in ('dispatch_paused','intake_paused','reservations_null','reservations_null_oldest_seconds','inflight','oldest_pending_seconds','report_dependency_blocked','quarantined','quarantined_oldest_seconds','shadowed_events','metrics_stale'):
            self.assertEqual(0,values['repo_triage_'+name],name)
        self.assertEqual(12,values['repo_triage_events{state="DONE"}'])

    def test_pending_age_excludes_human_waits_and_quarantine_but_includes_timed_retries(self):
        with self.store.db:
            self.store.db.execute('UPDATE events SET enqueued_at=? WHERE id=1',(NOW-9000,))
            self.store.db.execute('UPDATE events SET enqueued_at=? WHERE id=9',(NOW-100,))
        self.store.diagnose(1,'WAITING_INPUT')
        self.assertEqual(100,samples(self.snapshot.render())['repo_triage_oldest_pending_seconds'])
        with self.store.db:
            self.store.db.execute('DELETE FROM event_diagnostics WHERE event_id=1')
            self.store.db.execute("INSERT INTO event_processing VALUES(1,1,NULL,'REPORT_DEPENDENCY_BLOCKED')")
        self.assertEqual(100,samples(self.snapshot.render())['repo_triage_oldest_pending_seconds'])
        with self.store.db:self.store.db.execute('UPDATE event_processing SET retry_at=? WHERE event_id=1',(NOW+100,))
        self.assertEqual(9000,samples(self.snapshot.render())['repo_triage_oldest_pending_seconds'])

    def test_only_human_waits_and_permanent_blocks_have_zero_pending_age(self):
        self.store.diagnose(1,'WAITING_INPUT')
        with self.store.db:self.store.db.execute("INSERT INTO event_processing VALUES(9,1,NULL,'INVALID_LOCAL_STATE')")
        values=samples(self.snapshot.render())
        self.assertEqual(0,values['repo_triage_oldest_pending_seconds'])
        self.assertEqual(2,values['repo_triage_events{state="PENDING"}'])
        self.assertEqual(1,values['repo_triage_events{state="WAITING"}'])
        self.assertEqual(1,values['repo_triage_events{state="RECOVERY_BLOCKED"}'])
        self.assertEqual(2,values['repo_triage_quarantined'])
        self.assertEqual(0,values['repo_triage_metrics_stale'])

    def test_locked_database_uses_last_good_snapshot_then_recovers(self):
        good=samples(self.snapshot.render())
        self.snapshot.clock=lambda:NOW+100
        self.store.db.execute('BEGIN EXCLUSIVE')
        try:
            start=time.monotonic()
            with patch('web.gate_metrics.Snapshot',return_value=self.snapshot),web.metrics_listener(self.database,'127.0.0.1',0) as server:
                status,body,_=request(server.server_port)
                self.assertEqual(200,status)
            self.assertLess(time.monotonic()-start,1.5)
            self.assertEqual(good|{'repo_triage_metrics_stale':1},samples(body))
        finally:self.store.db.rollback()
        refreshed=samples(self.snapshot.render())
        self.assertEqual(0,refreshed['repo_triage_metrics_stale'])
        self.assertEqual(NOW+100,refreshed['repo_triage_metrics_scrape_timestamp_seconds'])

    def test_quarantine_metrics_exclude_retired_evidence_and_age_starts_at_enqueue(self):
        with self.store.db:
            self.store.db.execute('DELETE FROM event_processing')
            self.store.db.execute("UPDATE events SET state='SUPERSEDED',enqueued_at=0")
            self.store.db.executemany('INSERT INTO event_processing VALUES(?,8,NULL,?)',[(1,'OLD_FAILURE'),(2,'REPORT_DEPENDENCY_BLOCKED')])
            self.store.db.execute("UPDATE events SET state='DONE' WHERE id=2")
        self.store.diagnose(1,'OLD_FAILURE');self.store.diagnose(2,'REPORT_DEPENDENCY_BLOCKED')
        values=samples(self.snapshot.render())
        for name in ('quarantined','quarantined_oldest_seconds','shadowed_events','report_dependency_blocked'):
            self.assertEqual(0,values['repo_triage_'+name])
        self.store.update(1,state='PENDING')
        values=samples(self.snapshot.render())
        self.assertEqual(1,values['repo_triage_quarantined'])
        self.assertEqual(NOW,values['repo_triage_quarantined_oldest_seconds'])
        self.assertEqual(2,self.store.db.execute('SELECT COUNT(*) FROM event_processing').fetchone()[0])
        body=self.snapshot.render().decode()
        self.assertIn('excludes terminal history',body)
        self.assertIn('Age since enqueue',body)

    def test_shadow_count_uses_input_priority_and_excludes_nonselectable_states(self):
        self.store.enqueue({'repository':'private/project','kind':'PR','number':1,'state':'open','title':'new'},'newer')
        with self.store.db:
            # The newer operator input wins over an older GitHub event without input.
            self.store.db.execute("UPDATE events SET source='OPERATOR',input_id='explicit' WHERE event_key='newer'")
            event=self.store.db.execute("SELECT id FROM events WHERE event_key='newer'").fetchone()[0]
            self.store.db.execute("INSERT INTO event_processing VALUES(?,1,NULL,'REVIEW_HEAD_CHANGED')",(event,))
        self.assertEqual(1,samples(self.snapshot.render())['repo_triage_shadowed_events'])
        self.store.update(1,state='WAITING')
        self.assertEqual(0,samples(self.snapshot.render())['repo_triage_shadowed_events'])
        self.store.update(1,state='PENDING')
        with self.store.db:self.store.db.execute('UPDATE event_processing SET retry_at=? WHERE event_id=?',(NOW+60,event))
        self.assertEqual(0,samples(self.snapshot.render())['repo_triage_shadowed_events'])

    def test_initial_read_failure_is_stale_and_does_not_create_database(self):
        missing=Path(self.temp.name)/'missing.sqlite'
        values=samples(gate_metrics.Snapshot(missing).render())
        self.assertEqual(1,values['repo_triage_metrics_stale'])
        self.assertEqual(0,values['repo_triage_metrics_scrape_timestamp_seconds'])
        self.assertFalse(missing.exists())

    def test_read_connection_enforces_query_only_and_bounded_query_set(self):
        connect=sqlite3.connect
        statements=[]
        def readonly(*args,**kwargs):
            self.assertTrue(args[0].endswith('?mode=ro'))
            self.assertTrue(kwargs['uri'])
            self.assertLessEqual(kwargs['timeout'],0.1)
            db=connect(*args,**kwargs)
            db.set_trace_callback(statements.append)
            return db
        with patch('gate_metrics.sqlite3.connect',side_effect=readonly):self.snapshot.render()
        self.assertIn('PRAGMA query_only=ON',statements)
        self.assertLessEqual(len(statements),10)
        self.assertFalse(any(sql.lstrip().upper().startswith(('INSERT','UPDATE','DELETE','CREATE','ALTER')) for sql in statements))

    def test_metrics_socket_serves_only_get_metrics_and_ignores_auth(self):
        with web.metrics_listener(self.database,'127.0.0.1',0) as server:
            status,body,headers=request(server.server_port,headers={'Cookie':'repo_triage_session=invalid','Authorization':'invalid'})
            self.assertEqual(200,status)
            self.assertEqual(0,samples(body)['repo_triage_metrics_stale'])
            self.assertIn('version=0.0.4',headers['Content-Type'])
            self.assertNotIn('Set-Cookie',headers)
            for path in ('/','/reviews/','/reviews/api/session','/metrics/','/metrics?x=1','/%6detrics','//metrics'):
                self.assertEqual(404,request(server.server_port,path)[0],path)
            for method in ('HEAD','POST','PUT','DELETE','PATCH','OPTIONS','TRACE','CONNECT','CUSTOM'):
                self.assertEqual(404,request(server.server_port,method=method,headers={'Content-Length':'999999'})[0],method)
            for headers in ({'Content-Length':'1'},{'Content-Length':'invalid'},{'Transfer-Encoding':'chunked'}):
                self.assertEqual(404,request(server.server_port,headers=headers)[0])

    def test_main_review_socket_never_exposes_metrics(self):
        directory=Path(self.temp.name)/'review';directory.mkdir()
        app,server=fixture(directory)
        import threading
        thread=threading.Thread(target=server.serve_forever,daemon=True);thread.start()
        try:
            with web.metrics_listener(app.database,'127.0.0.1',0) as metrics:
                self.assertNotEqual(server.server_port,metrics.server_port)
                self.assertEqual(200,request(metrics.server_port)[0])
                self.assertEqual(200,request(server.server_port,'/reviews/')[0])
                for path in ('/metrics','/reviews/metrics'):
                    self.assertEqual(404,request(server.server_port,path)[0])
        finally:
            server.shutdown();server.server_close();thread.join()

    def test_cli_metrics_disabled_by_default_and_enabled_only_explicitly(self):
        argv=['web.py','--db',str(self.database),'--env-file','fixture','--auth-file','fixture','--origin','http://127.0.0.1']
        with patch.object(sys,'argv',argv),patch('web.triage.load_environment'),patch('web.triage.api_from_env'),patch('web.Application'),patch('web.Server'),patch('web.MetricsServer') as metrics:
            web.main()
            metrics.assert_not_called()
        with patch.object(sys,'argv',argv+['--metrics-host','127.0.0.1','--metrics-port','19083']),patch('web.triage.load_environment'),patch('web.triage.api_from_env'),patch('web.Application'),patch('web.Server'),patch('web.metrics_listener') as listener:
            web.main()
            listener.assert_called_once_with(str(self.database),'127.0.0.1',19083)

    def test_enqueue_timestamp_migration_and_replay_preserve_age(self):
        with self.store.db:self.store.db.execute('ALTER TABLE events DROP COLUMN enqueued_at')
        self.store.close();self.store=None
        with patch('triage.time.time',return_value=NOW-500),contextlib.closing(triage.Store(self.database)) as migrated:
            self.assertEqual({NOW-500},{r[0] for r in migrated.db.execute('SELECT enqueued_at FROM events')})
            event={'repository':'private/project','kind':'ISSUE','number':99,'state':'open','title':'new'}
            self.assertTrue(migrated.enqueue(event,'timestamp-fixture'))
        with patch('triage.time.time',return_value=NOW),contextlib.closing(triage.Store(self.database)) as migrated:
            self.assertFalse(migrated.enqueue(event,'timestamp-fixture'))
            self.assertEqual(NOW-500,migrated.db.execute("SELECT enqueued_at FROM events WHERE event_key='timestamp-fixture'").fetchone()[0])
        self.assertEqual(500,samples(self.snapshot.render())['repo_triage_oldest_pending_seconds'])


if __name__=='__main__':unittest.main()
