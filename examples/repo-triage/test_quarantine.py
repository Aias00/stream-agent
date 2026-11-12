import contextlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch

import closed_lifecycle
import gate_metrics
import source_content
import triage
from test_batched_review import plan


class QuarantineTest(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory()
        self.database=Path(self.temp.name)/'inbox.sqlite'
        self.store=triage.Store(self.database)
        self.snapshot={'repository':'example/project','number':1,'kind':'PR','title':'Change',
            'state':'open','base_sha':'b'*40,'head_sha':'a'*40}
        self.store.enqueue(self.snapshot,'original')
        with self.store.db:self.store.db.execute("UPDATE items SET work_id='work'")
        self.api=Mock(request=Mock(side_effect=self.request))
        self.processor=triage.Processor(self.store,self.api,version='11',resource_sources={'example/project':'source'})
        self.available={'b'*40};self.calls=[];self.error=None
        self.work_status='OPEN'
        self.now=1000
        self.stack=contextlib.ExitStack()
        self.addCleanup(self.stack.close)
        self.stack.enter_context(patch('problem_handoff.flush'))
        self.stack.enter_context(patch('reviews.github_from_env',return_value=Mock()))
        self.stack.enter_context(patch('batched_review.capture',return_value=plan(2,2)))
        self.stack.enter_context(patch('single_review.comparison_base',return_value='b'*40))
        self.stack.enter_context(patch('triage.time.time',side_effect=lambda:self.now))

    def tearDown(self):
        self.store.close();self.temp.cleanup()

    def request(self,method,path,body=None,key=None):
        self.calls.append((method,path,body,key))
        if path=='/api/v1/resource-snapshots':
            if self.error:raise self.error
            if body['version'] not in self.available:raise triage.RemoteError(422,'RESOURCE_VERSION_OR_CONTENT_UNAVAILABLE')
            return {'context_ref':{'resource_id':body['version'],'revision':1,'sha256':'f'*64},'deleted':False}
        if path==triage.ROOT+'/work':return {'status':self.work_status,'stage':'IDLE','revision':1,'attention':[]}
        if path.endswith('/inputs'):return {'input_id':'input'}
        if path.endswith('/execute'):return {'task':{'id':'task'},'attempt_id':'attempt'}
        if path.startswith('/api/v1/tasks/'):return {'status':'RUNNING'}
        if path=='/api/v1/context-resources':return {'resource_id':'evidence','revision':1,'sha256':'f'*64}
        if path.endswith('/transitions'):
            self.work_status='OPEN'
            return {'revision':2}
        raise AssertionError((method,path))

    def row(self,event=1):
        return self.store.db.execute('SELECT i.*,e.* FROM items i JOIN events e USING(repo,number) WHERE e.id=?',(event,)).fetchone()

    def processing(self):return self.store.db.execute('SELECT * FROM event_processing WHERE event_id=1').fetchone()

    def metrics(self):return gate_metrics.Snapshot(self.database,clock=lambda:self.now).read()

    def due(self):self.now=self.processing()['retry_at']

    def test_content_backoff_survives_restart_and_reuses_receipts_and_frozen_plan(self):
        first=self.processor.process()[-1]
        self.assertEqual(('RETRY_REQUIRED','SOURCE_CONTENT_UNAVAILABLE',1),
            (first['state'],first['error_code'],first['dependency_attempts']))
        self.assertEqual((0,1030),(self.processing()['attempts'],self.processing()['retry_at']))
        frozen=self.store.db.execute('SELECT * FROM review_plans').fetchone()
        original=dict(self.row());self.assertEqual('input',original['input_id'])
        self.assertEqual([],self.processor.process())
        self.store.close();self.store=triage.Store(self.database)
        self.processor=triage.Processor(self.store,self.api,version='11',resource_sources={'example/project':'source'})
        self.due();second=self.processor.process()[-1]
        self.assertEqual(2,second['dependency_attempts']);self.assertEqual(1090,self.processing()['retry_at'])
        self.available.add('a'*40);self.due()
        self.assertEqual('RUNNING',self.processor.process()[-1]['state'])
        self.assertIsNone(self.processing())
        self.assertEqual(tuple(frozen),tuple(self.store.db.execute('SELECT * FROM review_plans').fetchone()))
        self.assertEqual(original['payload'],self.row()['payload'])
        snapshots=[c for c in self.calls if c[1]=='/api/v1/resource-snapshots']
        self.assertEqual(1,sum(c[2]['version']=='b'*40 for c in snapshots))
        heads=[c for c in snapshots if c[2]['version']=='a'*40]
        self.assertEqual(3,len(heads));self.assertTrue(all(c==heads[0] for c in heads))
        self.assertEqual([1,2],[r[0] for r in self.store.db.execute('SELECT attempt FROM event_source_content_attempts ORDER BY id')])

    def test_content_budget_is_bounded_and_retains_generic_failure_count(self):
        with self.store.db:self.store.db.execute("INSERT INTO event_processing VALUES(1,7,0,'SOURCE_FETCH_FAILED')")
        for attempt in range(1,source_content.LIMIT+1):
            outcome=self.processor.process()[-1]
            self.assertEqual(attempt,outcome['dependency_attempts'])
            self.assertEqual(7,self.processing()['attempts'])
            if attempt<source_content.LIMIT:
                self.assertEqual(min(3600,30*2**(attempt-1)),self.processing()['retry_at']-self.now)
                self.due()
        self.assertEqual('OPERATOR_REQUIRED',outcome['state']);self.assertIsNone(self.processing()['retry_at'])
        self.assertEqual([],self.processor.process())
        self.assertEqual(source_content.LIMIT,self.store.db.execute('SELECT COUNT(*) FROM event_source_content_attempts').fetchone()[0])
        # Explicit resume removes the wait, retaining the attempt evidence.
        with self.store.db:self.store.db.execute('DELETE FROM event_processing WHERE event_id=1')
        outcome=self.processor.process()[-1]
        self.assertEqual(1,outcome['dependency_attempts']);self.assertEqual(self.now+30,self.processing()['retry_at'])
        self.assertEqual(source_content.LIMIT+1,self.store.db.execute('SELECT COUNT(*) FROM event_source_content_attempts').fetchone()[0])

    def test_real_failure_after_dependency_keeps_its_generic_budget(self):
        with self.store.db:self.store.db.execute("INSERT INTO event_processing VALUES(1,7,0,'SOURCE_FETCH_FAILED')")
        self.processor.process();self.due()
        with patch.object(self.processor,'one',side_effect=triage.AdapterError('SOURCE_FETCH_FAILED')):
            self.assertEqual('OPERATOR_REQUIRED',self.processor.process()[-1]['state'])
        self.assertEqual(8,self.processing()['attempts']);self.assertIsNone(self.processing()['retry_at'])
        self.assertEqual(1,self.store.db.execute('SELECT COUNT(*) FROM event_source_content_attempts').fetchone()[0])

    def test_resource_invalid_permission_and_policy_codes_remain_permanent(self):
        for status,code in ((400,'INVALID_RESOURCE_SNAPSHOT'),(400,'INVALID_IDEMPOTENCY_KEY'),
                (403,'SCOPE_DENIED'),(403,'TOOL_POLICY_DENIED'),(403,'RESOURCE_SOURCE_MISMATCH'),
                (404,'RESOURCE_SOURCE_NOT_FOUND'),(410,'RESOURCE_SOURCE_REVOKED'),
                (413,'RESOURCE_SNAPSHOT_TOO_LARGE'),(409,'IDEMPOTENCY_CONFLICT')):
            with self.subTest(code=code):
                with self.store.db:self.store.db.execute('DELETE FROM event_processing')
                self.error=triage.RemoteError(status,code)
                outcome=self.processor.process()[-1]
                self.assertEqual(('OPERATOR_REQUIRED',code),(outcome['state'],outcome['error_code']))
                self.assertIsNone(self.processing()['retry_at'])
                self.assertEqual(1,self.processing()['attempts'])

    def test_legacy_content_code_with_invalid_path_or_version_is_permanent(self):
        for fields in ({'paths':['../secret']},{'paths':['.git/config']},{'paths':['/etc/passwd']},
                {'paths':['a//b']},{'paths':['a\\b']},{'paths':['x','x']},{'version':'main'}):
            with self.subTest(fields=fields):
                with self.store.db:self.store.db.execute('DELETE FROM event_processing')
                self.error=triage.RemoteError(422,'RESOURCE_VERSION_OR_CONTENT_UNAVAILABLE')
                def one(row):
                    return self.processor.mutation('invalid.'+triage.digest(fields),'/api/v1/resource-snapshots',
                        {'source_id':'source','version':'a'*40,'paths':[]}|fields)
                with patch.object(self.processor,'one',side_effect=one):outcome=self.processor.process()[-1]
                self.assertEqual('OPERATOR_REQUIRED',outcome['state']);self.assertIsNone(self.processing()['retry_at'])

    def test_same_code_outside_resource_snapshot_is_not_a_content_dependency(self):
        def one(row):
            self.processor.mutation('other','/other',{})
        self.api.request.side_effect=triage.RemoteError(422,'RESOURCE_VERSION_OR_CONTENT_UNAVAILABLE')
        with patch.object(self.processor,'one',side_effect=one):outcome=self.processor.process()[-1]
        self.assertEqual('OPERATOR_REQUIRED',outcome['state']);self.assertEqual(1,self.processing()['attempts'])

    def test_new_github_snapshot_supersedes_quarantined_github_automatically(self):
        self.processor.process()
        with self.store.db:self.store.db.execute('UPDATE event_processing SET retry_at=NULL')
        old_processing=tuple(self.processing());old=dict(self.row())
        self.store.enqueue(self.snapshot|{'head_sha':'c'*40,'body':'Fresh evidence'},'new')
        with patch.object(self.processor,'one',return_value={'state':'RUNNING'}) as one:
            self.processor.process();self.assertEqual(2,one.call_args.args[0]['id'])
        self.assertEqual('SUPERSEDED',self.row()['state'])
        self.assertEqual(old_processing,tuple(self.processing()))
        for field in ('payload','input_id','event_key'):self.assertEqual(old[field],self.row()[field])
        self.assertEqual((0,0,0),tuple(self.metrics()[k] for k in ('quarantined','quarantined_oldest_seconds','shadowed_events')))

    def test_operator_request_stays_selected_and_shadows_new_github_snapshot(self):
        with self.store.db:
            self.store.db.execute("UPDATE events SET source='OPERATOR',input_id='explicit-input',enqueued_at=0")
            self.store.db.execute("INSERT INTO event_processing VALUES(1,1,NULL,'REVIEW_HEAD_CHANGED')")
        self.store.enqueue(self.snapshot|{'head_sha':'c'*40},'new')
        with patch.object(self.processor,'one') as one:
            self.assertEqual([],self.processor.process());one.assert_not_called()
        self.assertEqual('PENDING',self.row()['state'])
        self.assertEqual((1,1000,1),tuple(self.metrics()[k] for k in ('quarantined','quarantined_oldest_seconds','shadowed_events')))
        self.store.update(1,state='SUPERSEDED')
        self.assertEqual((0,0,0),tuple(self.metrics()[k] for k in ('quarantined','quarantined_oldest_seconds','shadowed_events')))

    def test_closed_source_settles_once_and_fresh_open_snapshot_resumes(self):
        self.work_status='ENDED'
        closed_lifecycle.initialize(self.store)
        with self.store.db:self.store.db.execute("INSERT INTO github_source_lifecycle VALUES('example/project',1,'closed',900,900,NULL)")
        self.assertEqual('SOURCE_CLOSED',self.processor.process()[-1]['state'])
        self.assertEqual('SUPERSEDED',self.row()['state'])
        self.assertEqual('SOURCE_CLOSED',self.store.db.execute('SELECT code FROM event_diagnostics').fetchone()[0])
        self.assertEqual([],self.processor.process());self.assertEqual([],self.calls)
        # Identical open evidence must not deduplicate away a verified reopen.
        self.available.add('a'*40)
        self.assertTrue(self.store.enqueue(self.snapshot))
        self.assertEqual('RUNNING',self.processor.process()[-1]['state'])
        self.assertEqual('RUNNING',self.row(2)['state'])
        self.assertEqual('RESUME',next(c[2]['action'] for c in self.calls if c[1].endswith('/transitions')))
        lifecycle=self.store.db.execute('SELECT * FROM github_source_lifecycle').fetchone()
        self.assertEqual('open',lifecycle['state']);self.assertEqual(900,lifecycle['archived_at'])

    def test_closed_snapshot_arriving_after_archive_settles(self):
        self.store.update(1,state='SUPERSEDED')
        closed_lifecycle.initialize(self.store)
        with self.store.db:self.store.db.execute("INSERT INTO github_source_lifecycle VALUES('example/project',1,'closed',900,900,NULL)")
        self.store.enqueue(self.snapshot|{'state':'closed','body':'closed update'},'late-closed')
        self.assertEqual('SOURCE_CLOSED',self.processor.process()[-1]['state'])
        self.assertEqual('SUPERSEDED',self.row(2)['state'])
        self.assertEqual([],self.processor.process());self.assertEqual([],self.calls)

    def test_closed_issue_without_input_task_or_plan_settles_and_retains_history(self):
        self.store.update(1,state='DONE')
        self.store.enqueue({'repository':'example/project','number':2,'kind':'ISSUE','title':'Bug','state':'closed'},'closed-issue')
        with self.store.db:self.store.db.execute("UPDATE items SET work_id='ended-work' WHERE number=2")
        closed_lifecycle.initialize(self.store)
        with self.store.db:self.store.db.execute("INSERT INTO github_source_lifecycle VALUES('example/project',2,'closed',900,900,NULL)")
        before=dict(self.row(2))
        self.assertIsNone(before['input_id']);self.assertIsNone(before['task_id'])
        self.assertEqual('SOURCE_CLOSED',self.processor.process()[-1]['state'])
        after=dict(self.row(2))
        self.assertEqual(before|{'state':'SUPERSEDED'},after)
        self.assertIsNone(self.store.db.execute('SELECT 1 FROM review_plans WHERE event_id=2').fetchone())
        self.assertEqual([],self.processor.process());self.assertEqual([],self.calls)

    def test_closed_settlement_keeps_execution_evidence(self):
        closed_lifecycle.initialize(self.store)
        with self.store.db:self.store.db.execute("INSERT INTO github_source_lifecycle VALUES('example/project',1,'closed',900,900,NULL)")
        self.store.update(1,input_id='input',task_id='old-task',attempt_id='attempt',result='{}',report_body='{}',attention_id='attention')
        before=dict(self.row())
        self.assertEqual('SOURCE_CLOSED',self.processor.process()[-1]['state'])
        self.assertEqual(before|{'state':'SUPERSEDED'},dict(self.row()))


if __name__=='__main__':unittest.main()
