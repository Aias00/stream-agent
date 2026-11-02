import importlib.util
import io
from pathlib import Path
import sys
import time
import unittest
sys.path.insert(0,str(Path(__file__).parent))
spec=importlib.util.spec_from_file_location('watch',Path(__file__).with_name('watch.py'));m=importlib.util.module_from_spec(spec);spec.loader.exec_module(m)
class WatchTest(unittest.TestCase):
    def test_multiline_frames_ignore_heartbeats_and_drop_incomplete_tail(self):
        raw=b': heartbeat\n\nevent: tool.started\nid: task:1\ndata: {"processing":\ndata: {"type":"PROCESSING"}}\n\nevent: task.preview\ndata: {"delta":"unfinished"}'
        result=list(m.frames(io.BytesIO(raw),time.monotonic()+1))
        self.assertEqual([('tool.started','task:1',{'processing':{'type':'PROCESSING'}})],result)
    def test_overlong_line_is_rejected(self):
        with self.assertRaisesRegex(ValueError,'budget'):
            list(m.frames(io.BytesIO(b'data: '+b'a'*131073+b'\n\n'),time.monotonic()+1))
if __name__=='__main__':unittest.main()
