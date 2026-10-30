"""Regression tests for bounded, private volume-access observations."""

import errno
import importlib.util
import json
import os
from pathlib import Path
import signal
import stat
import subprocess
import sys
import tempfile
import time
from types import SimpleNamespace
import unittest
from unittest.mock import patch


sys.dont_write_bytecode = True
SPEC = importlib.util.spec_from_file_location(
    "volume_access_observer", Path(__file__).with_name("observe-volume-access.py")
)
observer = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = observer
SPEC.loader.exec_module(observer)


def result_for(error=None):
    operation = {"ok": error is None}
    if error is not None:
        operation["errno"] = error
    return {
        "targets": [{"target": "/Volumes/test", "operations": {"read": operation}}],
        "worker": {"returncode": 0, "timed_out": False, "truncated": False},
    }


class ClassificationTest(unittest.TestCase):
    def test_permission_denials_are_distinct_from_missing_paths(self):
        for code in (errno.EPERM, errno.EACCES):
            with self.subTest(errno=code):
                self.assertEqual("denied", observer.classify_probe(result_for(code)))
        self.assertEqual("error", observer.classify_probe(result_for(errno.ENOENT)))
        self.assertEqual("error", observer.classify_probe(result_for(errno.EIO)))
        self.assertEqual("ok", observer.classify_probe(result_for()))

    def test_worker_timeout_or_truncation_cannot_report_access_healthy(self):
        for field in ("timed_out", "truncated"):
            with self.subTest(field=field):
                worker = {
                    "returncode": 0, "timed_out": False, "truncated": False,
                    "output": json.dumps({"targets": result_for()["targets"], "pid": 123, "ppid": 1}),
                }
                worker[field] = True
                with patch.object(observer, "bounded_command", return_value=worker):
                    result = observer.run_probe(["/Volumes/test"])
                self.assertEqual("error", observer.classify_probe(result))

    def test_one_denied_target_cannot_be_hidden_by_another_healthy_target(self):
        result = result_for()
        result["targets"].extend(result_for(errno.EPERM)["targets"])
        self.assertEqual("denied", observer.classify_probe(result))

    def test_recovery_requires_previous_failure(self):
        self.assertEqual("recovered", observer.transition("denied", "ok"))
        self.assertEqual("recovered", observer.transition("error", "ok"))
        self.assertEqual("ok", observer.transition("ok", "ok"))
        self.assertEqual("denied", observer.transition("ok", "denied"))


class IncidentCooldownTest(unittest.TestCase):
    def test_first_failure_captures_once_and_repeated_failure_waits_for_cooldown(self):
        self.assertTrue(observer.incident_due({}, "denied", 100, 500, cooldown=900))
        previous = {"status": "denied", "last_incident_monotonic": 100, "boot_time": 500}
        self.assertFalse(observer.incident_due(previous, "denied", 101, 500, cooldown=900))
        self.assertFalse(observer.incident_due(previous, "error", 999, 500, cooldown=900))
        self.assertTrue(observer.incident_due(previous, "denied", 1000, 500, cooldown=900))

    def test_recovery_is_an_event_without_another_expensive_capture(self):
        previous = {"status": "denied", "last_incident_monotonic": 100, "boot_time": 500}
        self.assertEqual("recovered", observer.transition(previous["status"], "ok"))
        self.assertFalse(observer.incident_due(previous, "ok", 110, 500, cooldown=900))
        self.assertFalse(observer.incident_due({}, "ok", 110, 500, cooldown=900))

    def test_a_new_boot_does_not_inherit_the_previous_monotonic_cooldown(self):
        previous = {"status": "denied", "last_incident_monotonic": 50000, "boot_time": 500}
        self.assertTrue(observer.incident_due(previous, "denied", 10, 600, cooldown=900))

    def test_a_new_failure_after_recovery_is_not_suppressed_by_old_cooldown(self):
        for status in ("ok", "recovered"):
            with self.subTest(status=status):
                previous = {"status": status, "last_incident_monotonic": 100, "boot_time": 500}
                self.assertTrue(observer.incident_due(previous, "denied", 110, 500, cooldown=900))


