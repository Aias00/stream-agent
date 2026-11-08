import copy
import json
import unittest
from unittest.mock import patch
import triage
import platform_workflow
import review_execution_projection as projection
import test_platform_workflow as fixtures

class ProjectionTest(unittest.TestCase):
    def setUp(self):self.f=fixtures.PlatformWorkflowTest();self.f.setUp();self.f.advance_platform()
    def tearDown(self):self.f.tearDown()
    def view(self):return self.f.api.request('GET','/api/v2/workflows/workflow-one')
    def updates(self):
        return [dict(r) for r in self.f.store.db.execute("SELECT node,level,document,task_id,state,result,retry,failure_code FROM review_nodes WHERE event_id=?",(self.f.row['id'],))]
    def test_projection_identity_cannot_reassign_execution_owner(self):
        with self.assertRaises(triage.AdapterError):projection.current(self.f.store,self.f.row['id'],'another-workflow',self.view())
    def test_stale_snapshot_cannot_regress_committed_state(self):
        view=self.view();view['revision']=2
        self.assertTrue(projection.apply(self.f.store,self.f.row['id'],'workflow-one',view,self.updates()))
        stale=self.view();stale['status']='RUNNING'
        self.assertFalse(projection.current(self.f.store,self.f.row['id'],'workflow-one',stale))
        value=triage.status(self.f.store)[0]['review_execution']
        self.assertEqual('platform',value['state_owner']);self.assertTrue(value['is_projection']);self.assertEqual(2,value['observed_revision'])
    def test_same_revision_changed_snapshot_is_rejected(self):
        view=self.view();view['status']='RUNNING'
        with self.assertRaises(triage.AdapterError):projection.current(self.f.store,self.f.row['id'],'workflow-one',view)
    def test_attempt_identity_conflict_rolls_back_entire_snapshot(self):
        before=self.updates();view=self.view();view['revision']=2
        view['nodes'][0]['task_id']='different-task';view['attempts'][0]['task_id']='different-task'
        updates=copy.deepcopy(before);updates[0]['task_id']='different-task'
        with self.assertRaises(triage.AdapterError):projection.apply(self.f.store,self.f.row['id'],'workflow-one',view,updates)
        self.assertEqual(before,self.updates())
        saved=self.f.store.db.execute('SELECT projection_json FROM review_workflow_backend').fetchone()[0]
        self.assertEqual(1,json.loads(saved)['revision'])
    def test_failure_fetching_last_result_never_leaves_half_projection(self):
        # Start a fresh projection cache while retaining the immutable graph/evidence.
        with self.f.store.db:
            self.f.store.db.execute("UPDATE review_nodes SET state='PENDING',result=NULL")
            self.f.store.db.execute('UPDATE review_workflow_backend SET projection_json=NULL')
        original=self.f.api.request
        def request(method,path,*args):
            if path.endswith('/root/result'):raise triage.AdapterError('REMOTE_TRANSPORT_FAILED')
            return original(method,path,*args)
        self.f.api.request=request
        with self.assertRaises(triage.AdapterError):self.f.advance_platform()
        self.assertTrue(all(n['state']=='PENDING' for n in self.updates()))
    def test_unknown_graph_nodes_are_rejected(self):
        view=self.view();view['nodes'][0]['id']='item-999'
        with self.assertRaises(triage.AdapterError):projection.current(self.f.store,self.f.row['id'],'workflow-one',view)
    def test_duplicate_snapshot_is_idempotent_and_keeps_observation_time(self):
        before=self.f.store.db.execute('SELECT projection_json FROM review_workflow_backend').fetchone()[0]
        self.assertIsNotNone(self.f.advance_platform())
        after=self.f.store.db.execute('SELECT projection_json FROM review_workflow_backend').fetchone()[0]
        self.assertEqual(before,after);self.assertEqual(1,self.f.api.workflow_calls)
