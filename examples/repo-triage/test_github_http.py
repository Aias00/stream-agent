import subprocess
import unittest
from unittest.mock import patch
import github_http
import triage


class NativeTest(unittest.TestCase):
    def test_json_body_and_credential_are_not_command_arguments(self):
        commands=[]
        def run(command,**kwargs):
            commands.append(command);self.assertEqual('fixture-secret',kwargs['env']['GH_TOKEN'])
            self.assertNotIn('fixture-secret',' '.join(command));self.assertNotIn('private draft',' '.join(command))
            self.assertIn(b'private draft',kwargs['input'])
            kwargs['stdout'].write(b'HTTP/2.0 200 OK\r\nContent-Type: application/json\r\n\r\n{"id":1}')
            return subprocess.CompletedProcess(command,0)
        with patch('github_http.subprocess.run',side_effect=run):
            self.assertEqual({'id':1},github_http.NativeGitHub('fixture-secret','gh').request('POST','/repos/example/project/pulls/1/reviews',{'body':'private draft'}))
        self.assertEqual(1,len(commands))

    def test_http_rate_limit_is_preserved_without_retrying_writes(self):
        def run(command,**kwargs):
            kwargs['stdout'].write(b'HTTP/2.0 429 Too Many Requests\nRetry-After: 60\n\n{}')
            return subprocess.CompletedProcess(command,1)
        with patch('github_http.subprocess.run',side_effect=run) as mock:
            with self.assertRaises(triage.RemoteError) as error:github_http.NativeGitHub('fixture','gh').request('POST','/repos/example/project/pulls/1/reviews',{})
            self.assertEqual(60,error.exception.retry_after);self.assertEqual(1,mock.call_count)

    def test_unknown_native_transport_outcome_never_reposts(self):
        with patch('github_http.subprocess.run',side_effect=subprocess.TimeoutExpired('gh',20)) as mock:
            with self.assertRaises(triage.AdapterError):github_http.NativeGitHub('fixture','gh').request('POST','/repos/example/project/pulls/1/reviews',{})
            self.assertEqual(1,mock.call_count)


if __name__=='__main__':unittest.main()