class BoundedCommandTest(unittest.TestCase):
    def test_stalled_command_has_a_wall_clock_deadline(self):
        started = time.monotonic()
        result = observer.bounded_command(
            [sys.executable, "-c", "import time; time.sleep(20)"],
            timeout=0.15,
            limit=1024,
        )
        self.assertTrue(result["timed_out"])
        self.assertLess(time.monotonic() - started, 3)
        self.assertNotEqual(0, result["returncode"])

    def test_unbounded_stdout_is_capped_without_waiting_for_producer_exit(self):
        started = time.monotonic()
        result = observer.bounded_command(
            [sys.executable, "-c", "import os\nwhile True: os.write(1, b'x' * 8192)"],
            timeout=0.5,
            limit=1024,
        )
        self.assertTrue(result["truncated"])
        self.assertLessEqual(len(result["output"].encode("utf-8")), 1024)
        self.assertLess(time.monotonic() - started, 3)

    def test_descendant_inheriting_stdout_does_not_defeat_timeout(self):
        program = (
            "import subprocess, sys, time; "
            "subprocess.Popen([sys.executable, '-c', 'import time; time.sleep(20)']); "
            "time.sleep(20)"
        )
        started = time.monotonic()
        result = observer.bounded_command(
            [sys.executable, "-c", program], timeout=0.2, limit=1024
        )
        self.assertTrue(result["timed_out"])
        self.assertLess(time.monotonic() - started, 3)

    def test_eof_does_not_kill_a_command_still_finishing_normally(self):
        program = "import os,time; os.close(1); os.close(2); time.sleep(0.15)"
        result = observer.bounded_command(
            [sys.executable, "-c", program], timeout=2, limit=1024
        )
        self.assertEqual(0, result["returncode"])
        self.assertFalse(result["timed_out"])
        self.assertFalse(result["truncated"])


class WatchLifecycleTest(unittest.TestCase):
    def test_terminating_watch_cleans_up_its_running_probe_child(self):
        with tempfile.TemporaryDirectory(prefix="volume-watch-stop-test-") as temporary:
            root = Path(temporary).resolve()
            marker = root / "test-child.pid"
            worker = Path(__file__).with_name("observe-volume-access.py").resolve()
            child_source = (
                "import os,time; from pathlib import Path; "
                "Path(%r).write_text(str(os.getpid())); time.sleep(20)" % str(marker)
            )
            harness = (
                "import importlib.util; "
                "spec=importlib.util.spec_from_file_location('observer', %r); "
                "m=importlib.util.module_from_spec(spec); spec.loader.exec_module(m); "
                "m.context=lambda fd: {'boot_time':1,'available_bytes':2*1024**3}; "
                "m.PROBE_SOURCE=%r; "
                "raise SystemExit(m.main(['watch','--state-dir',%r,'--target',%r,'--probe-timeout','20']))"
            ) % (str(worker), child_source, str(root / "state"), str(root / "README.md"))
            process = subprocess.Popen(
                [sys.executable, "-B", "-c", harness], stdin=subprocess.DEVNULL,
                stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, start_new_session=True,
            )
            child_pid = None
            try:
                deadline = time.monotonic() + 3
                while not marker.exists() and time.monotonic() < deadline and process.poll() is None:
                    time.sleep(0.02)
                self.assertTrue(marker.exists(), "watch must start the controlled probe before stop")
                child_pid = int(marker.read_text())
                process.terminate()
                process.wait(timeout=3)
                deadline = time.monotonic() + 2
                while time.monotonic() < deadline:
                    try:
                        os.kill(child_pid, 0)
                    except ProcessLookupError:
                        break
                    time.sleep(0.02)
                else:
                    self.fail("stopping watch left its probe child alive")
            finally:
                for pid in (child_pid, process.pid if process.poll() is None else None):
                    if pid is not None:
                        try:
                            os.killpg(pid, signal.SIGKILL)
                        except ProcessLookupError:
                            pass
                process.wait(timeout=3)
                process.stderr.close()


