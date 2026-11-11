import contextlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import triage
import followups


def snapshot():
    return {'repository':'example/project','number':1,'kind':'PR','title':'Change','state':'open',
            'head_sha':'a'*40,'checks':[{'name':'ci','status':'in_progress','conclusion':None}]}


class Api:
    def __init__(self):
        self.view={'status':'OPEN','stage':'IDLE','revision':1,'deadline':10**15,'wakeups':[]}
        self.receipts={};self.calls=[];self.lost=False;self.conflict=False
    def request(self,method,path,body=None,idem=None):
        if method=='GET':return json.loads(json.dumps(self.view))
        self.calls.append((path,dict(body),idem))
        if idem in self.receipts:return self.receipts[idem]
        if self.conflict:
            self.conflict=False;self.view['revision']+=1
            raise triage.RemoteError(409,'WORK_REVISION_CONFLICT')
        if path.endswith('/wakeups'):
            self.view['wakeups'].append({'wakeup_id':'timer','wakeup_key':body['key'],'status':'SCHEDULED','input_id':None})
            receipt={'wakeup_id':'timer','status':'SCHEDULED'}
        elif path.endswith('/cancel'):
            self.view['wakeups'][0]['status']='CANCELLED';receipt={'status':'CANCELLED'}
        elif path.endswith('/disposition'):receipt={'state':'IGNORED'}
        else:raise AssertionError(path)
        self.view['revision']+=1;self.receipts[idem]=receipt
        if self.lost:
            self.lost=False;raise triage.AdapterError('REMOTE_TRANSPORT_FAILED')
        return receipt
    def fire(self):
        self.view['wakeups'][0].update(status='FIRED',input_id='child')


class GitHub:
    def __init__(self):self.value=snapshot();self.calls=0;self.fail=False
    def get(self,path):return {'number':1}
    def snapshot(self,repo,issue):
        self.calls+=1
        if self.fail:raise triage.AdapterError('REMOTE_TRANSPORT_FAILED')
        return triage.validate_snapshot(self.value)


