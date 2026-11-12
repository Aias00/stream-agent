from testing_delivery_tools import AllowedTools
import contextlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import triage
from reviews import Publisher


class GitHub:
    def __init__(self):
        self.sha = 'a' * 40
        self.reviews = []
        self.posts = 0
        self.lose_receipt = False

    def request(self, method, path, body=None):
        if path == '/user':
            return {'id': 7}
        if method == 'POST':
            self.posts += 1
            review = {'id': 1, 'state': 'COMMENTED', 'commit_id': body['commit_id'],
                      'body': body['body'], 'user': {'id': 7}, 'html_url': 'https://github.com/example/project/pull/12#pullrequestreview-1'}
            self.reviews.append(review)
            if self.lose_receipt:
                raise RuntimeError('Transport failed')
            return review
        if '/reviews?' in path:
            return self.reviews
        return {'state': 'open', 'head': {'sha': self.sha}}


class ReviewTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.store = triage.Store(Path(self.directory.name) / 'inbox.sqlite')
        self.github = GitHub()
        self.publisher = Publisher(self.store, self.github,tools=AllowedTools())
        self.payload = {'repository': 'example/project', 'number': 12, 'kind': 'PR',
                        'title': 'Change', 'body': '', 'state': 'open', 'head_sha': 'a' * 40}
        self.add_event()

    def tearDown(self):
        self.store.close()
        self.directory.cleanup()

    def add_event(self):
        self.store.enqueue(self.payload)
        event = self.store.db.execute('SELECT MAX(id) FROM events').fetchone()[0]
        result = {'summary': 'Recommendation', 'category': 'BUG', 'priority': 'P2',
                  'decision': 'RECOMMENDATION', 'question': '', 'reply_draft': '',
                  'next_steps': ['Inspect'], 'evidence': ['Bounded patch']}
        self.store.update(event, state='DONE', result=triage.encoded(result), task_id='task')

    def test_submit_and_replay_without_duplicates(self):
        self.assertEqual('PUBLISHED', self.publisher.publish('example/project', 12)['state'])
        self.publisher.publish('example/project', 12)
        self.assertEqual(1, self.github.posts)

    def test_confirmed_event_replay_needs_no_github_access(self):
        self.publisher.publish('example/project',12)
        with patch.object(self.github,'request',side_effect=AssertionError('No remote I/O for confirmed receipt')):
            result=self.publisher.publish_one('example/project',12)
        self.assertEqual('LOCAL_RECEIPT',result['source'])
        self.assertTrue(result['replayed']);self.assertEqual(1,self.github.posts)

    def test_unknown_effect_does_not_use_cached_receipt(self):
        self.publisher.publish('example/project',12)
        event=self.store.db.execute('SELECT MAX(id) FROM events').fetchone()[0]
        self.store.db.execute("UPDATE github_review_deliveries SET state='SUBMITTING',review_id=NULL,url=NULL WHERE event_id=?",(event,))
        self.assertIsNone(self.publisher.local_receipt('example/project',12,event))
        result=self.publisher.publish_one('example/project',12)
        self.assertEqual('PUBLISHED',result['state']);self.assertEqual(1,self.github.posts)

    def test_lost_response_reconciles(self):
        self.github.lose_receipt = True
        with self.assertRaises(RuntimeError):
            self.publisher.publish('example/project', 12)
        self.assertEqual('PUBLISHED', self.publisher.publish('example/project', 12)['state'])
        self.assertEqual(1, self.github.posts)

    def test_uncertain_absent_review_is_not_reposted(self):
        self.github.lose_receipt = True
        with self.assertRaises(RuntimeError):
            self.publisher.publish('example/project', 12)
        self.github.reviews.clear()
        with self.assertRaisesRegex(ValueError, 'uncertain'):
            self.publisher.publish('example/project', 12)
        self.assertEqual(1, self.github.posts)

    def test_stale_head_rejected(self):
        self.github.sha = 'b' * 40
        result = self.publisher.publish('example/project', 12)
        self.assertEqual('HEAD_CHANGED', result['code'])
        self.assertEqual('SKIPPED', result['state'])
        self.assertEqual(0, self.github.posts)

    def test_collected_own_review_does_not_trigger_review_loop(self):
        self.publisher.publish('example/project', 12)
        self.payload['body'] = 'Discussion updated after review'
        self.add_event()
        self.publisher.publish('example/project', 12)
        self.assertEqual(1, self.github.posts)

    def test_closed_snapshot_is_skipped_without_a_write(self):
        self.payload['state']='closed'
        self.store.db.execute('UPDATE events SET payload=? WHERE id=1',(triage.encoded(self.payload),))
        result=self.publisher.publish_one('example/project',12)
        self.assertEqual('SKIPPED',result['state']);self.assertEqual('PR_CLOSED',result['code']);self.assertEqual(0,self.github.posts)

    def test_commit_guard_and_uncertainty_do_not_abort_other_publications(self):
        self.github.sha='b'*40
        result=self.publisher.publish_one('example/project',12)
        self.assertEqual('HEAD_CHANGED',result['code'])
        self.github.sha='a'*40
        self.assertEqual('PUBLISHED',self.publisher.publish_one('example/project',12)['state'])
        self.assertEqual('EVENT_SUPERSEDED',self.publisher.publish_one('example/project',12,expected_event=999)['code'])
        self.assertEqual(1,self.github.posts)

    def test_changed_head_queues_fresh_analysis_without_posting_stale_text(self):
        self.github.sha='b'*40;self.publisher.refresh_on_change=True
        snapshot=self.payload|{'head_sha':'b'*40}
        with patch('triage.GitHub.snapshot',return_value=snapshot):
            value=self.publisher.publish_one('example/project',12)
        self.assertEqual('REANALYSIS_QUEUED',value['state']);self.assertEqual(0,self.github.posts)
        self.assertEqual(1,self.store.db.execute("SELECT COUNT(*) FROM events WHERE source='OPERATOR'").fetchone()[0])

    def test_lost_receipt_reconciles_even_after_a_newer_analysis_of_same_commit(self):
        self.github.lose_receipt=True
        with self.assertRaises(RuntimeError):self.publisher.publish('example/project',12)
        self.payload['body']='New discussion';self.add_event()
        value=self.publisher.publish('example/project',12)
        self.assertEqual('PUBLISHED',value['state']);self.assertEqual(1,self.github.posts)

    def test_merge_receipt_reconciliation_never_posts_another_review(self):
        self.github.lose_receipt=True
        with self.assertRaises(RuntimeError):self.publisher.publish('example/project',12)
        self.assertTrue(self.publisher.reconcile_closed('example/project',12))
        self.assertEqual(1,self.github.posts)
        self.assertEqual('PUBLISHED',self.store.db.execute('SELECT state FROM github_reviews').fetchone()[0])

    def test_missing_merge_receipt_keeps_uncertain_intent(self):
        self.github.lose_receipt=True
        with self.assertRaises(RuntimeError):self.publisher.publish('example/project',12)
        self.github.reviews.clear()
        self.assertFalse(self.publisher.reconcile_closed('example/project',12))
        self.assertEqual('SUBMITTING',self.store.db.execute('SELECT state FROM github_reviews').fetchone()[0])
        self.assertEqual(1,self.github.posts)

    def test_new_unfinished_event_blocks_old_recommendation(self):
        self.payload['body'] = 'New input'
        self.store.enqueue(self.payload)
        with self.assertRaisesRegex(ValueError, 'Latest event'):
            self.publisher.publish('example/project', 12)
        self.assertEqual(0, self.github.posts)

    def test_closed_no_diff_pr_is_counted_as_skipped_by_the_publication_scan(self):
        from reviews import scan_numbers
        payload=self.payload|{'repository':'apache/shenyu','number':7042,'state':'closed','files':[]}
        self.store.enqueue(payload)
        self.store.update(2,state='DONE')
        self.store.diagnose(2,'REVIEW_NO_DIFF')
        self.assertEqual([7042],scan_numbers(self.store,'apache/shenyu',5))
        with patch.object(self.github,'request',side_effect=AssertionError('No GitHub I/O for skipped work')),patch('problem_handoff.observe_error') as handoff:
            self.assertEqual({'state':'SKIPPED','code':'REVIEW_NO_DIFF','number':7042},self.publisher.publish_one('apache/shenyu',7042))
            handoff.assert_not_called()
        self.assertEqual(0,self.github.posts)
        self.assertEqual('REVIEW_NO_DIFF',self.store.db.execute('SELECT code FROM event_diagnostics WHERE event_id=2').fetchone()[0])

    def test_open_no_diff_with_a_prepared_input_is_also_skipped(self):
        self.store.update(1,result=None,task_id=None,attempt_id=None,input_id='prepared-input')
        self.store.diagnose(1,'REVIEW_NO_DIFF')
        with patch.object(self.github,'request',side_effect=AssertionError('No GitHub I/O for no-diff work')):
            self.assertEqual('REVIEW_NO_DIFF',self.publisher.publish('example/project',12)['code'])

    def test_executed_review_missing_result_still_requires_operator_check(self):
        self.store.update(1,result=None,attempt_id='executed-attempt')
        for diagnostic in ('OK','REVIEW_NO_DIFF'):
            with self.subTest(diagnostic=diagnostic):
                self.store.diagnose(1,diagnostic)
                with self.assertRaisesRegex(ValueError,'Latest event must have a validated completed recommendation'):
                    self.publisher.publish('example/project',12)
                with patch('problem_handoff.observe_error'):
                    outcome=self.publisher.publish_one('example/project',12)
                self.assertEqual('OPERATOR_REQUIRED',outcome['state'])
                self.assertEqual('REVIEW_CHECK_REQUIRED',outcome['error_code'])
        self.assertEqual(0,self.github.posts)

    def test_closed_or_merged_source_skips_before_result_validation(self):
        for change,code in (({'state':'closed'},'PR_CLOSED'),({'merged':True},'PR_MERGED')):
            with self.subTest(change=change):
                with self.store.db:self.store.db.execute('UPDATE events SET payload=?,result=NULL WHERE id=1',(triage.encoded(self.payload|change),))
                with patch.object(self.github,'request',side_effect=AssertionError('No publication for a closed source')):
                    outcome=self.publisher.publish_one('example/project',12)
                self.assertEqual('SKIPPED',outcome['state']);self.assertEqual(code,outcome['code'])
        self.assertEqual(0,self.github.posts)

    def test_verified_closed_source_overrides_an_open_snapshot_and_cached_receipt(self):
        import closed_lifecycle
        self.publisher.publish('example/project',12)
        closed_lifecycle.initialize(self.store)
        with self.store.db:self.store.db.execute("INSERT INTO github_source_lifecycle VALUES('example/project',12,'closed',1,1,NULL)")
        with patch.object(self.github,'request',side_effect=AssertionError('No publication after verified closure')):
            outcome=self.publisher.publish_one('example/project',12)
        self.assertEqual('SKIPPED',outcome['state']);self.assertEqual('PR_CLOSED',outcome['code'])
        self.assertEqual(1,self.github.posts)

    def test_live_closed_source_never_posts_a_review(self):
        original=self.github.request
        def request(method,path,body=None):
            if path=='/repos/example/project/pulls/12':return {'state':'closed','merged':False,'head':{'sha':self.github.sha}}
            return original(method,path,body)
        with patch.object(self.github,'request',side_effect=request):outcome=self.publisher.publish_one('example/project',12)
        self.assertEqual('SKIPPED',outcome['state']);self.assertEqual('PR_CLOSED',outcome['code'])
        self.assertEqual(0,self.github.posts)


