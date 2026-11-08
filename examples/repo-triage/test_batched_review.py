from testing_delivery_tools import AllowedTools
import contextlib
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import approval
import batched_review as batch
import triage


def plan(files=5,lines=180):
    return {'repository':'example/project','number':1,'head_sha':'a'*40,'base_sha':'b'*40,
            'partition_strategy':'whole-file-v2','partition_budget':batch.BUDGET,'title':'Review multiple files','description':'Cross-file change','complete_diff':True,'ci':{'passed':True},
            'files':[{'path':f'src/file{i}.py','patch':'@@ -1 +1 @@\n-'+('old '+str(i)+'\n')+'+'+('new '+str(i)+'\n')+' '+('context\n'*lines),
                      'status':'modified','available':True,'additions':1,'deletions':1} for i in range(files)],'coverage':[]}


def result(head='a'*40,verdict='PASS'):
    return {'summary':'Checked scoped changes and interactions.','category':'MAINTENANCE','priority':'P2','decision':'RECOMMENDATION',
            'question':'','reply_draft':'','next_steps':[],'evidence':['Scoped diff reviewed.'],'review_verdict':verdict,
            'review_reason':'No blocking issue in the supplied scope.','reviewed_head':head,'blocking_findings':[]}


class Api:
    def __init__(self):self.tasks={};self.keys={};self.calls=0;self.lose=False;self.failed=False
    def request(self,method,path,body=None,key=None):
        if method=='POST':
            if path.endswith('/cancel'):return {'status':'CANCELLED'}
            if key in self.keys:return self.keys[key]
            if path=='/api/v1/context-resources':
                receipt={'resource_id':'resource-'+str(len(self.keys)),'revision':1,'sha256':hashlib.sha256(body['text'].encode()).hexdigest()}
            elif path=='/api/v1/tasks':
                self.calls+=1;task_id='task-'+str(self.calls);self.tasks[task_id]=result();receipt={'id':task_id}
            else:raise AssertionError(path)
            self.keys[key]=receipt
            if self.lose and path=='/api/v1/tasks':self.lose=False;raise triage.AdapterError('REMOTE_TRANSPORT_FAILED')
            return receipt
        task_id=path.split('/')[4]
        if path.endswith('/usage'):
            return {'task_id':task_id,'complete':True,'model_calls':1,'missing_usage_calls':0,'known_input_tokens':2,'known_output_tokens':3,'known_total_tokens':5,'input_tokens':2,'output_tokens':3,'total_tokens':5}
        if path.endswith('/result'):return {'validation':'VALIDATED','data':self.tasks[task_id]}
        return {'status':'FAILED' if self.failed else 'COMPLETED'}


