import json
import unittest
from unittest.mock import patch
import triage
import merged_lifecycle as merged
import review_history
from test_review_history import HistoryTest


class MergeTest(unittest.TestCase):
    def setUp(self):
        HistoryTest.setUp(self)
        self.processor=triage.Processor(self.store,None,version='5')
    def tearDown(self):HistoryTest.tearDown(self)
    def test_only_verified_merge_enables_early_cleanup_not_closed_or_failed_lookup(self):
        class GitHub:
            def __init__(self):self.value={'number':1,'state':'closed','merged':False,'merged_at':None}
            def request(self,*args):return self.value
        github=GitHub();merged.refresh(self.store,github,now=1000)
        self.assertFalse(merged.merged(self.store,'example/project',1))
        github.value={'number':1,'state':'closed','merged':True,'merged_at':'2026-11-03T00:00:00Z'}
        merged.refresh(self.store,github,now=1000+merged.CHECK_INTERVAL+1);self.assertTrue(merged.merged(self.store,'example/project',1))
    def test_confirmed_merge_is_not_repolled_and_work_stop_is_not_repeated(self):
        class GitHub:
            calls=0
            def request(self,*args):self.calls+=1;return {'number':1,'state':'closed','merged':True,'merged_at':'2026-11-03T00:00:00Z'}
        github=GitHub();merged.refresh(self.store,github,now=1000);merged.refresh(self.store,github,now=9999)
        self.assertEqual(1,github.calls)
        self.store.db.execute("UPDATE items SET work_id='work'")
        class Api:
            calls=0
            def request(self,method,path,body=None,key=None):
                self.calls+=1
                return {'status':'OPEN','revision':1,'executions':[]} if method=='GET' else {'status':'STOPPED'}
        api=Api();self.processor.api=api
        merged.close_work(self.processor,'example/project',1);count=api.calls
        merged.close_work(self.processor,'example/project',1);self.assertEqual(count,api.calls)

    def test_merge_hint_waits_for_verification_without_creating_model_work(self):
        self.store.enqueue(self.payload|{'merged':True})
        row=self.store.db.execute('SELECT e.*,i.kind,i.work_id,i.create_key FROM events e JOIN items i ON i.repo=e.repo AND i.number=e.number ORDER BY e.id DESC LIMIT 1').fetchone()
        self.assertEqual('MERGE_VERIFICATION_PENDING',self.processor.one(row)['state'])

    def test_lookup_failure_never_invents_merge(self):
        class GitHub:
            def request(self,*args):raise triage.AdapterError('REMOTE_TRANSPORT_FAILED')
        merged.refresh(self.store,GitHub(),now=1000)
        self.assertFalse(merged.merged(self.store,'example/project',1))
    def test_merge_requires_remote_history_deletion_before_local_archive_is_removed(self):
        calls=[]
        class Api:
            def request(self,method,path,body=None,key=None):calls.append((method,path));return {'history_expired':True}
        self.processor.api=Api();pairs={('example/project',1)}
        self.assertEqual(0,review_history.cleanup(self.store,now=100,merged_pairs=pairs))
        confirmed=merged.forget_archived(self.processor,pairs)
        self.assertEqual({self.resource},confirmed)
        self.assertEqual(1,review_history.cleanup(self.store,now=100,merged_pairs=pairs,forgotten_resources=confirmed))
        self.assertEqual('DELETE',calls[0][0])
    def test_active_server_binding_blocks_merged_cleanup(self):
        class Api:
            def request(self,*args):raise triage.RemoteError(409,'CONTEXT_RESOURCE_IN_USE')
        self.processor.api=Api();pairs={('example/project',1)}
        self.assertEqual(set(),merged.forget_archived(self.processor,pairs))
        self.assertEqual(0,review_history.cleanup(self.store,now=100,merged_pairs=pairs))
        self.assertEqual(1,self.store.db.execute('SELECT COUNT(*) FROM context_archives').fetchone()[0])
    def test_missing_resource_after_lost_reply_is_success_but_missing_route_is_not(self):
        class Api:
            code='REQUEST_REJECTED'
            def request(self,*args):raise triage.RemoteError(404,self.code)
        api=Api();self.processor.api=api;pairs={('example/project',1)}
        self.assertEqual(set(),merged.forget_archived(self.processor,pairs))
        api.code='CONTEXT_RESOURCE_NOT_FOUND';self.assertEqual({self.resource},merged.forget_archived(self.processor,pairs))
    def test_resource_owned_by_another_unmerged_pr_is_not_deleted(self):
        other=self.payload|{'number':2};self.store.enqueue(other)
        other_row=self.store.db.execute('SELECT * FROM events ORDER BY id DESC LIMIT 1').fetchone()
        original=self.store.db.execute('SELECT * FROM operations').fetchone()
        self.store.db.execute('INSERT INTO operations VALUES(?,?,?,?,?)',(other_row['event_key']+'.review-evidence',original['fingerprint'],original['path'],original['body'],original['receipt']))
        class Api:
            def request(self,*args):raise AssertionError('must not delete shared evidence')
        self.processor.api=Api()
        self.assertEqual(set(),merged.forget_archived(self.processor,{('example/project',1)}))

    def test_merge_stops_work_and_preserves_root_task_from_unknown_dispatch(self):
        self.store.update(self.row['id'],state='DISPATCHING',input_id='input',task_id=None)
        self.store.db.execute("UPDATE items SET work_id='work'")
        class Api:
            def __init__(self):self.stops=0
            def request(self,method,path,body=None,key=None):
                if method=='GET':return {'status':'OPEN','revision':3,'executions':[{'input_id':'input','task_id':'root-task','attempt_id':'attempt'}]}
                self.stops+=1;return {'status':'STOPPED'}
        api=Api();self.processor.api=api
        with patch('batched_review.cancel') as cancel:merged.close_work(self.processor,'example/project',1)
        row=self.store.db.execute('SELECT * FROM events').fetchone()
        self.assertEqual('MERGED',row['state']);self.assertEqual('root-task',row['task_id']);self.assertEqual(1,api.stops);cancel.assert_called_once()
