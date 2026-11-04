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

    def test_named_intent_is_frozen_and_legacy_intent_is_not_rewritten(self):
        with tempfile.TemporaryDirectory() as directory, contextlib.closing(triage.Store(Path(directory)/'inbox.sqlite')) as store:
            row={'id':1,'event_key':'event-1','state':'PENDING','repo':'apache/shenyu','number':123}
            value=correlation.final_reference(store,row)
            self.assertIn('apache/shenyu #123',value['trace_name'])
            self.assertEqual(value,correlation.final_reference(store,row|{'state':'DISPATCHING','number':456}))
            store.db.execute('INSERT INTO execution_correlations VALUES(?,?)',(2,'legacy'))
            self.assertNotIn('trace_name',correlation.final_reference(store,row|{'id':2}))
