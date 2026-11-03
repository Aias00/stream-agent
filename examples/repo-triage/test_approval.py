import hashlib
import json
import unittest
from unittest.mock import patch
import approval
import triage
from test_reviews import ReviewTest


class ExplicitReviewTest(ReviewTest):
    def explicit(self, verdict='PASS'):
        row=self.store.db.execute('SELECT * FROM events ORDER BY id DESC LIMIT 1').fetchone()
        result=json.loads(row['result']) | {'review_verdict':verdict,'review_reason':'Reviewed complete change','reviewed_head':self.github.sha,'blocking_findings':[]}
        if verdict=='NEEDS_CHANGES':result['blocking_findings']=[{'path':'a.py','line':1,'side':'RIGHT','severity':'HIGH','message':'Concrete defect'}]
        self.store.update(row['id'],result=triage.encoded(result))
        evidence={'head_sha':self.github.sha,'complete_diff':True,'ci':{'passed':True},'files':[{'path':'a.py','patch':'@@ -1 +1 @@\n-old\n+new'}]}
        text=triage.encoded(evidence);body={'text':text};receipt={'sha256':hashlib.sha256(text.encode()).hexdigest()}
        with self.store.db:
            self.store.db.execute('INSERT OR REPLACE INTO operations(op_key,path,fingerprint,body,receipt) VALUES(?,?,?,?,?)',(row['event_key']+'.review-evidence','/api/v1/context-resources','test',triage.encoded(body),triage.encoded(receipt)))
        original=self.github.request
        def request(method,path,body=None):
            if method=='POST':
                try:value=original(method,path,body)
                except RuntimeError:
                    self.github.reviews[-1]['state']=approval.STATES[body['event']]
                    raise
                value['state']=approval.STATES[body['event']];return value
            value=original(method,path,body)
            if isinstance(value,dict) and 'head' in value:value.update(mergeable=True,user={'id':8})
            return value
        self.github.request=request
        return result,evidence

    def test_explicit_pass_approves_and_reconciles_lost_response(self):
        self.explicit();self.github.lose_receipt=True
        with patch('approval.ci',return_value={'passed':True}):
            with self.assertRaises(RuntimeError):self.publisher.publish('example/project',12)
            value=self.publisher.publish('example/project',12)
        self.assertEqual('APPROVE',value['action']);self.assertEqual(1,self.github.posts)
        self.assertEqual('APPROVED',self.github.reviews[0]['state'])

    def test_old_comment_does_not_block_new_approval(self):
        self.publisher.publish('example/project',12)
        self.payload['body']='Fresh explicit review';self.add_event();self.explicit()
        with patch('approval.ci',return_value={'passed':True}):value=self.publisher.publish('example/project',12)
        self.assertEqual('APPROVE',value['action']);self.assertEqual(2,self.github.posts)
        self.assertEqual(2,self.store.db.execute('SELECT COUNT(*) FROM github_review_deliveries').fetchone()[0])

    def test_verified_blocker_requests_changes(self):
        self.explicit('NEEDS_CHANGES')
        value=self.publisher.publish('example/project',12)
        self.assertEqual('REQUEST_CHANGES',value['action'])

    def test_evidence_and_ci_gates(self):
        result,evidence=self.explicit();snapshot=self.payload
        self.assertEqual(('APPROVE','EXPLICIT_PASS'),approval.proposed(result,snapshot,evidence))
        for changed in (None,evidence|{'complete_diff':False},evidence|{'head_sha':'b'*40},evidence|{'ci':{'passed':False}}):
            self.assertEqual('COMMENT',approval.proposed(result,snapshot,changed)[0])
        result['reviewed_head']='b'*40
        self.assertEqual('COMMENT',approval.proposed(result,snapshot,evidence)[0])

    def test_live_gates(self):
        live={'user':{'id':8},'draft':False,'mergeable':True}
        for changed in (live|{'draft':True},live|{'user':{'id':7}},live|{'mergeable':None},live|{'mergeable':False}):
            self.assertEqual('COMMENT',approval.live_gate(self.github,'example/project',self.github.sha,'APPROVE',7,changed)[0])
        with patch('approval.ci',return_value={'passed':False}):self.assertEqual('COMMENT',approval.live_gate(self.github,'example/project',self.github.sha,'APPROVE',7,live)[0])

    def test_output_validation(self):
        result,_=self.explicit();triage.validate_result(result)
        for change in ({'review_verdict':'APPROVE'},{'review_reason':''},{'reviewed_head':'bad'},{'blocking_findings':[{}]}):
            with self.assertRaises(ValueError):triage.validate_result(result|change)


