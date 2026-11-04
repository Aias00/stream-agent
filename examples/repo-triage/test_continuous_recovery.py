import contextlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import triage
import batched_review as batch
import recovery
from test_batched_review import Api,plan

class ContinuousRecoveryTest(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory();self.path=Path(self.temp.name)/'inbox.sqlite';self.store=triage.Store(self.path)
        self.store.enqueue({'repository':'example/project','number':1,'kind':'PR','state':'open','head_sha':'a'*40,'title':'test','body':''})
        with self.store.db:self.store.db.execute("UPDATE items SET work_id='work'")
        self.row=self.store.db.execute('SELECT e.*,i.kind,i.work_id,i.create_key FROM events e JOIN items i USING(repo,number)').fetchone()
    def tearDown(self):self.store.close();self.temp.cleanup()
    def test_v8_enters_partitions_before_dispatching_final_task(self):
        api=Api()
        def request(method,path,body=None,key=None):
            self.assertEqual(('GET','/api/v1/work-items/work'),(method,path))
            return {'status':'OPEN','stage':'IDLE','attention':[],'revision':1}
        api.request=request;processor=triage.Processor(self.store,api,version='8')
        with patch('batched_review.advance',return_value=None) as advance,patch('recovery.partition_state',return_value=None):
            outcome=processor.one(self.row)
        self.assertEqual('PARTITIONS',outcome['review_phase']);advance.assert_called_once()
    def test_failed_partition_never_becomes_a_business_conclusion(self):
        api=Api();api.failed=True;p=triage.Processor(self.store,api,version='8')
        with patch('reviews.github_from_env',return_value=object()),patch('batched_review.capture',return_value=plan(1,1)),patch('recovery.time.time',side_effect=range(2000000000,2005000000,2000)):
            for _ in range(10):self.assertIsNone(batch.advance(p,self.row))
        node=self.store.db.execute('SELECT * FROM review_nodes').fetchone()
        self.assertEqual('RECOVERY_BLOCKED',node['state']);self.assertIsNone(node['result']);self.assertEqual(5,api.calls)
        self.assertEqual(5,len(triage.event_task_ids(self.store,1)))
    def test_pending_retry_survives_restart_and_does_not_resubmit_early(self):
        api=Api();api.failed=True;p=triage.Processor(self.store,api,version='8')
        with patch('reviews.github_from_env',return_value=object()),patch('batched_review.capture',return_value=plan(1,1)),patch('recovery.time.time',return_value=1000):
            batch.advance(p,self.row);batch.advance(p,self.row)
        self.store.close();self.store=triage.Store(self.path);p=triage.Processor(self.store,api,version='8')
        with patch('recovery.time.time',return_value=1001):batch.advance(p,self.row)
        self.assertEqual(1,api.calls)
        with patch('recovery.time.time',return_value=1061):batch.advance(p,self.row)
        self.assertEqual(2,api.calls)
    def test_resume_is_idempotent_and_only_reopens_failed_partition(self):
        api=Api();p=triage.Processor(self.store,api,version='8');batch.initialize(self.store)
        with self.store.db:
            self.store.db.execute("UPDATE events SET state='RECOVERY_BLOCKED'")
            self.store.db.execute("INSERT INTO review_nodes(event_id,node,level,document,state,task_id,retry,failure_code) VALUES(1,'ok',0,'{}','DONE','successful',0,NULL)")
            self.store.db.execute("INSERT INTO review_nodes(event_id,node,level,document,state,task_id,retry,failure_code) VALUES(1,'bad',0,'{}','RECOVERY_BLOCKED','failed',4,'MODEL_UPSTREAM_ERROR')")
        api.request=lambda *args:{'status':'OPEN','stage':'BLOCKED','revision':1,'attention':[]}
        self.assertFalse(recovery.resume(p,'example/project',1,'repair')['replayed'])
        self.assertTrue(recovery.resume(p,'example/project',1,'repair')['replayed'])
        good=self.store.db.execute("SELECT * FROM review_nodes WHERE node='ok'").fetchone();bad=self.store.db.execute("SELECT * FROM review_nodes WHERE node='bad'").fetchone()
        self.assertEqual('successful',good['task_id']);self.assertEqual('DONE',good['state'])
        self.assertIsNone(bad['task_id']);self.assertEqual(5,bad['retry'])
    def test_immediate_completion_uses_newly_created_work_input_and_attempt_ids(self):
        from test_batched_review import result
        with self.store.db:self.store.db.execute("UPDATE items SET kind='ISSUE',work_id=NULL")
        class Backend:
            def request(inner,method,path,body=None,key=None):
                if method=='GET':
                    if path.endswith('/result'):return {'validation':'VALIDATED','data':result()}
                    if path.endswith('/task'):return {'status':'COMPLETED'}
                    self.assertEqual(triage.ROOT+'/created-work',path)
                    return {'status':'OPEN','stage':'IDLE','revision':1,'attention':[],'recovery':None}
                if path==triage.ROOT:return {'id':'created-work'}
                if path.endswith('/inputs'):return {'input_id':'input'}
                if path.endswith('/execute'):return {'task':{'id':'task'},'attempt_id':'attempt'}
                if path.endswith('/reports'):return {'report_id':'report'}
                raise AssertionError(path)
        row=self.store.db.execute('SELECT e.*,i.kind,i.work_id,i.create_key FROM events e JOIN items i USING(repo,number)').fetchone()
        p=triage.Processor(self.store,Backend(),version='8');self.assertEqual('DONE',p.one(row)['state'])
        saved=self.store.db.execute('SELECT * FROM event_execution_attempts').fetchone()
        self.assertEqual(('task','input','attempt'),(saved['task_id'],saved['input_id'],saved['attempt_id']))
