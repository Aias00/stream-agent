import json
import unittest
from stream_agent import PressureGate,PressurePolicy
class PressureTest(unittest.TestCase):
    def setUp(self):self.state='{}';self.now=1000
    def load(self):return json.loads(self.state)
    def save(self,state):self.state=json.dumps(state)
    def gate(self):return PressureGate(self.load,self.save,PressurePolicy(),lambda:self.now)
    def test_policy_is_reusable_with_host_storage_and_survives_gate_recreation(self):
        self.assertFalse(self.gate().allow(4));self.assertFalse(self.gate().allow(3));self.assertTrue(self.gate().allow(2))
        self.assertFalse(self.gate().intake(64));self.assertFalse(self.gate().intake(40));self.assertTrue(self.gate().intake(32))
    def test_capacity_feedback_and_retry_share_are_independent(self):
        self.gate().rejected(429,'RATE_LIMITED',120,'operation')
        self.assertFalse(self.gate().allow(0));self.now+=121
        self.assertFalse(self.gate().allow(1,retries=1,retry=True));self.assertTrue(self.gate().allow(1,retries=1,retry=False))
        self.assertTrue(self.gate().known_rejection('operation'))
