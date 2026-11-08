import unittest
import triage
import delivery_tools
import test_reviews as fixtures
from unittest.mock import patch
class DeliveryToolTest(unittest.TestCase):
 def setUp(self):self.f=fixtures.ReviewTest();self.f.setUp();self.row=self.f.store.db.execute('SELECT * FROM events WHERE id=1').fetchone()
 def tearDown(self):self.f.tearDown()
 def test_permission_denial_prevents_all_external_writes(self):
  class API:
   def request(self,*args):raise triage.RemoteError(403,'DELIVERY_TOOL_NOT_AUTHORIZED')
  publisher=__import__('reviews').Publisher(self.f.store,self.f.github,tools=delivery_tools.Tools(self.f.store,API()))
  with self.assertRaises(triage.RemoteError):publisher.publish('example/project',12)
  self.assertEqual(0,self.f.github.posts);self.assertIsNone(self.f.store.db.execute("SELECT 1 FROM github_review_deliveries WHERE state='SUBMITTING'").fetchone())
 def test_unknown_start_never_repeats_github_write(self):
  class API:
   def request(self,method,path,*args):
    if path.endswith('/start'):raise triage.AdapterError('REMOTE_TRANSPORT_FAILED')
    return {'operation_id':'one','status':'PREPARED'}
  publisher=__import__('reviews').Publisher(self.f.store,self.f.github,tools=delivery_tools.Tools(self.f.store,API()))
  with self.assertRaises(triage.AdapterError):publisher.publish('example/project',12)
  with self.assertRaises(ValueError):publisher.publish('example/project',12)
  self.assertEqual(0,self.f.github.posts)
 def test_lost_receipt_is_reconciled_by_id_without_second_write(self):
  class API:
   lost=True
   def request(self,method,path,*args):
    if path.endswith('/start'):return {'status':'STARTED','execute_once':True}
    if path.endswith('/receipt'):
     if self.lost:self.lost=False;raise triage.AdapterError('REMOTE_TRANSPORT_FAILED')
     return {'status':'COMPLETED'}
    return {'operation_id':'one','status':'PREPARED'}
  publisher=__import__('reviews').Publisher(self.f.store,self.f.github,tools=delivery_tools.Tools(self.f.store,API()))
  with self.assertRaises(triage.AdapterError):publisher.publish('example/project',12)
  self.assertEqual(1,self.f.github.posts)
  self.assertEqual('PUBLISHED',publisher.publish('example/project',12)['state']);self.assertEqual(1,self.f.github.posts)
 def test_automatic_delivery_denial_keeps_advice_without_retry_storm(self):
  publisher=__import__('reviews').Publisher(self.f.store,self.f.github)
  outcome=publisher.publish_one('example/project',12)
  self.assertEqual('ADVICE_ONLY',outcome['state']);self.assertEqual(0,self.f.github.posts)

 def test_revoked_permission_at_start_is_not_recorded_as_unknown_github_effect(self):
  class API:
   def request(self,method,path,*args):
    if path.endswith('/start'):raise triage.RemoteError(403,'DELIVERY_TOOL_AUTHORITY_REVOKED')
    return {'operation_id':'one','status':'PREPARED'}
  publisher=__import__('reviews').Publisher(self.f.store,self.f.github,tools=delivery_tools.Tools(self.f.store,API()))
  self.assertEqual('ADVICE_ONLY',publisher.publish_one('example/project',12)['state'])
  self.assertEqual(0,self.f.github.posts);self.assertIsNone(self.f.store.db.execute("SELECT 1 FROM github_review_deliveries WHERE state='SUBMITTING'").fetchone())

 def test_acl_denials_are_advice_only_and_never_write_github(self):
  for code in ('AGENT_PERMISSION_DENIED','AGENT_PERMISSION_SNAPSHOT_MISSING','DELIVERY_PERMISSION_MAPPING_MISSING'):
   with self.subTest(code=code):
    class API:
     def request(self,*args):raise triage.RemoteError(403,code)
    publisher=__import__('reviews').Publisher(self.f.store,self.f.github,tools=delivery_tools.Tools(self.f.store,API()))
    self.assertEqual('ADVICE_ONLY',publisher.publish_one('example/project',12)['state'])
    self.assertEqual(0,self.f.github.posts)
