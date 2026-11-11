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
    def test_reconcile_failed_accepted_task_disallows_retry_and_publication(self):
        with self.store.db:self.store.db.execute("UPDATE events SET state='RUNNING',task_id='accepted',input_id='input',attempt_id='attempt'")
        processor=triage.Processor(self.store,Api(),version='8')
        with patch.object(processor.api,'request',return_value={'status':'FAILED','error':'EXECUTION_FAILED'}) as request,patch('recovery.root',return_value={'state':'RECOVERING'}) as root:
            self.assertEqual([{'state':'RECOVERING'}],recovery.reconcile_terminals(processor))
            self.assertEqual('GET',request.call_args.args[0]);self.assertFalse(root.call_args.kwargs['allow_retry'])
    def test_reconcile_failure_is_isolated(self):
        with self.store.db:self.store.db.execute("UPDATE events SET state='RUNNING',task_id='accepted'")
        processor=triage.Processor(self.store,Api(),version='8')
        with patch.object(processor.api,'request',side_effect=triage.RemoteError(429,'WORK_STORAGE_LIMITED')):
            self.assertEqual('RECONCILIATION_PENDING',recovery.reconcile_terminals(processor)[0]['state'])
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
                if path=='/api/v1/context-resources':return {'resource_id':'issue','revision':1,'sha256':'f'*64}
                if path==triage.ROOT:return {'id':'created-work'}
                if path.endswith('/inputs'):return {'input_id':'input'}
                if path.endswith('/execute'):return {'task':{'id':'task'},'attempt_id':'attempt'}
                if path.endswith('/reports'):return {'report_id':'report'}
                raise AssertionError(path)
        row=self.store.db.execute('SELECT e.*,i.kind,i.work_id,i.create_key FROM events e JOIN items i USING(repo,number)').fetchone()
        p=triage.Processor(self.store,Backend(),version='8');self.assertEqual('DONE',p.one(row)['state'])
        saved=self.store.db.execute('SELECT * FROM event_execution_attempts').fetchone()
        self.assertEqual(('task','input','attempt'),(saved['task_id'],saved['input_id'],saved['attempt_id']))
    def test_operator_recovery_key_is_bounded_and_legacy_pending_receipt_is_reused(self):
        self.store.reanalyze('example/project',1,'again','Review again')
        row=dict(self.store.db.execute('SELECT * FROM events ORDER BY id DESC LIMIT 1').fetchone())|{'work_id':'work'}
        keys=[]
        class API:
            def request(inner,method,path,body=None,key=None):
                if method=='GET':return {'revision':1}
                self.assertLessEqual(len(key),128);keys.append(key);return {'status':'BLOCKED'}
        p=triage.Processor(self.store,API())
        recovery.publish(p,row,'BLOCKED','MODEL_AUTH_REJECTED',0,0)
        recovery.publish(p,row,'BLOCKED','MODEL_AUTH_REJECTED',0,0)
        self.assertEqual(1,len(keys));self.assertEqual(73,len(keys[0]))
        ordinary=dict(self.row);values={'status':'BLOCKED','error_code':'EXECUTION_FAILED','retry_at':0,'attempt_count':0}
        legacy=ordinary['event_key']+'.recovery.'+triage.digest(values)
        body={'expected_revision':1,**values}
        with self.store.db:self.store.db.execute('INSERT INTO operations VALUES(?,?,?,?,NULL)',(legacy,triage.digest(values),triage.ROOT+'/work/recovery',triage.encoded(body)))
        recovery.publish(p,ordinary,'BLOCKED','EXECUTION_FAILED',0,0)
        self.assertEqual(legacy,keys[-1])

    def test_blocked_old_snapshot_does_not_starve_new_event_and_remains_resumable(self):
        batch.initialize(self.store)
        with self.store.db:
            self.store.db.execute("UPDATE events SET state='RECOVERY_BLOCKED'")
            self.store.db.execute("INSERT INTO review_nodes(event_id,node,level,document,state,task_id,retry,failure_code) VALUES(1,'bad',0,'{}','RECOVERY_BLOCKED','failed',4,'MODEL_UPSTREAM_ERROR')")
        self.store.enqueue({'repository':'example/project','number':1,'kind':'PR','state':'open','head_sha':'b'*40,'title':'new code','body':''})
        class API:
            def request(inner,*args):return {'status':'OPEN','stage':'BLOCKED','revision':1,'attention':[]}
        p=triage.Processor(self.store,API(),version='1');selected=[]
        with patch.object(p,'one',side_effect=lambda row:selected.append(row['id']) or {'state':'RUNNING'}):p.process()
        self.assertEqual([2],selected)
        with self.store.db:self.store.db.execute("INSERT INTO event_processing VALUES(1,1,NULL,'INVALID_LOCAL_STATE')")
        value=recovery.resume(p,'example/project',1,'repaired',event_id=1)
        self.assertEqual(1,value['event_id']);self.assertFalse(value['replayed'])
        self.assertIsNone(self.store.db.execute('SELECT 1 FROM event_processing WHERE event_id=1').fetchone())
        self.assertTrue(recovery.resume(p,'example/project',1,'repaired',event_id=1)['replayed'])
        self.assertEqual('PENDING',self.store.db.execute('SELECT state FROM events WHERE id=2').fetchone()['state'])

    def test_default_resume_finds_blocked_event_even_when_a_newer_event_exists(self):
        batch.initialize(self.store)
        with self.store.db:
            self.store.db.execute("UPDATE events SET state='RECOVERY_BLOCKED'")
            self.store.db.execute("INSERT INTO review_nodes(event_id,node,level,document,state,task_id,retry,failure_code) VALUES(1,'bad',0,'{}','RECOVERY_BLOCKED','failed',4,'MODEL_UPSTREAM_ERROR')")
        self.store.enqueue({'repository':'example/project','number':1,'kind':'PR','state':'open','head_sha':'b'*40,'title':'new code','body':''})
        api=Api();api.request=lambda *args:{'status':'OPEN','stage':'BLOCKED','revision':1,'attention':[]}
        receipt=recovery.resume(triage.Processor(self.store,api),'example/project',1,'fix')
        self.assertEqual(1,receipt['event_id'])
