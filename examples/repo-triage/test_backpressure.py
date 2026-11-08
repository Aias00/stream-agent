import os
import unittest
from unittest.mock import patch
import backpressure
import triage
import test_batched_review as fixtures

class BackpressureTest(unittest.TestCase):
    def setUp(self):
        self.f=fixtures.BatchTest();self.f.setUp();self.now=1000
    def tearDown(self):self.f.tearDown()
    def control(self):return backpressure.Control(self.f.store,clock=lambda:self.now)
    def test_dispatch_hysteresis_survives_restart_and_recovers_at_low_water(self):
        control=self.control();self.assertFalse(control.allow(4));self.assertFalse(self.control().allow(3));self.assertTrue(self.control().allow(2))
    def test_remote_rejection_persists_retry_after_without_blocking_unknown_replay(self):
        control=self.control();control.rejected(triage.RemoteError(429,'QUEUE_LIMITED',120),'intent')
        self.assertFalse(self.control().allow(0));self.assertTrue(control.known_rejection('intent'));self.assertFalse(control.known_rejection('unknown'))
        self.now+=121;self.assertTrue(self.control().allow(0))
    def test_retry_share_cannot_consume_fresh_capacity(self):
        control=self.control();self.assertFalse(control.allow(1,retries=1,retry=True));self.assertTrue(control.allow(1,retries=1,retry=False))
    def test_intake_bound_rejects_before_insert_and_does_not_drop_dedup_replay(self):
        with patch.dict(os.environ,{'REPO_TRIAGE_BACKLOG_HIGH':'1','REPO_TRIAGE_BACKLOG_LOW':'0'}):
            snapshot=dict(self.f.row);import json
            original=json.loads(self.f.row['payload']);self.assertFalse(self.f.store.enqueue(original))
            with self.assertRaises(triage.AdapterError):self.f.store.enqueue(original|{'number':2})
            self.assertEqual(1,self.f.store.db.execute('SELECT COUNT(*) FROM events').fetchone()[0])
            with self.f.store.db:self.f.store.db.execute("UPDATE events SET state='DONE'")
            self.assertTrue(self.f.store.enqueue(original|{'number':2}))
    def test_known_rejection_retries_after_cooldown_at_single_slot_limit(self):
        import dispatch_admission
        with patch.dict(os.environ,{'REPO_TRIAGE_MAX_INFLIGHT':'1'}):
            admission=dispatch_admission.Admission(self.f.processor);admission.reserve('intent')
            admission.control.rejected(triage.RemoteError(429,'QUEUE_LIMITED'),'intent')
            self.assertFalse(admission.available('intent'))
            state=admission.control.state();state['capacity_retry_at']=0;admission.control.save(state)
            self.assertTrue(admission.available('intent'))
    def test_invalid_watermarks_fail_before_submitting(self):
        with patch.dict(os.environ,{'REPO_TRIAGE_DISPATCH_LOW':'4'}),self.assertRaises(ValueError):self.control()
    def test_unknown_retry_reservation_survives_restart(self):
        import dispatch_admission
        admission=dispatch_admission.Admission(self.f.processor);admission.reserve('unknown-retry',retry=True)
        restarted=dispatch_admission.Admission(self.f.processor)
        self.assertFalse(restarted.available('second-retry',retry=True));self.assertTrue(restarted.available('fresh',retry=False))
        self.assertTrue(restarted.available('unknown-retry',retry=True))
    def test_issue_cursor_does_not_advance_when_intake_is_full(self):
        from test_issue_watch import GitHub,issue
        import issue_watch
        with patch.dict(os.environ,{'REPO_TRIAGE_BACKLOG_HIGH':'1','REPO_TRIAGE_BACKLOG_LOW':'0'}):
            with self.assertRaises(triage.AdapterError):issue_watch.collect(self.f.store,GitHub([[issue(2,999)]]),'example/project',now=1000)
            cursor=self.f.store.db.execute('SELECT since,checked_at FROM issue_watch_cursors').fetchone()
            self.assertIsNone(cursor['checked_at']);self.assertLess(cursor['since'],1000)

    def test_already_accepted_input_is_not_refused_by_intake_pressure(self):
        import json
        with patch.dict(os.environ,{'REPO_TRIAGE_BACKLOG_HIGH':'1','REPO_TRIAGE_BACKLOG_LOW':'0'}):
            snapshot=json.loads(self.f.row['payload'])|{'number':2}
            self.assertTrue(self.f.store.enqueue(snapshot,'accepted-input-event','already-accepted',source='HUMAN'))
    def test_same_capacity_error_is_not_counted_twice(self):
        control=self.control();error=triage.RemoteError(503,'CAPACITY_UNAVAILABLE')
        control.rejected(error,'intent');control.rejected(error)
        self.assertEqual(1030,control.state()['capacity_retry_at']);self.assertEqual(1,control.state()['capacity_rejections'])

    def test_terminal_provider_failure_is_observed_once(self):
        control=self.control();control.failed_task('failed-task','MODEL_RATE_LIMITED');self.now+=100
        self.control().failed_task('failed-task','MODEL_RATE_LIMITED')
        self.assertEqual(1030,control.state()['capacity_retry_at']);self.assertEqual(1,control.state()['capacity_rejections'])

    def test_large_attempt_history_cannot_renew_cooldown_forever(self):
        control=self.control()
        for index in range(130):control.failed_task('task-'+str(index),'MODEL_RATE_LIMITED')
        before=control.state()['capacity_retry_at'];self.now+=1000
        self.control().failed_task('task-0','MODEL_RATE_LIMITED')
        self.assertEqual(before,control.state()['capacity_retry_at']);self.assertTrue(control.allow(0))

    def test_accepted_receipt_reconciliation_is_not_stopped_by_full_capacity(self):
        import dispatch_admission
        admission=dispatch_admission.Admission(self.f.processor)
        admission.live.update({'one','two','three','four'})
        with self.f.store.db:self.f.store.db.execute("INSERT INTO review_dispatch_intents(op_key,task_id) VALUES('accepted','finished')")
        self.assertTrue(admission.available('accepted'));self.assertFalse(admission.available('new'))
