import contextlib
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch,Mock

import batched_review as batch
import review_policy as policy
import triage
from test_batched_review import plan


class PolicyTest(unittest.TestCase):
    def test_classification_and_full_license_evidence(self):
        raw=plan(1,1)
        raw['files']=[raw['files'][0]|{'path':'dist/licenses/LICENSE-bundled.txt','patch':'@@ -1 +1 @@\n-old\n+'+'license text\n'*4000},
                      raw['files'][0]|{'path':'src/main.py'}]
        prepared=policy.prepare(raw,'8');docs=batch.partitions(prepared)
        self.assertEqual({'license':1,'source':1},prepared['planning']['file_categories'])
        self.assertEqual(len(docs),prepared['planning']['partition_tasks'])
        self.assertTrue(all(batch.size(d)<=48000 for d in docs))
        self.assertLess(len(docs),len(batch.partitions(raw)))
        for original in raw['files']:
            views=[f for d in docs for f in d['files'] if f['path']==original['path']]
            if 'LICENSE' in original['path']:
                self.assertTrue(all(d['review_category']=='license' for d in docs if any(f['path']==original['path'] for f in d['files'])))
            offset=0
            for view in views:
                if 'source_span' not in view:
                    self.assertEqual(original['patch'],view['patch']);offset=len(original['patch']);continue
                span=view['source_span'];self.assertEqual(offset,span['start'])
                source=original['patch'][span['start']:span['end']]
                self.assertTrue(view['patch'].endswith(source))
                self.assertEqual(hashlib.sha256(source.encode()).hexdigest(),span['sha256'])
                offset=span['end']
            self.assertEqual(len(original['patch']),offset)
        self.assertTrue(all('review_focus' in d for d in docs))

    def test_escaped_unicode_long_lines_fit_without_dropping_bytes(self):
        raw=plan(1,1);raw['files'][0]['patch']='@@ -1 +1 @@\n-old\n+'+'数据\\"'*6000+'\n'
        prepared=policy.prepare(raw,'5');docs=batch.partitions(prepared)
        self.assertTrue(all(batch.size(d)<=batch.BUDGET for d in docs))
        fragments=batch.fragments(raw['files'][0],fragment_limit=5000)
        self.assertEqual(raw['files'][0]['patch'],''.join(f['source_text'] for f in fragments))

    def test_compact_render_keeps_patch_and_persistent_audit_but_removes_hash_from_prompt(self):
        raw=plan(1,1);raw['files'][0]['patch']='@@ -1 +1 @@\n-old\n+'+'license text\n'*5000
        prepared=policy.prepare(raw,'9');docs=batch.partitions(prepared)
        self.assertEqual('typed-lossless-v5',prepared['partition_strategy'])
        for doc in docs:
            text=batch.render(doc)
            for file in doc['files']:
                self.assertIn(file['patch'],text)
                if 'source_span' in file:
                    self.assertNotIn(file['source_span']['sha256'],text)
                    self.assertIn('sha256',file['source_span'])
            old=doc|{'evidence_render':'legacy'}
            self.assertLess(len(text),len(batch.render(old)))
        frozen=prepared|{'partition_strategy':'typed-lossless-v4'}
        self.assertTrue(all('evidence_render' not in d for d in batch.partitions(frozen)))

    def test_frozen_legacy_partition_documents_are_unchanged(self):
        for strategy in ('whole-file-v1','whole-file-v2','whole-file-v3'):
            raw=plan(2,800)|{'partition_strategy':strategy}
            before=batch.partitions(raw)
            policy.prepare(raw,'8')
            self.assertEqual(before,batch.partitions(raw))
            self.assertNotIn('planning',raw)

    def test_zero_diff_requires_verified_github_count(self):
        class Github:
            count=0
            def request(self,method,path):
                if '/files?' in path:return []
                return {'head':{'sha':'a'*40},'base':{'sha':'b'*40},'changed_files':self.count,'state':'closed'}
        snapshot=plan(0)|{'body':''};github=Github()
        with self.assertRaisesRegex(triage.AdapterError,'REVIEW_NO_DIFF'):batch.capture(github,snapshot)
        github.count=1
        with patch('approval.ci',return_value={}):captured=batch.capture(github,snapshot)
        self.assertFalse(captured['complete_diff'])


