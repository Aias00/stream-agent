import contextlib
import json
import os
import unittest
from unittest.mock import patch
import platform_workflow as workflow
import batched_review as batch
import triage
import test_batched_review as fixtures
from test_batched_review import Api,result,plan

class WorkflowApi(Api):
    def __init__(self):super().__init__();self.workflow_calls=0;self.lose_workflow=False;self.fail=False
    def request(self,method,path,body=None,key=None):
        if path=='/api/v2/workflows/batches':
            if key not in self.keys:
                self.workflow_calls+=1;self.body=body;self.keys[key]={'id':'workflow-one'}
            if self.lose_workflow:self.lose_workflow=False;raise triage.AdapterError('REMOTE_TRANSPORT_FAILED')
            return self.keys[key]
        if path=='/api/v2/workflows/workflow-one':
            nodes=[{'id':'item-'+str(i),'status':'COMPLETED','task_id':'leaf-'+str(i),'attempt':0} for i in range(len(self.body['items']))]
            nodes.append({'id':'reduce-0-0','status':'COMPLETED','task_id':'root','attempt':0})
            self.tasks.update({n['task_id']:result(verdict='INCONCLUSIVE' if self.fail and n['id']=='item-0' else 'PASS') for n in nodes})
            return {'id':'workflow-one','revision':1,'status':'COMPLETED','result_node':'reduce-0-0','nodes':nodes,'attempts':[{'node_id':n['id'],'attempt_no':0,'task_id':n['task_id']} for n in nodes]}
        return super().request(method,path,body,key)

