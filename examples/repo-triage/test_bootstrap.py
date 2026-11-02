import importlib.util
from pathlib import Path
import tempfile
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

    def test_private_state_is_atomic_and_environment_rejects_process_configuration(self):
        with tempfile.TemporaryDirectory() as directory:
            file=Path(directory)/'private.json';m.private_json(file,{'phase':'ISSUING'})
            self.assertEqual(0o600,file.stat().st_mode & 0o777)
            self.assertFalse(file.with_name(file.name+'.next').exists())
            m.private_json(file,{'PATH':'/untrusted'})
            with self.assertRaises(ValueError):m.triage.load_environment(file)

if __name__=='__main__':unittest.main()
