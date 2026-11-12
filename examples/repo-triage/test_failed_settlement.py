import copy
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import dispatch_admission
import integration
import recovery
import triage


class FailedSettlementTest(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory();self.path=Path(self.temp.name)/'inbox.sqlite';self.store=triage.Store(self.path)
        self.snapshot={'repository':'example/project','number':1,'kind':'ISSUE','state':'open','title':'Issue'}
        self.store.enqueue(self.snapshot,'old')
        with self.store.db:self.store.db.execute("UPDATE items SET work_id='work'")
        self.store.update(1,state='RECOVERY_BLOCKED',task_id='failed',attempt_id='attempt',input_id='old-input')
        recovery.initialize(self.store)
        with self.store.db:
            self.store.db.execute("INSERT INTO event_recovery VALUES(1,'BLOCKED','RESULT_SCHEMA_INVALID',0,4,'failed')")
            self.store.db.execute("INSERT INTO event_execution_attempts VALUES(1,4,'failed','old-input','attempt')")
        integration.remember_protocol(self.store,'failed',2)
        self.view={'status':'OPEN','stage':'BLOCKED','revision':17,'attention':[],
                   'inputs':[{'input_id':'old-input','task_id':'failed','state':'DISPATCHED'}],
                   'executions':[{'input_id':'old-input','attempt_id':'attempt','task_id':'failed'}],'reports':[]}
        self.task={'status':'FAILED','result_status':'INVALID','error':'RESULT_SCHEMA_INVALID'}
        self.calls=[];self.lose=None;self.revision_conflict=False;self.reject=None
        self.processor=triage.Processor(self.store,self,version='11')

    def tearDown(self):self.store.close();self.temp.cleanup()

    def row(self,event_id=1):
        return self.store.db.execute('SELECT i.*,e.* FROM items i JOIN events e USING(repo,number) WHERE e.id=?',(event_id,)).fetchone()

    def request(self,method,path,body=None,key=None):
        if method=='GET':
            if path==triage.ROOT+'/work':return copy.deepcopy(self.view)
            if path in ('/api/v1/tasks/failed','/api/v2/tasks/failed','/api/v2/tasks/next-task'):return copy.deepcopy(self.task)
            if path=='/api/v2/tasks/next-task/result':
                from test_batched_review import result
                return {'validation':'VALIDATED','data':result()}
            if path=='/api/v1/tasks/new-task':return {'status':'RUNNING'}
            raise AssertionError(path)
        self.calls.append((path,copy.deepcopy(body),key))
        if path.endswith('/reports'):
            saved=self.store.db.execute('SELECT * FROM operations WHERE op_key=?',(key,)).fetchone()
            self.assertEqual(body,json.loads(saved['body']))
            self.assertEqual(body,json.loads(self.row()['report_body']))
            self.assertFalse(self.store.db.in_transaction)
            if self.revision_conflict:
                self.revision_conflict=False;self.view['revision']+=1
                raise triage.RemoteError(409,'WORK_REVISION_CONFLICT')
            if self.lose=='uncommitted':
                self.lose=None;self.view['revision']+=1
                raise triage.AdapterError('REMOTE_TRANSPORT_FAILED')
            if not any(r['attempt_id']==body['attempt_id'] for r in self.view['reports']):
                self.view['reports'].append({'report_id':'report','attempt_id':body['attempt_id'],'kind':body['kind'],'summary':body['summary']})
                source=next(i for i in self.view['inputs'] if i['input_id']==self.view['executions'][-1]['input_id'])
                source['state']='PROCESSED';self.view['revision']+=1
            if self.lose=='committed':
                self.lose=None;raise triage.AdapterError('REMOTE_TRANSPORT_FAILED')
            return {'report_id':'report','kind':body['kind'],'attention_id':''}
        if path.endswith('/recovery'):return {'status':body['status']}
        if path=='/api/v1/context-resources':return {'resource_id':'evidence','revision':1,'sha256':'f'*64}
        if path.endswith('/execute'):
            if self.reject:raise self.reject
            if self.view['inputs'][0]['state']!='PROCESSED':raise triage.RemoteError(409,'WORK_REPORT_REQUIRED')
            return {'task':{'id':'new-task'},'attempt_id':'new-attempt'}
        if path.startswith('/api/v3/incidents'):return {'id':'incident'}
        raise AssertionError(path)

    def reports(self):return [c for c in self.calls if c[0].endswith('/reports')]

    def newer(self):
        self.store.enqueue(self.snapshot|{'body':'New evidence'},'new','new-input')
        self.view['inputs'].append({'input_id':'new-input','task_id':None,'state':'PENDING'})
        return self.row(2)

    def test_issue_exhaustion_sends_one_stable_failed_report_and_retains_technical_block(self):
        self.assertFalse(self.store.db.execute("SELECT 1 FROM sqlite_master WHERE name='review_plans'").fetchone())
        recovery.root(self.processor,self.row(),self.task)
        dispatch_admission.reconcile_blocked(self.processor)
        self.assertEqual(1,len(self.reports()));self.assertEqual('old.close-failed-attempt',self.reports()[0][2])
        self.assertEqual('FAILED',self.reports()[0][1]['kind'])
        self.assertEqual('RECOVERY_BLOCKED',self.row()['state'])
        self.assertEqual('BLOCKED',self.store.db.execute('SELECT status FROM event_recovery').fetchone()[0])
        self.assertEqual('PROCESSED',self.view['inputs'][0]['state'])

    def test_response_loss_replays_identical_key_and_body_after_restart(self):
        self.lose='uncommitted'
        with self.assertRaises(triage.AdapterError):recovery.root(self.processor,self.row(),self.task)
        self.store.close();self.store=triage.Store(self.path);self.processor=triage.Processor(self.store,self,version='11')
        self.processor.one(self.row())
        self.assertEqual(2,len(self.reports()));self.assertEqual(self.reports()[0],self.reports()[1])
        receipt=self.store.db.execute("SELECT receipt FROM operations WHERE op_key='old.close-failed-attempt'").fetchone()[0]
        self.assertEqual('report',json.loads(receipt)['report_id'])
        self.assertIsNone(self.store.db.execute("SELECT 1 FROM operations WHERE op_key='old.report'").fetchone())

    def test_committed_response_loss_syncs_existing_final_without_second_post(self):
        self.lose='committed'
        with self.assertRaises(triage.AdapterError):recovery.root(self.processor,self.row(),self.task)
        dispatch_admission.reconcile_blocked(self.processor)
        self.assertEqual(1,len(self.reports()))
        self.assertEqual('report',json.loads(self.store.db.execute("SELECT receipt FROM operations WHERE op_key='old.close-failed-attempt'").fetchone()[0])['report_id'])

    def test_preexisting_failed_report_intent_reuses_original_key_and_body(self):
        body={'expected_revision':17,'attempt_id':'attempt','kind':'FAILED','summary':'Earlier failed intent'}
        self.store.update(1,report_body=triage.encoded(body));self.lose='uncommitted'
        with self.assertRaises(triage.AdapterError):self.processor.mutation('old.report',triage.ROOT+'/work/reports',body)
        dispatch_admission.reconcile_blocked(self.processor)
        self.assertEqual(2,len(self.reports()));self.assertEqual(self.reports()[0],self.reports()[1])
        self.assertEqual('old.report',self.reports()[1][2])
        self.assertIsNone(self.store.db.execute("SELECT 1 FROM operations WHERE op_key='old.close-failed-attempt'").fetchone())

    def test_completed_task_with_invalid_business_result_replays_failed_settlement(self):
        self.task={'status':'COMPLETED'};self.lose='uncommitted'
        with self.assertRaises(triage.AdapterError):recovery.root(self.processor,self.row(),self.task)
        dispatch_admission.reconcile_blocked(self.processor)
        self.assertEqual(2,len(self.reports()));self.assertEqual(self.reports()[0],self.reports()[1])
        self.assertEqual('RECOVERY_BLOCKED',self.row()['state'])

    def successor(self):
        recovery.root(self.processor,self.row(),self.task)
        self.store.update(1,state='RUNNING',input_id='next-input',task_id='next-task',attempt_id='next-attempt',report_body=None)
        integration.remember_protocol(self.store,'next-task',2)
        self.view['executions'].append({'input_id':'next-input','task_id':'next-task','attempt_id':'next-attempt'})
        self.view['inputs'].append({'input_id':'next-input','task_id':'next-task','state':'DISPATCHED'})

    def test_operator_successor_failure_uses_its_own_stable_settlement_key(self):
        self.successor();self.lose='uncommitted'
        with self.assertRaises(triage.AdapterError):self.processor.one(self.row())
        self.processor.one(self.row())
        self.assertEqual('old.close-failed-attempt',self.reports()[0][2])
        self.assertEqual('next-attempt.close-failed-attempt',self.reports()[1][2]);self.assertEqual(self.reports()[1],self.reports()[2])
        self.assertEqual('next-attempt',json.loads(self.row()['report_body'])['attempt_id'])

    def test_old_settlement_intent_does_not_close_a_successful_operator_successor(self):
        self.successor();self.task={'status':'COMPLETED'}
        outcome=self.processor.one(self.row())
        self.assertEqual('DONE',outcome['state']);self.assertEqual('READY',self.reports()[-1][1]['kind'])
        self.assertEqual('old.report',self.reports()[-1][2])

    def test_existing_final_is_verified_and_synced_without_post(self):
        self.view['inputs'][0]['state']='PROCESSED'
        self.view['reports']=[{'attempt_id':'attempt','report_id':'earlier','kind':'FAILED','summary':'Earlier failure report'}]
        dispatch_admission.reconcile_blocked(self.processor)
        self.assertEqual([],self.reports());self.assertEqual('Earlier failure report',json.loads(self.row()['report_body'])['summary'])
        self.assertEqual('earlier',json.loads(self.store.db.execute("SELECT receipt FROM operations WHERE op_key='old.close-failed-attempt'").fetchone()[0])['report_id'])

    def test_inconsistent_existing_final_is_isolated(self):
        self.view['reports']=[{'attempt_id':'attempt','report_id':'earlier','kind':'FAILED','summary':'Earlier failure report'}]
        outcome=dispatch_admission.reconcile_blocked(self.processor)
        self.assertEqual('REPORT_SETTLEMENT_MISMATCH',outcome[0]['error_code']);self.assertEqual([],self.reports())

    def test_stopped_expired_historical_or_undispatched_attempt_never_reports(self):
        original=copy.deepcopy(self.view)
        for change in ({'status':'STOPPED'},{'stage':'EXPIRED'},{'deadline':1},
                       {'executions':[{'task_id':'other','input_id':'other','attempt_id':'other'}]},
                       {'inputs':[{'input_id':'old-input','task_id':'failed','state':'PROCESSED'}]}):
            with self.subTest(change=change):
                self.view=copy.deepcopy(original)|change
                dispatch_admission.reconcile_blocked(self.processor)
                self.assertEqual([],self.reports())

    def test_pr_shards_without_final_attempt_never_report(self):
        import batched_review
        from test_batched_review import plan
        with self.store.db:self.store.db.execute("UPDATE items SET kind='PR'")
        self.store.update(1,task_id=None,attempt_id=None,input_id=None)
        batched_review.initialize(self.store)
        document=triage.encoded(plan(1,1))
        with self.store.db:
            self.store.db.execute('DELETE FROM event_execution_attempts');self.store.db.execute('DELETE FROM event_recovery')
            self.store.db.execute('INSERT INTO review_plans VALUES(?,?,?)',(1,document,triage.digest(document)))
            self.store.db.execute("INSERT INTO review_nodes(event_id,node,level,document,state,task_id,retry,failure_code) VALUES(1,'part-0',0,?,'RECOVERY_BLOCKED','failed',4,'RESULT_SCHEMA_INVALID')",(document,))
        self.view['executions']=[];self.view['inputs']=[]
        dispatch_admission.reconcile_blocked(self.processor)
        self.assertEqual([],self.reports());self.assertIsNone(self.row()['attempt_id'])
        self.assertEqual('RECOVERY_BLOCKED',self.store.db.execute('SELECT state FROM review_nodes').fetchone()[0])
        self.assertEqual(0,self.store.db.execute('SELECT COUNT(*) FROM event_execution_attempts').fetchone()[0])

    def test_permanent_failure_settles_without_retrying(self):
        with self.store.db:self.store.db.execute('DELETE FROM event_recovery');self.store.db.execute('DELETE FROM event_execution_attempts')
        recovery.root(self.processor,self.row(),{'status':'FAILED','error':'MODEL_AUTH_REJECTED'})
        self.assertEqual(1,len(self.reports()));self.assertFalse(any(c[0].endswith('/retry') for c in self.calls))

    def test_retryable_failure_with_remaining_budget_does_not_report(self):
        with self.store.db:self.store.db.execute('DELETE FROM event_recovery');self.store.db.execute('DELETE FROM event_execution_attempts')
        recovery.root(self.processor,self.row(),self.task)
        self.assertEqual([],self.reports());self.assertEqual('RECOVERING',self.row()['state'])

    def test_definitive_revision_conflict_refreshes_only_cas_on_same_key(self):
        self.revision_conflict=True
        with self.assertRaises(triage.RemoteError):recovery.root(self.processor,self.row(),self.task)
        recovery.root(self.processor,self.row(),self.task)
        first,second=self.reports();self.assertEqual(first[2],second[2])
        self.assertEqual(first[1]|{'expected_revision':18},second[1])

    def test_dependency_wait_keeps_attempts_settles_prior_and_dispatches_on_later_run(self):
        self.newer()
        with self.store.db:self.store.db.execute("INSERT INTO event_processing VALUES(2,3,0,'REMOTE_TRANSPORT_FAILED')")
        # Settlement initially needs replay; dependency handling itself then settles it.
        with patch('dispatch_admission.reconcile_blocked',return_value=[]):outcome=self.processor.process()
        self.assertEqual('WAITING_REPORT',outcome[-1]['state'])
        saved=self.store.db.execute('SELECT * FROM event_processing WHERE event_id=2').fetchone()
        self.assertEqual(3,saved['attempts']);self.assertEqual('WORK_REPORT_REQUIRED',saved['code'])
        self.assertEqual('PROCESSED',self.view['inputs'][0]['state']);self.assertEqual(1,len(self.reports()))
        self.assertEqual(0,self.store.db.execute('SELECT COUNT(*) FROM review_dispatch_intents WHERE task_id IS NULL').fetchone()[0])
        outcome=self.processor.process()
        self.assertEqual('new-task',self.row(2)['task_id']);self.assertEqual('RUNNING',outcome[-1]['state'])
        self.assertIsNone(self.store.db.execute('SELECT 1 FROM event_processing WHERE event_id=2').fetchone())
        self.assertEqual(2,len([c for c in self.calls if c[0].endswith('/execute')]))

    def test_unsettleable_dependency_has_separate_bound_and_never_burns_attempts(self):
        self.newer();self.view['status']='STOPPED'
        with self.store.db:self.store.db.execute("INSERT INTO event_processing VALUES(2,3,0,'WORK_REPORT_REQUIRED')")
        with patch('triage.REPORT_DEPENDENCY_LIMIT',3):
            for _ in range(3):
                with self.store.db:self.store.db.execute('UPDATE event_processing SET retry_at=0 WHERE event_id=2')
                outcome=self.processor.process()
        saved=self.store.db.execute('SELECT * FROM event_processing WHERE event_id=2').fetchone()
        self.assertEqual((3,None,'REPORT_DEPENDENCY_BLOCKED'),(saved['attempts'],saved['retry_at'],saved['code']))
        self.assertEqual('REPORT_DEPENDENCY_BLOCKED',outcome[-1]['error_code']);self.assertEqual('OPERATOR_REQUIRED',outcome[-1]['state'])
        self.assertFalse(any(c[0].endswith('/execute') for c in self.calls))

    def test_legacy_exhausted_report_dependency_wakes_when_prior_processed(self):
        self.newer()
        with self.store.db:self.store.db.execute("INSERT INTO event_processing VALUES(2,8,NULL,'WORK_REPORT_REQUIRED')")
        self.processor.process()
        self.assertEqual('new-task',self.row(2)['task_id']);self.assertEqual(1,len(self.reports()))

    def test_ignored_dependency_does_not_dispatch(self):
        row=self.newer();self.view['inputs'][0]['state']='IGNORED'
        self.assertFalse(self.processor.report_dependency_ready(row));self.assertEqual([],self.calls)

    def test_definitive_execute_rejection_releases_reservation_with_giveup(self):
        self.newer();self.reject=triage.RemoteError(422,'INVALID_TASK_REQUEST')
        outcome=self.processor.process()
        self.assertEqual('OPERATOR_REQUIRED',outcome[-1]['state'])
        saved=self.store.db.execute('SELECT * FROM event_processing WHERE event_id=2').fetchone()
        self.assertIsNone(saved['retry_at']);self.assertEqual(1,saved['attempts'])
        self.assertEqual(0,self.store.db.execute('SELECT COUNT(*) FROM review_dispatch_intents WHERE task_id IS NULL').fetchone()[0])
        self.processor.admission.counts();self.assertNotIn('new.final.new-input',self.processor.admission.reservations)

    def test_dependency_rejection_releases_previously_ambiguous_reservation_atomically(self):
        self.newer();admission=dispatch_admission.Admission(self.processor);admission.reserve('new.final.new-input')
        with self.store.db:
            self.store.db.execute("UPDATE review_dispatch_intents SET ambiguous=1 WHERE op_key='new.final.new-input'")
            self.store.db.execute("CREATE TRIGGER require_dependency BEFORE DELETE ON review_dispatch_intents BEGIN SELECT CASE WHEN NOT EXISTS (SELECT 1 FROM event_processing WHERE event_id=2 AND code='WORK_REPORT_REQUIRED' AND attempts=0) THEN RAISE(ABORT,'dependency not recorded') END; END")
        with patch('dispatch_admission.reconcile_blocked',return_value=[]):self.processor.process()
        self.assertEqual(0,self.store.db.execute('SELECT COUNT(*) FROM review_dispatch_intents WHERE task_id IS NULL').fetchone()[0])

    def test_ambiguous_execute_failure_keeps_reservation_even_after_attempt_cap_and_restart(self):
        self.newer();self.reject=triage.AdapterError('REMOTE_TRANSPORT_FAILED')
        with self.store.db:self.store.db.execute("INSERT INTO event_processing VALUES(2,7,0,'REMOTE_TRANSPORT_FAILED')")
        self.processor.process()
        saved=self.store.db.execute('SELECT * FROM event_processing WHERE event_id=2').fetchone()
        self.assertEqual((8,None),(saved['attempts'],saved['retry_at']))
        self.assertIsNone(self.store.db.execute("SELECT task_id FROM review_dispatch_intents WHERE op_key='new.final.new-input'").fetchone()[0])
        restarted=dispatch_admission.Admission(self.processor)
        self.assertIn('new.final.new-input',restarted.reservations)
        self.assertEqual(1,restarted.counts()['reservations_null'])

    def test_http_server_failure_keeps_reservation_after_quarantine(self):
        self.newer();self.reject=triage.RemoteError(500,'INTERNAL_ERROR')
        with self.store.db:self.store.db.execute("INSERT INTO event_processing VALUES(2,7,0,'INTERNAL_ERROR')")
        self.processor.process()
        self.assertIn('new.final.new-input',dispatch_admission.Admission(self.processor).reservations)

    def test_process_cli_prints_gate_metrics(self):
        self.origin='https://agent.test';self.headers={'X-Agent-Tenant':'team','X-Agent-Subject':'bot'}
        output=io.StringIO()
        with patch('triage.Store',return_value=self.store),patch.object(self.store,'close'),patch('triage.api_from_env',return_value=self),patch('sys.argv',['triage.py','--db',str(self.path),'process','--version','11']),patch('sys.stdout',output):
            self.assertEqual(0,triage.main())
        status=json.loads(output.getvalue())[-1]
        self.assertEqual('DISPATCH_STATUS',status['state'])
        self.assertEqual({'reservations_null':0,'dispatch_paused':False,'reservations_null_oldest_age_seconds':0,'reservations_reconciled':0},status['counts'])


if __name__=='__main__':unittest.main()
