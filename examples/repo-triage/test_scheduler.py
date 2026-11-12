import contextlib
import importlib.util
import json
from pathlib import Path
import signal
import sys
import tempfile
import threading
import unittest
from unittest.mock import patch
from types import SimpleNamespace

sys.path.insert(0, str(Path(__file__).parent))
spec = importlib.util.spec_from_file_location("scheduler", Path(__file__).with_name("scheduler.py"))
m = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m)


class SchedulerTest(unittest.TestCase):
    def test_v8_starts_with_hourly_ci_followups(self):
        jobs=[]
        api=SimpleNamespace(origin="https://agent.test",headers={"X-Agent-Tenant":"team","X-Agent-Subject":"bot"})
        with tempfile.TemporaryDirectory() as directory:
            argv=["scheduler.py","--db",str(Path(directory)/"inbox.sqlite"),"--repo","apache/shenyu","--version","8","--followup-ci-seconds","3600","--once"]
            def tick(schedule,scheduled,stop,timeout):jobs.extend(scheduled);return 0
            with patch.object(sys,"argv",argv),patch.object(m.triage,"api_from_env",return_value=api),patch.object(m,"tick",side_effect=tick):
                self.assertEqual(0,m.main())
        followup=next(j for j in jobs if j[0]=='followups:ci')
        self.assertEqual(['followups','--delay-seconds','3600'],followup[2][-3:])
        self.assertEqual(3600,next(j[1] for j in jobs if j[0].startswith('collect:')))

    def test_repository_window_only_changes_the_selected_repository_job(self):
        jobs = []
        api = SimpleNamespace(origin="https://agent.test", headers={"X-Agent-Tenant": "team", "X-Agent-Subject": "bot"})
        with tempfile.TemporaryDirectory() as directory:
            argv = ["scheduler.py", "--db", str(Path(directory) / "inbox.sqlite"), "--repo", "Aias00/stream-agent",
                    "--repo", "Apache/Shenyu", "--repo-latest-items", "apache/shenyu=5", "--once"]
            def tick(schedule, scheduled, stop, timeout):
                jobs.extend(scheduled)
                return 0
            with patch.object(sys, "argv", argv), patch.object(m.triage, "api_from_env", return_value=api), patch.object(m, "tick", side_effect=tick):
                self.assertEqual(0, m.main())
        self.assertEqual("collect:aias00/stream-agent:all", jobs[0][0])
        self.assertNotIn("--latest-items", jobs[0][2])
        self.assertEqual("collect:apache/shenyu:all:latest=5", jobs[1][0])
        self.assertEqual(["--latest-items", "5"], jobs[1][2][-2:])
        issue_jobs=[job for job in jobs if job[0].startswith('issues:new:')]
        self.assertEqual(2,len(issue_jobs))
        self.assertTrue(all('--latest-items' not in job[2] for job in issue_jobs))
        self.assertTrue(all('collect-new-issues' in job[2] for job in issue_jobs))
        self.assertTrue(all(job[1]==3600 for job in issue_jobs))
        self.assertEqual("process", jobs[2][0])
        usage_jobs=[job for job in jobs if job[0]=="usage:sync"]
        self.assertEqual(1,len(usage_jobs))
        self.assertEqual(60,usage_jobs[0][1])
        self.assertEqual(["sync-usage","--limit","32"],usage_jobs[0][2][-3:])

    def test_ci_followups_are_explicit_and_keep_original_collection_jobs(self):
        jobs=[]
        api=SimpleNamespace(origin="https://agent.test",headers={"X-Agent-Tenant":"team","X-Agent-Subject":"bot"})
        with tempfile.TemporaryDirectory() as directory:
            argv=["scheduler.py","--db",str(Path(directory)/"inbox.sqlite"),"--repo","apache/shenyu","--version","5","--followup-ci-seconds","300","--once"]
            with patch.object(sys,"argv",argv),patch.object(m.triage,"api_from_env",return_value=api),patch.object(m,"tick",side_effect=lambda s,j,*_:jobs.extend(j) or 0):
                self.assertEqual(0,m.main())
        followup=[j for j in jobs if j[0]=="followups:ci"]
        self.assertEqual(1,len(followup));self.assertEqual(["followups","--delay-seconds","300"],followup[0][2][-3:])
        self.assertTrue(any(j[0].startswith("issues:new:") for j in jobs))

    def test_schedule_survives_restart_and_does_not_replay_missed_ticks(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "inbox.sqlite"
            with contextlib.closing(m.Schedule(path)) as schedule:
                self.assertTrue(schedule.due("collect", 100))
                self.assertEqual(400, schedule.finish("collect", 300, {"ok": True}, 100))
            with contextlib.closing(m.Schedule(path)) as schedule:
                self.assertFalse(schedule.due("collect", 399))
                self.assertTrue(schedule.due("collect", 100000))
                self.assertEqual(100300, schedule.finish("collect", 300, {"ok": True}, 100000))
                self.assertFalse(schedule.due("collect", 100001))

    def test_backoff_respects_server_retry_and_success_resets_failures(self):
        with tempfile.TemporaryDirectory() as directory, contextlib.closing(m.Schedule(Path(directory) / "inbox.sqlite")) as schedule:
            self.assertEqual(700, schedule.finish("process", 30, {"ok": False, "code": "LIMITED", "retry_after": 600}, 100, lambda: 0))
            self.assertEqual(760, schedule.finish("process", 30, {"ok": False, "code": "FAILED"}, 700, lambda: 0))
            self.assertEqual(790, schedule.finish("process", 30, {"ok": True}, 760))
            self.assertEqual(0, schedule.db.execute("SELECT failures FROM jobs").fetchone()[0])

    def test_context_storage_pressure_does_not_exponentially_delay_every_item(self):
        with tempfile.TemporaryDirectory() as directory, contextlib.closing(m.Schedule(Path(directory)/'inbox.sqlite')) as schedule:
            for now in (100,130,160,190):
                self.assertEqual(now+30,schedule.finish('process',30,{'ok':False,'code':'WORK_STORAGE_LIMITED'},now,lambda:0))
            self.assertEqual(0,schedule.db.execute('SELECT failures FROM jobs').fetchone()[0])
            self.assertEqual(800,schedule.finish('process',30,{'ok':False,'code':'CONTEXT_STORAGE_LIMITED','retry_after':600},200,lambda:0))

    def test_long_and_http_date_retry_after_and_github_reset_are_honored(self):
        self.assertEqual(7200, m.triage.retry_delay({"Retry-After": "7200"}, 0))
        self.assertEqual(3600, m.triage.retry_delay({"Retry-After": "Thu, 01 Jan 1970 01:00:00 GMT"}, 0))
        self.assertEqual(80, m.triage.retry_delay({"X-RateLimit-Remaining": "0", "X-RateLimit-Reset": "100"}, 20))
        self.assertIsNone(m.triage.retry_delay({"Retry-After": "unknown"}, 0))

    def test_single_scheduler_does_not_hold_the_inbox_operator_lock(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "inbox.sqlite"
            with contextlib.closing(m.Schedule(path)):
                with self.assertRaises(BlockingIOError):
                    m.Schedule(path)
                with contextlib.closing(m.triage.Store(path)) as store:
                    self.assertEqual(0, store.db.execute("SELECT COUNT(*) FROM events").fetchone()[0])

    def test_collection_failure_does_not_block_existing_processing_and_logs_no_drafts(self):
        calls, logs = [], []
        def runner(command, stop, timeout):
            calls.append(command[0])
            return {"ok": False, "code": "FAILED", "reply_draft": "PRIVATE"} if command[0] == "collect" else {"ok": True, "code": "OK"}
        with tempfile.TemporaryDirectory() as directory, contextlib.closing(m.Schedule(Path(directory) / "inbox.sqlite")) as schedule:
            jobs = [("collect", 300, ["collect"]), ("process", 30, ["process"])]
            self.assertEqual(2, m.tick(schedule, jobs, threading.Event(), 20, runner, lambda: 100, lambda value, **_: logs.append(value)))
            self.assertEqual(["collect", "process"], calls)
            self.assertNotIn("PRIVATE", "".join(logs))
            m.tick(schedule, jobs, threading.Event(), 20, runner, lambda: 101, lambda *_, **__: None)
            self.assertEqual(2, len(calls))

    def test_child_timeout_is_killed_and_reported_without_hanging(self):
        result = m.run_child([sys.executable, "-c", "import time; time.sleep(10)"], threading.Event(), .1)
        self.assertFalse(result["ok"])
        self.assertEqual("JOB_TIMEOUT", result["code"])

    def test_shutdown_stops_child_and_skips_next_job(self):
        stop = threading.Event();stop.set()
        result = m.run_child([sys.executable, "-c", "import time; time.sleep(10)"], stop, 10)
        self.assertEqual("STOPPED", result["code"])
        with tempfile.TemporaryDirectory() as directory, contextlib.closing(m.Schedule(Path(directory) / "inbox.sqlite")) as schedule:
            m.tick(schedule, [("never", 1, ["unused"])], stop, 1, lambda *_: self.fail("Must not launch child"))
            self.assertEqual(0, schedule.db.execute("SELECT COUNT(*) FROM jobs").fetchone()[0])

    def test_publication_summary_separates_existing_receipts_from_new_publications(self):
        script='import json; print(json.dumps([{"state":"PUBLISHED","replayed":True},{"state":"PUBLISHED"},{"state":"SKIPPED"}]))'
        value=m.run_child([sys.executable,"-c",script],threading.Event(),5)
        self.assertEqual({"ALREADY_PUBLISHED":1,"PUBLISHED":1,"SKIPPED":1},value["counts"])

    def test_child_summary_omits_results_and_preserves_rate_limit_hint(self):
        success = m.run_child([sys.executable, "-c", 'import json; print(json.dumps([{"state":"DONE","result":{"reply_draft":"PRIVATE"}}]))'], threading.Event(), 5)
        self.assertEqual({"DONE": 1}, success["counts"])
        self.assertNotIn("PRIVATE", json.dumps(success))
        failed = m.run_child([sys.executable, "-c", 'import json; print(json.dumps([{"state":"RETRY_REQUIRED","retry_after":90}])); raise SystemExit(2)'], threading.Event(), 5)
        self.assertFalse(failed["ok"])
        self.assertEqual(90, failed["retry_after"])

    def test_isolated_item_errors_keep_scheduler_polling_and_visible_counts(self):
        script='import json; print(json.dumps([{"state":"OPERATOR_REQUIRED","isolated":True,"error":"PRIVATE"},{"state":"RUNNING"}])); raise SystemExit(2)'
        result=m.run_child([sys.executable,'-c',script],threading.Event(),5)
        self.assertTrue(result['ok']);self.assertEqual('ITEMS_REQUIRE_ATTENTION',result['code'])
        self.assertNotIn('PRIVATE',json.dumps(result))
        with tempfile.TemporaryDirectory() as directory,contextlib.closing(m.Schedule(Path(directory)/'db')) as schedule:
            self.assertEqual(130,schedule.finish('process',30,result,100))
            row=schedule.db.execute('SELECT * FROM jobs').fetchone()
            self.assertEqual(0,row['failures']);self.assertEqual('ITEMS_REQUIRE_ATTENTION',row['last_outcome'])

    def test_process_dispatch_metrics_reach_printed_counts_on_success_and_item_failure(self):
        metrics={'reservations_null':3,'dispatch_paused':True,'reservations_null_oldest_age_seconds':3600}
        for state,exit_code,isolated in (('WAITING_CAPACITY',0,False),('OPERATOR_REQUIRED',2,True),('RETRY_REQUIRED',2,False)):
            with self.subTest(state=state):
                output=[{'state':state,'isolated':isolated},{'state':'DISPATCH_STATUS','counts':metrics}]
                script='import json; print('+repr(json.dumps(output))+'); raise SystemExit('+str(exit_code)+')'
                result=m.run_child([sys.executable,'-c',script],threading.Event(),5)
                self.assertEqual(metrics,{k:result['counts'][k] for k in metrics})
                self.assertNotIn('DISPATCH_STATUS',result['counts'])


if __name__ == "__main__":
    unittest.main()
