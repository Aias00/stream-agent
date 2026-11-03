import contextlib
import json
from pathlib import Path
import tempfile
import unittest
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
        self.publisher = Publisher(self.store, self.github)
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
        with self.assertRaisesRegex(ValueError, 'head changed'):
            self.publisher.publish('example/project', 12)
        self.assertEqual(0, self.github.posts)

    def test_collected_own_review_does_not_trigger_review_loop(self):
        self.publisher.publish('example/project', 12)
        self.payload['body'] = 'Discussion updated after review'
        self.add_event()
        self.publisher.publish('example/project', 12)
        self.assertEqual(1, self.github.posts)

    def test_new_unfinished_event_blocks_old_recommendation(self):
        self.payload['body'] = 'New input'
        self.store.enqueue(self.payload)
        with self.assertRaisesRegex(ValueError, 'Latest event'):
            self.publisher.publish('example/project', 12)
        self.assertEqual(0, self.github.posts)


if __name__ == '__main__':
    unittest.main()
