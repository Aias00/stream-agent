import contextlib
import io
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import run_executor

class Tests(unittest.TestCase):
    def test_platform_scheduling_cannot_be_overridden(self):
        with tempfile.TemporaryDirectory() as d:
            file=Path(d)/'args.json'
            for flag in ('--db','--platform-managed','--env-file','--once','--help','--db=/other'):
                file.write_text(json.dumps(['--repo','apache/shenyu',flag]))
                with self.assertRaises(ValueError):run_executor.command(file,'/secrets/env.json','/data/inbox.sqlite')
    def test_fixed_entrypoint_reuses_scheduler_parser(self):
        with tempfile.TemporaryDirectory() as d:
            file=Path(d)/'args.json';file.write_text(json.dumps(['--repo','apache/shenyu','--version','11']))
            args=run_executor.command(file,'/secrets/env.json','/data/inbox.sqlite')
            self.assertTrue(args[1].endswith('scheduler.py'))
            self.assertIn('--platform-managed',args)
            self.assertIn('/data/inbox.sqlite',args)
    def test_validation_never_calls_network_or_starts_executor(self):
        with tempfile.TemporaryDirectory() as d,patch.dict(os.environ,{},clear=True):
            args=Path(d)/'args.json';args.write_text(json.dumps(['--repo','apache/shenyu']))
            env=Path(d)/'env.json';env.write_text(json.dumps({'AGENT_API_URL':'https://platform.example.com','AGENT_API_KEY':'test-placeholder','AGENT_BUSINESS_TENANT':'team','AGENT_BUSINESS_SUBJECT':'worker','AGENT_SCHEDULE_API_KEY':'schedule-placeholder','GH_TOKEN':'token-placeholder'}))
            out=io.StringIO()
            with patch('os.execv') as execute,patch('triage.Http.request',side_effect=AssertionError('must stay offline')),contextlib.redirect_stdout(out):
                self.assertEqual(0,run_executor.main(['--config',str(args),'--environment',str(env),'--check']))
                execute.assert_not_called()
            self.assertNotIn('token-placeholder',out.getvalue())
            self.assertIn('platform-managed',out.getvalue())
