import contextlib
import json
from pathlib import Path
import tempfile
import unittest
import analytics
import reviews
import triage


class AnalyticsTest(unittest.TestCase):
    def test_old_head_receipt_does_not_count_as_current_delivery_and_repository_is_scoped(self):
        with tempfile.TemporaryDirectory() as tmp,contextlib.closing(triage.Store(Path(tmp)/'db')) as store:
            store.enqueue({'repository':'a/repo','number':1,'kind':'PR','state':'open','title':'old','head_sha':'a'*40})
            reviews.Publisher(store,object())
            with store.db:
                store.db.execute("INSERT INTO github_review_deliveries(event_id,action,body,commit_sha,author_id,state,review_id,url) VALUES(1,'APPROVE','body',?,1,'PUBLISHED',123,'https://github.com/a/repo')",('a'*40,))
            store.enqueue({'repository':'a/repo','number':1,'kind':'PR','state':'open','title':'new','head_sha':'b'*40})
            store.enqueue({'repository':'b/repo','number':2,'kind':'ISSUE','state':'open','title':'other'})
            before=store.db.total_changes;value=analytics.snapshot(store.db,'a/repo')
            self.assertEqual(before,store.db.total_changes)
            self.assertEqual(1,value['items_count']);self.assertEqual(0,value['current_head_published_items'])
            self.assertIsNone(value['delivery_cohort']['mean_tokens_per_delivered_item'])
            self.assertEqual('b'*40,value['rankings'][0]['head_sha'])
            self.assertEqual(2,analytics.snapshot(store.db)['items_count'])
            self.assertEqual(0,analytics.snapshot(store.db,'missing/repo')['items_count'])
            with self.assertRaises(ValueError):analytics.snapshot(store.db,top=0)


if __name__=='__main__':unittest.main()
