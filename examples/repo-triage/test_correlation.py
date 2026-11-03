import contextlib
from pathlib import Path
import tempfile
import unittest
import triage
import correlation

class CorrelationTest(unittest.TestCase):
    def test_new_intent_keeps_correlation_after_lost_dispatch_but_legacy_does_not_change(self):
        with tempfile.TemporaryDirectory() as directory, contextlib.closing(triage.Store(Path(directory)/'inbox.sqlite')) as store:
            row={'id':1,'event_key':'event-1','state':'PENDING'}
            value=correlation.final_reference(store,row)
            self.assertEqual({'correlation_id':'event-1','step_id':'final'},value)
            self.assertEqual(value,correlation.final_reference(store,row|{'state':'DISPATCHING'}))
            self.assertEqual({},correlation.final_reference(store,{'id':2,'event_key':'legacy','state':'DISPATCHING'}))
            self.assertNotEqual(value,correlation.final_reference(store,{'id':3,'event_key':'new-event','state':'PENDING'}))