class EvidenceTest(unittest.TestCase):
    def test_truncated_or_binary_diff_never_complete(self):
        self.assertFalse(approval.complete_patch({'patch':'@@ -1 +1 @@\n-a\n+b','additions':2,'deletions':1}))
        self.assertFalse(approval.complete_patch({'additions':0,'deletions':0}))
        self.assertTrue(approval.complete_patch({'patch':'@@ -1 +1 @@\n-a\n+b','additions':1,'deletions':1}))

    def test_budget_marks_evidence_incomplete(self):
        class Github:
            def request(self,method,path):
                if '/files?' in path:return [{'filename':'a','patch':'@@ -0,0 +1 @@\n+'+'a'*9000,'additions':1,'deletions':0}]
                return {'head':{'sha':'a'*40},'changed_files':1}
        with patch('approval.ci',return_value={'passed':True}):
            evidence=approval.document(Github(),{'repository':'a/b','number':1,'head_sha':'a'*40,'title':'test'})
        self.assertFalse(evidence['complete_diff'])
        self.assertLess(len(triage.encoded({'text':triage.encoded(evidence)}).encode('utf-16-le'))//2,approval.MAX_EVIDENCE)

class FrozenEvidenceTest(unittest.TestCase):
    def test_retry_uses_same_attachment_without_refetching_github(self):
        import tempfile
        import contextlib
        from pathlib import Path
        with tempfile.TemporaryDirectory() as directory, contextlib.closing(triage.Store(Path(directory)/'inbox.sqlite')) as store:
            store.enqueue({'repository':'a/b','number':1,'kind':'PR','head_sha':'a'*40,'title':'test','body':'','state':'open'})
            row=store.db.execute('SELECT e.*,i.kind FROM events e JOIN items i ON i.repo=e.repo AND i.number=e.number').fetchone()
            class Api:
                def __init__(self):self.calls=0
                def request(self,method,path,body,key=None):
                    self.calls+=1
                    return {'resource_id':'resource','revision':1,'sha256':hashlib.sha256(body['text'].encode()).hexdigest()}
            api=Api();processor=triage.Processor(store,api,version='4')
            evidence={'head_sha':'a'*40,'complete_diff':True,'ci':{'passed':True}}
            with patch('reviews.github_from_env',return_value=object()),patch('approval.document',return_value=evidence):
                first=processor.source_refs(row)
            with patch('reviews.github_from_env',side_effect=AssertionError('must not refetch')):
                second=processor.source_refs(row)
            self.assertEqual(first,second);self.assertEqual(1,api.calls)
            self.assertEqual(evidence,approval.frozen_document(store,row))

    def test_ci_needs_actual_success_and_full_coverage(self):
        class GitHub:
            def __init__(self,checks,status):self.checks=checks;self.status=status
            def request(self,method,path):return self.checks if 'check-runs' in path else self.status
        success={'status':'completed','conclusion':'success'}
        for checks,status,expected in [
            ({'check_runs':[]},{'statuses':[]},False),
            ({'check_runs':[success],'total_count':2},{'statuses':[]},False),
            ({'check_runs':[success]},{'statuses':[]},True),
            ({'check_runs':[success]},{'statuses':[{'state':'pending'}]},False),
            ({'check_runs':[{'status':'completed','conclusion':'skipped'}]},{'statuses':[]},False)]:
            self.assertEqual(expected,approval.ci(GitHub(checks,status),'a/b','a'*40)['passed'])
