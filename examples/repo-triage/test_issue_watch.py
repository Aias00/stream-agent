import contextlib
import json
from pathlib import Path
import tempfile
import unittest
import urllib.parse
import triage
import issue_watch


class GitHub:
    def __init__(self,pages):self.pages=pages;self.calls=[];self.snapshots=[];self.fail_snapshot=False
    def get(self,path):
        self.calls.append(path);page=int(urllib.parse.parse_qs(urllib.parse.urlsplit(path).query)['page'][0])
        value=self.pages[page-1]
        if isinstance(value,Exception):raise value
        return value
    def snapshot(self,repo,row):
        if self.fail_snapshot:raise triage.AdapterError('REMOTE_TRANSPORT_FAILED')
        self.snapshots.append(row['number'])
        return {'repository':repo,'number':row['number'],'kind':'ISSUE','title':row['title'],'body':'body','state':row.get('state','open'),
                'author':row['user']['login'],'updated_at':row.get('updated_at','')}


def issue(number,created,author='other-user',**extra):
    return {'number':number,'title':'Issue '+str(number),'state':'open','created_at':issue_watch.iso(created),
            'user':{'login':author}}|extra


class IssueWatchTest(unittest.TestCase):
    def setUp(self):
        self.directory=tempfile.TemporaryDirectory();self.store=triage.Store(Path(self.directory.name)/'inbox.sqlite');self.now=1793718000
    def tearDown(self):self.store.close();self.directory.cleanup()
    def cursor(self):return self.store.db.execute('SELECT * FROM issue_watch_cursors').fetchone()
    def test_all_authors_and_issues_beyond_a_page_of_prs_are_discovered(self):
        prs=[{'number':1000+i,'pull_request':{}} for i in range(100)]
        github=GitHub([prs,[issue(1,self.now-60,'Aias00'),issue(2,self.now-30,'contributor')]])
        result=issue_watch.collect(self.store,github,'example/project',max_pages=2,now=self.now)
        self.assertEqual([1,2],github.snapshots);self.assertEqual(2,result['new_events']);self.assertEqual('ALL',result['author_filter'])
        self.assertEqual({'Aias00','contributor'},{json.loads(r[0])['author'] for r in self.store.db.execute('SELECT payload FROM events')})
        for path in github.calls:
            query=urllib.parse.parse_qs(urllib.parse.urlsplit(path).query)
            self.assertNotIn('creator',query);self.assertNotIn('assignee',query);self.assertEqual(['all'],query['state'])
    def test_overlap_and_restart_are_deduplicated_and_old_tracked_issue_updates_are_followed(self):
        first=GitHub([[issue(1,self.now-30)]])
        issue_watch.collect(self.store,first,'example/project',now=self.now)
        second=GitHub([[issue(1,self.now-30),issue(2,self.now-200000),issue(3,self.now+20)]])
        result=issue_watch.collect(self.store,second,'example/project',now=self.now+300)
        self.assertEqual([1,3],second.snapshots);self.assertEqual(1,result['new_events'])
        # After discovery, creation age does not stop a known Issue's new discussion from being read.
        later=GitHub([[issue(1,self.now-30,title='Discussion changed')]])
        result=issue_watch.collect(self.store,later,'example/project',now=self.now+100000)
        self.assertEqual([1],later.snapshots);self.assertEqual(1,result['new_events'])
        self.assertEqual(self.now+100000,self.cursor()['since'])
    def test_incomplete_page_or_snapshot_failure_never_advances_checkpoint(self):
        first=GitHub([[issue(1,self.now-30)]])
        issue_watch.collect(self.store,first,'example/project',now=self.now)
        before=self.cursor()['since']
        incomplete=GitHub([[{'number':100+i,'pull_request':{}} for i in range(100)]])
        with self.assertRaises(triage.AdapterError):issue_watch.collect(self.store,incomplete,'example/project',max_pages=1,now=self.now+300)
        self.assertEqual(before,self.cursor()['since'])
        failed=GitHub([[issue(2,self.now+200)]]);failed.fail_snapshot=True
        with self.assertRaises(triage.AdapterError):issue_watch.collect(self.store,failed,'example/project',now=self.now+300)
        self.assertEqual(before,self.cursor()['since'])
    def test_mixed_latest_window_and_issue_lane_do_not_alternate_duplicate_tasks(self):
        github=GitHub([[issue(1,self.now-60)]])
        snapshot=github.snapshot('example/project',issue(1,self.now-60))
        snapshot['coverage']=['Bounded evidence','Collection scope: latest 5 updated all items only; not full repository history or a lossless change feed.']
        self.store.enqueue(snapshot)
        class IssueGitHub(GitHub):
            def snapshot(self,repo,row):return super().snapshot(repo,row)|{'coverage':['Bounded evidence']}
        result=issue_watch.collect(self.store,IssueGitHub([[issue(1,self.now-60)]]),'example/project',now=self.now)
        self.assertEqual(0,result['new_events'])
        self.assertFalse(self.store.enqueue(snapshot))
        self.assertTrue(self.store.enqueue(snapshot|{'coverage':['Bounded evidence','Comments omitted']}))

    def test_initial_boundary_is_frozen_across_failures(self):
        github=GitHub([triage.AdapterError('REMOTE_TRANSPORT_FAILED')])
        with self.assertRaises(triage.AdapterError):issue_watch.collect(self.store,github,'example/project',now=self.now)
        initial=self.cursor()['since']
        with self.assertRaises(triage.AdapterError):issue_watch.collect(self.store,github,'example/project',now=self.now+3*86400)
        self.assertEqual(initial,self.cursor()['since'])
    def test_watermark_uses_poll_start_and_empty_poll_advances(self):
        result=issue_watch.collect(self.store,GitHub([[]]),'example/project',now=self.now)
        self.assertEqual(0,result['new_events']);self.assertEqual(self.now,self.cursor()['since'])
        self.assertEqual(issue_watch.iso(self.now),result['checkpoint'])
