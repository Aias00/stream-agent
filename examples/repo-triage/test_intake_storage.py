import contextlib
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import triage


def snapshot(n):
    return {'repository':'example/project','number':n,'kind':'ISSUE','title':'Issue','body':'Needs investigation','state':'open'}

class IntakeStorageTest(unittest.TestCase):
    def test_history_beyond_128_does_not_block_intake_or_break_dedup(self):
        with tempfile.TemporaryDirectory() as tmp, contextlib.closing(triage.Store(Path(tmp)/'inbox.sqlite')) as store:
            for n in range(1,130):
                self.assertTrue(store.enqueue(snapshot(n)))
                store.db.execute("UPDATE events SET state='DONE'");store.db.commit()
            self.assertFalse(store.enqueue(snapshot(129)))
            self.assertEqual(129,store.db.execute('SELECT count(*) FROM items').fetchone()[0])

    def test_storage_limits_are_explicit_and_existing_items_still_deduplicate(self):
        with patch.dict(os.environ,{'REPO_TRIAGE_MAX_ITEMS':'1','REPO_TRIAGE_MAX_EVENTS':'2'}), tempfile.TemporaryDirectory() as tmp, contextlib.closing(triage.Store(Path(tmp)/'inbox.sqlite')) as store:
            store.enqueue(snapshot(1))
            with self.assertRaises(triage.AdapterError) as e:store.enqueue(snapshot(2))
            self.assertEqual('LOCAL_ITEM_STORAGE_LIMITED',e.exception.code)
            self.assertFalse(store.enqueue(snapshot(1)))
            store.enqueue(snapshot(1)|{'body':'updated'})
            with self.assertRaises(triage.AdapterError) as e:store.enqueue(snapshot(1)|{'body':'updated again'})
            self.assertEqual('LOCAL_EVENT_STORAGE_LIMITED',e.exception.code)

    def test_issue_input_is_not_a_request_for_pr_diff(self):
        text=triage.task_text(triage.validate_snapshot(snapshot(1)))
        self.assertIn('Issue triage only',text)
        self.assertIn('missing PR/diff alone is not a reason for NEEDS_INPUT',text)
        self.assertLessEqual(len(triage.encoded({'text':text}).encode('utf-16-le'))//2,3800)

class GitProcessCleanupTest(unittest.TestCase):
    def test_timeout_kills_and_reaps_the_whole_git_group(self):
        import subprocess
        import signal
        import sources
        from unittest.mock import Mock
        child=Mock(pid=123,returncode=-9)
        child.communicate.side_effect=[subprocess.TimeoutExpired(['git'],1),(b'',b'')]
        with patch('sources.subprocess.Popen',return_value=child) as launch,patch('sources.os.killpg') as kill:
            with self.assertRaises(triage.AdapterError) as e:sources.run_git(['git'],{},1)
            self.assertEqual('SOURCE_FETCH_TIMEOUT',e.exception.code)
            self.assertTrue(launch.call_args.kwargs['start_new_session'])
            kill.assert_called_once_with(123,signal.SIGKILL)
            self.assertEqual(2,child.communicate.call_count)

class SourceLockOwnershipTest(unittest.TestCase):
    def test_timeout_quarantines_only_new_lock_and_preserves_existing_lock(self):
        import sources
        import subprocess
        for preexisting in [False,True]:
            with tempfile.TemporaryDirectory() as tmp:
                lock=Path(tmp)/'shallow.lock'
                if preexisting:lock.write_text('existing')
                def git(command,env,timeout):
                    if 'rev-parse' in command:return subprocess.CompletedProcess(command,0,b'true\n',b'')
                    if 'cat-file' in command:return subprocess.CompletedProcess(command,1,b'',b'')
                    if not preexisting:lock.write_text('own interrupted fetch')
                    raise triage.AdapterError('SOURCE_FETCH_TIMEOUT')
                with patch('sources.run_git',side_effect=git):
                    with self.assertRaises(triage.AdapterError):sources.ensure('example/project',tmp,['a'*40])
                self.assertEqual(preexisting,lock.exists())
                self.assertEqual(0 if preexisting else 1,len(list(Path(tmp).glob('stream-agent-aborted-*.lock'))))

class GitTerminationTest(unittest.TestCase):
    def test_parent_termination_reaps_git_and_restores_handler(self):
        import sources
        import signal
        from unittest.mock import Mock
        child=Mock(pid=124)
        child.communicate.side_effect=[KeyboardInterrupt(),(b'',b'')]
        previous=signal.getsignal(signal.SIGTERM)
        with patch('sources.subprocess.Popen',return_value=child),patch('sources.os.killpg') as kill:
            with self.assertRaises(KeyboardInterrupt):sources.run_git(['git'],{},1)
            kill.assert_called_once_with(124,signal.SIGKILL)
        self.assertEqual(previous,signal.getsignal(signal.SIGTERM))

class MirrorWaitTest(unittest.TestCase):
    def test_repeated_contention_does_not_consume_attempts(self):
        import sources
        with tempfile.TemporaryDirectory() as tmp, contextlib.closing(triage.Store(Path(tmp)/'inbox.sqlite')) as store:
            store.enqueue(snapshot(1));event=store.db.execute('SELECT id FROM events').fetchone()[0]
            for now in [1,20,40]:sources.defer_busy(store,event,7,now)
            row=store.db.execute('SELECT * FROM event_processing WHERE event_id=?',(event,)).fetchone()
            self.assertEqual(7,row['attempts']);self.assertEqual(55,row['retry_at']);self.assertEqual('SOURCE_CACHE_BUSY',row['code'])