class FollowupTest(unittest.TestCase):
    def test_v8_accepts_the_persistent_ci_followup_policy(self):
        self.processor.version='8'
        followups.maintain(self.processor,self.github,3600)

    def setUp(self):
        self.temp=tempfile.TemporaryDirectory();self.path=Path(self.temp.name)/'inbox.sqlite'
        self.store=triage.Store(self.path);self.api=Api();self.github=GitHub()
        self.processor=triage.Processor(self.store,self.api,version='5')
        followups.initialize(self.store)
        self.add(snapshot())
    def tearDown(self):self.store.close();self.temp.cleanup()
    def add(self,value):
        self.store.enqueue(value)
        with self.store.db:
            self.store.db.execute("UPDATE items SET work_id='work'")
            self.store.db.execute("UPDATE events SET state='DONE',input_id='root' WHERE id=(SELECT MAX(id) FROM events)")
    def run_followup(self):return followups.maintain(self.processor,self.github)
    def state(self):return self.store.db.execute('SELECT state FROM ci_followups ORDER BY event_id DESC LIMIT 1').fetchone()[0]

    def test_change_creates_one_linked_input_and_regular_collection_deduplicates(self):
        self.assertEqual('SCHEDULED',self.run_followup()[0]['state']);self.api.fire()
        self.github.value['checks'][0].update(status='completed',conclusion='success')
        self.assertEqual('ENQUEUED',self.run_followup()[0]['state'])
        child=self.store.db.execute('SELECT * FROM events ORDER BY id DESC LIMIT 1').fetchone()
        self.assertEqual('WAKEUP',child['source']);self.assertEqual('child',child['input_id']);self.assertEqual('PENDING',child['state'])
        self.assertFalse(self.store.enqueue(self.github.value));self.assertEqual([],self.run_followup())
        self.assertEqual(1,self.github.calls)
        self.store.coalesce_pending()
        self.assertEqual('PENDING',self.store.db.execute('SELECT state FROM events WHERE id=?',(child['id'],)).fetchone()[0])

    def test_ci_reuse_ignores_wakeup_input_without_creating_new_event(self):
        self.run_followup();self.api.fire();self.github.value['checks'][0].update(status='completed',conclusion='success')
        with patch('ci_refresh.capture',return_value=True):self.assertEqual('CI_REFRESHED',self.run_followup()[0]['state'])
        self.assertEqual(1,self.store.db.execute('SELECT COUNT(*) FROM events').fetchone()[0])
        self.assertTrue(self.api.calls[-1][0].endswith('/inputs/child/disposition'))
        self.assertFalse(any('/execute' in c[0] for c in self.api.calls))

    def test_unchanged_or_timestamp_only_never_creates_task_or_rearms(self):
        self.run_followup();self.api.fire();self.github.value['updated_at']='later'
        self.assertEqual('UNCHANGED',self.run_followup()[0]['state']);self.assertEqual([],self.run_followup())
        self.assertEqual(1,self.store.db.execute('SELECT count(*) FROM events').fetchone()[0])
        self.assertTrue(self.api.calls[-1][0].endswith('/inputs/child/disposition'))
        self.assertFalse(any('/execute' in c[0] for c in self.api.calls))

    def test_lost_schedule_response_and_restart_reuse_original_intent(self):
        self.api.lost=True;self.assertEqual('RETRY_REQUIRED',self.run_followup()[0]['state'])
        self.store.close();self.store=triage.Store(self.path);self.processor=triage.Processor(self.store,self.api,version='5')
        self.assertEqual('SCHEDULED',self.run_followup()[0]['state'])
        self.assertEqual(1,len(self.api.view['wakeups']))
        self.assertEqual(self.api.calls[0][1],self.api.calls[1][1])

    def test_schedule_cas_conflict_refreshes_work_path_without_changing_intent(self):
        self.api.conflict=True;self.assertEqual('RETRY_REQUIRED',self.run_followup()[0]['state'])
        self.assertEqual('SCHEDULED',self.run_followup()[0]['state'])
        first,second=self.api.calls
        self.assertEqual(first[2],second[2]);self.assertNotEqual(first[1]['expected_revision'],second[1]['expected_revision'])
        self.assertEqual(first[1]['due_at'],second[1]['due_at'])

    def test_newer_event_cancels_scheduled_or_disposes_fired_wakeup(self):
        self.run_followup();self.store.enqueue(snapshot()|{'body':'new evidence'})
        self.assertEqual('SUPERSEDED',self.run_followup()[0]['state']);self.assertEqual('CANCELLED',self.api.view['wakeups'][0]['status'])

    def test_refresh_failure_retains_wakeup_for_later_retry(self):
        self.run_followup();self.api.fire();self.github.fail=True
        self.assertEqual('RETRY_REQUIRED',self.run_followup()[0]['state'])
        self.github.fail=False;self.assertEqual('UNCHANGED',self.run_followup()[0]['state'])

    def test_closed_or_blocked_work_never_refreshes_or_executes(self):
        self.run_followup();self.api.view['wakeups'][0].update(status='BLOCKED',last_error='WORK_LINEAGE_LIMITED')
        self.assertEqual('BLOCKED',self.run_followup()[0]['state']);self.assertEqual(0,self.github.calls)

    def test_existing_history_is_not_scheduled_on_enable(self):
        with tempfile.TemporaryDirectory() as d, contextlib.closing(triage.Store(Path(d)/'other.sqlite')) as store:
            store.enqueue(snapshot());store.db.execute("UPDATE events SET state='DONE',input_id='root'")
            followups.initialize(store)
            self.assertEqual('BEFORE_ENABLE',store.db.execute('SELECT state FROM ci_followups').fetchone()[0])

    def test_crash_after_enqueue_does_not_ignore_the_committed_child(self):
        self.run_followup();self.api.fire()
        changed=snapshot()|{'body':'new facts'}
        self.store.enqueue(changed, 'wakeup.timer', 'child', source='WAKEUP')
        self.assertEqual('ENQUEUED',self.run_followup()[0]['state'])
        self.assertFalse(any(c[0].endswith('/disposition') for c in self.api.calls))

    def test_newer_event_disposes_fired_input_without_refresh(self):
        self.run_followup();self.api.fire();self.store.enqueue(snapshot()|{'body':'new facts'})
        self.assertEqual('SUPERSEDED',self.run_followup()[0]['state'])
        self.assertEqual(0,self.github.calls)
        self.assertTrue(self.api.calls[-1][0].endswith('/inputs/child/disposition'))

    def test_no_ci_is_not_interpreted_as_pending(self):
        self.assertFalse(followups.waiting_ci(snapshot()|{'checks':[]}))
        self.assertFalse(followups.waiting_ci(snapshot()|{'merged':True}))
        self.assertFalse(followups.waiting_ci(snapshot()|{'state':'closed'}))

if __name__=='__main__':unittest.main()
