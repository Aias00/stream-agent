from testing_delivery_tools import AllowedTools
import contextlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import triage
import approval
import batched_review as batch
import bootstrap
from test_batched_review import Api,plan,result
from test_reviews import GitHub
from reviews import Publisher


class LongReviewTest(unittest.TestCase):
    def test_v6_contract_and_business_validator_accept_full_unicode_results(self):
        cap=json.loads(Path(__file__).with_name('capability-v6.json').read_text())
        values=result()|{'summary':'审'*2000,'review_reason':'理'*2000,'reply_draft':'🙂'*8000}
        self.assertEqual(values,triage.validate_result(values))
        for name in ('summary','review_reason','reply_draft'):
            self.assertEqual(len(values[name]),cap['resultSchema']['properties'][name]['maxLength'])
            self.assertEqual(values[name]+'x',triage.validate_result(values|{name:values[name]+'x'})[name])

    def test_complete_body_is_published_and_replayed_without_truncation(self):
        with tempfile.TemporaryDirectory() as directory,contextlib.closing(triage.Store(Path(directory)/'inbox.sqlite')) as store:
            store.enqueue({'repository':'example/project','number':12,'kind':'PR','title':'Long review','state':'open','head_sha':'a'*40})
            value=result()|{'summary':'摘要'*1000,'review_reason':'理由'*1000,'reply_draft':'正文'*3998+'END!','review_verdict':'INCONCLUSIVE'}
            store.update(1,state='DONE',result=triage.encoded(value),task_id='task')
            github=GitHub();publisher=Publisher(store,github,tools=AllowedTools())
            self.assertEqual('PUBLISHED',publisher.publish('example/project',12)['state'])
            body=github.reviews[0]['body']
            for name in ('summary','review_reason','reply_draft'):self.assertIn(value[name],body)
            publisher.publish('example/project',12);self.assertEqual(1,github.posts)
            self.assertEqual(value,json.loads(store.db.execute('SELECT result FROM events').fetchone()[0]))

    def test_long_partition_results_reduce_without_changing_originals(self):
        class LongApi(Api):
            def request(self,method,path,body=None,key=None):
                value=super().request(method,path,body,key)
                if method=='POST' and path=='/api/v1/tasks':
                    self.tasks[value['id']]=result()|{'summary':'摘'*2000,'review_reason':'理'*2000,'reply_draft':'文'*8000}
                return value
        with tempfile.TemporaryDirectory() as directory,contextlib.closing(triage.Store(Path(directory)/'inbox.sqlite')) as store:
            store.enqueue({'repository':'example/project','number':1,'kind':'PR','title':'Long review','state':'open','head_sha':'a'*40})
            row=store.db.execute('SELECT e.*,i.kind FROM events e JOIN items i ON i.repo=e.repo AND i.number=e.number').fetchone()
            api=LongApi();processor=triage.Processor(store,api,version='6');raw=plan(files=6,lines=700)
            # Keep separate module scopes so full child results still exercise
            # hierarchical reduction with the larger partition input window.
            for index,file in enumerate(raw['files']):file['path']=f'module{index}/source.py'
            with patch('reviews.github_from_env',return_value=object()),patch('batched_review.capture',return_value=raw):
                for _ in range(100):
                    final=batch.advance(processor,row)
                    if final is not None:break
                else:self.fail('Long review reduction did not converge')
            self.assertTrue(final['all_parts_passed']);self.assertLessEqual(batch.size(final),batch.LONG_REVIEW_BUDGET)
            self.assertGreater(store.db.execute('SELECT MAX(level) FROM review_nodes').fetchone()[0],0)
            for n in store.db.execute('SELECT result FROM review_nodes'):
                value=json.loads(n[0]);self.assertEqual(2000,len(value['summary']));self.assertEqual(8000,len(value['reply_draft']))

if __name__=='__main__':unittest.main()
