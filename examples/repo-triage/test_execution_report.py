import json
from pathlib import Path
import sqlite3
import tempfile
import unittest
import batched_review
import execution_report
import triage
import recovery


class ReportTest(unittest.TestCase):
    def test_all_attempts_deduplicated_missing_usage_never_zeroed(self):
        with tempfile.TemporaryDirectory() as tmp:
            store=triage.Store(Path(tmp)/'db')
            try:
                store.enqueue({'repository':'example/project','number':1,'kind':'PR','state':'open','title':'review'})
                batched_review.initialize(store);recovery.initialize(store)
                with store.db:
                    store.db.execute("UPDATE events SET task_id='final',state='DONE'")
                    for attempt,task in enumerate(('failed','retry')):store.db.execute('INSERT INTO review_node_attempts VALUES(1,?,?,?)',('part-0',attempt,task))
                    store.db.execute("INSERT INTO review_nodes(event_id,node,level,document,state,task_id) VALUES(1,'part-0',0,'{}','DONE','retry')")
                    store.db.execute("INSERT INTO event_execution_attempts VALUES(1,0,'final','input','attempt')")
                    for task,tokens in [('failed',30),('retry',50)]:
                        store.db.execute('INSERT INTO task_usage VALUES(?,?)',(task,json.dumps({'complete':True,'known_input_tokens':10,'known_output_tokens':tokens-10,'known_total_tokens':tokens,'model_calls':1,'missing_usage_calls':0})))
                before=store.db.total_changes;value=execution_report.report(store.db)
                self.assertEqual(before,store.db.total_changes)
                self.assertEqual(3,value['usage']['unique_tasks']);self.assertEqual(80,value['usage']['known_total_tokens'])
                self.assertIsNone(value['usage']['total_tokens']);self.assertEqual(1,value['usage']['uncached_tasks'])
                self.assertEqual(50,value['retry_usage']['total_tokens'])
                self.assertEqual('DONE',value['items'][0]['latest_state'])
            finally:store.close()


if __name__=='__main__':unittest.main()