class BatchTest(unittest.TestCase):
    def setUp(self):
        self.directory=tempfile.TemporaryDirectory();self.store=triage.Store(Path(self.directory.name)/'inbox.sqlite')
        self.store.enqueue({'repository':'example/project','number':1,'kind':'PR','state':'open','head_sha':'a'*40,'title':'test','body':''})
        self.row=self.store.db.execute('SELECT e.*,i.kind,i.work_id,i.create_key FROM events e JOIN items i ON i.repo=e.repo AND i.number=e.number').fetchone()
        self.api=Api();self.processor=triage.Processor(self.store,self.api,version='5');batch.initialize(self.store)
    def tearDown(self):self.store.close();self.directory.cleanup()
    def advance(self):return batch.advance(self.processor,self.row)
    def complete(self):
        for _ in range(200):
            doc=self.advance()
            if doc is not None:return doc
        self.fail('Review did not converge')
    def freeze(self,doc):
        self.processor.mutation(self.row['event_key']+'.review-evidence','/api/v1/context-resources',{'text':triage.encoded(doc)})
    def test_new_strategy_reuses_code_reviews_on_ci_only_changes_but_approval_stays_gated(self):
        frozen=plan()|{'partition_strategy':'whole-file-v3'}
        with patch('reviews.github_from_env',return_value=object()),patch('batched_review.capture',return_value=frozen):self.advance()
        self.complete();before=self.api.calls
        self.store.reanalyze('example/project',1,'ci-only-update','CI status changed; source remains identical')
        self.row=self.store.db.execute('SELECT e.*,i.kind,i.work_id,i.create_key FROM events e JOIN items i ON i.repo=e.repo AND i.number=e.number ORDER BY e.id DESC LIMIT 1').fetchone()
        with patch('reviews.github_from_env',return_value=object()),patch('batched_review.capture',return_value=frozen|{'ci':{'passed':False}}):document=self.advance()
        self.assertIsNotNone(document);self.assertEqual(before,self.api.calls)
        self.assertFalse(document['ci']['passed'])
        self.assertTrue(all(n[0] for n in self.store.db.execute('SELECT reused_from FROM review_nodes WHERE event_id=?',(self.row['id'],))))
        self.freeze(document)
        evidence=batch.verified(self.store,self.row,document)
        self.assertEqual(('COMMENT','CI_NOT_PASSED'),approval.proposed(result(),{'head_sha':'a'*40},evidence))

    def test_reduction_uses_its_own_coverage_but_final_keeps_global_gate(self):
        raw=plan()|{'complete_diff':False}
        children=[{'node':'part-0','task_id':'task-0','result':triage.encoded(result()),'document':triage.encoded({'complete_diff':True})}]
        group=batch.summary_document(raw,children,'SYNTHESIS')
        self.assertTrue(group['complete_diff']);self.assertFalse(group['global_complete_diff'])
        self.assertFalse(batch.summary_document(raw,children,'FINAL')['complete_diff'])
        children[0]['document']=triage.encoded({'complete_diff':False})
        self.assertFalse(batch.summary_document(raw,children,'SYNTHESIS')['complete_diff'])

    def test_large_diff_lossless_and_each_attachment_bounded(self):
        raw=plan(12,400)
        for file in raw['files']:
            self.assertEqual(file['patch'],''.join(f['source_text'] for f in batch.fragments(file)))
        docs=batch.partitions(raw);self.assertGreater(len(docs),1)
        for doc in docs:self.assertLessEqual(batch.size(doc),batch.BUDGET)
        self.assertEqual({x['path'] for d in docs for x in d['files']},{x['path'] for x in raw['files']})

    def test_existing_legacy_plan_resumes_and_verifies_without_replanning(self):
        frozen=plan(2,500)|{'partition_strategy':'whole-file-v3'}
        text=triage.encoded(frozen)
        with self.store.db:
            self.store.db.execute('INSERT INTO review_plans VALUES(?,?,?)',(self.row['id'],text,hashlib.sha256(text.encode()).hexdigest()))
            for index,doc in enumerate(batch.partitions(frozen)):
                self.store.db.execute('INSERT INTO review_nodes(event_id,node,level,document) VALUES(?,?,0,?)',(self.row['id'],f'part-{index}',triage.encoded(doc)))
        with patch('batched_review.capture') as capture,patch('review_policy.prepare') as prepare:
            final=self.complete();capture.assert_not_called();prepare.assert_not_called()
        self.freeze(final)
        self.assertTrue(batch.verified(self.store,self.row,final)['all_parts_passed'])
        self.assertEqual(text,self.store.db.execute('SELECT document FROM review_plans').fetchone()[0])
    def test_whole_file_first_and_adjacent_context_for_oversize_files(self):
        raw=plan(1,1);raw['files'][0]['patch']='@@ -1 +1 @@\n-a\n+'+'x'*6000+'\n'
        documents=batch.partitions(raw)
        self.assertEqual(1,len(documents));self.assertEqual(raw['files'][0]['patch'],documents[0]['files'][0]['patch'])
        raw['files'][0]['patch']+='@@ -4 +4 @@\n-old\n+'+'y'*9000+'\n'
        documents=batch.partitions(raw)
        self.assertGreater(len(documents),1)
        self.assertTrue(all('neighbor_context' in f for doc in documents for f in doc['files']))
        self.assertTrue(all(batch.size(doc)<=batch.BUDGET for doc in documents))

    def test_large_single_hunk_unicode_and_long_line_are_not_dropped(self):
        file=plan(1,2)['files'][0];file['patch']='@@ -1 +1 @@\n-old\n+'+'数据'*5000+'\n'
        fragments=batch.fragments(file)
        self.assertEqual(file['patch'],''.join(f['source_text'] for f in fragments))
        self.assertGreater(len(fragments),2);self.assertTrue(any('line_fragment' in f for f in fragments))
    def test_restart_resumes_without_duplicate_task_and_final_gate_passes(self):
        with patch('reviews.github_from_env',return_value=object()),patch('batched_review.capture',return_value=plan()):
            self.assertIsNone(self.advance())
        self.processor=triage.Processor(self.store,self.api,version='5')
        doc=self.complete();self.freeze(doc)
        evidence=batch.verified(self.store,self.row,approval.frozen_document(self.store,self.row))
        self.assertTrue(evidence['complete_diff']);self.assertLessEqual(batch.size(doc),batch.BUDGET)
        count=self.store.db.execute('SELECT COUNT(*) FROM review_nodes').fetchone()[0]
        self.assertEqual(count,self.api.calls)
    def test_lost_task_response_replays_stable_key(self):
        self.api.lose=True
        with patch('reviews.github_from_env',return_value=object()),patch('batched_review.capture',return_value=plan()):
            with self.assertRaises(triage.AdapterError):self.advance()
        doc=self.complete();self.assertTrue(doc['all_parts_passed'])
        self.assertEqual(self.api.calls,self.store.db.execute('SELECT COUNT(*) FROM review_nodes').fetchone()[0])
    def test_old_lost_dispatch_intent_is_replayed_without_new_metadata(self):
        self.api.lose=True
        with patch('reviews.github_from_env',return_value=object()),patch('batched_review.capture',return_value=plan()):
            with self.assertRaises(triage.AdapterError):self.advance()
        operation=self.store.db.execute("SELECT * FROM operations WHERE path='/api/v1/tasks'").fetchone()
        body=json.loads(operation['body']);body['business_reference'].pop('correlation_id');body['business_reference'].pop('step_id')
        with self.store.db:
            self.store.db.execute('UPDATE operations SET body=?,fingerprint=? WHERE op_key=?',(triage.encoded(body),triage.digest(body),operation['op_key']))
        self.complete()
        restored=json.loads(self.store.db.execute('SELECT body FROM operations WHERE op_key=?',(operation['op_key'],)).fetchone()[0])
        self.assertNotIn('correlation_id',restored['business_reference'])
        self.assertEqual(self.api.calls,self.store.db.execute('SELECT COUNT(*) FROM review_nodes').fetchone()[0])

    def test_fresh_partition_plan_persists_final_correlation_before_dispatching(self):
        import correlation
        with patch('reviews.github_from_env',return_value=object()),patch('batched_review.capture',return_value=plan()):self.advance()
        row=self.store.db.execute('SELECT * FROM events WHERE id=?',(self.row['id'],)).fetchone()
        self.assertEqual('DISPATCHING',row['state'])
        self.assertEqual(row['event_key'],correlation.final_reference(self.store,row)['correlation_id'])
        for operation in self.store.db.execute("SELECT body FROM operations WHERE path='/api/v1/tasks'"):
            reference=json.loads(operation['body'])['business_reference']
            self.assertEqual(row['event_key'],reference['correlation_id'])
            self.assertTrue(reference['step_id'].startswith('part-'))

    def test_one_inconclusive_partition_prevents_approval_even_if_final_claims_pass(self):
        with patch('reviews.github_from_env',return_value=object()),patch('batched_review.capture',return_value=plan()):self.advance()
        next(iter(self.api.tasks.values()))['review_verdict']='INCONCLUSIVE'
        doc=self.complete();self.freeze(doc)
        evidence=batch.verified(self.store,self.row,doc)
        self.assertTrue(evidence['complete_diff']);self.assertFalse(evidence['all_parts_passed'])
        self.assertEqual('COMMENT',approval.proposed(result(),json.loads(self.row['payload']),evidence)[0])
    def test_summary_tree_reduces_many_partitions(self):
        with patch('reviews.github_from_env',return_value=object()),patch('batched_review.capture',return_value=plan(30,600)):
            self.advance()
        # Representative valid verbose summaries force hierarchical synthesis.
        for task in self.api.tasks.values():task['summary']='S'*350;task['review_reason']='R'*250
        original=self.api.request
        def request(method,path,body=None,key=None):
            value=original(method,path,body,key)
            if method=='POST' and path=='/api/v1/tasks':
                self.api.tasks[value['id']]['summary']='S'*350;self.api.tasks[value['id']]['review_reason']='R'*250
            return value
        self.api.request=request
        doc=self.complete();self.assertTrue(doc['all_parts_passed'])
        self.assertGreater(self.store.db.execute('SELECT MAX(level) FROM review_nodes').fetchone()[0],0)
    def test_retry_is_durable_delayed_and_output_limit_changes_only_retry_prompt(self):
        self.api.failed=True
        original=self.api.request
        def request(method,path,body=None,key=None):
            value=original(method,path,body,key)
            if method=='GET' and not path.endswith(('/usage','/result')):value['error']='MODEL_OUTPUT_LIMIT'
            return value
        self.api.request=request
        with patch('reviews.github_from_env',return_value=object()),patch('batched_review.capture',return_value=plan(1,1)),patch('batched_review.time.time',return_value=1000):
            self.advance();self.advance();self.advance()
        self.assertEqual(1,self.api.calls)
        node=self.store.db.execute('SELECT * FROM review_nodes').fetchone()
        self.assertEqual('MODEL_OUTPUT_LIMIT',node['failure_code']);self.assertGreaterEqual(node['retry_at'],1030)
        with patch('batched_review.time.time',return_value=1061):self.advance()
        self.assertEqual(2,self.api.calls)
        bodies=[json.loads(r[0]) for r in self.store.db.execute("SELECT body FROM operations WHERE path='/api/v1/tasks' ORDER BY op_key")]
        self.assertNotIn('Previous attempt',bodies[0]['input']['text'])
        self.assertIn('Previous attempt',bodies[1]['input']['text'])
        self.assertEqual(bodies[0]['context_refs'],bodies[1]['context_refs'])

    def test_v9_doubles_completion_limit_without_changing_result_contract(self):
        root=Path(__file__).parent
        old=json.loads((root/'capability-v8.json').read_text())
        cap=json.loads((root/'capability-v9.json').read_text())
        agent=json.loads((root/'agent-v9.json').read_text())
        profile=json.loads((root/'execution-profile-v9.json').read_text())
        self.assertEqual(old['resultSchema'],cap['resultSchema'])
        self.assertEqual(old['inputSchema'],cap['inputSchema'])
        self.assertEqual(24000,agent['maxOutputTokens']);self.assertEqual(24000,profile['maxOutputTokens'])
        self.assertEqual(88000,agent['maxRunTokens']);self.assertEqual(88000,profile['maxRunTokens'])
        self.assertEqual(profile['id'],cap['executionProfileId'])
        self.assertIn('9',triage.PARTITIONED_REVIEW_VERSIONS)

    def test_v7_publication_preserves_schema_and_adds_reasoning_headroom(self):
        root=Path(__file__).parent
        previous=json.loads((root/'capability-v6.json').read_text())
        capability=json.loads((root/'capability-v7.json').read_text())
        agent=json.loads((root/'agent-v7.json').read_text())
        profile=json.loads((root/'execution-profile-v7.json').read_text())
        self.assertEqual(previous['resultSchema'],capability['resultSchema'])
        self.assertEqual(profile['id'],capability['executionProfileId'])
        self.assertEqual(profile['id'],agent['executionProfileId'])
        self.assertEqual(12000,agent['maxOutputTokens'])
        self.assertEqual(agent['maxOutputTokens'],profile['maxOutputTokens'])
        self.assertLess(profile['generationSeconds'],capability['deadlineSeconds'])

    def test_auth_failure_blocks_without_manufacturing_a_review(self):
        original=self.api.request
        self.api.failed=True
        def request(method,path,body=None,key=None):
            value=original(method,path,body,key)
            if method=='GET' and not path.endswith(('/usage','/result')):value['error']='MODEL_AUTH_REJECTED'
            return value
        self.api.request=request
        with patch('reviews.github_from_env',return_value=object()),patch('batched_review.capture',return_value=plan(1,1)):
            self.advance();document=self.advance()
        self.assertEqual(1,self.api.calls);self.assertIsNone(document)
        self.assertEqual('RECOVERY_BLOCKED',self.store.db.execute('SELECT state FROM review_nodes').fetchone()['state'])

    def test_execution_failure_has_bounded_delayed_retries_and_preserves_all_usage(self):
        self.api.failed=True
        with patch('reviews.github_from_env',return_value=object()),patch('batched_review.capture',return_value=plan(1,1)):self.advance()
        with patch('batched_review.time.time',side_effect=range(2000000000,2001000000,2000)):
            for _ in range(20):doc=self.advance()
        self.assertIsNone(doc)
        self.assertEqual(5,self.api.calls)
        rows=triage.status(self.store,self.api)
        self.assertEqual(5,rows[0]['review_usage']['tasks']);self.assertEqual(25,rows[0]['review_usage']['total_tokens'])
        self.assertEqual(25,rows[0]['item_usage']['total_tokens'])
    def test_final_review_approves_only_after_complete_partition_ledger(self):
        from reviews import Publisher
        with patch('reviews.github_from_env',return_value=object()),patch('batched_review.capture',return_value=plan()):self.advance()
        doc=self.complete();self.freeze(doc)
        self.store.update(self.row['id'],state='DONE',task_id='final-task',result=triage.encoded(result()))
        class GitHub:
            def __init__(self):self.reviews=[]
            def request(self,method,path,body=None):
                if path=='/user':return {'id':7}
                if method=='POST':
                    value={'id':8,'state':approval.STATES[body['event']],'commit_id':body['commit_id'],'body':body['body'],'user':{'id':7},'html_url':'https://github.com/example/project/pull/1#pullrequestreview-8'}
                    self.reviews.append(value);return value
                if '/reviews?' in path:return self.reviews
                return {'state':'open','head':{'sha':'a'*40},'base':{'sha':'b'*40},'user':{'id':8},'mergeable':True}
        github=GitHub()
        with patch('approval.ci',return_value={'passed':True}):
            receipt=Publisher(self.store,github,tools=AllowedTools()).publish('example/project',1)
        self.assertEqual('APPROVE',receipt['action']);self.assertEqual('APPROVED',github.reviews[0]['state'])

    def test_missing_partition_or_tampered_plan_cannot_pass_coverage_gate(self):
        with patch('reviews.github_from_env',return_value=object()),patch('batched_review.capture',return_value=plan()):self.advance()
        doc=self.complete()
        self.assertTrue(batch.verified(self.store,self.row,doc)['complete_diff'])
        self.store.db.execute("DELETE FROM review_nodes WHERE event_id=? AND node='part-0'",(self.row['id'],))
        self.assertIsNone(batch.verified(self.store,self.row,doc))

    def test_cancel_reconciles_unknown_submission_before_cancelling_children(self):
        self.api.lose=True
        with patch('reviews.github_from_env',return_value=object()),patch('batched_review.capture',return_value=plan()):
            with self.assertRaises(triage.AdapterError):self.advance()
        batch.cancel(self.processor,self.row)
        self.assertEqual(1,self.api.calls)
        self.assertEqual({'CANCELLED'},{r[0] for r in self.store.db.execute('SELECT state FROM review_nodes')})
        batch.cancel(self.processor,self.row)
        self.assertEqual(1,self.api.calls)

    def test_identical_passing_partitions_are_reused_but_changed_evidence_is_not(self):
        frozen=plan()
        with patch('reviews.github_from_env',return_value=object()),patch('batched_review.capture',return_value=frozen):self.advance()
        self.complete();before=self.api.calls
        self.store.reanalyze('example/project',1,'reuse-same-evidence','Recheck identical evidence')
        self.row=self.store.db.execute('SELECT e.*,i.kind,i.work_id,i.create_key FROM events e JOIN items i ON i.repo=e.repo AND i.number=e.number ORDER BY e.id DESC LIMIT 1').fetchone()
        with patch('reviews.github_from_env',return_value=object()),patch('batched_review.capture',return_value=frozen):doc=self.advance()
        self.assertIsNotNone(doc);self.assertEqual(before,self.api.calls)
        self.assertTrue(all(n[0] for n in self.store.db.execute('SELECT reused_from FROM review_nodes WHERE event_id=?',(self.row['id'],))))
        self.store.reanalyze('example/project',1,'changed-evidence','Source changed')
        self.row=self.store.db.execute('SELECT e.*,i.kind,i.work_id,i.create_key FROM events e JOIN items i ON i.repo=e.repo AND i.number=e.number ORDER BY e.id DESC LIMIT 1').fetchone()
        changed=frozen|{'files':[f|{'patch':f['patch']+'+new evidence\n'} for f in frozen['files']]}
        with patch('reviews.github_from_env',return_value=object()),patch('batched_review.capture',return_value=changed):self.advance()
        self.assertGreater(self.api.calls,before)

    def test_budget_counts_utf8_and_http_json_escaping(self):
        doc={'scope':'PARTITION','files':[{'path':'unicode.py','patch':'@@ -1 +1 @@\n-a\n+'+'数据\\"'*500}]}
        attachment=triage.encoded({'text':batch.render(doc)})
        actual=len(triage.encoded({'content':attachment}).encode())
        self.assertGreaterEqual(batch.size(doc),actual)
        self.assertIn(doc['files'][0]['patch'],batch.render(doc))

    def test_plan_is_frozen_and_not_recollected(self):
        with patch('reviews.github_from_env',return_value=object()),patch('batched_review.capture',return_value=plan()):self.advance()
        with patch('reviews.github_from_env',side_effect=AssertionError('must use frozen plan')):self.complete()
        state=self.store.db.execute('SELECT state FROM events').fetchone()[0];self.assertEqual('DISPATCHING',state)


class CaptureTest(unittest.TestCase):
    def test_files_are_paginated_and_head_race_rejected(self):
        snapshot={'repository':'a/b','number':1,'head_sha':'a'*40,'title':'test'}
        class GitHub:
            def __init__(self):self.live_calls=0;self.changed=False
            def request(self,method,path):
                if '/files?' in path:
                    n=100 if path.endswith('page=1') else 2
                    return [{'filename':path+str(i),'patch':'@@ -1 +1 @@\n-a\n+b','additions':1,'deletions':1} for i in range(n)]
                self.live_calls+=1
                return {'head':{'sha':'c'*40 if self.changed and self.live_calls>1 else 'a'*40},'base':{'sha':'b'*40},'changed_files':102}
        with patch('approval.ci',return_value={'passed':True}):
            doc=batch.capture(GitHub(),snapshot);self.assertEqual(102,len(doc['files']));self.assertTrue(doc['complete_diff'])
            github=GitHub();github.changed=True
            with self.assertRaises(triage.AdapterError):batch.capture(github,snapshot)
