import contextlib
import json
from pathlib import Path
import tempfile
import unittest
from types import SimpleNamespace
import operator_actions as actions
import triage

TASK='aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa'
class OperatorActionsTest(unittest.TestCase):
 def setUp(self):
  self.directory=tempfile.TemporaryDirectory();self.store=triage.Store(Path(self.directory.name)/'inbox.sqlite')
  self.store.enqueue({'repository':'example/project','number':1,'kind':'ISSUE','state':'open','title':'First'})
  self.store.update(1,state='RUNNING',task_id=TASK)
  self.calls=[];self.status='RUNNING';self.lose=False
  def request(method,path,body=None,idem=None):
   self.calls.append((method,path,body,idem))
   if method=='GET':return {'status':self.status,'revision':1}
   if path.endswith('/cancel'):
    self.status='CANCELLED'
    if self.lose:raise TimeoutError('accepted, response lost')
    return {'status':'CANCELLED'}
   raise AssertionError('No submissions or external publication allowed')
  self.processor=SimpleNamespace(store=self.store,api=SimpleNamespace(request=request))
 def tearDown(self):self.store.close();self.directory.cleanup()
 def row(self):return self.store.db.execute('SELECT * FROM events WHERE id=1').fetchone()
 def test_supplement_is_durable_idempotent_and_preserves_evidence(self):
  row=self.row();body={'key':'one','text':'Focus on compatibility'}
  actions.supplement(self.store,row,body);actions.supplement(self.store,row,body)
  self.assertEqual(2,self.store.db.execute('SELECT COUNT(*) FROM events').fetchone()[0]);self.assertEqual([],self.calls)
  new=self.store.db.execute('SELECT * FROM events ORDER BY id DESC LIMIT 1').fetchone()
  self.assertEqual('OPERATOR',new['source']);self.assertEqual('Focus on compatibility',json.loads(new['payload'])['analysis_request'])
  self.assertNotIn('analysis_request',json.loads(self.row()['payload']))
  with self.assertRaises(ValueError):actions.supplement(self.store,row,body|{'text':'Changed'})
 def test_stale_supplement_and_unknown_submission_are_rejected(self):
  row=self.row();self.store.enqueue({'repository':'example/project','number':1,'kind':'ISSUE','state':'open','title':'Changed'})
  with self.assertRaises(triage.AdapterError):actions.supplement(self.store,row,{'key':'one','text':'Focus'})
  with self.store.db:self.store.db.execute('DELETE FROM events WHERE id=2')
  with self.store.db:self.store.db.execute('INSERT INTO operations VALUES(?,?,?,?,NULL)',(row['event_key']+'.submit','hash','/api/v1/tasks','{}'))
  with self.assertRaises(triage.AdapterError):actions.stop(self.processor,row,{'key':'stop','text':'Stop'})
  self.assertEqual([],self.calls)
 def test_stop_loss_reconciles_without_resubmitting_and_leaves_other_items(self):
  self.store.enqueue({'repository':'example/project','number':2,'kind':'ISSUE','state':'open','title':'Other'})
  self.lose=True
  with self.assertRaises(TimeoutError):actions.stop(self.processor,self.row(),{'key':'stop','text':'Stop'})
  self.assertIsNotNone(actions.pending(self.store,1));self.assertEqual('RUNNING',self.row()['state'])
  # Simulate a fresh process observing the persisted intent after response loss.
  receipt=actions.apply_stop(self.processor,actions.pending(self.store,1))
  self.assertEqual('STOPPED',receipt['state']);self.assertIsNone(actions.pending(self.store,1))
  self.assertEqual('FAILED',self.row()['state']);self.assertEqual('PENDING',self.store.db.execute('SELECT state FROM events WHERE id=2').fetchone()[0])
  self.assertEqual(1,len([x for x in self.calls if x[0]=='POST']))
  calls=len(self.calls);self.assertEqual(receipt,actions.stop(self.processor,self.row(),{'key':'stop','text':'Stop'}));self.assertEqual(calls,len(self.calls))
  self.assertEqual('OPERATOR_STOPPED',self.store.db.execute('SELECT code FROM event_diagnostics WHERE event_id=1').fetchone()[0])
 def test_scheduler_prioritizes_pending_stop_and_never_dispatches_it(self):
  self.lose=True
  with self.assertRaises(TimeoutError):actions.stop(self.processor,self.row(),{'key':'stop','text':'Stop'})
  processor=triage.Processor(self.store,self.processor.api,'fixture','1')
  outcomes=processor.process();self.assertTrue(any(x.get('state')=='STOPPED' for x in outcomes))
  self.assertEqual('FAILED',self.row()['state']);self.assertTrue(all(x[0]=='GET' or x[1].endswith('/cancel') for x in self.calls))
 def test_changed_stop_key_payload_conflicts(self):
  actions.stop(self.processor,self.row(),{'key':'stop','text':'Stop'})
  with self.assertRaises(ValueError):actions.stop(self.processor,self.row(),{'key':'stop','text':'Changed'})

 def test_workflow_stop_cancels_parent_and_never_submits_children(self):
  with self.store.db:
   self.store.db.execute('CREATE TABLE review_workflow_backend(event_id INTEGER PRIMARY KEY,backend TEXT,workflow_id TEXT)')
   self.store.db.execute("INSERT INTO review_workflow_backend VALUES(1,'platform','parent-workflow')")
  actions.stop(self.processor,self.row(),{'key':'parent-stop','text':'Stop'})
  writes=[c for c in self.calls if c[0]=='POST']
  self.assertEqual(['/api/v2/workflows/parent-workflow/cancel'],[c[1] for c in writes])
  self.assertIn(('GET','/api/v1/tasks/'+TASK,None,None),self.calls)
  self.assertEqual({'expected_revision':1},writes[0][2])

 def test_descriptors_match_target_and_resolve_waiting_states(self):
  running=actions.describe({'id':1,'state':'RUNNING'})
  self.assertEqual({'id':'1'},running['target']);self.assertEqual(1,running['version'])
  self.assertTrue(next(a for a in running['actions'] if a['id']=='stop')['enabled'])
  waiting=actions.describe({'id':2,'state':'PENDING','blocking_question':{'attention_id':'question','question':'Confirm?'}})
  answer=next(a for a in waiting['actions'] if a['id']=='answer');self.assertEqual('question',answer['input']['reference'])
  self.assertFalse(next(a for a in waiting['actions'] if a['id']=='supplement')['enabled'])
  stopping=actions.describe({'id':1,'state':'RUNNING','stop_pending':True})
  self.assertEqual(['stop'],[a['id'] for a in stopping['actions'] if a['enabled']])
  merged=actions.describe({'id':1,'state':'DONE','display_state':'MERGED'})
  self.assertFalse(any(a['enabled'] for a in merged['actions']))

if __name__=='__main__':unittest.main()
