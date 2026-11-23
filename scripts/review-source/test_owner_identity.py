#!/usr/bin/env python3
"""Run against the exact statically built helper in the isolated Linux root fixture."""
import ctypes
import os
from pathlib import Path
import platform
import shutil
import subprocess
import tempfile
import unittest


class CacheOwner(unittest.TestCase):
    uid = gid = 995
    receipt = b"REVIEW_SOURCE_QUIESCENT_V1 0\n"
    rejected = b"REVIEW_SOURCE_IDENTITY_REJECTED_V1\n"

    @classmethod
    def setUpClass(cls):
        if platform.system() != "Linux" or os.getuid() != 0:
            raise RuntimeError("Linux root qualification required")
        cls.helper = Path(os.environ["REVIEW_SUPERVISOR_BINARY"])
        if not cls.helper.is_absolute() or cls.helper.is_symlink() or not cls.helper.is_file():
            raise RuntimeError("exact regular helper artifact required")
        cls.git = shutil.which("git")
        if cls.git is None:
            raise RuntimeError("real Git required")

    def setUp(self):
        tmp = tempfile.TemporaryDirectory(prefix="review-cache-owner-")
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.root.chmod(0o755)
        self.cache = self.root / "cache.git"
        self.cache.mkdir(mode=0o700)
        os.chown(self.cache, self.uid, self.gid)
        self.env = {
            "PATH": "/usr/bin:/bin", "LC_ALL": "C", "GIT_CONFIG_NOSYSTEM": "1",
            "GIT_CONFIG_GLOBAL": "/dev/null", "GIT_AUTHOR_NAME": "fixture",
            "GIT_AUTHOR_EMAIL": "fixture@example.invalid", "GIT_COMMITTER_NAME": "fixture",
            "GIT_COMMITTER_EMAIL": "fixture@example.invalid", "GIT_NO_REPLACE_OBJECTS": "1",
        }
        self.identity = {"user": self.uid, "group": self.gid, "extra_groups": []}
        self.git_run("init", "--bare", identity=self.identity)

    def git_run(self, *args, identity=None, data=None, check=True):
        return subprocess.run(
            [self.git, "--git-dir=.", *args], cwd=self.cache,
            env=self.env, input=data, capture_output=True, timeout=8,
            check=check, **(identity or {}))

    def invoke(self, *args, path=None, identity=None):
        with tempfile.TemporaryFile() as out, tempfile.TemporaryFile() as err:
            with subprocess.Popen(
                [str(self.helper), "4000", str(path or self.cache), "--cache-owner", "--", *args],
                env=self.env, stdin=subprocess.PIPE, stdout=out, stderr=err,
                **(identity or {})
            ) as proc:
                try:
                    proc.wait(timeout=8)
                finally:
                    if proc.poll() is None:
                        proc.kill()
                        proc.wait(timeout=5)
                out.seek(0)
                err.seek(0)
                return proc.returncode, out.read(), err.read()

    def verify_rejection(self, *args, **kwargs):
        self.assertEqual(self.invoke(*args, **kwargs), (126, b"", self.rejected))
        self.assertFalse((self.cache / "stream-agent-maintenance-running").exists())
        self.assertFalse((self.cache / "stream-agent-maintenance-blocked").exists())

    def test_root_git_writer_and_runtime_read_full_pack_object_closure(self):
        # Reproduce the pre-fix visibility failure with a real restricted pack.
        seed = self.root / "seed"
        subprocess.run([self.git, "init", str(seed)], env=self.env, check=True, capture_output=True)
        test_file = seed / "file.txt"
        test_file.write_text("before\n")
        def commit():
            subprocess.run([self.git, "-C", str(seed), "add", "."], env=self.env,
                           check=True, capture_output=True)
            subprocess.run([self.git, "-C", str(seed), "commit", "-qm", "fixture"],
                           env=self.env, check=True, capture_output=True)
            return subprocess.check_output(
                [self.git, "-C", str(seed), "rev-parse", "HEAD"], env=self.env).decode().strip()
        base = commit()
        self.git_run("-c", "transfer.unpackLimit=1", "fetch", "--no-write-fetch-head",
                     "--no-auto-maintenance", str(seed), base)
        self.assertEqual(self.git_run("cat-file", "-t", base).stdout, b"commit\n")
        packs = list((self.cache / "objects/pack").glob("pack-*"))
        self.assertTrue(packs)
        for entry in packs:
            self.assertEqual((entry.stat().st_uid, entry.stat().st_gid), (0, 0))
            entry.chmod(0o440)
        self.assertNotEqual(self.git_run("cat-file", "-t", base, identity=self.identity,
                                         check=False).returncode, 0)

        # Separate the existing broken pack correction from the durable writer identity.
        for entry in packs:
            os.chown(entry, self.uid, self.gid)
            self.assertEqual(entry.stat().st_mode & 0o777, 0o440)
        test_file.write_text("after\n")
        head = commit()
        # Local upload-pack validates ownership of the disposable remote.
        for entry in seed.rglob("*"):
            os.chown(entry, self.uid, self.gid, follow_symlinks=False)
        os.chown(seed, self.uid, self.gid)
        code, _, receipt = self.invoke(
            self.git, "--git-dir=.", "-c", "transfer.unpackLimit=1",
            "fetch", "--no-write-fetch-head", "--no-auto-maintenance", str(seed), head)
        self.assertEqual((code, receipt), (0, self.receipt))
        self.assertGreater(len(list((self.cache / "objects/pack").glob("*.pack"))), 1)
        for entry in (self.cache / "objects").rglob("*"):
            self.assertEqual((entry.stat().st_uid, entry.stat().st_gid), (self.uid, self.gid))
        self.assertEqual(self.git_run("cat-file", "-t", head, identity=self.identity).stdout,
                         b"commit\n")
        self.assertNotIn(b"?", self.git_run(
            "rev-list", "--objects", "--missing=print", head, identity=self.identity).stdout)
        diff = self.git_run("diff", base, head, identity=self.identity).stdout
        self.assertIn(b"-before\n+after\n", diff)
        self.assertEqual(self.invoke(self.git, "--git-dir=.", "cat-file", "-t", head,
                                     identity=self.identity), (0, b"commit\n", self.receipt))

    def test_effective_saved_ids_groups_and_capabilities(self):
        command = ["/bin/sh", "-c", "cat /proc/self/status"]
        code, output, receipt = self.invoke(*command)
        self.assertEqual((code, receipt), (0, self.receipt))
        fields = dict(line.split(b":", 1) for line in output.splitlines() if b":" in line)
        for name in (b"Uid", b"Gid"):
            self.assertEqual(fields[name].split(), [b"995"] * 4)
        self.assertEqual(fields[b"Groups"].strip(), b"")
        for name in (b"CapInh", b"CapPrm", b"CapEff", b"CapAmb"):
            self.assertEqual(int(fields[name].strip(), 16), 0)
        self.assertEqual(fields[b"NoNewPrivs"].strip(), b"1")

    def test_rejects_root_owner_mismatched_owner_and_unsafe_directory_modes(self):
        original = self.cache.stat()
        os.chown(self.cache, 0, 0)
        self.verify_rejection("/bin/true")
        os.chown(self.cache, original.st_uid, original.st_gid)
        pack = self.cache / "objects/pack"
        os.chown(pack, 996, 996)
        self.verify_rejection("/bin/true")
        os.chown(pack, self.uid, self.gid)
        self.cache.chmod(0o720)
        self.verify_rejection("/bin/true")
        self.cache.chmod(0o755)
        self.verify_rejection(
            "/bin/true", identity={"user": 996, "group": 996, "extra_groups": []})

    def test_rejects_cache_parent_and_objects_symlinks(self):
        alias = self.root / "alias"
        alias.symlink_to(self.root, target_is_directory=True)
        self.verify_rejection("/bin/true", path=alias / self.cache.name)
        objects = self.cache / "objects"
        objects.rename(self.cache / "other-objects")
        objects.symlink_to("other-objects", target_is_directory=True)
        self.verify_rejection("/bin/true")

    def test_privilege_failure_does_not_launch_git(self):
        # A test-only exec launcher removes CAP_SETUID from the root bounding set.
        libc = ctypes.CDLL(None, use_errno=True)

        def without_setuid():
            if libc.prctl(24, 7, 0, 0, 0):  # PR_CAPBSET_DROP, CAP_SETUID
                os._exit(99)

        marker = self.cache / "unexpected"
        with subprocess.Popen(
            [str(self.helper), "3000", str(self.cache), "--cache-owner", "--",
             "/bin/touch", str(marker)], preexec_fn=without_setuid,
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        ) as proc:
            try:
                self.assertEqual(proc.wait(timeout=8), 126)
                self.assertEqual(proc.stderr.read(), self.rejected)
            finally:
                if proc.poll() is None:
                    proc.kill()
                    proc.wait(timeout=5)
        self.assertFalse(marker.exists())
        self.assertFalse((self.cache / "stream-agent-maintenance-running").exists())
        self.assertFalse((self.cache / "stream-agent-maintenance-blocked").exists())


if __name__ == "__main__":
    unittest.main()
