import json
import unittest
import triage
import platform_workflow as workflow
import test_platform_workflow as fixtures

class TerminalTest(unittest.TestCase):
    def setUp(self):
        self.f=fixtures.PlatformWorkflowTest();self.f.setUp();self.f.advance_platform()
        with self.f.store.db:self.f.store.db.execute("UPDATE events SET state='DISPATCHING' WHERE id=?",(self.f.row['id'],))
    def tearDown(self):self.f.tearDown()
    def terminal(self,state):
        original=self.f.api.request
        def request(method,path,*args):
            value=original(method,path,*args)
            if path=='/api/v2/workflows/workflow-one':value.update(status=state,revision=2,error='CHILD_TASK_FAILED',finished_at=1000)
            return value
        self.f.api.request=request
    def test_exhausted_processing_does_not_block_terminal_reconciliation(self):
        self.terminal('FAILED')
        with self.f.store.db:self.f.store.db.execute('INSERT OR REPLACE INTO event_processing VALUES(?,8,NULL,?)',(self.f.row['id'],'REVIEW_PLATFORM_WORKFLOW_FAILED'))
        self.assertEqual(1,workflow.active_batches(self.f.store))
        outcomes=workflow.reconcile_terminals(self.f.processor)
        self.assertEqual('FAILED',outcomes[0]['state']);self.assertEqual(0,workflow.active_batches(self.f.store))
        self.assertEqual('FAILED',self.f.store.db.execute('SELECT state FROM events').fetchone()[0])
        self.assertIsNone(self.f.store.db.execute('SELECT * FROM event_processing').fetchone());self.assertEqual(1,self.f.api.workflow_calls)
    def test_all_terminal_states_release_parent_slot_without_restarting(self):
        for state in ('COMPLETED','CANCELLED','EXPIRED'):
            with self.subTest(state=state):
                with self.f.store.db:
                    self.f.store.db.execute("UPDATE events SET state='DISPATCHING'")
                    self.f.store.db.execute('UPDATE review_workflow_backend SET terminal_json=NULL')
                self.f.api.request=lambda method,path,*args:dict(id='workflow-one',status=state,revision=2,error=None,finished_at=1000)
                workflow.reconcile_terminals(self.f.processor);self.assertEqual(0,workflow.active_batches(self.f.store))
        self.assertEqual(1,self.f.api.workflow_calls)
    def test_unreachable_or_invalid_parent_keeps_slot_reserved(self):
        def unavailable(*args):raise triage.RemoteError(503,'DATABASE_UNAVAILABLE')
        self.f.api.request=unavailable;workflow.reconcile_terminals(self.f.processor)
        self.assertEqual(1,workflow.active_batches(self.f.store))
        self.f.api.request=lambda *args:dict(id='foreign-parent',status='FAILED',revision=1)
        workflow.reconcile_terminals(self.f.processor);self.assertEqual(1,workflow.active_batches(self.f.store))
    def test_completed_parent_does_not_fail_or_discard_business_finalization(self):
        self.terminal('COMPLETED');workflow.reconcile_terminals(self.f.processor)
        self.assertEqual('DISPATCHING',self.f.store.db.execute('SELECT state FROM events').fetchone()[0])
        self.assertIsNotNone(self.f.advance_platform())
    def test_prepared_but_unsubmitted_old_snapshot_can_be_coalesced(self):
        with self.f.store.db:
            self.f.store.db.execute('UPDATE review_workflow_backend SET workflow_id=NULL,terminal_json=NULL')
            self.f.store.db.execute("DELETE FROM operations WHERE path='/api/v2/workflows/batches'")
        snapshot=json.loads(self.f.row['payload'])|{'head_sha':'c'*40}
        self.f.store.enqueue(snapshot);self.f.processor.coalesce=True
        workflow.reconcile_terminals(self.f.processor)
        self.assertEqual('SUPERSEDED',self.f.store.db.execute('SELECT state FROM events WHERE id=?',(self.f.row['id'],)).fetchone()[0])

    def test_context_capacity_preflight_does_not_upload_partial_batch(self):
        import os
        from unittest.mock import patch
        with self.f.store.db:
            self.f.store.db.execute('UPDATE review_workflow_backend SET workflow_id=NULL,terminal_json=NULL')
            self.f.store.db.execute("DELETE FROM operations WHERE path IN ('/api/v2/workflows/batches','/api/v1/context-resources')")
        original=self.f.api.request;posts=[]
        def request(method,path,*args):
            if method=='POST':posts.append(path)
            if path=='/api/v1/context-resources/usage':return {'limits':{'retained_bodies':64},'scope':{'retained_bodies':63}}
            return original(method,path,*args)
        self.f.api.request=request
        with patch.dict(os.environ,{'REPO_TRIAGE_ADMISSION_MODE':'platform'}):self.assertIsNone(self.f.advance_platform())
        self.assertEqual([],posts)

    def test_known_validation_rejection_is_coalesced_but_unknown_intent_is_retained(self):
        with self.f.store.db:
            self.f.store.db.execute('UPDATE review_workflow_backend SET workflow_id=NULL,terminal_json=NULL')
        snapshot=json.loads(self.f.row['payload'])|{'head_sha':'d'*40}
        self.f.store.enqueue(snapshot);self.f.processor.coalesce=True
        workflow.reconcile_terminals(self.f.processor)
        self.assertEqual('DISPATCHING',self.f.store.db.execute('SELECT state FROM events WHERE id=?',(self.f.row['id'],)).fetchone()[0])
        with self.f.store.db:
            self.f.store.db.execute("UPDATE review_workflow_submissions SET status='REJECTED',code='INPUT_SCHEMA_INVALID'")
        workflow.reconcile_terminals(self.f.processor)
        self.assertEqual('SUPERSEDED',self.f.store.db.execute('SELECT state FROM events WHERE id=?',(self.f.row['id'],)).fetchone()[0])
        self.assertEqual(0,workflow.active_batches(self.f.store))
