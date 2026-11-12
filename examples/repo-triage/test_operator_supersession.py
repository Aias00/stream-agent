import contextlib
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch

import batched_review
import triage


class OperatorSupersessionTest(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory()
        self.path=Path(self.temp.name)/'inbox.sqlite'
        self.store=triage.Store(self.path)
        self.snapshot={'repository':'example/project','number':1,'kind':'PR','title':'Change',
            'state':'open','base_sha':'b'*40,'head_sha':'a'*40}
        self.store.enqueue(self.snapshot|{'analysis_request':'Pinned request'},'operator.old',source='OPERATOR')
        self.store.enqueue(self.snapshot|{'head_sha':'c'*40},'github.current')
        self.store.bind({'origin':'https://agent.example','tenant':'tenant','subject':'subject','capability':'repo.triage','version':'11'})
        with self.store.db:
            self.store.db.execute("UPDATE items SET work_id='work'")
            self.store.db.execute("INSERT INTO event_processing VALUES(1,3,NULL,'REVIEW_HEAD_CHANGED')")
        self.api=Mock(origin='https://agent.example',headers={'X-Agent-Tenant':'tenant','X-Agent-Subject':'subject'})
        self.api.request.return_value={'inputs':[{'input_id':'input','state':'PENDING'}],'executions':[]}

    def tearDown(self):
        self.store.close();self.temp.cleanup()

    def row(self):return dict(self.store.db.execute('SELECT * FROM events WHERE id=1').fetchone())

    def test_cli_preserves_evidence_and_unshadows_current_head_without_dispatch(self):
        self.store.update(1,input_id='input')
        before=self.row();quarantine=tuple(self.store.db.execute('SELECT * FROM event_processing').fetchone())
        self.store.close()
        with patch('sys.argv',['triage.py','--db',str(self.path),'supersede-operator-request','--event-id','1','--reason','Review current head']),patch('triage.api_from_env',return_value=self.api),contextlib.redirect_stdout(io.StringIO()) as output:
            triage.main()
        self.assertEqual('SUPERSEDED',json.loads(output.getvalue())['state'])
        self.api.request.assert_called_once_with('GET',triage.ROOT+'/work')
        self.store=triage.Store(self.path)
        self.assertEqual(before|{'state':'SUPERSEDED'},self.row())
        self.assertEqual(quarantine,tuple(self.store.db.execute('SELECT * FROM event_processing').fetchone()))
        self.assertEqual('Review current head',self.store.db.execute('SELECT reason FROM operator_supersessions').fetchone()[0])
        selected=self.store.db.execute('SELECT id FROM events WHERE '+triage.SELECTABLE_EVENT_PREDICATE+' ORDER BY (input_id IS NULL),id LIMIT 1').fetchone()[0]
        self.assertEqual(2,selected)
        result=self.store.supersede_operator_request(1,'Review current head')
        self.assertTrue(result['replayed']);self.assertEqual(1,self.store.db.execute('SELECT COUNT(*) FROM operator_supersessions').fetchone()[0])
        with self.assertRaises(ValueError):self.store.supersede_operator_request(1,'Different reason')

    def test_no_input_needs_no_remote_access(self):
        self.assertEqual('SUPERSEDED',self.store.supersede_operator_request(1,'Current head')['state'])
        self.api.request.assert_not_called()

    def test_rejects_non_operator_non_pending_and_non_quarantined(self):
        for field,value in (('source','GITHUB'),('source','HUMAN'),('state','DISPATCHING'),('state','DONE')):
            with self.subTest(field=field,value=value):
                with self.store.db:self.store.db.execute('UPDATE events SET '+field+'=? WHERE id=1',(value,))
                with self.assertRaises(ValueError):self.store.supersede_operator_request(1,'Current head')
                with self.store.db:self.store.db.execute("UPDATE events SET source='OPERATOR',state='PENDING' WHERE id=1")
        with self.store.db:self.store.db.execute('UPDATE event_processing SET retry_at=123')
        with self.assertRaises(ValueError):self.store.supersede_operator_request(1,'Current head')
        with self.assertRaises(ValueError):self.store.supersede_operator_request(999,'Current head')

    def test_rejects_execution_evidence_and_unknown_dispatch_intents(self):
        for field in ('task_id','attempt_id','result','report_body','attention_id'):
            with self.subTest(field=field):
                self.store.update(1,**{field:'evidence'})
                with self.assertRaises(ValueError):self.store.supersede_operator_request(1,'Current head')
                self.store.update(1,**{field:None})
        with self.store.db:
            self.store.db.execute('CREATE TABLE review_dispatch_intents(op_key TEXT PRIMARY KEY,task_id TEXT)')
            self.store.db.execute("INSERT INTO review_dispatch_intents VALUES('operator.old.final.input',NULL)")
        with self.assertRaises(ValueError):self.store.supersede_operator_request(1,'Current head')
        self.assertEqual('PENDING',self.row()['state'])

    def test_rejects_dispatched_partition(self):
        batched_review.initialize(self.store)
        with self.store.db:self.store.db.execute("INSERT INTO review_nodes(event_id,node,level,document,task_id,state) VALUES(1,'leaf',0,'{}','task','RUNNING')")
        with self.assertRaises(ValueError):self.store.supersede_operator_request(1,'Current head')

    def test_remote_input_must_be_pending_without_execution(self):
        self.store.update(1,input_id='input')
        for view in ({},{'inputs':[{'input_id':'input','state':'PROCESSED'}]},
                {'inputs':[{'input_id':'input','state':'PENDING','task_id':'task'}]},
                {'inputs':[{'input_id':'input','state':'PENDING'}],'executions':[{'input_id':'input','task_id':'task'}]}):
            with self.subTest(view=view):
                self.api.request.return_value=view
                with self.assertRaises(ValueError):self.store.supersede_operator_request(1,'Current head',self.api)
                self.assertEqual('PENDING',self.row()['state'])
        with self.assertRaises(ValueError):self.store.supersede_operator_request(1,'Current head')
        self.api.origin='https://other.example'
        with self.assertRaises(ValueError):self.store.supersede_operator_request(1,'Current head',self.api)

    def test_reason_is_required_and_bounded(self):
        for reason in ('','  ','x'*501,'\U0001f600'*251,None):
            with self.subTest(reason_type=type(reason).__name__):
                with self.assertRaises(ValueError):self.store.supersede_operator_request(1,reason)
        self.assertEqual('PENDING',self.row()['state'])


if __name__=='__main__':unittest.main()
