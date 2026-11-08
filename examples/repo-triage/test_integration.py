import copy
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import integration
import triage
import test_batched_review as fixtures

class IntegrationTest(unittest.TestCase):
    def test_new_version_is_declared_without_new_code(self):
        with tempfile.TemporaryDirectory() as directory:
            path=Path(directory)/'manifest.json';policy=integration.profile('9');policy.update(retry_delays=[7,21],publication='comment_only')
            path.write_text(json.dumps({'schema_version':1,'profiles':{'10':policy}}))
            with patch.dict(os.environ,{'REPO_TRIAGE_INTEGRATION_CONFIG':str(path)}):
                self.assertEqual([7,21],integration.profile('10')['retry_delays'])
                with self.assertRaises(ValueError):integration.profile('missing')
    def test_policy_is_frozen_per_event_and_not_shared(self):
        fixture=fixtures.BatchTest();fixture.setUp()
        try:
            processor=fixture.processor
            first=integration.frozen(processor,fixture.row)
            processor.policy={**processor.policy,'retry_delays':[1],'publication':'comment_only'}
            self.assertEqual(first,integration.frozen(processor,fixture.row))
            fixture.store.reanalyze('example/project',1,'new-policy','Explicit new execution')
            row=fixture.store.db.execute('SELECT * FROM events ORDER BY id DESC LIMIT 1').fetchone()
            second=integration.frozen(processor,row)
            self.assertEqual([1],second['retry_delays']);self.assertEqual('comment_only',second['publication'])
        finally:fixture.tearDown()
    def test_invalid_policy_is_rejected(self):
        for change in ({'retry_delays':[-1]},{'partitioned':'true'},{'publication':'skip_checks'},{'evidence_characters':999999},{'prompts':{'unknown':'x'}}):
            with tempfile.TemporaryDirectory() as directory:
                path=Path(directory)/'manifest.json';path.write_text(json.dumps({'schema_version':1,'profiles':{'10':integration.profile('9')|change}}))
                with self.assertRaises(ValueError):integration.profile('10',path)
    def test_node_protocol_uses_identity_not_supplied_links(self):
        self.assertEqual('/api/v2/tasks/task-2',integration.node_protocol({'task_id':'task-2','protocol_version':2,'links':{'self':'https://untrusted'}}))
        for node in ({'task_id':'../../secret','protocol_version':1},{'task_id':'task','protocol_version':3},{'task_id':'task','protocol_version':True}):
            with self.assertRaises(ValueError):integration.node_protocol(node)
    def test_duplicate_fields_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            path=Path(directory)/'manifest.json';path.write_text('{"schema_version":1,"schema_version":1,"profiles":{}}')
            with self.assertRaises(ValueError):integration.document(path)
    def test_bootstrap_accepts_custom_application_and_version(self):
        import bootstrap
        root=Path(__file__).parent
        with tempfile.TemporaryDirectory() as directory:
            folder=Path(directory);policy=integration.profile('9');policy['files']['execution_profile']=None
            for key,name in policy['files'].items():
                if not name:continue
                value=json.loads((root/name).read_text())
                if key=='capability':value.update(id='custom.review',version='10')
                if key=='client':value['id']='custom-application'
                (folder/name).write_text(json.dumps(value))
            manifest=folder/'manifest.json';manifest.write_text(json.dumps({'schema_version':1,'profiles':{'10':policy}}))
            calls=[]
            class Admin:
                def call(self,method,path,body=None):
                    calls.append(path);raise triage.RemoteError(404,'REQUEST_REJECTED')
            with self.assertRaisesRegex(ValueError,'WorkItem API unavailable'):
                bootstrap.provision(Admin(),folder,{},lambda _:None,'tenant','user',publication_version='10',manifest_path=manifest)
            self.assertEqual(['/integrations/clients/custom-application/work-items?limit=1'],calls)

    def test_task_protocol_is_immutable_and_legacy_defaults_to_v1(self):
        fixture=fixtures.BatchTest();fixture.setUp()
        try:
            self.assertEqual('/api/v1/tasks/old-task',integration.task_path(fixture.store,'old-task'))
            integration.remember_protocol(fixture.store,'new-task',2)
            self.assertEqual('/api/v2/tasks/new-task',integration.task_path(fixture.store,'new-task'))
            with self.assertRaises(ValueError):integration.remember_protocol(fixture.store,'new-task',1)
        finally:fixture.tearDown()
