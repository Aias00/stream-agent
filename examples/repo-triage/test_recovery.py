import contextlib
import io
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import urllib.error
import triage
import sources
import scheduler


class RecoveryTest(unittest.TestCase):
    def test_transport_retry_is_get_only_and_bounded(self):
        class Opener:
            count=0
            def open(self, request, timeout):
                self.count+=1
                if self.count==1:raise urllib.error.URLError('private transport text')
                response=io.BytesIO(b'{"ok":true}');response.headers={}
                return response
        http=triage.Http('https://example.test',{});http.opener=Opener()
        with patch('triage.time.sleep'):
            self.assertTrue(http.request('GET','/snapshot')['ok']);self.assertEqual(2,http.opener.count)
        http.opener=Opener()
        with self.assertRaises(triage.AdapterError) as error:http.request('POST','/task',{})
        self.assertEqual('REMOTE_TRANSPORT_FAILED',error.exception.code);self.assertEqual(1,http.opener.count)
        self.assertNotIn('private',str(error.exception))

    def test_coalescing_keeps_tasks_human_intent_and_auditable_history(self):
        with tempfile.TemporaryDirectory() as directory,contextlib.closing(triage.Store(Path(directory)/'db')) as store:
            item={'repository':'example/project','number':12,'kind':'PR','title':'Change','state':'open'}
            for i in range(3):store.enqueue(item|{'body':str(i)})
            store.update(1,task_id='accepted-task',state='RUNNING')
            store.enqueue(item|{'analysis_request':'explicit operator intent'},event_key='operator',source='OPERATOR')
            self.assertEqual(1,store.coalesce_pending())
            rows=list(store.db.execute('SELECT state,source FROM events ORDER BY id'))
            self.assertEqual(['RUNNING','SUPERSEDED','PENDING','PENDING'],[r['state'] for r in rows])
            self.assertEqual(0,store.coalesce_pending());self.assertEqual(4,len(rows))

    def test_explicit_reanalysis_does_not_also_execute_its_pending_baseline(self):
        with tempfile.TemporaryDirectory() as directory,contextlib.closing(triage.Store(Path(directory)/'db')) as store:
            store.enqueue({'repository':'example/project','number':12,'kind':'PR','state':'open','title':'Change'})
            store.reanalyze('example/project',12,'recover-once','Corrected execution policy')
            self.assertEqual(1,store.coalesce_pending())
            rows=list(store.db.execute('SELECT state,source FROM events ORDER BY id'))
            self.assertEqual('SUPERSEDED',rows[0]['state']);self.assertEqual('PENDING',rows[1]['state']);self.assertEqual('OPERATOR',rows[1]['source'])

    def test_lost_dispatch_response_is_not_superseded_or_migrated(self):
        with tempfile.TemporaryDirectory() as directory,contextlib.closing(triage.Store(Path(directory)/'db')) as store:
            store.bind({'origin':'https://agent.test','tenant':'team','subject':'bot','capability':'repo.triage','version':'1'})
            item={'repository':'example/project','number':12,'kind':'ISSUE','state':'open','title':'Issue'}
            store.enqueue(item);store.update(1,input_id='input')
            with store.db:store.db.execute("UPDATE items SET work_id='work'")
            row=store.db.execute('SELECT i.*,e.* FROM items i JOIN events e ON i.repo=e.repo AND i.number=e.number').fetchone()
            class Api:
                def request(self,method,path,body=None,idem=None):
                    if method=='GET':return {'status':'OPEN','stage':'IDLE','revision':1,'attention':[]}
                    assert store.db.execute('SELECT state FROM events WHERE id=1').fetchone()[0]=='DISPATCHING'
                    raise triage.AdapterError('REMOTE_TRANSPORT_FAILED')
            with self.assertRaises(triage.AdapterError):triage.Processor(store,Api()).one(row)
            store.enqueue(item|{'body':'new evidence'})
            self.assertEqual(0,store.coalesce_pending())
            self.assertEqual('DISPATCHING',store.db.execute('SELECT state FROM events WHERE id=1').fetchone()[0])
            with self.assertRaises(ValueError):store.use_version('2')

    def test_exact_commit_cache_uses_only_canonical_allowlisted_public_remote(self):
        calls=[];available=set()
        def run(command,env,timeout):
            kwargs={"env":env,"timeout":timeout}
            calls.append((command,kwargs));verb=next(x for x in command if x in ('rev-parse','cat-file','fetch'))
            if verb=='rev-parse':return subprocess.CompletedProcess(command,0,stdout=b'true\n')
            if verb=='cat-file':return subprocess.CompletedProcess(command,0 if command[-1].split('^')[0] in available else 1,stdout=b'')
            available.add(command[-1]);return subprocess.CompletedProcess(command,0,stdout=b'')
        with tempfile.TemporaryDirectory() as directory,patch('sources.run_git',side_effect=run):
            sources.ensure('example/project',directory,['a'*40,'b'*40])
            fetches=[c for c,_ in calls if 'fetch' in c]
            self.assertEqual(2,len(fetches));self.assertTrue(all('https://github.com/example/project.git' in c for c in fetches))
            sources.ensure('example/project',directory,['a'*40,'b'*40]);self.assertEqual(2,len([c for c,_ in calls if 'fetch' in c]))
            with self.assertRaises(ValueError):sources.ensure('example/project',directory,['main'])
            with self.assertRaises(ValueError):sources.binding('example/project=relative')

    def test_capability_switch_preserves_scope_and_history_and_refuses_running_tasks(self):
        with tempfile.TemporaryDirectory() as directory,contextlib.closing(triage.Store(Path(directory)/'db')) as store:
            store.bind({'origin':'https://agent.test','tenant':'team','subject':'bot','capability':'repo.triage','version':'1'})
            self.assertEqual('2',store.use_version('2')['version']);store.use_version('2')
            self.assertEqual(1,store.db.execute('SELECT COUNT(*) FROM binding_history').fetchone()[0])
            store.enqueue({'repository':'example/project','number':1,'kind':'ISSUE','state':'open','title':'Issue'})
            store.update(1,state='RUNNING',task_id='accepted-task')
            with self.assertRaises(ValueError):store.use_version('3')

    def test_capability_switch_allows_only_explicitly_pinned_blocked_history(self):
        with tempfile.TemporaryDirectory() as directory,contextlib.closing(triage.Store(Path(directory)/'db')) as store:
            store.bind({'origin':'https://agent.test','tenant':'team','subject':'bot','capability':'repo.triage','version':'10'})
            store.enqueue({'repository':'example/project','number':1,'kind':'ISSUE','state':'open','title':'Issue'})
            store.update(1,state='RECOVERY_BLOCKED',task_id='old-task')
            with self.assertRaises(ValueError):store.use_version('11')
            with store.db:
                store.db.execute('CREATE TABLE review_integration_policy(event_id INTEGER PRIMARY KEY,document TEXT NOT NULL)')
                store.db.execute('INSERT INTO review_integration_policy VALUES(?,?)',(1,json.dumps({'_execution_version':'10'})))
            self.assertEqual('11',store.use_version('11')['version'])
            self.assertEqual('RECOVERY_BLOCKED',store.db.execute('SELECT state FROM events WHERE id=1').fetchone()[0])
            self.assertEqual('10',json.loads(store.db.execute('SELECT document FROM review_integration_policy WHERE event_id=1').fetchone()[0])['_execution_version'])

    def test_background_filesystem_denial_becomes_an_item_diagnostic(self):
        with patch('sources._ensure',side_effect=PermissionError(1,'private path denied')):
            with self.assertRaises(triage.AdapterError) as error:sources.ensure('example/project','/cache',['a'*40])
            self.assertEqual('SOURCE_CACHE_UNAVAILABLE',error.exception.code)
            self.assertNotIn('private path',str(error.exception))

    def test_automatic_review_runs_only_after_successful_report_commit(self):
        with tempfile.TemporaryDirectory() as directory,contextlib.closing(triage.Store(Path(directory)/'db')) as store:
            store.enqueue({'repository':'example/project','number':12,'kind':'PR','state':'open','title':'Change','head_sha':'a'*40})
            store.update(1,input_id='input',task_id='task',attempt_id='attempt',state='RUNNING')
            with store.db:store.db.execute("UPDATE items SET work_id='work'")
            row=store.db.execute('SELECT i.*,e.* FROM items i JOIN events e ON i.repo=e.repo AND i.number=e.number').fetchone()
            result={'summary':'Review','category':'BUG','priority':'P2','decision':'RECOMMENDATION','question':'','reply_draft':'','evidence':['Patch'],'next_steps':['Inspect']}
            calls=[]
            class Api:
                def request(self,method,path,body=None,idem=None):
                    if path.endswith('/result'):return {'validation':'VALIDATED','data':result}
                    if path=='/api/v1/tasks/task':return {'status':'COMPLETED'}
                    if method=='GET':return {'status':'OPEN','stage':'IDLE','revision':1,'attention':[]}
                    return {'report_id':'report'}
            class Publisher:
                def publish_one(self,repo,number,expected_event):
                    assert store.db.execute('SELECT state FROM events WHERE id=1').fetchone()[0]=='DONE'
                    assert not store.db.in_transaction
                    calls.append((repo,number,expected_event))
                    return {'state':'PUBLISHED','review_id':7}
            value=triage.Processor(store,Api(),publisher=Publisher()).one(row)
            self.assertEqual([('example/project',12,1)],calls)
            self.assertEqual(7,value['review']['review_id']);self.assertEqual('DONE',value['state'])

    def test_timestamp_only_update_does_not_create_a_new_analysis(self):
        with tempfile.TemporaryDirectory() as directory,contextlib.closing(triage.Store(Path(directory)/'db')) as store:
            value={'repository':'example/project','number':12,'kind':'PR','state':'open','title':'Change','updated_at':'before'}
            self.assertTrue(store.enqueue(value));self.assertFalse(store.enqueue(value|{'updated_at':'after'}))
            self.assertTrue(store.enqueue(value|{'updated_at':'after','body':'meaningful new evidence'}))

    def test_collector_ignores_only_receipted_own_review_ids_and_authors(self):
        class Http:
            def request(self,method,path):
                if '/check-runs' in path:return {'check_runs':[]}
                if '/reviews?' in path:return [{'id':7,'body':'own delivery','user':{'id':10,'login':'bot'}},{'id':8,'body':'foreign comment','user':{'id':11,'login':'other'}},{'id':9,'body':'copied marker','user':{'id':11,'login':'other'}}]
                if '?' in path:return []
                return {'head':{'sha':'a'*40},'base':{'sha':'b'*40}}
        snapshot=triage.GitHub(Http(),ignored_reviews={7:10,9:10}).snapshot('example/project',{'number':12,'title':'Change','state':'open','pull_request':{}})
        self.assertEqual(['foreign comment','copied marker'],[r['text'] for r in snapshot['reviews']])

    def test_scheduler_preserves_safe_error_code_without_logging_exception_text(self):
        import sys,threading
        result=scheduler.run_child([sys.executable,'-c','import json,sys; print(json.dumps({"error":"REMOTE_TRANSPORT_FAILED"}),file=sys.stderr);sys.exit(1)'],threading.Event(),5)
        self.assertEqual('REMOTE_TRANSPORT_FAILED',result['code'])


if __name__=='__main__':unittest.main()
