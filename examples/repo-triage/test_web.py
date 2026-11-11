import contextlib
import http.cookiejar
import io
import json
from pathlib import Path
import sqlite3
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request

import triage
import web

TASK='aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa'
ACCESS='fixture_access_key_'+'x'*32


class Api:
    origin='http://127.0.0.1:18080'
    headers={'X-Agent-Tenant':'engineering','X-Agent-Subject':'bot','X-API-Key':'fixture-platform-key'}

    def __init__(self):
        self.opener=self
        self.calls=[]

    def request(self, method, path, body=None, idem=None):
        self.calls.append((method,path))
        if path.endswith('/delivery-tools'):
            return {'operation_id':'authorized-operation','status':'PREPARED'}
        if path.endswith('/delivery-tools/authorized-operation/start'):
            return {'status':'STARTED','execute_once':True}
        if path.endswith('/delivery-tools/authorized-operation/receipt'):
            return {'status':'COMPLETED'}
        if path.endswith('/observations'):
            return {'accepted':True,'observation_id':body['observation_id']}
        if path.endswith('/usage'):
            return {'task_id':TASK,'complete':True,'model_calls':1,'missing_usage_calls':0,
                    'known_input_tokens':10,'known_output_tokens':20,'known_total_tokens':30,
                    'input_tokens':10,'output_tokens':20,'total_tokens':30,'observed_at':1}
        raise AssertionError('Unexpected upstream request')

    def open(self, request, timeout=None):
        self.calls.append(('SSE', request.full_url))
        return io.BytesIO(('event: task.snapshot\nid: '+TASK+':1\ndata: {"status":"COMPLETED"}\n\n').encode())


def fixture(directory, waiting=False, automatic=False):
    directory=Path(directory)
    auth=directory/'web-login.json';auth.write_text(json.dumps({'access_key':ACCESS}));auth.chmod(0o600)
    api=Api();database=directory/'inbox.sqlite'
    with contextlib.closing(triage.Store(database)) as store:
        store.bind({'origin':api.origin,'tenant':'engineering','subject':'bot','capability':'repo.triage','version':'1'})
        store.enqueue({'repository':'example/project','kind':'PR','number':12,'state':'open',
                       'title':'Review <img src=x onerror=window.__injected=true>','head_sha':'a'*40,'coverage':['Bounded fixture evidence']})
        store.update(1,state='DONE',task_id=TASK,result=triage.encoded({'summary':'Validated fixture recommendation','category':'BUG','priority':'P2',
            'decision':'RECOMMENDATION','question':'','reply_draft':'','evidence':['Patch changed'],'next_steps':['Inspect behavior']}))
        store.enqueue({'repository':'example/project','kind':'ISSUE','number':13,'state':'open','title':'Need reproduction'})
    if waiting:
        attention='cccccccc-cccc-cccc-cccc-cccccccccccc';work='dddddddd-dddd-dddd-dddd-dddddddddddd'
        with contextlib.closing(triage.Store(database)) as store:
            store.update(2,state='WAITING',attention_id=attention,result=triage.encoded({'summary':'Need version','category':'BUG','priority':'P2','decision':'NEEDS_INPUT','question':'Which version?','reply_draft':'','next_steps':[],'evidence':[]}),report_body=triage.encoded({'summary':'Which version?'}))
            with store.db:store.db.execute('UPDATE items SET work_id=? WHERE number=13',(work,))
        original=api.request
        def request(method,path,body=None,idem=None):
            if '/work-items/' not in path:return original(method,path,body,idem)
            if method=='GET':return {'revision':1,'attention':[{'state':'OPEN','attention_id':attention}]}
            if path.endswith('/answer'):return {'attention_id':attention,'input_id':'fixture-human-input'}
            raise AssertionError('Unexpected workflow mutation')
        api.request=request
    app=web.Application(database,auth,api,'http://127.0.0.1',auto_publish=automatic)
    server=web.Server(('127.0.0.1',0),app);app.origin='http://127.0.0.1:'+str(server.server_port)
    return app,server