if __name__ == '__main__':
    unittest.main()

    def test_frozen_comment_only_policy_restricts_approval(self):
        with self.store.db:
            self.store.db.execute('CREATE TABLE review_integration_policy(event_id INTEGER PRIMARY KEY,document TEXT NOT NULL)')
            event=self.store.db.execute('SELECT MAX(id) FROM events').fetchone()[0]
            self.store.db.execute('INSERT INTO review_integration_policy VALUES(?,?)',(event,triage.encoded({'publication':'comment_only'})))
        with patch('approval.proposed',return_value=('APPROVE','EXPLICIT_PASS')):
            self.assertEqual('PUBLISHED',self.publisher.publish('example/project',12)['state'])
        policy=self.store.db.execute('SELECT effective,reason FROM github_review_policy WHERE event_id=?',(event,)).fetchone()
        self.assertEqual('COMMENT',policy['effective']);self.assertEqual('CONFIGURED_COMMENT_ONLY',policy['reason'])

    def test_unconfigured_tool_never_creates_github_write_or_local_submit_intent(self):
        from reviews import Publisher
        publisher=Publisher(self.store,self.github)
        with self.assertRaisesRegex(triage.AdapterError,'DELIVERY_TOOL_NOT_AUTHORIZED'):publisher.publish('example/project',12)
        self.assertEqual(0,self.github.posts)
        self.assertIsNone(self.store.db.execute("SELECT 1 FROM github_review_deliveries WHERE state='SUBMITTING'").fetchone())
