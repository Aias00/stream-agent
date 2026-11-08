import sys
from pathlib import Path
try:import stream_agent
except ModuleNotFoundError:sys.path.insert(0,str(Path(__file__).resolve().parents[2]/'sdk/python'))
import os
import unittest
from unittest.mock import patch
import test_batched_review as fixtures
import triage
import dispatch_admission
class PlatformAdmissionTest(unittest.TestCase):
    def setUp(self):self.f=fixtures.BatchTest();self.f.setUp()
    def tearDown(self):self.f.tearDown()
    def test_platform_pressure_defers_new_tasks_but_keeps_unknown_replay(self):
        def request(method,path,*args):
            if path=='/api/v1/capacity':raise triage.RemoteError(429,'QUEUE_LIMITED',30)
            return {'status':'COMPLETED'}
        self.f.processor.api.request=request
        with patch.dict(os.environ,{'REPO_TRIAGE_ADMISSION_MODE':'platform'}):
            admission=dispatch_admission.Admission(self.f.processor)
            self.assertFalse(admission.available('fresh'))
            admission.reserve('original-unknown');self.assertTrue(admission.available('original-unknown'))
            self.assertEqual('QUEUE_LIMITED',admission.control.state()['capacity_reason'])
    def test_local_safety_and_server_capacity_both_apply(self):
        from stream_agent import CapacityGate
        def bucket(name):return dict(resource=name,active=0,limit=16,available=16,can_submit=True)
        calls=[]
        self.f.processor.api.request=lambda *args:calls.append(args) or dict(protocol_version='1',advisory=True,tasks=bucket('tasks'),executions=bucket('executions'),max_running=4,dispatch_available=1)
        with patch.dict(os.environ,{'REPO_TRIAGE_ADMISSION_MODE':'platform'}):
            admission=dispatch_admission.Admission(self.f.processor);self.assertTrue(admission.available('first'));admission.reserve('first')
            self.assertFalse(admission.available('second'));self.assertEqual(1,len(calls))
