import contextlib
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import triage
import context_lifecycle
import review_history
from reviews import Publisher


class HistoryTest(unittest.TestCase):
    def setUp(self):
        self.directory=tempfile.TemporaryDirectory();self.store=triage.Store(Path(self.directory.name)/'inbox.sqlite')
        self.payload={'repository':'example/project','number':1,'kind':'PR','state':'open','head_sha':'a'*40,'title':'Review','body':''}
        self.store.enqueue(self.payload);self.row=self.store.db.execute('SELECT * FROM events').fetchone()
        context_lifecycle.initialize(self.store)
        self.resource='resource';self.sha=hashlib.sha256(b'evidence').hexdigest()
        with self.store.db:
            self.store.db.execute('INSERT INTO operations VALUES(?,?,?,?,?)',(self.row['event_key']+'.review-evidence','digest','/api/v1/context-resources',triage.encoded({'text':'evidence'}),triage.encoded({'resource_id':self.resource,'sha256':self.sha})))
            self.store.db.execute('INSERT INTO context_archives(resource_id,sha256,body_json,archived_at,released_at) VALUES(?,?,?,?,?)',(self.resource,self.sha,triage.encoded({'text':'evidence'}),10,10))
        self.store.update(self.row['id'],state='DONE',task_id='task',result=triage.encoded({'summary':'Reviewed','category':'MAINTENANCE','priority':'P2','decision':'RECOMMENDATION','question':'','reply_draft':'','next_steps':[],'evidence':['Reviewed code']}))
    def tearDown(self):self.store.close();self.directory.cleanup()
    def test_expiry_removes_full_evidence_and_hash_but_preserves_result_and_task(self):
        self.assertEqual(1,review_history.cleanup(self.store,days=30,now=31*86400))
        self.assertEqual(0,self.store.db.execute('SELECT COUNT(*) FROM context_archives').fetchone()[0])
        self.assertEqual(0,self.store.db.execute('SELECT COUNT(*) FROM operations').fetchone()[0])
        row=self.store.db.execute('SELECT * FROM events').fetchone()
        self.assertEqual('task',row['task_id']);self.assertEqual('Reviewed',json.loads(row['result'])['summary'])
        self.assertTrue(review_history.expired(self.store,row['id']))
        self.assertEqual(0,review_history.cleanup(self.store,days=30,now=40*86400))
        self.assertEqual('EVIDENCE_HISTORY_EXPIRED',Publisher(self.store,None).publish('example/project',1)['code'])
        self.assertFalse(self.store.enqueue(self.payload),'Expiration must not manufacture a new GitHub event')
    def test_recent_and_waiting_review_evidence_remain(self):
        self.assertEqual(0,review_history.cleanup(self.store,days=30,now=20*86400))
        self.store.update(self.row['id'],state='WAITING')
        self.assertEqual(0,review_history.cleanup(self.store,days=30,now=100*86400))
        self.assertEqual(1,self.store.db.execute('SELECT COUNT(*) FROM context_archives').fetchone()[0])
    def test_undelivered_or_unreleased_evidence_remains(self):
        self.store.db.execute('UPDATE context_archives SET released_at=NULL')
        self.assertEqual(0,review_history.cleanup(self.store,days=30,now=100*86400))
        self.store.db.execute('UPDATE context_archives SET released_at=10')
        publisher=Publisher(self.store,None)
        self.store.db.execute('INSERT INTO github_review_deliveries VALUES(?,?,?,?,?,?,?,?)',(self.row['id'],'APPROVE','body','a'*40,1,'SUBMITTING',None,None))
        self.assertEqual(0,review_history.cleanup(self.store,days=30,now=100*86400))
    def test_shared_evidence_expires_with_all_eligible_owners_atomically(self):
        self.store.enqueue(self.payload|{'body':'Updated discussion'})
        other=self.store.db.execute('SELECT * FROM events ORDER BY id DESC LIMIT 1').fetchone()
        self.store.update(other['id'],state='DONE')
        original=self.store.db.execute('SELECT * FROM operations').fetchone()
        self.store.db.execute('INSERT INTO operations VALUES(?,?,?,?,?)',(other['event_key']+'.review-evidence',original['fingerprint'],original['path'],original['body'],original['receipt']))
        self.assertEqual(2,review_history.cleanup(self.store,days=30,now=31*86400))
        self.assertEqual(0,self.store.db.execute('SELECT COUNT(*) FROM context_archives').fetchone()[0])

    def test_invalid_window_is_rejected(self):
        for days in (0,-1,366):
            with self.assertRaises(ValueError):review_history.cleanup(self.store,days=days)
