import threading
import unittest
import platform_schedule

class Api:
    def __init__(self):
        self.calls=[]
    def request(self,method,path,body):
        self.calls.append((path,body))
        if path.endswith('/claim'):
            return {'run_id':'12345678-1234-1234-1234-123456789012','job_key':'process','lease_token':'lease','lease_remaining_ms':90000}
        return {'status':'COMPLETED'}
class Tests(unittest.TestCase):
    def test_executes_only_claimed_local_binding_and_reports_receipt(self):
        api=Api();seen=[]
        result=platform_schedule.tick(api,[('process',999,['python','process'])],threading.Event(),600,lambda cmd,stop,timeout:(seen.append(cmd) or {'ok':True,'code':'OK'}),lambda *a,**k:None)
        self.assertEqual(0,result);self.assertEqual([['python','process']],seen)
        self.assertTrue(api.calls[-1][0].endswith('/complete'));self.assertTrue(api.calls[-1][1]['success'])
    def test_timeout_never_declares_definitive_failure(self):
        api=Api()
        self.assertEqual(2,platform_schedule.tick(api,[('process',30,['process'])],threading.Event(),600,lambda *a:{'ok':False,'code':'JOB_TIMEOUT'},lambda *a,**k:None))
        self.assertEqual(1,len(api.calls))
    def test_unknown_job_never_executes(self):
        with self.assertRaises(Exception):
            platform_schedule.tick(Api(),[('another',30,['another'])],threading.Event(),600,lambda *a:self.fail('must not execute'),lambda *a,**k:None)

class RetryTests(unittest.TestCase):
    def test_transient_heartbeat_recovers_within_live_lease(self):
        class Clock:
            value=0
            def __call__(self):return self.value
        clock=Clock()
        class Stop:
            def is_set(self):return False
            def wait(self,delay):clock.value+=delay;return False
        class Flaky:
            timeout=2
            calls=0
            def request(self,*args):
                self.calls+=1
                if self.calls<3:raise platform_schedule.triage.AdapterError('REMOTE_TRANSPORT_FAILED')
                return {'status':'RUNNING','lease_remaining_ms':90000}
        api=Flaky();value=platform_schedule.request(api,'/heartbeat',{'lease_token':'same'},deadline=lambda:40,stop=Stop(),clock=clock)
        self.assertEqual('RUNNING',value['status']);self.assertEqual(3,api.calls)
    def test_expiring_lease_never_starts_another_network_attempt(self):
        class Api:
            timeout=10
            def request(self,*args):raise AssertionError('deadline must fence the request')
        with self.assertRaises(platform_schedule.triage.AdapterError):
            platform_schedule.request(Api(),'/heartbeat',{},deadline=lambda:10,clock=lambda:0)
    def test_permission_rejection_is_not_retried(self):
        class Denied:
            calls=0
            def request(self,*args):
                self.calls+=1
                raise platform_schedule.triage.RemoteError(403,'SCOPE_DENIED')
        api=Denied()
        with self.assertRaises(platform_schedule.triage.RemoteError):platform_schedule.request(api,'/heartbeat',{})
        self.assertEqual(1,api.calls)
    def test_remaining_duration_does_not_depend_on_client_wall_clock(self):
        self.assertEqual(110,platform_schedule.lease_deadline({'lease_remaining_ms':15000,'_observed_start':100}))
    def test_watchdog_stops_execution_when_lease_expires(self):
        class Short(Api):
            def request(self,method,path,body):
                value=super().request(method,path,body)
                if path.endswith('/claim'):value['lease_remaining_ms']=5100
                return value
        api=Short()
        def running(cmd,cancel,timeout):
            self.assertTrue(cancel.wait(2))
            return {'ok':False,'code':'STOPPED'}
        result=platform_schedule.tick(api,[('process',30,['process'])],threading.Event(),600,running,lambda *a,**k:None)
        self.assertEqual(2,result);self.assertEqual(1,len(api.calls))

class TransportDiagnosticsTests(unittest.TestCase):
    def test_transport_errors_report_a_finite_phase_without_original_message(self):
        from unittest.mock import patch
        import socket
        import urllib.error
        for reason,phase in [(socket.gaierror('private resolver detail'),'DNS'),(TimeoutError('_ssl.c: private TLS detail'),'TLS')]:
            api=platform_schedule.triage.Http('https://platform.example.com',{},timeout=5)
            with patch.object(api.opener,'open',side_effect=urllib.error.URLError(reason)):
                with self.assertRaises(platform_schedule.triage.AdapterError) as caught:api.request('POST','/heartbeat',{})
            self.assertEqual(phase,caught.exception.transport_phase)
            self.assertEqual('REMOTE_TRANSPORT_FAILED',str(caught.exception))
