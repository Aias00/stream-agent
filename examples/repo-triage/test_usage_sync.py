import contextlib
import json
from pathlib import Path
import tempfile
import unittest
from types import SimpleNamespace
import sys
sys.path.insert(0, str(Path(__file__).parent))
import triage
import usage_sync


class UsageSyncTest(unittest.TestCase):
    def test_terminal_freeze_bounded_fair_retry_and_preserve_good_cache(self):
        with tempfile.TemporaryDirectory() as directory, contextlib.closing(triage.Store(Path(directory)/'inbox.sqlite')) as store:
            store.bind({'origin':'http://test', 'tenant':'team', 'subject':'bot'})
            for n in range(1,4):
                store.enqueue({'repository':'example/project','number':n,'kind':'ISSUE','title':'test','body':'test','state':'open'})
                store.db.execute('UPDATE events SET task_id=? WHERE number=?', (str(n),n))
            store.db.commit()
            calls=[]
            fail=set()
            def request(method,path):
                calls.append(path)
                task=path.split('/')[4]
                if task in fail: raise ValueError('private response must not escape')
                if not path.endswith('/usage'): return {'id':task,'status':'COMPLETED' if task!='2' else 'RUNNING'}
                return {'task_id':task,'complete':True,'model_calls':1,'missing_usage_calls':0,
                        **{k: v for stem,v in [('input_tokens',2),('output_tokens',3),('total_tokens',5)] for k in (stem,'known_'+stem)}}
            api=SimpleNamespace(origin='http://test',headers={'X-Agent-Tenant':'team','X-Agent-Subject':'bot'},request=request)
            first=usage_sync.refresh(store,api,1,lambda:10)
            self.assertEqual(1,first['finalized'])
            usage_sync.refresh(store,api,1,lambda:20) # running task remains refreshable
            fail.add('2')
            usage_sync.refresh(store,api,1,lambda:30) # untouched 3 precedes running 2
            result=usage_sync.refresh(store,api,1,lambda:40)
            self.assertEqual(1,result['failed'])
            self.assertEqual(1,calls.count('/api/v1/tasks/1'))
            self.assertEqual(3,store.db.execute('SELECT count(*) FROM task_usage').fetchone()[0])
            self.assertEqual(5,json.loads(store.db.execute("SELECT payload FROM task_usage WHERE task_id='2'").fetchone()[0])['total_tokens'])
            api.headers['X-Agent-Tenant']='other'
            before=len(calls)
            with self.assertRaises(ValueError):usage_sync.refresh(store,api)
            self.assertEqual(before,len(calls))

    def test_rate_limit_stops_batch_and_leaves_pending_for_later(self):
        with tempfile.TemporaryDirectory() as directory, contextlib.closing(triage.Store(Path(directory)/'inbox.sqlite')) as store:
            store.bind({'origin':'http://test','tenant':'team','subject':'bot'})
            for n in range(1,4):
                store.enqueue({'repository':'example/project','number':n,'kind':'ISSUE','title':'test','body':'test','state':'open'})
                store.db.execute('UPDATE events SET task_id=? WHERE number=?',(str(n),n))
            store.db.commit()
            calls=[]
            def request(method,path):
                calls.append(path)
                raise triage.RemoteError(429,'RATE_LIMITED',300)
            api=SimpleNamespace(origin='http://test',headers={'X-Agent-Tenant':'team','X-Agent-Subject':'bot'},request=request)
            result=usage_sync.refresh(store,api)
            self.assertEqual(1,len(calls))
            self.assertEqual(3,result['remaining'])
            self.assertEqual(1,result['failed'])
            self.assertEqual(300,result['retry_after'])
            self.assertEqual('RATE_LIMITED',store.db.execute('SELECT error_code FROM usage_sync').fetchone()[0])

    def test_missing_provider_usage_is_backed_off_persistently_and_can_recover(self):
        with tempfile.TemporaryDirectory() as directory, contextlib.closing(triage.Store(Path(directory)/'inbox.sqlite')) as store:
            store.bind({'origin':'http://test','tenant':'team','subject':'bot'})
            store.enqueue({'repository':'example/project','number':1,'kind':'ISSUE','title':'test','body':'test','state':'open'})
            with store.db:store.db.execute("UPDATE events SET task_id='1'")
            complete=[False];calls=[]
            def request(method,path):
                calls.append(path)
                if not path.endswith('/usage'):return {'id':'1','status':'FAILED'}
                value={'task_id':'1','complete':complete[0],'model_calls':1,'missing_usage_calls':0 if complete[0] else 1,
                       'known_input_tokens':2,'known_output_tokens':3,'known_total_tokens':5}
                value.update({key:value['known_'+key] if complete[0] else None for key in ['input_tokens','output_tokens','total_tokens']})
                return value
            api=SimpleNamespace(origin='http://test',headers={'X-Agent-Tenant':'team','X-Agent-Subject':'bot'},request=request)
            first=usage_sync.refresh(store,api,clock=lambda:100)
            self.assertEqual(1,first['waiting_usage']);self.assertEqual(1,first['remaining'])
            self.assertEqual('PROVIDER_USAGE_MISSING',store.db.execute('SELECT error_code FROM usage_sync').fetchone()[0])
            self.assertEqual(1,usage_sync.refresh(store,api,clock=lambda:399)['deferred']);self.assertEqual(2,len(calls))
            complete[0]=True
            self.assertEqual(1,usage_sync.refresh(store,api,clock=lambda:400)['finalized'])
            self.assertEqual(0,usage_sync.refresh(store,api,clock=lambda:1000)['remaining'])
