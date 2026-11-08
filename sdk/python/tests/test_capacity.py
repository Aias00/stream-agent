import unittest
from stream_agent import CapacityGate,validate_capacity

def snapshot(available=4):
    def bucket(name):return dict(resource=name,active=0,limit=16,available=16,can_submit=True)
    return dict(protocol_version='1',advisory=True,tasks=bucket('tasks'),executions=bucket('executions'),max_running=4,dispatch_available=available,retry_after_seconds=1)
class CapacityTest(unittest.TestCase):
    def test_gate_uses_one_snapshot_and_reserves_locally(self):
        calls=[]
        gate=CapacityGate(lambda *args:calls.append(args) or snapshot())
        self.assertTrue(gate.allow('executions',2));gate.reserve(2);self.assertTrue(gate.allow('tasks',2));gate.reserve(2)
        self.assertFalse(gate.allow());self.assertEqual([('GET','/api/v1/capacity')],calls)
    def test_malformed_feedback_fails_closed(self):
        for change in ({'dispatch_available':True},{'dispatch_available':5},{'protocol_version':'2'},{'advisory':False}):
            with self.assertRaises(ValueError):validate_capacity(snapshot()|change)