class PlatformWorkflowTest(unittest.TestCase):
    # Reuse fixture helpers without inheriting the legacy test methods.
    def setUp(self):
        fixtures.BatchTest.setUp(self);self.api=WorkflowApi();self.processor=triage.Processor(self.store,self.api,version='9')
        self.environment=patch.dict(os.environ,{'REPO_TRIAGE_PLATFORM_WORKFLOW_REPOSITORY':'example/project','REPO_TRIAGE_PLATFORM_WORKFLOW_MIN_EVENT_ID':'1'});self.environment.start()
    def tearDown(self):self.environment.stop();fixtures.BatchTest.tearDown(self)
    def advance_platform(self):
        with patch('reviews.github_from_env',return_value=object()),patch('batched_review.capture',return_value=plan(1,1)):
            return batch.advance(self.processor,self.row)
    def test_platform_owns_dispatch_and_business_keeps_coverage_gate(self):
        doc=self.advance_platform();self.assertIsNotNone(doc);self.assertEqual(1,self.api.workflow_calls);self.assertEqual(0,self.api.calls)
        self.assertTrue(doc['all_parts_passed']);self.assertIsNotNone(batch.verified(self.store,self.row,doc));self.assertEqual(2,doc['batch_review']['nodes'])
        self.assertIn('frozen whole-PR file manifest',self.api.body['reduce']['input']['text'])
        self.assertEqual(1,len(self.api.body['reduce']['context_refs']))
        self.assertLessEqual(len(self.api.body['reduce']['input']['text']),3000)
        self.assertIn('not the whole PR',self.api.body['items'][0]['input']['text'])
        self.assertEqual(doc,self.advance_platform());self.assertEqual(1,self.api.workflow_calls)
    def test_lost_create_response_replays_frozen_backend_after_flag_disabled(self):
        self.api.lose_workflow=True
        with self.assertRaises(triage.AdapterError):self.advance_platform()
        with patch.dict(os.environ,{'REPO_TRIAGE_PLATFORM_WORKFLOW_REPOSITORY':''}):doc=self.advance_platform()
        self.assertIsNotNone(doc);self.assertEqual(1,self.api.workflow_calls)
    def test_passing_reducer_cannot_override_inconclusive_leaf(self):
        self.api.fail=True;doc=self.advance_platform();self.assertFalse(doc['all_parts_passed']);self.assertFalse(batch.verified(self.store,self.row,doc)['all_parts_passed'])
    def test_accepted_legacy_plan_does_not_migrate(self):
        with patch.dict(os.environ,{'REPO_TRIAGE_PLATFORM_WORKFLOW_REPOSITORY':''}):self.advance_platform()
        self.advance_platform();self.assertEqual(0,self.api.workflow_calls)
    def test_cancel_unknown_create_replays_parent_without_leaf_cancellation(self):
        self.api.lose_workflow=True
        with self.assertRaises(triage.AdapterError):self.advance_platform()
        self.assertTrue(workflow.cancel(self.processor,self.row));self.assertEqual(1,self.api.workflow_calls)


    def test_execution_configuration_is_frozen_before_unknown_submission(self):
        settings={'REPO_TRIAGE_WORKFLOW_MAX_PARALLEL':'3','REPO_TRIAGE_WORKFLOW_FAN_IN':'4','REPO_TRIAGE_WORKFLOW_DEADLINE_SECONDS':'7200','REPO_TRIAGE_WORKFLOW_MAX_ATTEMPTS':'2','REPO_TRIAGE_WORKFLOW_BACKOFF_SECONDS':'15','REPO_TRIAGE_WORKFLOW_MAX_TOKENS':'900000','REPO_TRIAGE_WORKFLOW_MAP_CAPABILITY':'review.map','REPO_TRIAGE_WORKFLOW_MAP_VERSION':'2','REPO_TRIAGE_WORKFLOW_REDUCE_CAPABILITY':'review.reduce','REPO_TRIAGE_WORKFLOW_REDUCE_VERSION':'3'}
        self.api.lose_workflow=True
        with patch.dict(os.environ,settings),self.assertRaises(triage.AdapterError):self.advance_platform()
        self.advance_platform()
        self.assertEqual(3,self.api.body['max_parallel']);self.assertEqual(4,self.api.body['fan_in']);self.assertEqual(7200,self.api.body['deadline_seconds'])
        self.assertEqual({'max_attempts':2,'backoff_seconds':15},self.api.body['retry'])
        self.assertEqual('review.map',self.api.body['map']['capability_id']);self.assertEqual('3',self.api.body['reduce']['capability_version']);self.assertEqual(1,self.api.workflow_calls)
    def test_invalid_configuration_fails_before_upload_or_submit(self):
        for name,value in [('MAX_PARALLEL','5'),('FAN_IN','1'),('MAX_ATTEMPTS','0'),('BACKOFF_SECONDS','301'),('DEADLINE_SECONDS','86401'),('MAX_ACTIVE_BATCHES','0'),('MAX_TOKENS','1.5'),('MAP_CAPABILITY','bad/reference')]:
            with patch.dict(os.environ,{'REPO_TRIAGE_WORKFLOW_'+name:value}),self.assertRaises(ValueError):self.advance_platform()
            self.assertEqual(0,self.api.workflow_calls);self.assertEqual({},self.api.keys)
    def test_waiting_unsubmitted_batches_do_not_deadlock_admission(self):
        self.store.db.execute("INSERT INTO events(event_key,repo,number,digest,payload,state,source) SELECT event_key||'.other',repo,number,digest,payload,'DISPATCHING',source FROM events WHERE id=?",(self.row['id'],))
        other=self.store.db.execute('SELECT MAX(id) FROM events').fetchone()[0]
        workflow.initialize(self.store)
        with self.store.db:self.store.db.execute("INSERT INTO review_workflow_backend(event_id,backend) VALUES(?,'platform')",(other,))
        self.assertIsNotNone(self.advance_platform());self.assertEqual(1,self.api.workflow_calls)
    def test_batch_admission_limit_is_configurable(self):
        self.store.db.execute("INSERT INTO events(event_key,repo,number,digest,payload,state,source) SELECT event_key||'.other',repo,number,digest,payload,'DISPATCHING',source FROM events WHERE id=?",(self.row['id'],))
        other=self.store.db.execute('SELECT MAX(id) FROM events').fetchone()[0]
        workflow.initialize(self.store)
        with self.store.db:self.store.db.execute("INSERT INTO review_workflow_backend(event_id,backend,workflow_id) VALUES(?,'platform','other-workflow')",(other,))
        self.assertIsNone(self.advance_platform());self.assertEqual(0,self.api.workflow_calls)
        with patch.dict(os.environ,{'REPO_TRIAGE_WORKFLOW_MAX_ACTIVE_BATCHES':'2','REPO_TRIAGE_WORKFLOW_RESERVED_SLOTS':'0'}):self.assertIsNotNone(self.advance_platform())
    def test_private_environment_file_supports_workflow_options(self):
        from pathlib import Path
        path=Path(self.directory.name)/'env.json';path.write_text(json.dumps({'REPO_TRIAGE_WORKFLOW_FAN_IN':'3'}))
        with patch.dict(os.environ,{},clear=False):
            triage.load_environment(path);self.assertEqual('3',os.environ['REPO_TRIAGE_WORKFLOW_FAN_IN'])

    def test_unknown_submission_recovery_bypasses_new_admission_limit(self):
        self.api.lose_workflow=True
        with self.assertRaises(triage.AdapterError):self.advance_platform()
        with self.store.db:
            self.store.db.execute("INSERT INTO events(event_key,repo,number,digest,payload,state,source) SELECT event_key||'.other',repo,number,digest,payload,'DISPATCHING',source FROM events WHERE id=?",(self.row['id'],))
            other=self.store.db.execute('SELECT MAX(id) FROM events').fetchone()[0]
            self.store.db.execute("INSERT INTO review_workflow_backend(event_id,backend,workflow_id) VALUES(?,'platform','other-workflow')",(other,))
        self.assertIsNotNone(self.advance_platform());self.assertEqual(1,self.api.workflow_calls)
    def test_platform_v2_leaf_results_use_reported_protocol(self):
        original=self.api.request;calls=[]
        def request(method,path,body=None,key=None):
            calls.append(path);value=original(method,path,body,key)
            if method=='GET' and path=='/api/v2/workflows/workflow-one':
                for node in value['nodes']:node['protocol_version']=2
            return value
        self.api.request=request
        self.assertIsNotNone(self.advance_platform())
        self.assertIn('/api/v2/tasks/leaf-0/result',calls)
        self.assertNotIn('/api/v1/tasks/leaf-0/result',calls)
        import dispatch_admission
        dispatch_admission.Admission(self.processor).remember('test-v2','leaf-0')
        triage.status(self.store,self.api)
        self.assertIn('/api/v2/tasks/leaf-0',calls)
        self.assertIn('/api/v2/tasks/leaf-0/usage',calls)
        self.assertNotIn('/api/v1/tasks/leaf-0/usage',calls)

    def test_batch_thresholds_reserve_capacity_and_reject_overcommit(self):
        self.assertEqual(1,workflow.admission_thresholds(2))
        with patch.dict(os.environ,{'REPO_TRIAGE_WORKFLOW_MAX_ACTIVE_BATCHES':'2'}),self.assertRaises(ValueError):workflow.admission_thresholds(2)
        with patch.dict(os.environ,{'REPO_TRIAGE_MAX_INFLIGHT':'8','REPO_TRIAGE_WORKFLOW_MAX_ACTIVE_BATCHES':'2'}):self.assertEqual(2,workflow.admission_thresholds(2))
        with patch.dict(os.environ,{'REPO_TRIAGE_WORKFLOW_RESERVED_SLOTS':'4'}),self.assertRaises(ValueError):workflow.admission_thresholds(2)

    def test_long_manifest_is_attachment_not_input(self):
        frozen=plan(20,1)
        for i,f in enumerate(frozen['files']):f['path']='src/'+str(i)+'x'*180+'.java'
        with patch('reviews.github_from_env',return_value=object()),patch('batched_review.capture',return_value=frozen):
            self.assertIsNotNone(batch.advance(self.processor,self.row))
        self.assertLess(len(self.api.body['reduce']['input']['text']),3000)
        self.assertEqual(1,len(self.api.body['reduce']['context_refs']))
        op=self.store.db.execute("SELECT body FROM operations WHERE op_key LIKE '%.manifest'").fetchone()
        self.assertEqual(20,len(json.loads(json.loads(op['body'])['text'])['files']))

    def test_rejected_submission_releases_slot_but_lost_response_keeps_it(self):
        original=self.api.request
        def rejected(method,path,*args):
            if path=='/api/v2/workflows/batches':raise triage.RemoteError(422,'INPUT_SCHEMA_INVALID')
            return original(method,path,*args)
        self.api.request=rejected
        with self.assertRaises(triage.RemoteError):self.advance_platform()
        self.store.db.execute("UPDATE events SET state='DISPATCHING' WHERE id=?",(self.row['id'],))
        self.assertEqual(0,workflow.active_batches(self.store))
        self.api.request=original;self.api.lose_workflow=True
        with self.assertRaises(triage.AdapterError):self.advance_platform()
        self.assertEqual(1,workflow.active_batches(self.store))
        self.assertEqual('UNKNOWN',self.store.db.execute('SELECT status FROM review_workflow_submissions').fetchone()[0])
