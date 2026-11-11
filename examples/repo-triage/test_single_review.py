import json
import unittest
from unittest.mock import patch
import triage
import single_review as single
import approval
import test_batched_review as fixtures

class SingleTest(unittest.TestCase):
    def setUp(self):
        self.f=fixtures.BatchTest();self.f.setUp();self.p=triage.Processor(self.f.store,self.f.api,version='10')
    def tearDown(self):self.f.tearDown()
    def prepare(self,plan):
        with patch('reviews.github_from_env',return_value=object()),patch('batched_review.capture',return_value=plan),patch('single_review.comparison_base',return_value=plan['base_sha']):return single.context_refs(self.p,self.f.row)
    def test_small_whole_pr_has_no_child_tasks_and_keeps_exact_patches(self):
        plan=fixtures.plan(2,2);refs=self.prepare(plan)
        evidence=approval.frozen_document(self.f.store,self.f.row)
        self.assertEqual(1,len(refs));self.assertEqual('WHOLE_PR',evidence['scope']);self.assertEqual(plan['files'],evidence['files'])
        self.assertEqual('FULL_DIFF',evidence['single_review']['mode']);self.assertEqual(0,self.f.store.db.execute('select count(*) from review_nodes').fetchone()[0]);self.assertEqual(0,self.f.api.calls)
        self.assertEqual(refs,self.prepare(plan));self.assertEqual(1,self.f.store.db.execute('select count(*) from review_plans').fetchone()[0])
    def test_followup_evidence_is_retained_in_whole_pr_attachment(self):
        row=dict(self.f.row);snapshot=json.loads(row['payload'])
        snapshot.update(analysis_request='Verify previously missing cross-file evidence.',previous_question='Which CI check failed?')
        row['payload']=triage.encoded(snapshot);self.f.row=row
        self.prepare(fixtures.plan(2,2))
        evidence=approval.frozen_document(self.f.store,row)
        self.assertEqual(snapshot['analysis_request'],evidence['follow_up']['analysis_request'])
        self.assertEqual(snapshot['previous_question'],evidence['follow_up']['previous_question'])

    def test_large_pr_requires_resource_access_and_never_truncates_into_passing_evidence(self):
        with self.assertRaises(triage.AdapterError) as error:self.prepare(fixtures.plan(20,500))
        self.assertEqual('REVIEW_SOURCE_REQUIRED',error.exception.code)
        self.assertIsNone(self.f.store.db.execute("select 1 from operations where op_key like '%.review-evidence'").fetchone())
    def test_large_pr_uses_same_task_bound_base_and_head_and_persists_full_diff(self):
        self.p.resource_sources={'example/project':'source'};original=self.f.api.request
        def request(method,path,body=None,key=None):
            if path=='/api/v1/resource-snapshots':return {'context_ref':{'resource_id':body['version'],'revision':1,'sha256':'f'*64},'deleted':False}
            return original(method,path,body,key)
        self.f.api.request=request;plan=fixtures.plan(20,500);refs=self.prepare(plan)
        self.assertEqual(3,len(refs));evidence=approval.frozen_document(self.f.store,self.f.row)
        self.assertEqual('VERSIONED_DIFF',evidence['single_review']['mode']);self.assertEqual(plan['files'],evidence['files'])
        body=json.loads(self.f.store.db.execute("select body from operations where op_key like '%.review-evidence'").fetchone()[0]);doc=json.loads(body['text']);self.assertNotIn('patch',doc['files'][0]);self.assertLess(len(body['text']),32000)
    def test_approval_requires_platform_coverage_not_a_model_claim(self):
        from types import SimpleNamespace
        row={'task_id':'task'};e={'single_review':{'mode':'VERSIONED_DIFF'},'resources':{'head':{'resource_id':'head'},'base':{'resource_id':'base'}}}
        api=SimpleNamespace(request=lambda *a:{'resource_diff_coverage':[]})
        self.assertFalse(single.require_read_coverage(api,self.f.store,row,e))
        api.request=lambda *a:{'resource_diff_coverage':[{'resource_id':'head','base_resource_id':'base','complete':True}]}
        self.assertTrue(single.require_read_coverage(api,self.f.store,row,e))

    def test_comparison_base_is_exact_merge_base_not_tip(self):
        from types import SimpleNamespace
        plan=fixtures.plan(1,1);github=SimpleNamespace(request=lambda *a:{'merge_base_commit':{'sha':'c'*40}})
        self.assertEqual('c'*40,single.comparison_base(plan,github))
        plan['files'][0]['diff_base_sha']='d'*40
        self.assertEqual('d'*40,single.comparison_base(plan,github))
