import importlib.util
from pathlib import Path
import tempfile
import json
import time
import unittest
import sys
sys.path.insert(0,str(Path(__file__).parent))
spec=importlib.util.spec_from_file_location('bootstrap',Path(__file__).with_name('bootstrap.py'))
m=importlib.util.module_from_spec(spec);spec.loader.exec_module(m)

class BootstrapTest(unittest.TestCase):
    def test_drift_does_not_silently_replace_ownership_or_handlers(self):
        self.assertTrue(m.matches({'revision':4,'scopes':['b','a'],'processors':None},{'revision':0,'scopes':['a','b']}))
        self.assertFalse(m.matches({'scopes':['a','admin']},{'scopes':['a']}))
        self.assertFalse(m.matches({'id':'agent','processors':{'bindings':['unexpected']}},{'id':'agent'}))
        self.assertFalse(m.matches({'id':'cap','modelBindingId':'other'},{'id':'cap'}))

    def test_unknown_feature_stops_before_registration_or_key_issuance(self):
        calls=[]
        class Admin:
            def call(self,method,path,body=None):
                calls.append((method,path));raise m.triage.RemoteError(404,'REQUEST_REJECTED')
        with tempfile.TemporaryDirectory() as directory,self.assertRaisesRegex(ValueError,'WorkItem API unavailable'):
            m.provision(Admin(),Path(directory),{},lambda _:None,'engineering','bot')
        self.assertEqual(1,len(calls));self.assertEqual('GET',calls[0][0])

    def test_resource_mode_requires_explicit_matching_application_and_key_scopes(self):
        root=Path(__file__).parent
        agent,capability,client,policy=[json.loads((root/name).read_text()) for name in ('agent.json','capability.json','client.json','business-tenants.json')]
        legacy=list(client['scopes']);client['scopes']=legacy+['context:read','context:write'];policy['revision']=1
        calls=[]
        class Admin:
            def call(self,method,path,body=None):
                calls.append((method,path))
                if path.endswith('/agents'):return {'items':[agent]}
                if path.endswith('/business-tenant-policy'):return policy
                return {}
            def pages(self,path):
                if path.endswith('/capabilities'):return [{'enabled':True,'definition':{'agent':agent,'capability':capability}}]
                if path.endswith('/clients'):return [client]
                return [{'id':'legacy','revoked':False,'expiresAt':int(time.time()*1000)+60000,'scopes':legacy}]
        state={'credential':{'id':'legacy'},'phase':'READY'}
        with tempfile.TemporaryDirectory() as directory:
            with self.assertRaisesRegex(ValueError,'application differs'):
                m.provision(Admin(),Path(directory),state,lambda _:None,'engineering','bot')
            with self.assertRaisesRegex(ValueError,'lacks required scopes'):
                m.provision(Admin(),Path(directory),state,lambda _:None,'engineering','bot',True)
        self.assertTrue(all(method=='GET' for method,_ in calls),'No implicit grant or credential rotation')

    def test_v3_registers_bounded_profile_before_freezing_capability(self):
        root=Path(__file__).parent
        agent=json.loads((root/'agent-v2.json').read_text());agent['revision']=2
        client=json.loads((root/'client.json').read_text());client['grants']=['repo.triage@3']
        policy=json.loads((root/'business-tenants.json').read_text());policy['revision']=1
        calls=[]
        class Admin:
            def call(self,method,path,body=None):
                calls.append((method,path,body))
                if path=='/agents':return {'items':[agent]}
                if path.endswith('/business-tenant-policy'):return policy
                return body or {}
            def pages(self,path):
                if path.endswith('/clients'):return [client]
                if path.endswith('/keys'):return [{'id':'existing','revoked':False,'expiresAt':int(time.time()*1000)+60000,'scopes':client['scopes']}]
                return []
        with tempfile.TemporaryDirectory() as directory:
            state={'origin':'http://127.0.0.1:18080','phase':'READY','credential':{'id':'existing'},'api_key':'fixture-only'}
            m.provision(Admin(),Path(directory),state,lambda _:None,'engineering','bot',publication_version='3')
        profile=next(i for i,x in enumerate(calls) if x[0]=='PUT' and '/execution-profiles/' in x[1])
        cap=next(i for i,x in enumerate(calls) if x[0]=='POST' and '/capabilities?' in x[1])
        self.assertLess(profile,cap);self.assertEqual(60,calls[profile][2]['firstResponseSeconds']);self.assertEqual('repo-triage',calls[cap][2]['executionProfileId'])

    def test_v4_requests_context_scopes_and_explicit_review_schema(self):
        root=Path(__file__).parent
        agent=json.loads((root/'agent-v4.json').read_text());agent['revision']=2
        client=json.loads((root/'client.json').read_text());client['grants']=['repo.triage@4']
        client['scopes']=sorted(set(client['scopes'])|{'context:read','context:write'})
        policy=json.loads((root/'business-tenants.json').read_text());policy['revision']=1
        calls=[]
        class Admin:
            def call(self,method,path,body=None):
                calls.append((method,path,body))
                if path=='/agents':return {'items':[agent]}
                if path.endswith('/business-tenant-policy'):return policy
                return body or {}
            def pages(self,path):
                if path.endswith('/clients'):return [client]
                if path.endswith('/keys'):return [{'id':'existing','revoked':False,'expiresAt':int(time.time()*1000)+60000,'scopes':client['scopes']}]
                return []
        with tempfile.TemporaryDirectory() as directory:
            state={'origin':'http://127.0.0.1:18080','phase':'READY','credential':{'id':'existing'},'api_key':'fixture-only'}
            m.provision(Admin(),Path(directory),state,lambda _:None,'engineering','bot',publication_version='4')
        cap=next(x[2] for x in calls if x[0]=='POST' and '/capabilities?' in x[1])
        self.assertEqual('4',cap['version']);self.assertIn('review_verdict',cap['resultSchema']['required'])

    def test_v5_requests_context_scopes_and_partitioned_review_schema(self):
        root=Path(__file__).parent
        agent=json.loads((root/'agent-v5.json').read_text());agent['revision']=2
        client=json.loads((root/'client.json').read_text());client['grants']=['repo.triage@5']
        client['scopes']=sorted(set(client['scopes'])|{'context:read','context:write'})
        policy=json.loads((root/'business-tenants.json').read_text());policy['revision']=1
        calls=[]
        class Admin:
            def call(self,method,path,body=None):
                calls.append((method,path,body))
                if path=='/agents':return {'items':[agent]}
                if path.endswith('/business-tenant-policy'):return policy
                return body or {}
            def pages(self,path):
                if path.endswith('/clients'):return [client]
                if path.endswith('/keys'):return [{'id':'existing','revoked':False,'expiresAt':int(time.time()*1000)+60000,'scopes':client['scopes']}]
                return []
        with tempfile.TemporaryDirectory() as directory:
            state={'origin':'http://127.0.0.1:18080','phase':'READY','credential':{'id':'existing'},'api_key':'fixture-only'}
            m.provision(Admin(),Path(directory),state,lambda _:None,'engineering','bot',publication_version='5')
        cap=next(x[2] for x in calls if x[0]=='POST' and '/capabilities?' in x[1])
        self.assertEqual('5',cap['version']);self.assertIn('review_verdict',cap['resultSchema']['required'])

    def test_v6_requests_long_review_profile_and_expanded_schema(self):
        root=Path(__file__).parent
        agent=json.loads((root/'agent-v6.json').read_text());agent['revision']=2
        client=json.loads((root/'client.json').read_text());client['grants']=['repo.triage@6']
        client['scopes']=sorted(set(client['scopes'])|{'context:read','context:write'})
        policy=json.loads((root/'business-tenants.json').read_text());policy['revision']=1
        calls=[]
        class Admin:
            def call(self,method,path,body=None):
                calls.append((method,path,body))
                if path=='/agents':return {'items':[agent]}
                if path.endswith('/business-tenant-policy'):return policy
                return body or {}
            def pages(self,path):
                if path.endswith('/clients'):return [client]
                if path.endswith('/keys'):return [{'id':'existing','revoked':False,'expiresAt':int(time.time()*1000)+60000,'scopes':client['scopes']}]
                return []
        with tempfile.TemporaryDirectory() as directory:
            state={'origin':'http://127.0.0.1:18080','phase':'READY','credential':{'id':'existing'},'api_key':'fixture-only'}
            m.provision(Admin(),Path(directory),state,lambda _:None,'engineering','bot',publication_version='6')
        cap=next(x[2] for x in calls if x[0]=='POST' and '/capabilities?' in x[1])
        self.assertEqual('6',cap['version']);self.assertIn('review_verdict',cap['resultSchema']['required'])
        self.assertEqual(8000,cap['resultSchema']['properties']['reply_draft']['maxLength'])
        self.assertEqual('repo-triage-long-review',cap['executionProfileId'])

    def test_private_state_is_atomic_and_environment_rejects_process_configuration(self):
        with tempfile.TemporaryDirectory() as directory:
            file=Path(directory)/'private.json';m.private_json(file,{'phase':'ISSUING'})
            self.assertEqual(0o600,file.stat().st_mode & 0o777)
            self.assertFalse(file.with_name(file.name+'.next').exists())
            m.private_json(file,{'PATH':'/untrusted'})
            with self.assertRaises(ValueError):m.triage.load_environment(file)

if __name__=='__main__':unittest.main()
