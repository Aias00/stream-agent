import pathlib
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import triage
import approval
import review_diff

class ReviewDiffTest(unittest.TestCase):
    def test_recovers_full_exact_commit_diff_and_literal_names_without_running_diff_drivers(self):
        with tempfile.TemporaryDirectory() as directory:
            root=pathlib.Path(directory);tree=root/'tree';cache=root/'cache.git'
            def git(*args):return subprocess.run(['git',*args],cwd=tree,check=True,capture_output=True,text=True).stdout.strip()
            tree.mkdir();git('init');git('config','user.name','test');git('config','user.email','test@example.invalid')
            (tree/'LICENSE.txt').write_text('old license\n');(tree/'binary').write_bytes(b'\x00old')
            git('add','.');git('commit','-m','base');base=git('rev-parse','HEAD')
            (tree/'LICENSE.txt').write_text('new license\nmore license\n');(tree/'binary').write_bytes(b'\x00new')
            (tree/'[literal].txt').write_text('literal data\n')
            git('add','.');git('commit','-m','head');head=git('rev-parse','HEAD')
            git('clone','--bare',str(tree),str(cache))
            files=[{'filename':'LICENSE.txt','status':'modified','additions':2,'deletions':1},
                   {'filename':'binary','status':'modified','additions':0,'deletions':0},
                   {'filename':'[literal].txt','status':'added','additions':1,'deletions':0}]
            value=review_diff.recover(None,'example/project',str(cache),base,head,files)
            self.assertTrue(approval.complete_patch(value[0]));self.assertIn('+more license',value[0]['patch'])
            self.assertEqual(base,value[0]['diff_base_sha']);self.assertNotIn('patch',value[1]);self.assertTrue(approval.complete_patch(value[2]))
            self.assertNotIn('patch',files[0], 'Frozen input objects must not be mutated')
            with patch.object(review_diff,'MAX_PATCH_BYTES',10):
                with self.assertRaises(triage.AdapterError):review_diff.recover(None,'example/project',str(cache),base,head,files)
