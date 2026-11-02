import hashlib
import importlib.util
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location('prepare_git', Path(__file__).with_name('prepare_git.py'))
m = importlib.util.module_from_spec(spec);spec.loader.exec_module(m)


class PrepareTest(unittest.TestCase):
    def test_fetch_pins_exact_version_replays_without_network_and_rejects_source_drift(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory);source = root / 'source';source.mkdir()
            def git(*args):
                result = subprocess.run(['/usr/bin/git', '-C', str(source), '-c', 'core.hooksPath=/dev/null', '-c', 'user.name=fixture', '-c', 'user.email=fixture@example.invalid', '-c', 'commit.gpgsign=false', *args], capture_output=True, text=True, check=True)
                return result.stdout.strip()
            git('init');(source/'code.txt').write_text('versioned\n');git('add', '.');git('commit', '-m', 'first');revision = git('rev-parse', 'HEAD')
            original = m.run;fetches=[]
            def run(cache, args, *budgets):
                if args[0] == 'fetch':
                    self.assertEqual('https://example.invalid/source.git', args[-2]);self.assertEqual(revision + ':refs/resource-versions/' + revision, args[-1]);fetches.append(args)
                    args = [*args[:-2], str(source), args[-1]]  # Local fixture replaces transport only.
                return original(cache, args, *budgets)
            cache = root/'cache.git'
            with patch.object(m, 'run', side_effect=run):
                self.assertEqual('READY', m.prepare(cache, 'https://example.invalid/source.git', [revision])['status'])
                self.assertEqual('READY', m.prepare(cache, 'https://example.invalid/source.git', [revision])['status'])
                self.assertEqual(1, len(fetches))
                with self.assertRaises(ValueError):m.prepare(cache, 'https://example.invalid/other.git', [revision])
            self.assertFalse((cache/'code.txt').exists())
            self.assertEqual(revision, original(cache, ['rev-parse', 'refs/resource-versions/' + revision]))
    def test_rejects_credentials_mutable_versions_and_symlink_cache(self):
        for remote in ('http://example.invalid/repo', 'https://user:secret@example.invalid/repo', 'https://example.invalid/repo?token=x', 'file:///tmp/repo'):
            with self.subTest(remote=remote), self.assertRaises(ValueError):m.remote_url(remote)
        with tempfile.TemporaryDirectory() as directory:
            cache=Path(directory)/'cache.git'
            with self.assertRaises(ValueError):m.prepare(cache,'https://example.invalid/repo',['main'])
            actual=Path(directory)/'actual';actual.mkdir();cache.symlink_to(actual)
            with self.assertRaises(ValueError):m.prepare(cache,'https://example.invalid/repo',['a'*40])

if __name__ == '__main__':unittest.main()
