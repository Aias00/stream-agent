import json
from pathlib import Path
import tempfile
import unittest
import triage
import result_length_report

class ResultLengthsTest(unittest.TestCase):
    def value(self):
        return dict(summary='摘要'*2000,question='',reply_draft='正文'*5000,category='MAINTENANCE',priority='P2',decision='RECOMMENDATION',next_steps=['后续'*500],evidence=['证据'*500],review_verdict='PASS',review_reason='理由'*2000,reviewed_head='a'*40,blocking_findings=[])
    def test_long_fields_are_accepted_and_lengths_are_idempotent_metadata_only(self):
        value=self.value();self.assertEqual(value,triage.validate_result(value))
        with tempfile.TemporaryDirectory() as d:
            with __import__('contextlib').closing(triage.Store(Path(d)/'inbox.sqlite')) as store:
                store.observe_result('task',value);store.observe_result('task',value)
                rows=store.db.execute('SELECT lengths FROM result_lengths').fetchall();self.assertEqual(1,len(rows))
                lengths=json.loads(rows[0]['lengths']);self.assertEqual(4000,lengths['summary_characters']);self.assertEqual(10000,lengths['reply_draft_characters'])
                self.assertNotIn('正文',rows[0]['lengths'])
                stats=result_length_report.report(Path(d)/'inbox.sqlite');self.assertEqual(1,stats['tasks']);self.assertEqual(10000,stats['fields']['reply_draft_characters']['p95'])
    def test_v8_has_no_answer_field_length_caps_and_preserves_verdict_rules(self):
        root=Path(__file__).parent;cap=json.loads((root/'capability-v8.json').read_text())
        self.assertNotIn('maxLength',json.dumps(cap['resultSchema']))
        value=self.value();value['review_verdict']='NEEDS_CHANGES'
        with self.assertRaises(ValueError):triage.validate_result(value)
