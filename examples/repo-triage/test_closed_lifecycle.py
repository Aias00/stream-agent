import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
import triage
import closed_lifecycle as closed

class ClosedTest(unittest.TestCase):
 def setUp(self):
  self.tmp=tempfile.TemporaryDirectory();self.store=triage.Store(Path(self.tmp.name)/'db')
  self.store.enqueue({'repository':'example/project','number':1,'kind':'ISSUE','state':'closed','title':'Bug','body':'Details'})
  with self.store.db:self.store.db.execute("UPDATE items SET work_id='work'")
  self.processor=triage.Processor(self.store,None)
 def tearDown(self):self.store.db.close();self.tmp.cleanup()
 def test_archive_replay_and_reopen(self):
  class API:
   def request(self,*args):return {'status':'OPEN','revision':2}
  class GitHub:
   state='closed'
   def request(self,*args):return {'number':1,'state':self.state}
  gh=GitHub();self.processor.api=API()
  with patch.object(self.processor,'mutation') as mutate,patch('batched_review.cancel'):
   closed.maintain(self.processor,gh,now=1000)
   self.assertEqual('ARCHIVE',mutate.call_args.args[2]['action'])
   closed.maintain(self.processor,gh,now=1001);self.assertEqual(1,mutate.call_count)
   self.assertTrue(closed.verified_closed(self.store,'example/project',1))
   self.assertEqual('SUPERSEDED',self.store.db.execute('SELECT state FROM events').fetchone()[0])
   gh.state='open';closed.maintain(self.processor,gh,now=5000)
   self.assertFalse(closed.verified_closed(self.store,'example/project',1))
 def test_invalid_lookup_never_closes(self):
  class GitHub:
   def request(self,*args):return {'number':2,'state':'closed'}
  with patch.object(self.processor,'mutation') as mutate:
   closed.maintain(self.processor,GitHub(),now=1000);mutate.assert_not_called()
  self.assertFalse(closed.verified_closed(self.store,'example/project',1))
 def test_merge_keeps_existing_cleanup(self):
  with self.store.db:self.store.db.execute("UPDATE items SET kind='PR'")
  class GitHub:
   def request(self,*args):return {'number':1,'state':'closed','merged':True}
  with patch.object(self.processor,'mutation') as mutate:
   closed.maintain(self.processor,GitHub(),now=1000);mutate.assert_not_called()