class ProbePrivacyTest(unittest.TestCase):
    def test_real_probe_reports_operations_without_document_body_or_environment(self):
        with tempfile.TemporaryDirectory(prefix="volume-probe-test-") as temporary:
            target = Path(temporary).resolve() / "README.md"
            body = "PRIVATE_DOCUMENT_BODY_7c5f1ad4"
            environment = "PRIVATE_ENVIRONMENT_VALUE_5280ad5b"
            target.write_text(body)
            with patch.dict(os.environ, {"OBSERVER_TEST_SECRET": environment}):
                result = observer.run_probe([str(target)], timeout=3)
            self.assertEqual("ok", observer.classify_probe(result))
            self.assertGreater(len(result["targets"][0]["operations"]), 1)
            serialized = json.dumps(result)
            self.assertNotIn(body, serialized)
            self.assertNotIn(environment, serialized)
            self.assertNotIn("OBSERVER_TEST_SECRET", serialized)
            self.assertNotIn('"environ"', serialized)
            self.assertNotIn('"argv"', serialized)
            self.assertNotIn('"args"', serialized)
            self.assertEqual(body, target.read_text())

    def test_missing_target_is_a_diagnostic_error_not_a_permission_denial(self):
        with tempfile.TemporaryDirectory(prefix="volume-missing-test-") as temporary:
            result = observer.run_probe([str(Path(temporary).resolve() / "missing.md")], timeout=3)
            self.assertEqual("error", observer.classify_probe(result))
            operations = result["targets"][0]["operations"].values()
            self.assertTrue(any(item.get("errno") == errno.ENOENT for item in operations))


class PrivateOutputTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="volume-observer-test-")
        self.addCleanup(self.temporary.cleanup)
        # macOS's /var and /tmp aliases are not part of these test fixtures.
        self.root = Path(self.temporary.name).resolve()

    def open_output(self, path=None):
        target = path or self.root / "evidence"
        with patch.object(observer, "system_device", return_value=self.root.stat().st_dev):
            fd = observer.open_state_dir(str(target))
        self.addCleanup(os.close, fd)
        return target, fd

    def test_output_directory_and_written_json_are_private(self):
        path, fd = self.open_output()
        observer.write_json(fd, "state.json", {"status": "ok"})
        self.assertEqual(0o700, stat.S_IMODE(path.stat().st_mode))
        self.assertEqual(0o600, stat.S_IMODE((path / "state.json").stat().st_mode))
        self.assertEqual({"status": "ok"}, json.loads((path / "state.json").read_text()))

    def test_symlink_output_directory_or_ancestor_is_rejected(self):
        actual = self.root / "actual"
        actual.mkdir()
        alias = self.root / "alias"
        alias.symlink_to(actual, target_is_directory=True)
        with patch.object(observer, "system_device", return_value=self.root.stat().st_dev):
            for target in (alias, alias / "nested"):
                with self.subTest(target=target), self.assertRaises((ValueError, OSError)):
                    observer.open_state_dir(str(target))
        self.assertFalse((actual / "nested").exists())

    def test_output_on_a_different_device_is_rejected(self):
        with patch.object(observer, "system_device", return_value=self.root.stat().st_dev + 1):
            with self.assertRaises((ValueError, OSError)):
                observer.open_state_dir(str(self.root / "other-device"))

    def test_write_refuses_symlink_or_path_escape_without_touching_target(self):
        path, fd = self.open_output()
        outside = self.root / "do-not-touch.txt"
        outside.write_text("UNCHANGED")
        (path / "state.json").symlink_to(outside)
        for name in ("state.json", "../do-not-touch.txt", str(outside)):
            with self.subTest(name=name), self.assertRaises((ValueError, OSError)):
                observer.write_json(fd, name, {"status": "denied"})
        self.assertEqual("UNCHANGED", outside.read_text())
        self.assertTrue((path / "state.json").is_symlink())

    def test_sample_rotation_is_bounded_and_keeps_recent_complete_rows(self):
        path, fd = self.open_output()
        for index in range(10):
            observer.append_sample(fd, {"n": index, "payload": "x" * 64}, max_bytes=128)
        files = sorted(path.glob("samples.jsonl*"))
        self.assertLessEqual(len(files), 3)
        rows = []
        for filename in files:
            self.assertLessEqual(filename.stat().st_size, 128)
            self.assertEqual(0o600, stat.S_IMODE(filename.stat().st_mode))
            rows.extend(json.loads(line) for line in filename.read_text().splitlines())
        self.assertEqual({7, 8, 9}, {row["n"] for row in rows})
        self.assertEqual(9, json.loads((path / "samples.jsonl").read_text())["n"])

    def test_sample_output_cannot_follow_a_symlink(self):
        path, fd = self.open_output()
        outside = self.root / "unrelated.log"
        outside.write_text("UNCHANGED")
        (path / "samples.jsonl").symlink_to(outside)
        with self.assertRaises((ValueError, OSError)):
            observer.append_sample(fd, {"status": "ok"})
        self.assertEqual("UNCHANGED", outside.read_text())

    def test_retention_only_prunes_older_owned_incidents(self):
        path, fd = self.open_output()
        names = []
        for index in range(5):
            name = "incident-20261029T01000%d000000Z-%032x.json" % (index, index)
            observer.write_json(fd, name, {"n": index})
            os.utime(path / name, (1000 + index, 1000 + index))
            names.append(name)
        unrelated = path / "user-notes.json"
        unrelated.write_text("UNCHANGED")
        external = self.root / "external-evidence.json"
        external.write_text("EXTERNAL_UNCHANGED")
        (path / ("incident-20261029T020000000000Z-" + "f" * 32 + ".json")).symlink_to(external)
        observer.prune_incidents(fd, keep=2)
        self.assertEqual(names[-2:], [name for name in names if (path / name).exists()])
        self.assertEqual("UNCHANGED", unrelated.read_text())
        self.assertEqual("EXTERNAL_UNCHANGED", external.read_text())

    def test_diagnostic_failure_keeps_current_denial_and_does_not_retry_each_sample(self):
        path, fd = self.open_output()
        args = SimpleNamespace(target=["/Volumes/test/README.md"], probe_timeout=1)
        persisted_before_capture = []

        def failed_capture(_):
            persisted_before_capture.append(json.loads((path / "state.json").read_text())["status"])
            raise OSError(errno.EIO, "simulated diagnostic failure")

        with patch.object(observer, "context", return_value={"boot_time": 500, "available_bytes": 2 * 1024**3}), \
                patch.object(observer, "run_probe", return_value=result_for(errno.EPERM)), \
                patch.object(observer, "capture_incident", side_effect=failed_capture) as capture:
            state = observer.sample(fd, args, {"status": "ok"})
            self.assertEqual(["denied"], persisted_before_capture)
            self.assertEqual("denied", state["status"])
            self.assertTrue(state.get("diagnostic_error"))
            self.assertEqual("denied", json.loads((path / "state.json").read_text())["status"])
            observer.sample(fd, args, state)
            self.assertEqual(1, capture.call_count)

    def test_incident_write_error_does_not_erase_current_probe_state(self):
        path, fd = self.open_output()
        args = SimpleNamespace(target=["/Volumes/test/README.md"], probe_timeout=1)
        write_json = observer.write_json

        def fail_incident_write(dirfd, name, value):
            if name.startswith("incident-"):
                raise OSError(errno.ENOSPC, "simulated evidence write failure")
            return write_json(dirfd, name, value)

        with patch.object(observer, "context", return_value={"boot_time": 500, "available_bytes": 2 * 1024**3}), \
                patch.object(observer, "run_probe", return_value=result_for(errno.EPERM)), \
                patch.object(observer, "capture_incident", return_value={"output": "", "returncode": 0}), \
                patch.object(observer, "write_json", side_effect=fail_incident_write):
            state = observer.sample(fd, args, {"status": "ok"})
        self.assertEqual("denied", state["status"])
        self.assertTrue(state.get("diagnostic_error"))
        self.assertEqual("denied", json.loads((path / "state.json").read_text())["status"])

    def test_context_does_not_persist_environment_arguments_or_unrelated_processes(self):
        _, fd = self.open_output()
        own_pid = os.getpid()
        unrelated = "UNRELATED_PROCESS_PRIVATE_NAME_3b26"
        calls = []

        def metadata_command(argv, *_, **__):
            calls.append(argv)
            if argv[0] == "/usr/sbin/sysctl":
                output = "{ sec = 500, usec = 0 }\n12\n1024\n"
            else:
                output = "%d 1 %d /safe/python\n1 0 0 /sbin/launchd\n424242 1 501 %s\n" % (
                    own_pid, os.getuid(), unrelated
                )
            return {"output": output, "returncode": 0, "timed_out": False, "truncated": False}

        secret = "PRIVATE_CONTEXT_ENV_VALUE_2ead"
        with patch.object(observer, "bounded_command", side_effect=metadata_command), \
                patch.dict(os.environ, {"OBSERVER_TEST_SECRET": secret}):
            value = observer.context(fd)
        self.assertEqual([own_pid, 1], [item["pid"] for item in value["ancestors"]])
        self.assertIn(["/bin/ps", "-axo", "pid=,ppid=,uid=,comm="], calls)
        serialized = json.dumps(value)
        for omitted in (secret, "OBSERVER_TEST_SECRET", unrelated, '"args"', '"argv"', '"environ"'):
            self.assertNotIn(omitted, serialized)
        self.assertIn("not other", value["notice"])


if __name__ == "__main__":
    unittest.main()
