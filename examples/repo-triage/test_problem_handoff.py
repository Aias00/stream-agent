import contextlib
import json
from pathlib import Path
import tempfile
import unittest
from types import SimpleNamespace
import triage
import problem_handoff as handoff

class HandoffTest(unittest.TestCase):
 def setUp(self):
  self.tmp=tempfile.TemporaryDirectory();self.store=triage.Store(Path(self.tmp.name)/'inbox.sqlite')
  self.row={'id':1,'repo':'example/project','number':12,'event_key':'event'};self.calls=[]
  def request(method,path,body=None,idem=None):self.calls.append((method,path,body,idem));return {'incident_id':'incident'}
  self.processor=SimpleNamespace(store=self.store,api=SimpleNamespace(request=request))
 def tearDown(self):self.store.close();self.tmp.cleanup()
 def test_failed_ci_run_attempt_is_deduplicated_and_does_not_fail_review(self):
  ci={'failed_checks':[{'run_id':123,'run_attempt':2,'name':'build','head_sha':'a'*40,'conclusion':'failure'}]}
  handoff.observe_ci(self.processor,self.row,ci);handoff.observe_ci(self.processor,self.row,ci);handoff.flush(self.processor);handoff.flush(self.processor)
  self.assertEqual(1,len(self.calls));self.assertEqual('ci.failure',self.calls[0][2]['task_type']);self.assertIn('/runs/123/attempts/2',self.calls[0][2]['evidence_ref'])
  self.assertFalse(json.loads(self.calls[0][2]['evidence'])['logs_collected'])
  ci['failed_checks'][0]['run_attempt']=3;handoff.observe_ci(self.processor,self.row,ci);handoff.flush(self.processor);self.assertEqual(2,len(self.calls))
 def test_lost_receipt_replays_exact_identity_after_backoff(self):
  handoff.observe_error(self.processor,self.row,'SOURCE_CACHE_UNAVAILABLE')
  def fail(*args):self.calls.append(args);raise triage.AdapterError('REMOTE_TRANSPORT_FAILED')
  self.processor.api.request=fail;handoff.flush(self.processor);handoff.flush(self.processor);self.assertEqual(1,len(self.calls))
  first=self.calls[0];self.store.db.execute('UPDATE problem_handoffs SET retry_at=0');self.store.db.commit();handoff.flush(self.processor);self.assertEqual(first,self.calls[1])
 def test_missing_authorization_is_blocked_not_infinite_retry(self):
  handoff.observe_error(self.processor,self.row,'SOURCE_CACHE_UNAVAILABLE')
  def denied(*args):raise triage.RemoteError(403,'SCOPE_DENIED')
  self.processor.api.request=denied;handoff.flush(self.processor)
  self.assertEqual('BLOCKED',self.store.db.execute('SELECT state FROM problem_handoffs').fetchone()[0])
 def test_source_observed_green_ci_closes_only_same_head_incident(self):
  snapshot={'repository':'example/project','number':12,'kind':'PR','state':'open','title':'Change','head_sha':'a'*40}
  self.store.enqueue(snapshot);row=self.store.db.execute('SELECT * FROM events').fetchone()
  ci={'failed_checks':[{'run_id':123,'run_attempt':1,'name':'build','head_sha':'a'*40,'conclusion':'failure'}]}
  handoff.observe_ci(self.processor,row,ci);handoff.flush(self.processor)
  handoff.observe_recovery(self.processor,row,{'passed':True,'complete':False})
  self.assertEqual('DELIVERED',self.store.db.execute('SELECT state FROM problem_handoffs').fetchone()[0])
  handoff.observe_recovery(self.processor,row,{'passed':True,'complete':True});handoff.flush(self.processor)
  self.assertEqual('RESOLVED',self.store.db.execute('SELECT state FROM problem_handoffs').fetchone()[0]);self.assertTrue(self.calls[-1][1].endswith('/recovered'))
 def test_capacity_and_unclassified_raw_errors_are_not_incidents(self):
  for code in ['WAITING_CAPACITY','INTAKE_BACKPRESSURE','secret error details']:
   handoff.observe_error(self.processor,self.row,code)
  handoff.initialize(self.store);self.assertEqual(0,self.store.db.execute('SELECT COUNT(*) FROM problem_handoffs').fetchone()[0])

class CiFailureSourceTest(unittest.TestCase):
 def test_failed_checks_on_already_successful_rerun_do_not_emit_false_failure(self):
  import approval
  class Github:
   def request(self,method,path):
    if 'check-runs' in path:return {'total_count':1,'check_runs':[{'status':'completed','conclusion':'failure','name':'build','details_url':'https://github.com/example/project/actions/runs/123/job/1'}]}
    if path.endswith('/status?per_page=100&page=1'):return {'total_count':0,'statuses':[]}
    return {'head_sha':'a'*40,'run_attempt':2,'status':'completed','conclusion':'success'}
  self.assertEqual([],approval.ci(Github(),'example/project','a'*40)['failed_checks'])