class ProcessingIsolationTest(unittest.TestCase):
    def test_bad_event_is_quarantined_other_items_continue_and_resume_is_explicit(self):
        with tempfile.TemporaryDirectory() as directory,contextlib.closing(triage.Store(Path(directory)/'db')) as store:
            for number in (1,2):store.enqueue({'repository':'example/project','number':number,'kind':'ISSUE','state':'open','title':'x'})
            processor=triage.Processor(store,Mock(request=Mock(side_effect=triage.AdapterError("REMOTE_TRANSPORT_FAILED"))));seen=[]
            def one(row):
                seen.append(row['number'])
                if row['number']==1:raise ValueError('bad local state')
                return {'state':'RUNNING'}
            with patch('problem_handoff.flush'),patch.object(processor,'one',side_effect=one):
                outcomes=processor.process();processor.process()
            self.assertEqual([1,2,2],seen)
            self.assertTrue(outcomes[0]['isolated'])
            row=triage.status(store)[0]
            self.assertIsNone(row['processing']['retry_at'])
            self.assertEqual('OPERATOR_REQUIRED',triage.display_state(row))

    def test_retry_is_persistent_and_does_not_hammer_each_tick(self):
        with tempfile.TemporaryDirectory() as directory:
            path=Path(directory)/'db'
            with contextlib.closing(triage.Store(path)) as store:
                store.enqueue({'repository':'example/project','number':1,'kind':'ISSUE','state':'open','title':'x'})
                processor=triage.Processor(store,Mock(request=Mock(side_effect=triage.AdapterError("REMOTE_TRANSPORT_FAILED"))))
                with patch.object(processor,'one',side_effect=triage.AdapterError('TEMPORARY')),patch('triage.time.time',return_value=100):processor.process()
            with contextlib.closing(triage.Store(path)) as store:
                processor=triage.Processor(store,Mock(request=Mock(side_effect=triage.AdapterError("REMOTE_TRANSPORT_FAILED"))))
                with patch.object(processor,'one',return_value={'state':'RUNNING'}) as one,patch('triage.time.time',return_value=110):
                    self.assertEqual([],processor.process());one.assert_not_called()
                with patch.object(processor,'one',return_value={'state':'RUNNING'}),patch('triage.time.time',return_value=131):processor.process()
                self.assertEqual(0,store.db.execute('SELECT count(*) FROM event_processing').fetchone()[0])

    def test_shared_auth_failure_remains_a_scheduler_failure(self):
        with tempfile.TemporaryDirectory() as directory,contextlib.closing(triage.Store(Path(directory)/'db')) as store:
            for number in (1,2):store.enqueue({'repository':'example/project','number':number,'kind':'ISSUE','state':'open','title':'x'})
            processor=triage.Processor(store,Mock(request=Mock(side_effect=triage.AdapterError("REMOTE_TRANSPORT_FAILED"))))
            with patch.object(processor,'one',side_effect=triage.RemoteError(401,'UNAUTHORIZED')) as one:
                outcomes=processor.process()
            self.assertEqual(1,one.call_count)
            self.assertFalse(outcomes[0]['isolated'])
            self.assertEqual(0,store.db.execute('SELECT count(*) FROM event_processing').fetchone()[0])

    def test_empty_diff_terminates_without_approval_or_model_execution(self):
        with tempfile.TemporaryDirectory() as directory,contextlib.closing(triage.Store(Path(directory)/'db')) as store:
            store.enqueue({'repository':'example/project','number':1,'kind':'ISSUE','state':'open','title':'x'})
            processor=triage.Processor(store,Mock(request=Mock(side_effect=triage.AdapterError("REMOTE_TRANSPORT_FAILED"))))
            with patch.object(processor,'one',side_effect=triage.AdapterError('REVIEW_NO_DIFF')):
                self.assertEqual('SKIPPED',processor.process()[0]['state']);self.assertEqual([],processor.process())
            self.assertEqual('DONE',store.db.execute('SELECT state FROM events').fetchone()[0])


if __name__=='__main__':unittest.main()
