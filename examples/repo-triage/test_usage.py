import contextlib
import tempfile
from pathlib import Path
import unittest
import triage


def usage(task, complete=True):
    return {'task_id': task, 'model_calls': 2, 'missing_usage_calls': 0 if complete else 1,
            'complete': complete, 'known_input_tokens': 10, 'known_output_tokens': 20,
            'known_total_tokens': 30, 'input_tokens': 10 if complete else None,
            'output_tokens': 20 if complete else None, 'total_tokens': 30 if complete else None}


class UsageTest(unittest.TestCase):
    def test_refresh_caches_and_aggregates_unique_tasks_including_failed(self):
        with tempfile.TemporaryDirectory() as directory, contextlib.closing(triage.Store(Path(directory) / 'db')) as store:
            payload = {'repository': 'example/project', 'kind': 'PR', 'number': 12, 'title': 'Review', 'state': 'open'}
            for i, task in enumerate(['a', 'a', 'b']):
                store.enqueue(payload | {'body': str(i)})
                store.update(i+1, task_id=task, state='DONE' if task == 'a' else 'FAILED')
            class Api:
                calls = []
                def request(self, method, path):
                    self.calls.append(path)
                    task = path.split('/')[-2]
                    return usage(task, task == 'a')
            api = Api()
            rows = triage.status(store, api)
            self.assertEqual(2, len(api.calls))
            self.assertEqual(2, rows[0]['item_usage']['tasks'])
            self.assertEqual(60, rows[0]['item_usage']['known_total_tokens'])
            self.assertIsNone(rows[0]['item_usage']['total_tokens'])
            self.assertEqual(1, rows[0]['item_usage']['missing_usage_calls'])
            self.assertEqual(rows, triage.status(store))
            store.db.execute('DELETE FROM task_usage WHERE task_id=?', ('b',))
            self.assertEqual(1, triage.status(store)[0]['item_usage']['unavailable_tasks'])

    def test_complete_total_and_published_review_are_linked(self):
        from reviews import Publisher
        with tempfile.TemporaryDirectory() as directory, contextlib.closing(triage.Store(Path(directory) / 'db')) as store:
            store.enqueue({'repository': 'example/project', 'kind': 'PR', 'number': 12, 'title': 'Review', 'state': 'open'})
            store.update(1, task_id='a', state='DONE')
            Publisher(store, None)
            store.db.execute("INSERT INTO github_reviews VALUES(?,?,?,?,?,?,?)", (1, 'body', 'a'*40, 7, 'PUBLISHED', 123, 'https://github.com/example/project/pull/12#pullrequestreview-123'))
            class Api:
                def request(self, method, path):
                    return usage('a')
            row = triage.status(store, Api())[0]
            self.assertEqual(30, row['item_usage']['total_tokens'])
            self.assertEqual(123, row['review']['review_id'])
            self.assertEqual(30, row['usage']['total_tokens'])

    def test_missing_usage_is_not_zero_and_invalid_responses_rejected(self):
        triage.validate_usage(usage('a', False), 'a')
        for value in [usage('foreign'), usage('a') | {'complete': True, 'missing_usage_calls': 1},
                      usage('a', False) | {'total_tokens': 0}]:
            with self.assertRaises(ValueError):
                triage.validate_usage(value, 'a')


if __name__ == '__main__':
    unittest.main()
