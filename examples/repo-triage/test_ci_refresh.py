import hashlib
import json
import unittest
from unittest.mock import patch
import approval
import ci_refresh
import reviews
import triage
from test_approval import ExplicitReviewTest

class CiRefreshTest(unittest.TestCase):
    def setUp(self):
        self.f=ExplicitReviewTest();self.f.setUp();self.store=self.f.store
        self.snapshot=triage.validate_snapshot(self.f.payload|{'base_sha':'b'*40,'checks':[{'name':'build','status':'in_progress','conclusion':None}]})
        self.row=self.store.db.execute('SELECT * FROM events').fetchone()
        self.store.db.execute('UPDATE events SET payload=? WHERE id=?',(triage.encoded(self.snapshot),self.row['id']));self.store.db.commit()
        self.f.explicit('PASS')
        self.row=self.store.db.execute('SELECT * FROM events').fetchone()
        self.store.bind({'version':'11'})
        with self.store.db:
            self.store.db.execute('CREATE TABLE review_integration_policy(event_id INTEGER PRIMARY KEY,document TEXT)')
            self.store.db.execute('INSERT INTO review_integration_policy VALUES(?,?)',(self.row['id'],json.dumps({'_execution_version':'11'})))
        original=self.f.github.request
        def request(method,path,body=None):
            value=original(method,path,body)
            if isinstance(value,dict) and 'head' in value:value['base']={'sha':'b'*40}
            return value
        self.f.github.request=request
        self.green=self.snapshot|{'checks':[{'name':'build','status':'completed','conclusion':'success'}]}
    def tearDown(self):self.f.tearDown()
    def test_ci_only_refresh_keeps_original_task_and_result_without_new_event(self):
        original=dict(self.row)
        self.assertFalse(self.store.enqueue(self.green))
        self.assertEqual(1,self.store.db.execute('SELECT COUNT(*) FROM events').fetchone()[0])
        latest=self.store.db.execute('SELECT * FROM events').fetchone()
        self.assertEqual(original,dict(latest));self.assertIsNotNone(ci_refresh.pending(self.store,self.row['id']))
        self.assertFalse(self.store.enqueue(self.green));self.assertEqual(1,self.store.db.execute('SELECT COUNT(*) FROM review_ci_refresh').fetchone()[0])
    def test_unchanged_snapshot_does_not_create_refresh(self):
        self.assertFalse(self.store.enqueue(self.snapshot));self.assertIsNone(ci_refresh.pending(self.store,self.row['id']))
    def test_ci_reversion_and_restart_keep_latest_state(self):
        self.store.enqueue(self.green);saved=ci_refresh.pending(self.store,self.row['id']);ci_refresh.evaluated(self.store,self.row['id'],saved['fingerprint'])
        self.assertFalse(self.store.enqueue(self.snapshot));self.assertIsNotNone(ci_refresh.pending(self.store,self.row['id']))
        self.assertEqual(self.snapshot,json.loads(ci_refresh.pending(self.store,self.row['id'])['snapshot']))
    def test_code_base_or_discussion_changes_still_enqueue(self):
        for change in [{'head_sha':'c'*40},{'base_sha':'c'*40},{'body':'new evidence'},{'comments':[{'text':'new defect'}]},{'draft':True},{'state':'closed'}]:
            with self.subTest(change=change):
                before=self.store.db.execute('SELECT COUNT(*) FROM events').fetchone()[0]
                self.assertTrue(self.store.enqueue(self.green|change));self.assertEqual(before+1,self.store.db.execute('SELECT COUNT(*) FROM events').fetchone()[0])
                self.store.db.execute('DELETE FROM events WHERE id>?',(self.row['id'],));self.store.db.commit()
    def test_unknown_base_or_missing_frozen_evidence_does_not_reuse(self):
        self.assertFalse(ci_refresh.capture(self.store,self.row,self.green|{'base_sha':None}))
        with patch('approval.frozen_document',return_value=None):self.assertFalse(ci_refresh.capture(self.store,self.row,self.green))
    def test_ci_refresh_still_rejects_live_base_changes(self):
        self.store.enqueue(self.green)
        original=self.f.github.request
        def moved(method,path,body=None):
            value=original(method,path,body)
            if isinstance(value,dict) and 'head' in value:value['base']={'sha':'c'*40}
            return value
        self.f.github.request=moved
        self.assertEqual('BASE_CHANGED',self.f.publisher.publish_one('example/project',12)['code']);self.assertEqual(0,self.f.github.posts)

    def test_new_execution_contract_does_not_reuse_old_review(self):
        self.store.db.execute('UPDATE binding SET value=?',(json.dumps({'version':'12'}),));self.store.db.commit()
        self.assertTrue(self.store.enqueue(self.green))
    def test_only_completed_valid_recommendations_are_eligible(self):
        self.store.update(self.row['id'],state='FAILED');self.assertTrue(self.store.enqueue(self.green))
    def test_ci_green_can_unlock_existing_pass_without_model_or_duplicate_review(self):
        with patch('approval.ci',return_value={'passed':False}):self.assertEqual('COMMENT',self.f.publisher.publish_one('example/project',12)['action'])
        self.assertFalse(self.store.enqueue(self.green));self.assertEqual([12],reviews.scan_numbers(self.store,'example/project',5))
        with patch('approval.ci',return_value={'passed':True}):
            value=self.f.publisher.publish_one('example/project',12);self.assertEqual('APPROVE',value['action'])
        self.assertIsNone(ci_refresh.pending(self.store,self.row['id']));self.assertEqual(2,self.f.github.posts)
        self.f.publisher.publish_one('example/project',12);self.assertEqual(2,self.f.github.posts)
        self.assertEqual(self.row['result'],self.store.db.execute('SELECT result FROM events').fetchone()[0])
    def test_ci_green_never_promotes_inconclusive_review(self):
        self.f.explicit('INCONCLUSIVE');self.assertFalse(self.store.enqueue(self.green))
        with patch('approval.ci',return_value={'passed':True}):self.assertEqual('COMMENT',self.f.publisher.publish_one('example/project',12)['action'])
        self.assertEqual('INCONCLUSIVE',json.loads(self.store.db.execute('SELECT result FROM events').fetchone()[0])['review_verdict'])