class WebTest(unittest.TestCase):
    def test_manual_intake_is_authenticated_repository_scoped_and_deduplicated(self):
        from unittest.mock import patch
        body={'repository':'example/project','number':99}
        self.assertEqual(401,self.call('/api/intake',body)[0]);self.login()
        self.assertEqual(403,self.call('/api/intake',body,csrf='wrong')[0])
        with patch('triage.GitHub') as collector:
            self.assertEqual(403,self.call('/api/intake',{'repository':'foreign/project','number':99})[0]);collector.assert_not_called()
            collector.return_value.get.return_value={'number':99}
            collector.return_value.snapshot.return_value={'repository':'example/project','number':99,'kind':'ISSUE','state':'open','title':'new item','body':''}
            self.app.github_factory=lambda:object()
            first=self.call('/api/intake',body);self.assertEqual(200,first[0]);self.assertTrue(json.loads(first[1])['new_snapshot'])
            second=self.call('/api/intake',body);self.assertEqual(200,second[0]);self.assertFalse(json.loads(second[1])['new_snapshot'])
        self.assertEqual([],self.app.api.calls,'Intake never executes a model or publishes a review')
    def test_manual_retry_targets_exact_latest_blocked_event(self):
        from unittest.mock import patch
        self.login()
        with contextlib.closing(triage.Store(self.app.database)) as store:store.update(1,state='RECOVERY_BLOCKED')
        with patch('recovery.resume',return_value={'state':'ACCEPTED','event_id':1,'replayed':True}) as resume:
            self.assertEqual(200,self.call('/api/events/1/retry',{'key':'retry-exact'})[0]);self.assertEqual(1,resume.call_args.kwargs['event_id']);self.assertEqual('retry-exact',resume.call_args.args[3])
        self.assertEqual([],self.app.api.calls)
    def test_retry_rejects_nonblocked_event_without_effects(self):
        self.login();self.assertEqual(409,self.call('/api/events/1/retry',{'key':'manual-retry'})[0]);self.assertEqual([],self.app.api.calls)
    def test_analytics_requires_login_filters_repository_and_never_calls_upstream(self):
        self.assertEqual(401,self.call('/api/analytics')[0])
        self.login();before=list(self.app.api.calls)
        code,raw,_=self.call('/api/analytics?repository=example%2Fproject')
        self.assertEqual(200,code);data=json.loads(raw)
        self.assertEqual('adapter_database_lifetime_snapshot',data['scope'])
        self.assertFalse(data['usage_refreshed']);self.assertEqual(before,self.app.api.calls)
        self.assertEqual(400,self.call('/api/analytics?repository=invalid')[0])
        self.assertEqual(400,self.call('/api/analytics?unknown=1')[0])
        self.assertNotIn('fixture-platform-key',raw.decode())
        self.assertEqual(200,self.call('/assets/analytics.js')[0])

    def setUp(self):
        self.directory=tempfile.TemporaryDirectory();self.app,self.server=fixture(self.directory.name)
        self.thread=threading.Thread(target=self.server.serve_forever,daemon=True);self.thread.start()
        self.http=urllib.request.build_opener(urllib.request.ProxyHandler({}),urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
        self.csrf=''

    def tearDown(self):
        self.server.shutdown();self.server.server_close();self.thread.join();self.directory.cleanup()

    def call(self,path,body=None,origin=None,csrf=None):
        headers={'Origin':origin or self.app.origin,'X-CSRF-Token':csrf if csrf is not None else self.csrf}
        if body is not None:headers['Content-Type']='application/json'
        req=urllib.request.Request(self.app.origin+'/reviews'+path,headers=headers,data=None if body is None else json.dumps(body).encode())
        try:r=self.http.open(req,timeout=3)
        except urllib.error.HTTPError as e:r=e
        with r:
            raw=r.read();return r.status,raw,r.headers

    def login(self):
        status,body,headers=self.call('/api/login',{'key':ACCESS});self.assertEqual(200,status)
        self.csrf=json.loads(body)['csrf']
        self.assertIn('HttpOnly',headers['Set-Cookie']);self.assertIn('SameSite=Strict',headers['Set-Cookie'])

    def test_workspace_bridge_bootstrap(self):
        bridge='b'*43
        self.app.auth['workspace_bridge_key']=bridge
        self.assertEqual(401,self.call('/api/session')[0])
        for key in ['wrong',bridge]:
            req=urllib.request.Request(self.app.origin+'/reviews/api/session',headers={'X-Workspace-Bridge':key})
            try: response=self.http.open(req,timeout=3)
            except urllib.error.HTTPError as e: response=e
            with response:
                self.assertEqual(200 if key==bridge else 401,response.status)
                if key==bridge:self.csrf=json.loads(response.read())['csrf']
        self.assertEqual(200,self.call('/api/items')[0])
        self.assertEqual(403,self.call('/api/logout',{},csrf='wrong')[0])
        self.assertEqual(200,self.call('/api/logout',{})[0])

    def test_auth_data_minimization_and_logout(self):
        self.assertEqual(401,self.call('/api/items')[0]);self.assertEqual(401,self.call('/api/login',{'key':'invalid'})[0])
        self.login();status,raw,_=self.call('/api/items');self.assertEqual(200,status)
        self.assertNotIn(b'fixture-platform-key',raw);self.assertNotIn(ACCESS.encode(),raw)
        items=json.loads(raw)['items'];self.assertEqual(2,len(items));self.assertNotIn('history',items[0])
        self.assertEqual(200,self.call('/api/items/1')[0])
        self.assertEqual(200,self.call('/api/logout',{})[0]);self.assertEqual(401,self.call('/api/items')[0])
        self.assertEqual([],self.app.api.calls,'Viewing the console never creates or submits tasks')

    def test_origin_csrf_and_nonblocking_reads_during_scheduler_lock(self):
        self.assertEqual(403,self.call('/api/login',{'key':ACCESS},origin='https://evil.example')[0])
        self.login();self.assertEqual(403,self.call('/api/events/1/usage',{},csrf='wrong')[0])
        with contextlib.closing(triage.Store(self.app.database)):
            self.assertEqual(200,self.call('/api/items')[0])
            self.assertEqual(409,self.call('/api/events/1/usage',{})[0])
        self.assertEqual([],self.app.api.calls)

    def test_usage_refresh_and_scoped_durable_stream(self):
        self.login();self.assertEqual(200,self.call('/api/events/1/usage',{})[0])
        data=json.loads(self.call('/api/items/1')[1]);self.assertEqual(30,data['latest']['usage']['total_tokens'])
        self.assertEqual(30,data['latest']['item_usage']['total_tokens'])
        status,raw,headers=self.call('/api/tasks/'+TASK+'/events');self.assertEqual(200,status)
        self.assertIn('text/event-stream',headers['Content-Type']);self.assertIn(b'task.snapshot',raw)
        self.assertEqual(404,self.call('/api/tasks/bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb/events')[0])
        self.assertEqual(400,self.call('/api/tasks/'+TASK+'/events?cursor=foreign:1')[0])
        self.assertTrue(all(method in ('GET','SSE') for method,_ in self.app.api.calls))

    def test_publish_receipt_is_persisted_and_replayed_without_duplicate_write(self):
        from test_reviews import GitHub
        github=GitHub();self.app.github_factory=lambda:github
        self.login()
        status,raw,_=self.call('/api/events/1/publish',{})
        self.assertEqual(200,status);self.assertEqual('PUBLISHED',json.loads(raw)['state'])
        self.assertEqual(200,self.call('/api/events/1/publish',{})[0]);self.assertEqual(1,github.posts)
        self.assertEqual(1,json.loads(self.call('/api/items/1')[1])['latest']['review']['review_id'])

    def test_password_verifier_login_and_rotation(self):
        import hashlib
        self.login()
        auth=Path(self.directory.name)/'web-login.json'
        salt='ab'*16
        verifier={'algorithm':'pbkdf2-sha256','iterations':100000,'salt':salt,'hash':hashlib.pbkdf2_hmac('sha256',b'fixture-password',bytes.fromhex(salt),100000).hex()}
        auth.write_text(json.dumps({'password':verifier}))
        app=web.Application(self.app.database,auth,self.app.api,self.app.origin)
        self.assertEqual(401,self.call('/api/items')[0])
        with self.assertRaises(web.Problem):app.login('incorrect')
        with self.assertRaises(web.Problem):app.login(ACCESS)
        token,csrf=app.login('fixture-password')
        self.assertTrue(token);self.assertTrue(csrf)

    def test_access_key_rotation_revokes_old_sessions(self):
        self.login()
        auth=Path(self.directory.name)/'web-login.json'
        auth.write_text(json.dumps({'access_key':'new_fixture_key_'+'z'*35}))
        web.Application(self.app.database,auth,self.app.api,self.app.origin)
        self.assertEqual(401,self.call('/api/items')[0])

    def test_question_answer_is_authorized_idempotent_and_queues_human_input(self):
        attention='cccccccc-cccc-cccc-cccc-cccccccccccc';work='dddddddd-dddd-dddd-dddd-dddddddddddd'
        with contextlib.closing(triage.Store(self.app.database)) as store:
            result={'summary':'Need version','category':'BUG','priority':'P2','decision':'NEEDS_INPUT','question':'Which version?','reply_draft':'','evidence':[],'next_steps':[]}
            store.update(2,state='WAITING',attention_id=attention,result=triage.encoded(result),report_body=triage.encoded({'summary':'Which version?'}))
            with store.db:store.db.execute('UPDATE items SET work_id=? WHERE number=13',(work,))
        calls=[]
        def request(method,path,body=None,idem=None):
            calls.append((method,path))
            if method=='GET':return {'id':work,'revision':1,'attention':[{'state':'OPEN','attention_id':attention}]}
            return {'attention_id':attention,'input_id':'human-input'}
        self.app.api.request=request;self.login()
        body={'text':'Version 2.1','key':'answer-once','attention_id':attention}
        self.assertEqual(200,self.call('/api/events/2/answer',body)[0])
        self.assertEqual(200,self.call('/api/events/2/answer',body)[0])
        self.assertEqual(1,len([x for x in calls if x[0]=='POST']))
        with self.app.read_db() as db:
            self.assertEqual(1,db.execute("SELECT COUNT(*) FROM events WHERE source='HUMAN'").fetchone()[0])
        self.assertTrue(all('/execute' not in path for _,path in calls))

    def test_later_pending_input_displays_earlier_unanswered_question(self):
        with contextlib.closing(triage.Store(self.app.database)) as store:
            result={'summary':'Need version','category':'BUG','priority':'P2','decision':'NEEDS_INPUT','question':'Which version?','reply_draft':'','next_steps':[],'evidence':[]}
            store.update(2,state='WAITING',attention_id='attention',result=triage.encoded(result))
            store.enqueue({'repository':'example/project','kind':'ISSUE','number':13,'state':'open','title':'Updated issue'})
        self.login();item=next(x for x in json.loads(self.call('/api/items')[1])['items'] if x['number']==13)
        self.assertEqual('WAITING',item['state']);self.assertEqual('PENDING',item['queue_state'])
        self.assertEqual('Which version?',item['latest']['blocking_question']['question'])
        self.assertEqual('WAITING',item['latest']['display_state'])
        with contextlib.closing(triage.Store(self.app.database)) as store:
            store.diagnose(item['latest']['id'],'WAITING_INPUT')
        self.assertEqual('WAITING',self.app.data(3)['latest']['display_state'])

    def test_static_csp_and_stale_publication_rejected(self):
        status,_,headers=self.call('/');self.assertEqual(200,status)
        self.assertIn("script-src 'self'",headers['Content-Security-Policy'])
        self.login()
        with contextlib.closing(triage.Store(self.app.database)) as store:
            store.enqueue({'repository':'example/project','kind':'PR','number':12,'state':'open','title':'New revision','head_sha':'b'*40})
        status,raw,_=self.call('/api/events/1/publish',{})
        self.assertEqual(409,status);self.assertEqual('EVENT_SUPERSEDED',json.loads(raw)['code'])
        self.assertEqual([],self.app.api.calls)

    def test_supplement_endpoint_reuses_queue_and_requires_csrf(self):
        self.login();body={'key':'supplement-once','text':'Check compatibility'}
        self.assertEqual(403,self.call('/api/events/1/supplement',body,csrf='invalid')[0])
        self.assertEqual(200,self.call('/api/events/1/supplement',body)[0])
        self.assertEqual(200,self.call('/api/events/1/supplement',body)[0])
        with self.app.read_db() as db:self.assertEqual(1,db.execute("SELECT COUNT(*) FROM events WHERE source='OPERATOR'").fetchone()[0])
        self.assertEqual([],self.app.api.calls)
        self.assertEqual(400,self.call('/api/events/1/supplement',body|{'text':'Changed'})[0])

    def test_stop_endpoint_cancels_only_known_task_and_is_idempotent(self):
        with contextlib.closing(triage.Store(self.app.database)) as store:store.update(1,state='RUNNING',result=None)
        state={'value':'RUNNING'};calls=[]
        def request(method,path,body=None,idem=None):
            calls.append((method,path))
            if method=='GET':return {'status':state['value']}
            if path.endswith('/cancel'):state['value']='CANCELLED';return {'status':'CANCELLED'}
            raise AssertionError('No submission or publication allowed')
        self.app.api.request=request;self.login();body={'key':'stop-once','text':'Stop current execution'}
        self.assertEqual(200,self.call('/api/events/1/stop',body)[0])
        self.assertEqual(200,self.call('/api/events/1/stop',body)[0])
        self.assertEqual(1,len([c for c in calls if c[0]=='POST']))
        self.assertEqual('STOPPED',self.app.data(1)['state'])
        self.assertEqual(409,self.call('/api/events/1/stop',body|{'key':'another'})[0])


if __name__=='__main__':
    if '--serve-fixture' in sys.argv:
        with tempfile.TemporaryDirectory() as directory:
            app,server=fixture(directory, waiting="--waiting-fixture" in sys.argv, automatic="--automatic-fixture" in sys.argv)
            print(json.dumps({'origin':app.origin,'key':ACCESS}),flush=True)
            server.serve_forever()
    else:
        unittest.main()
