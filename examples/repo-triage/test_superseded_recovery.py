from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock,patch

import backpressure
import batched_review
import dispatch_admission
import recovery
import triage
from test_batched_review import result


class SupersededRecoveryTest(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory()
        self.store=triage.Store(Path(self.temp.name)/'inbox.sqlite')
        self.api=Mock(request=Mock(side_effect=AssertionError('Local superseding must not call the platform')))
        self.processor=triage.Processor(self.store,self.api)

    def tearDown(self):
        self.store.close();self.temp.cleanup()

    def event(self,number=1,repo='example/project',state='RECOVERY_BLOCKED',value=None):
        key='fixture-'+str(self.store.db.execute('SELECT COUNT(*) FROM events').fetchone()[0])
        self.store.enqueue({'repository':repo,'number':number,'kind':'PR','state':'open','title':'review','head_sha':'a'*40},event_key=key)
        event=self.store.db.execute('SELECT MAX(id) FROM events').fetchone()[0]
        # Raw state models historical rows before the new transition existed.
        with self.store.db:
            self.store.db.execute('UPDATE events SET state=?,result=? WHERE id=?',(state,value,event))
            self.store.db.execute('UPDATE items SET work_id=? WHERE repo=? AND number=?',('work-'+str(number),repo,number))
        return event

    def test_reconcile_supersedes_history_without_changing_failure_evidence(self):
        old=self.event()
        self.store.update(old,task_id='failed-task',input_id='old-input',attempt_id='old-attempt',report_body='{"kind":"FAILED","attempt_id":"old-attempt"}',attention_id='old-attention')
        self.store.diagnose(old,'REMOTE_TRANSPORT_FAILED')
        recovery.initialize(self.store);batched_review.initialize(self.store)
        with self.store.db:
            self.store.db.execute("INSERT INTO event_processing VALUES(?,3,NULL,'REMOTE_TRANSPORT_FAILED')",(old,))
            self.store.db.execute("INSERT INTO event_recovery VALUES(?,'BLOCKED','RESULT_SCHEMA_INVALID',0,4,'failed-task')",(old,))
            self.store.db.execute("INSERT INTO event_execution_attempts VALUES(?,0,'failed-task','old-input','old-attempt')",(old,))
            self.store.db.execute("INSERT INTO recovery_commands VALUES('retry-command',?)",(old,))
            self.store.db.execute("INSERT INTO event_task_requests VALUES(?,'{\"capability_version\":\"8\"}')",(old,))
            self.store.db.execute("INSERT INTO review_nodes(event_id,node,level,document,state,task_id) VALUES(?,'failed-node',0,'{}','RECOVERY_BLOCKED','failed-child')",(old,))
            self.store.db.execute("INSERT INTO review_node_attempts VALUES(?,'failed-node',0,'failed-child')",(old,))
            self.store.db.execute("INSERT INTO operations VALUES('failed-report','fingerprint','/reports','{\"kind\":\"FAILED\"}','{\"id\":\"old-report\"}')")
        newer=self.event(state='DONE',value=triage.encoded(result(verdict='INCONCLUSIVE')))
        control=backpressure.Control(self.store)
        self.assertEqual(1,control.pending())
        tables=[r[0] for r in self.store.db.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'")]
        before={table:[dict(r) for r in self.store.db.execute('SELECT * FROM '+table)] for table in tables}
        outcome=dispatch_admission.reconcile_blocked(self.processor)
        self.assertEqual([old],[r['event_id'] for r in outcome])
        self.assertEqual('SUPERSEDED',outcome[0]['state'])
        before['events'][old-1]['state']='SUPERSEDED'
        after={table:[dict(r) for r in self.store.db.execute('SELECT * FROM '+table)] for table in tables}
        self.assertEqual(before,after)
        self.assertEqual(0,control.pending())
        self.assertEqual([],dispatch_admission.reconcile_blocked(self.processor))
        self.assertEqual('DONE',self.store.db.execute('SELECT state FROM events WHERE id=?',(newer,)).fetchone()[0])
        self.api.request.assert_not_called()

    def test_committing_newer_validated_done_releases_intake_pressure(self):
        with patch.dict('os.environ',{'REPO_TRIAGE_BACKLOG_HIGH':'1','REPO_TRIAGE_BACKLOG_LOW':'0'}):
            old=self.event()
            control=backpressure.Control(self.store)
            self.assertFalse(control.intake())
            # This input is already accepted; it must bypass intake pressure.
            self.store.enqueue({'repository':'example/project','number':1,'kind':'PR','state':'open','title':'successor','head_sha':'b'*40},'accepted-successor','accepted-input',source='HUMAN')
            newer=self.store.db.execute('SELECT MAX(id) FROM events').fetchone()[0]
            self.store.update(newer,state='DONE',result=triage.encoded(result(head='b'*40)))
            self.assertEqual('SUPERSEDED',self.store.db.execute('SELECT state FROM events WHERE id=?',(old,)).fetchone()[0])
            self.assertEqual(0,control.pending());self.assertTrue(control.intake())
            self.assertEqual([],self.store.supersede_blocked())
        self.api.request.assert_not_called()

    def test_only_newer_done_with_a_valid_recommendation_can_supersede(self):
        needs_input=result()|{'decision':'NEEDS_INPUT','question':'Which version?'}
        cases=[('PENDING',triage.encoded(result())),('FAILED',triage.encoded(result())),
               ('DONE',None),('DONE','null'),('DONE','{}'),('DONE','invalid-json'),
               ('DONE',triage.encoded(needs_input))]
        for number,(state,value) in enumerate(cases,1):
            with self.subTest(state=state,value=value):
                old=self.event(number=number)
                self.event(number=number,state=state,value=value)
                self.assertEqual([],self.store.supersede_blocked())
                self.assertEqual('RECOVERY_BLOCKED',self.store.db.execute('SELECT state FROM events WHERE id=?',(old,)).fetchone()[0])

    def test_success_for_another_item_or_older_success_does_not_supersede(self):
        self.event(state='DONE',value=triage.encoded(result()))
        old=self.event()
        self.event(number=2,state='DONE',value=triage.encoded(result()))
        self.event(repo='other/project',state='DONE',value=triage.encoded(result()))
        self.assertEqual([],self.store.supersede_blocked())
        self.assertEqual('RECOVERY_BLOCKED',self.store.db.execute('SELECT state FROM events WHERE id=?',(old,)).fetchone()[0])

    def test_successful_successor_can_be_followed_by_an_unfinished_event(self):
        old=self.event()
        self.event(state='DONE',value=triage.encoded(result()))
        current=self.event(state='PENDING')
        self.assertEqual([old],self.store.supersede_blocked())
        self.assertEqual('PENDING',self.store.db.execute('SELECT state FROM events WHERE id=?',(current,)).fetchone()[0])

    def test_process_reconciles_historical_success_before_remote_reconciliation(self):
        old=self.event()
        self.event(state='DONE',value=triage.encoded(result()))
        def check(processor):
            self.assertEqual('SUPERSEDED',processor.store.db.execute('SELECT state FROM events WHERE id=?',(old,)).fetchone()[0])
            return []
        with patch('problem_handoff.flush'),patch('platform_workflow.reconcile_terminals',side_effect=check):
            self.assertEqual('SUPERSEDED',self.processor.process()[0]['state'])
        self.api.request.assert_not_called()


if __name__=='__main__':unittest.main()
