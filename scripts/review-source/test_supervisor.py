#!/usr/bin/env python3
"""Offline native Linux fixture. Origin must run in an isolated existing fixture,
not in either live role. Uses an existing compiler, never installs packages.
On unsupported hosts test the compiled fail-closed branch; this never certifies Linux
subreaper cleanup. The complete Linux qualification suite remains unchanged.
"""
import hashlib
import ctypes
import fcntl
import json
import os
import pathlib
import platform
import select
import signal
import shutil
import subprocess
import sys
import tempfile
import time
import unittest


HERE = pathlib.Path(__file__).resolve().parent


class Supervisor(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        if platform.system() != 'Linux':
            raise RuntimeError('Linux subreaper acceptance requires an isolated Linux fixture')
        cls.scratch = tempfile.TemporaryDirectory(prefix='review-source-native-')
        cls.directory = pathlib.Path(cls.scratch.name)
        cls.binary = cls.directory / 'git-supervisor'
        subprocess.run(['cc', '-std=c11', '-O2', '-Wall', '-Wextra', '-Werror',
                        str(HERE / 'git-supervisor.c'), '-o', str(cls.binary)], check=True, timeout=30)
        if os.environ.get('REVIEW_SUPERVISOR_BINARY'):
            supplied = pathlib.Path(os.environ['REVIEW_SUPERVISOR_BINARY'])
            if not supplied.is_absolute() or supplied.is_symlink() or not supplied.is_file():
                raise RuntimeError('exact regular helper artifact required')
            cls.binary = supplied
        cls.libc = ctypes.CDLL(None, use_errno=True)
        previous = ctypes.c_int()
        if cls.libc.prctl(37, ctypes.byref(previous), 0, 0, 0) or cls.libc.prctl(36, 1, 0, 0, 0):
            raise RuntimeError('fixture cannot own orphan cleanup')
        cls.previous_subreaper = previous.value

    @classmethod
    def tearDownClass(cls):
        cls.libc.prctl(36, cls.previous_subreaper, 0, 0, 0)
        cls.scratch.cleanup()

    def run_child(self, script, budget=2000, eof=False):
        cache = pathlib.Path(tempfile.mkdtemp(dir=self.directory))
        self.addCleanup(lambda: shutil.rmtree(cache))
        p = subprocess.Popen([str(self.binary), str(budget), str(cache), '--', sys.executable, '-c', script],
                             stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        if eof:
            return p, p.communicate(timeout=8)
        # communicate() would close stdin and cancel instead of testing normal exit.
        try:
            p.wait(timeout=8)
            p.stdin.close()
            if p.returncode == 0:
                self.assertFalse((cache / 'stream-agent-maintenance-running').exists())
                self.assertFalse((cache / 'stream-agent-maintenance-blocked').exists())
            else:
                self.assertTrue((cache / 'stream-agent-maintenance-blocked').exists())
            return p, (p.stdout.read(), p.stderr.read())
        finally:
            if p.poll() is None:
                p.kill()
            p.wait(timeout=3)
            p.stdout.close()
            p.stderr.close()

    def gone(self, pid):
        with self.assertRaises(ProcessLookupError):
            os.kill(pid, 0)

    def test_normal_exit_nonzero_output_and_private_receipt(self):
        p, (out, receipt) = self.run_child("import os; print('fixture output', flush=True); os.write(2,b'forged receipt'); raise SystemExit(7)")
        self.assertEqual(p.returncode, 0)
        self.assertEqual(out, b'fixture output\n')
        self.assertEqual(receipt, b'REVIEW_SOURCE_QUIESCENT_V1 7\n')

    def test_child_and_orphaned_group_members_are_killed_and_reaped(self):
        script = """import os,time
child=os.fork()
if not child:
    time.sleep(60)
else:
    print(child,flush=True)
    os._exit(0)
"""
        p, (out, receipt) = self.run_child(script, budget=300)
        self.assertEqual(p.returncode, 0)
        # Open stdout in the orphan cannot hold the finished command hostage.
        self.assertEqual(receipt, b'REVIEW_SOURCE_QUIESCENT_V1 0\n')
        self.gone(int(out.strip()))

    def test_double_fork_group_escape_is_reaped_but_quarantined(self):
        script = """import os,time
child=os.fork()
if not child:
    os.setsid()
    child=os.fork()
    if child: os._exit(0)
    print(os.getpid(),flush=True)
    os.close(1)
    time.sleep(60)
else:
    time.sleep(.1)
    os._exit(0)
"""
        p, (out, receipt) = self.run_child(script)
        self.assertEqual(p.returncode, 125)
        self.assertEqual(receipt, b'')
        self.gone(int(out.strip()))

    def test_eof_stops_owned_tree_and_leaves_unrelated_process_alive(self):
        unrelated = subprocess.Popen([sys.executable, '-c', 'import time;time.sleep(60)'])
        try:
            p, (_, receipt) = self.run_child('import time;time.sleep(60)', eof=True)
            self.assertEqual(p.returncode, 0)
            self.assertEqual(receipt, b'REVIEW_SOURCE_QUIESCENT_V1 124\n')
            self.assertIsNone(unrelated.poll())
        finally:
            unrelated.terminate()
            unrelated.wait(timeout=3)

    def test_output_limit_remains_bounded_and_tree_quiescent(self):
        # Redirect to files, as the Java caller does, so pipe capacity is not the limit.
        with tempfile.TemporaryFile() as out, tempfile.TemporaryFile() as receipt:
            cache = pathlib.Path(tempfile.mkdtemp(dir=self.directory))
            self.addCleanup(lambda: shutil.rmtree(cache))
            p = subprocess.Popen([str(self.binary), '2000', str(cache), '--', sys.executable, '-c',
                                  "import os; b=b'x'*65536\nwhile True: os.write(1,b)"],
                                 stdin=subprocess.PIPE, stdout=out, stderr=receipt)
            p.wait(timeout=8)
            p.stdin.close()
            self.assertEqual(p.returncode, 0)
            self.assertLessEqual(out.tell(), 8 * 1024 * 1024)
            receipt.seek(0)
            self.assertEqual(receipt.read(), b'REVIEW_SOURCE_QUIESCENT_V1 125\n')

    def test_invalid_budget_and_caller_pid_are_never_accepted(self):
        for value in ('0', '90001', '-1', str(2**64), '12x'):
            p = subprocess.run([str(self.binary), value, str(self.directory), '--', '/bin/true'], capture_output=True, timeout=3)
            self.assertEqual(p.returncode, 125)
            self.assertEqual(p.stderr, b'')
        unrelated = subprocess.Popen([sys.executable, '-c', 'import time;time.sleep(60)'])
        try:
            # The old standalone-killer interface must not be usable here.
            p = subprocess.run([str(self.binary), str(unrelated.pid)], capture_output=True, timeout=3)
            self.assertEqual(p.returncode, 125)
            self.assertIsNone(unrelated.poll())
        finally:
            unrelated.terminate()
            unrelated.wait(timeout=3)

    def test_existing_quarantine_is_never_overwritten_or_unsealed(self):
        cache = pathlib.Path(tempfile.mkdtemp(dir=self.directory))
        self.addCleanup(lambda: shutil.rmtree(cache))
        marker = cache / 'stream-agent-maintenance-blocked'
        marker.write_bytes(b'original diagnostics\n')
        before = marker.stat()
        launched = cache / 'must-not-launch'
        command = f"import pathlib;pathlib.Path({str(launched)!r}).write_text('launched')"
        p = subprocess.run([str(self.binary), '1000', str(cache), '--', sys.executable, '-c', command], capture_output=True, timeout=3)
        self.assertEqual(p.returncode, 125)
        self.assertFalse(launched.exists())
        self.assertEqual(marker.read_bytes(), b'original diagnostics\n')
        self.assertEqual(marker.stat().st_mtime_ns, before.st_mtime_ns)

    def test_other_owners_process_lock_prevents_launch(self):
        cache = pathlib.Path(tempfile.mkdtemp(dir=self.directory))
        self.addCleanup(lambda: shutil.rmtree(cache))
        with (cache / 'stream-agent-process.lock').open('w') as lock:
            fcntl.lockf(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            launched = cache / 'must-not-launch'
            command = f"import pathlib;pathlib.Path({str(launched)!r}).write_text('launched')"
            p = subprocess.run([str(self.binary), '1000', str(cache), '--', sys.executable, '-c', command], capture_output=True, timeout=3)
            self.assertEqual(p.returncode, 125)
            self.assertFalse(launched.exists())
            self.assertEqual(p.stderr, b'')
            self.assertFalse((cache / 'stream-agent-maintenance-running').exists())
            self.assertTrue((cache / 'stream-agent-maintenance-blocked').exists())

    def test_replaced_active_sentinel_is_not_removed(self):
        cache = pathlib.Path(tempfile.mkdtemp(dir=self.directory))
        self.addCleanup(lambda: shutil.rmtree(cache))
        marker = cache / 'stream-agent-maintenance-running'
        script = f"import pathlib;p=pathlib.Path({str(marker)!r});p.unlink();p.write_text('replacement')"
        p = subprocess.Popen([str(self.binary), '1000', str(cache), '--', sys.executable, '-c', script],
                             stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
        p.wait(timeout=5)
        p.stdin.close()
        self.assertEqual(p.returncode, 125)
        self.assertEqual(p.stderr.read(), b'')
        p.stderr.close()
        self.assertEqual(marker.read_text(), 'replacement')
        self.assertTrue((cache / 'stream-agent-maintenance-blocked').exists())

    def test_modified_active_sentinel_is_not_removed(self):
        cache = pathlib.Path(tempfile.mkdtemp(dir=self.directory))
        self.addCleanup(lambda: shutil.rmtree(cache))
        marker = cache / 'stream-agent-maintenance-running'
        script = f"import pathlib;pathlib.Path({str(marker)!r}).write_text('modified same inode')"
        p = subprocess.Popen([str(self.binary), '1000', str(cache), '--', sys.executable, '-c', script],
                             stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
        p.wait(timeout=5)
        p.stdin.close()
        self.assertEqual(p.returncode, 125)
        self.assertEqual(p.stderr.read(), b'')
        p.stderr.close()
        self.assertEqual(marker.read_text(), 'modified same inode')
        self.assertTrue((cache / 'stream-agent-maintenance-blocked').exists())

    def test_supervisor_crash_leaves_durable_fence_without_stale_pid_kill(self):
        cache = pathlib.Path(tempfile.mkdtemp(dir=self.directory))
        self.addCleanup(lambda: shutil.rmtree(cache))
        pid_file = cache / 'fixture-child'
        script = f"import os,pathlib,time;pathlib.Path({str(pid_file)!r}).write_text(str(os.getpid()));time.sleep(60)"
        p = subprocess.Popen([str(self.binary), '10000', str(cache), '--', sys.executable, '-c', script],
                             stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
        pid = None
        try:
            until = time.monotonic() + 3
            while time.monotonic() < until and not pid_file.exists():
                time.sleep(.01)
            pid = int(pid_file.read_text())
            p.kill()
            p.wait(timeout=3)
            p.stdin.close()
            self.assertEqual(p.stderr.read(), b'')
            active = cache / 'stream-agent-maintenance-running'
            before = active.read_bytes()
            q = subprocess.run([str(self.binary), '1000', str(cache), '--', '/bin/true'], capture_output=True, timeout=3)
            self.assertEqual(q.returncode, 125)
            self.assertEqual(active.read_bytes(), before)
        finally:
            if p.poll() is None:
                p.kill()
            p.wait(timeout=3)
            p.stdin.close()
            p.stderr.close()
            if pid is not None:
                # waitid proves this PID is now our own unreaped child, so no
                # unrelated/reused PID can be signalled by fixture cleanup.
                os.waitid(os.P_PID, pid, os.WEXITED | os.WNOHANG | os.WNOWAIT)
                os.kill(pid, signal.SIGKILL)
                os.waitpid(pid, 0)

    def test_old_kill_zero_probe_refuses_a_nonwriting_zombie(self):
        # A deliberately nonreaping parent owns this fixture zombie and reaps it
        # in finally. No orphan is left for the container's PID 1 to handle.
        ready_r, ready_w = os.pipe()
        child = os.fork()
        if child == 0:
            os.close(ready_r)
            os.setsid()
            os.write(ready_w, b'R')
            os._exit(0)
        os.close(ready_w)
        try:
            self.assertTrue(select.select([ready_r], [], [], 2)[0])
            self.assertEqual(os.read(ready_r, 1), b'R')
            deadline = time.monotonic() + 2
            while time.monotonic() < deadline:
                state = pathlib.Path(f'/proc/{child}/stat').read_text().rsplit(')', 1)[1].split()[0]
                if state == 'Z':
                    break
                time.sleep(.01)
            self.assertEqual(state, 'Z')
            # This is exactly the old helper's kill -0 -- -PGID predicate.
            for _ in range(5):
                os.killpg(child, signal.SIGKILL)
                os.killpg(child, 0)
                time.sleep(.02)
        finally:
            os.close(ready_r)
            os.waitpid(child, 0)
        self.gone(child)


class UnsupportedSupervisor(unittest.TestCase):
    """Native unsupported-OS behavior, never a replacement for Linux qualification."""
    @classmethod
    def setUpClass(cls):
        cls.scratch = tempfile.TemporaryDirectory(prefix='review-source-unsupported-')
        cls.directory = pathlib.Path(cls.scratch.name)
        cls.binary = cls.directory / 'git-supervisor'
        subprocess.run(['cc', '-std=c11', '-O2', '-Wall', '-Wextra', '-Werror',
                        str(HERE / 'git-supervisor.c'), '-o', str(cls.binary)], check=True, timeout=30)

    @classmethod
    def tearDownClass(cls):
        cls.scratch.cleanup()

    def reject(self, *args):
        p = subprocess.run([str(self.binary), *map(str, args)], capture_output=True, timeout=3)
        self.assertEqual(p.returncode, 125)
        self.assertEqual(p.stdout, b'')
        self.assertEqual(p.stderr, b'')

    def test_native_helper_refuses_to_launch_even_a_valid_owned_command(self):
        launched = self.directory / 'must-not-launch'
        script = f"import pathlib;pathlib.Path({str(launched)!r}).write_text('unsafe')"
        self.reject('1000', self.directory, '--', sys.executable, '-c', script)
        self.assertFalse(launched.exists())

    def test_invalid_budget_and_old_pid_interface_are_rejected(self):
        for budget in ('0', '-1', '90001', '12x', str(2**64)):
            with self.subTest(budget=budget):
                self.reject(budget, self.directory, '--', '/usr/bin/true')
        self.reject(str(os.getpid()))

    def test_original_fences_remain_byte_and_metadata_identical(self):
        for name in ('stream-agent-maintenance-blocked', 'stream-agent-maintenance-running'):
            marker = self.directory / name
            marker.write_bytes(b'original diagnostics\x00\n')
            before = marker.stat()
            self.reject('1000', self.directory, '--', '/usr/bin/true')
            self.assertEqual(marker.read_bytes(), b'original diagnostics\x00\n')
            after = marker.stat()
            for field in ('st_ino', 'st_dev', 'st_mode', 'st_mtime_ns', 'st_ctime_ns'):
                self.assertEqual(getattr(before, field), getattr(after, field))
            marker.unlink()

    def test_no_success_receipt_or_cache_artifact_is_created(self):
        cache = self.directory / 'empty-cache'
        cache.mkdir()
        self.reject('1000', cache, '--', '/usr/bin/true')
        self.assertEqual(list(cache.iterdir()), [])

    def test_rejection_does_not_signal_an_unrelated_owned_process_group(self):
        # Bounded fixture in its own session; no persisted/caller PGID is signalled.
        child = subprocess.Popen([sys.executable, '-c', 'import time;time.sleep(10)'],
                                 start_new_session=True)
        try:
            self.assertEqual(os.getpgid(child.pid), child.pid)
            self.reject('1000', self.directory, '--', '/usr/bin/true')
            self.assertIsNone(child.poll())
            self.assertEqual(os.getpgid(child.pid), child.pid)
        finally:
            child.terminate()
            child.wait(timeout=3)


if __name__ == '__main__':
    linux = platform.system() == 'Linux'
    suite = Supervisor if linux else UnsupportedSupervisor
    result = unittest.TextTestRunner(verbosity=2).run(unittest.defaultTestLoader.loadTestsFromTestCase(suite))
    metadata = {'platform': platform.platform(), 'tests': result.testsRun,
                'qualification': 'linux-subreaper' if linux else 'unsupported-host-fail-closed',
                'linux_qualified': linux and result.wasSuccessful(),
                'failures': len(result.failures), 'errors': len(result.errors),
                'source_sha256': hashlib.sha256((HERE / 'git-supervisor.c').read_bytes()).hexdigest(),
                'fixture_sha256': hashlib.sha256(pathlib.Path(__file__).read_bytes()).hexdigest(),
                'boundary': 'offline fixture only; no service/cache/credentials/business access'}
    print(json.dumps(metadata, sort_keys=True))
    raise SystemExit(0 if result.wasSuccessful() and result.testsRun == (12 if linux else 5) else 1)
