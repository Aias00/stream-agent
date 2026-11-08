import hashlib
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import batched_review as batch
import dispatch_admission
import recovery
import triage
from test_batched_review import Api,plan,result


class DispatchTest(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory();self.path=Path(self.temp.name)/'db';self.store=triage.Store(self.path)
        self.store.enqueue({'repository':'example/project','number':1,'kind':'PR','state':'open','head_sha':'a'*40,'title':'review'})
        with self.store.db:self.store.db.execute("UPDATE items SET work_id='work'")
        batch.initialize(self.store);self.api=Api();self.processor=triage.Processor(self.store,self.api,version='8')
        self.row=self.store.db.execute('SELECT e.*,i.work_id FROM events e JOIN items i USING(repo,number)').fetchone()

    def tearDown(self):self.store.close();self.temp.cleanup()

    def freeze(self):
        raw=plan(2,1);text=triage.encoded(raw)
        with self.store.db:
            self.store.db.execute('INSERT INTO review_plans VALUES(?,?,?)',(1,text,hashlib.sha256(text.encode()).hexdigest()))
            for i in range(2):
                self.store.db.execute("INSERT INTO review_nodes(event_id,node,level,document,state,task_id) VALUES(?,?,0,?,'RUNNING',?)",(1,f'part-{i}',triage.encoded(raw),f'task-{i}'))
        return raw

    def test_expired_child_retries_but_explicit_cancel_does_not(self):
        raw=self.freeze()
        self.api.request=lambda method,path,*_:({'status':'EXPIRED','error':'TASK_DEADLINE_EXCEEDED'} if path.endswith('task-0') else {'status':'CANCELLED','error':None})
        with patch('recovery.time.time',return_value=1000):batch.reconcile(self.processor,self.row,raw)
        rows=self.store.db.execute('SELECT * FROM review_nodes ORDER BY node').fetchall()
        self.assertEqual(('PENDING','TASK_DEADLINE_EXCEEDED',1),(rows[0]['state'],rows[0]['failure_code'],rows[0]['retry']))
        self.assertGreater(rows[0]['retry_at'],1000)
        self.assertEqual('RECOVERY_BLOCKED',rows[1]['state']);self.assertEqual(0,self.api.calls)

    def test_blocked_sibling_does_not_prevent_harvesting_or_restart_frozen_plan(self):
        self.freeze()
        with self.store.db:
            self.store.db.execute("UPDATE events SET state='RECOVERY_BLOCKED'")
            self.store.db.execute("UPDATE review_nodes SET state='RECOVERY_BLOCKED',failure_code='MODEL_AUTH_REJECTED' WHERE node='part-0'")
        original=self.api.request
        def request(method,path,*args):
            if path==triage.ROOT+'/work':return {'status':'OPEN','stage':'BLOCKED'}
            if path.endswith('task-0'):return {'status':'FAILED','error':'MODEL_AUTH_REJECTED'}
            if path.endswith('task-1/result'):return {'validation':'VALIDATED','data':result()}
            if path.endswith('task-1'):return {'status':'COMPLETED'}
            return original(method,path,*args)
        self.api.request=request
        with patch('recovery.publish'):dispatch_admission.reconcile_blocked(self.processor)
        row=self.store.db.execute("SELECT * FROM review_nodes WHERE node='part-1'").fetchone()
        self.assertEqual('DONE',row['state']);self.assertEqual(0,self.api.calls)
        self.assertEqual('RECOVERY_BLOCKED',self.store.db.execute('SELECT state FROM events').fetchone()[0])

    def test_global_slots_include_ambiguous_posts_and_resume_replays(self):
        with patch.dict(os.environ,{'REPO_TRIAGE_MAX_INFLIGHT':'2'}):admission=dispatch_admission.Admission(self.processor)
        admission.reserve('unknown-post');admission.accepted('running','task-live',1)
        self.assertFalse(admission.available('new'));self.assertTrue(admission.available('unknown-post'))
        admission.accepted('unknown-post','task-live',1)
        self.assertTrue(admission.available('new'),'Aliases of one accepted task consume one slot')
        with self.store.db:self.store.db.execute("INSERT INTO operations VALUES('unknown','fingerprint','/api/v1/tasks','{}',NULL)")
        with patch.dict(os.environ,{'REPO_TRIAGE_MAX_INFLIGHT':'1'}):restarted=dispatch_admission.Admission(self.processor)
        self.assertFalse(restarted.available('new'));self.assertTrue(restarted.available('unknown'))

    def test_dispatch_cursor_rotates_after_restart(self):
        with patch.dict(os.environ,{'REPO_TRIAGE_MAX_INFLIGHT':'2'}):admission=dispatch_admission.Admission(self.processor)
        admission.accepted('accepted','task',1)
        self.assertEqual([2,3,1],[r['id'] for r in admission.ordered([{'id':1},{'id':2},{'id':3}])])

    def test_waiting_input_without_execute_intent_does_not_consume_a_slot(self):
        with self.store.db:self.store.db.execute("UPDATE events SET state='DISPATCHING',input_id='ready'")
        with patch.dict(os.environ,{'REPO_TRIAGE_MAX_INFLIGHT':'1'}):admission=dispatch_admission.Admission(self.processor)
        self.assertTrue(admission.available('new'))

    def test_committed_receipt_releases_unknown_reservation_after_crash(self):
        with patch.dict(os.environ,{'REPO_TRIAGE_MAX_INFLIGHT':'1'}):admission=dispatch_admission.Admission(self.processor)
        admission.reserve('crashed')
        with self.store.db:self.store.db.execute("INSERT INTO operations VALUES('crashed','fingerprint','/api/v1/tasks','{}','{\"id\":\"completed\"}')")
        with patch.dict(os.environ,{'REPO_TRIAGE_MAX_INFLIGHT':'1'}),patch.object(self.api,'request',return_value={'status':'COMPLETED'}):
            restarted=dispatch_admission.Admission(self.processor)
        self.assertTrue(restarted.available('new'))
        self.assertEqual('completed',self.store.db.execute("SELECT task_id FROM review_dispatch_intents WHERE op_key='crashed'").fetchone()[0])

    def test_old_blocked_event_harvests_without_restarting_superseded_work(self):
        self.freeze()
        with self.store.db:self.store.db.execute("UPDATE events SET state='RECOVERY_BLOCKED'")
        self.store.reanalyze('example/project',1,'newer','new review')
        def request(method,path,*args):
            if path==triage.ROOT+'/work':return {'status':'OPEN','stage':'BLOCKED'}
            return {'status':'EXPIRED','error':'TASK_DEADLINE_EXCEEDED'}
        self.api.request=request;dispatch_admission.reconcile_blocked(self.processor)
        self.assertEqual({'RECOVERY_BLOCKED'},{r[0] for r in self.store.db.execute('SELECT state FROM review_nodes')})
        self.assertEqual(0,self.api.calls)

    def test_root_expiry_uses_bounded_recovery_and_old_block_is_reclassified(self):
        with self.store.db:self.store.db.execute("UPDATE events SET task_id='expired',input_id='input',attempt_id='attempt'")
        row=self.store.db.execute('SELECT e.*,i.work_id FROM events e JOIN items i USING(repo,number)').fetchone();recovery.initialize(self.store)
        with self.store.db:self.store.db.execute("INSERT INTO event_recovery VALUES(1,'BLOCKED','TASK_DEADLINE_EXCEEDED',0,0,'expired')")
        with patch('recovery.publish'),patch('recovery.time.time',return_value=1000):
            outcome=recovery.root(self.processor,row,{'status':'EXPIRED','error':'TASK_DEADLINE_EXCEEDED'})
        self.assertEqual('RECOVERING',outcome['state'])
        saved=self.store.db.execute('SELECT * FROM event_recovery').fetchone()
        self.assertEqual('TASK_DEADLINE_EXCEEDED',saved['error_code']);self.assertGreater(saved['retry_at'],1000)


    def test_blocked_v2_failure_is_closed_before_new_event_and_internal_block_is_removed(self):
        self.freeze()
        with self.store.db:
            self.store.db.execute('DELETE FROM review_nodes')
            self.store.db.execute("UPDATE events SET state='RECOVERY_BLOCKED',task_id='root',attempt_id='attempt',input_id='input'")
            self.store.db.execute("INSERT INTO event_processing VALUES(1,1,NULL,'TASK_NOT_FOUND')")
        import integration
        integration.remember_protocol(self.store,'root',2)
        snapshot=__import__('json').loads(self.row['payload'])|{'head_sha':'c'*40}
        self.store.enqueue(snapshot);new=self.store.db.execute('SELECT MAX(id) FROM events').fetchone()[0]
        self.store.db.execute("INSERT INTO event_processing VALUES(?,8,NULL,'WORK_REPORT_REQUIRED')",(new,))
        calls=[]
        def request(method,path,*args):
            calls.append(path)
            if path==triage.ROOT+'/work':return {'status':'OPEN','stage':'BLOCKED','revision':7,'executions':[{'task_id':'root'}]}
            if path=='/api/v2/tasks/root':return {'status':'FAILED','error':'MODEL_UPSTREAM_ERROR'}
            if path.endswith('/reports'):return {'report_id':'report'}
            raise AssertionError(path)
        self.api.request=request
        outcome=dispatch_admission.reconcile_blocked(self.processor)
        self.assertEqual('FAILED',outcome[0]['state']);self.assertIn('/api/v2/tasks/root',calls);self.assertNotIn('/api/v1/tasks/root',calls)
        self.assertEqual(0,self.store.db.execute('SELECT COUNT(*) FROM event_processing').fetchone()[0])
        self.assertEqual('FAILED',self.store.db.execute('SELECT state FROM events WHERE id=1').fetchone()[0])


if __name__=='__main__':unittest.main()
