import unittest
import hashlib
import json
from unittest.mock import patch
from test_batched_review import BatchTest
import context_lifecycle as lifecycle
import triage


class LifecycleTest(unittest.TestCase):
    def setUp(self):
        BatchTest.setUp(self)
        self.text='immutable archived diff';self.sha=hashlib.sha256(self.text.encode()).hexdigest()
        self.resource='11111111-1111-1111-1111-111111111111'
        self.reads=0;self.releases=0;self.blocked=False;self.corrupt=False;self.lose=False
        self.processor.mutation(self.row['event_key']+'.review-evidence','/api/v1/context-resources',{'text':self.text})
        self.store.db.execute('UPDATE operations SET receipt=?',(triage.encoded({'resource_id':self.resource,'revision':1,'sha256':self.sha}),))
        self.store.update(self.row['id'],state='DONE')
        original=self.api.request
        def request(method,path,body=None,key=None):
            if path.endswith('/content'):
                self.reads+=1
                return {'resource_id':self.resource,'sha256':self.sha,'text':'tampered' if self.corrupt else self.text}
            if path.endswith('/release'):
                self.releases+=1
                archive=self.store.db.execute('SELECT body_json FROM context_archives WHERE resource_id=?',(self.resource,)).fetchone()
                self.assertEqual(self.text,json.loads(archive[0])['text'],'archive must commit before retirement')
                if self.blocked:raise triage.RemoteError(409,'CONTEXT_RESOURCE_IN_USE')
                if self.lose:self.lose=False;raise triage.AdapterError('REMOTE_TRANSPORT_FAILED')
                return {'body_retained':False,'sha256':self.sha}
            return original(method,path,body,key)
        self.api.request=request
    def tearDown(self):BatchTest.tearDown(self)
    def advance(self):return BatchTest.advance(self)
    def test_archive_then_release_is_idempotent(self):
        self.assertEqual(1,lifecycle.maintain(self.processor)['released'])
        self.assertEqual(0,lifecycle.maintain(self.processor)['released'])
        self.assertEqual(1,self.reads);self.assertEqual(1,self.releases)
    def test_active_binding_is_not_retired_and_archive_is_reused_later(self):
        self.blocked=True
        self.assertEqual(1,lifecycle.maintain(self.processor)['blocked'])
        self.blocked=False
        self.assertEqual(1,lifecycle.maintain(self.processor)['released']);self.assertEqual(1,self.reads)
    def test_checksum_failure_never_releases(self):
        self.corrupt=True
        self.assertEqual(1,lifecycle.maintain(self.processor)['failed']);self.assertEqual(0,self.releases)
    def test_pending_and_unknown_submissions_keep_unbound_attachments(self):
        for state in ('PENDING','DISPATCHING','RUNNING'):
            self.store.update(self.row['id'],state=state)
            self.assertEqual(0,lifecycle.maintain(self.processor)['released'])
        self.assertEqual(0,self.reads)
    def test_lost_retirement_response_recovers_without_reexport(self):
        self.lose=True;self.assertEqual(1,lifecycle.maintain(self.processor)['failed'])
        self.assertEqual(1,lifecycle.maintain(self.processor)['released']);self.assertEqual(1,self.reads)
    def test_only_completed_children_release_before_parent_finishes(self):
        from test_batched_review import plan
        self.store.db.execute('DELETE FROM operations');self.store.update(self.row['id'],state='DISPATCHING')
        with patch('reviews.github_from_env',return_value=object()),patch('batched_review.capture',return_value=plan()):self.advance()
        self.assertEqual({},lifecycle.candidates(self.store))
        self.advance()
        self.assertTrue(lifecycle.candidates(self.store))
