import contextlib
import importlib.util
import io
import json
import sqlite3
import tempfile
import unittest
import urllib.error
from email.message import Message
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch


spec = importlib.util.spec_from_file_location('sse_client', Path(__file__).resolve().parents[1] / 'examples/api/sse-client.py')
client = importlib.util.module_from_spec(spec)
spec.loader.exec_module(client)
TASK = '00000000-0000-0000-0000-000000000001'


class Response(io.BytesIO):
    def __init__(self, content, content_type='text/event-stream'):
        super().__init__(content.encode())
        self.headers = Message()
        self.headers['Content-Type'] = content_type


def frame(number, event='task.accepted'):
    return f'id: {TASK}:{number}\nevent: {event}\ndata: ' + json.dumps({'task_id': TASK}) + '\n\n'


def acknowledgement(number):
    return Response(json.dumps({'last_ack_seq': str(number)}), 'application/json')


class Opener:
    def __init__(self, steps, checkpoint=0):
        self.steps = list(steps)
        self.requests = []
        self.checkpoint = checkpoint
        self.checkpoint_requests = []

    def open(self, request, timeout):
        if request.get_method() == 'GET' and request.full_url.endswith('/consumers/food'):
            self.checkpoint_requests.append(request)
            return Response(json.dumps({'last_ack_seq': str(self.checkpoint)}), 'application/json')
        self.requests.append(request)
        if not self.steps:
            raise AssertionError('Unexpected request: ' + request.get_method())
        method, action = self.steps.pop(0)
        assert request.get_method() == method, request.get_method()
        return action(request) if callable(action) else action


class SseClientTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.path = str(Path(self.temp.name) / 'business.sqlite')
        self.binding = {'task': TASK, 'protocol': '2', 'consumer': 'food', 'preview': False, 'endpoint': 'https://example.test'}
        self.inbox = client.EventInbox(self.path, self.binding)
        self.args = SimpleNamespace(task_id=TASK, protocol='2', consumer='food', preview=False,
                                    last_event_id=None, timeout=30, reconnects=1)

    def tearDown(self):
        self.inbox.close()
        self.temp.cleanup()

    def consume(self, opener, inbox=True):
        output = io.StringIO()
        with patch.object(client.urllib.request, 'build_opener', return_value=opener), patch.object(client.time, 'sleep'), contextlib.redirect_stdout(output):
            client.consume(self.args, 'https://example.test', 'fixture-key', self.inbox if inbox else None)
        self.assertEqual([], opener.steps)
        return output.getvalue()

    def test_business_commit_precedes_ack_and_visible_sequences_can_have_gaps(self):
        self.args.last_event_id = TASK + ':3'  # Transport position must not pre-populate the business cursor.
        def ack(request):
            event_id = json.loads(request.data)['event_id']
            sequence = int(event_id.rsplit(':', 1)[1])
            with sqlite3.connect(self.path) as observer:
                self.assertEqual(str(sequence), observer.execute("SELECT value FROM metadata WHERE key='cursor'").fetchone()[0])
                self.assertEqual(1, observer.execute('SELECT COUNT(*) FROM events WHERE event_id=?', (event_id,)).fetchone()[0])
            return acknowledgement(sequence)
        opener = Opener([('GET', Response(frame(1) + frame(3, 'task.completed'))), ('POST', ack), ('POST', ack)])
        output = self.consume(opener)
        self.assertEqual(3, self.inbox.cursor)
        self.assertEqual(2, len(output.splitlines()))
        self.assertTrue(opener.requests[0].full_url.endswith('/api/v2/tasks/' + TASK + '/events?preview=false&consumer=food'))
        self.assertTrue(opener.requests[1].full_url.endswith('/consumers/food/ack'))

    def test_lost_ack_response_replays_and_reacknowledges_without_reapplying_business(self):
        def lost(_):
            raise urllib.error.URLError('ACK response lost')
        content = frame(1) + frame(3, 'task.completed')
        opener = Opener([('GET', Response(content)), ('POST', lost), ('GET', Response(content)),
                         ('POST', acknowledgement(1)), ('POST', acknowledgement(3))])
        output = self.consume(opener)
        self.assertEqual(2, self.inbox.db.execute('SELECT COUNT(*) FROM events').fetchone()[0])
        self.assertEqual(2, len(output.splitlines()))
        self.assertEqual(TASK + ':1', opener.requests[2].get_header('Last-event-id'))
        self.assertEqual([TASK + ':1', TASK + ':1', TASK + ':3'],
                         [json.loads(request.data)['event_id'] for request in opener.requests if request.get_method() == 'POST'])

    def test_failed_business_transaction_never_acknowledges_or_advances_cursor(self):
        self.inbox.db.execute("CREATE TRIGGER fail_business BEFORE INSERT ON events BEGIN SELECT RAISE(ABORT,'fixture business failure'); END")
        opener = Opener([('GET', Response(frame(1)))])
        with self.assertRaisesRegex(RuntimeError, 'Business transaction failed'):
            self.consume(opener)
        self.assertEqual(0, self.inbox.cursor)
        self.assertEqual(0, self.inbox.db.execute('SELECT COUNT(*) FROM events').fetchone()[0])
        self.assertEqual(['GET'], [request.get_method() for request in opener.requests])

    def test_incomplete_event_is_not_committed_or_acknowledged(self):
        incomplete = frame(1).removesuffix('\n\n')
        opener = Opener([('GET', Response(incomplete)), ('GET', Response(frame(1) + frame(3, 'task.completed'))),
                         ('POST', acknowledgement(1)), ('POST', acknowledgement(3))])
        self.consume(opener)
        self.assertIsNone(opener.requests[1].get_header('Last-event-id'))
        self.assertEqual(2, self.inbox.db.execute('SELECT COUNT(*) FROM events').fetchone()[0])

    def test_legacy_cursor_mode_keeps_no_ack_endpoint_and_v1_paths(self):
        self.args.protocol = '1'; self.args.consumer = None; self.args.last_event_id = TASK + ':1'
        opener = Opener([('GET', Response(frame(1) + frame(3, 'task.completed')))])
        output = self.consume(opener, inbox=False)
        self.assertEqual(1, len(output.splitlines()))
        self.assertIn('/api/v1/tasks/', opener.requests[0].full_url)
        self.assertNotIn('consumer=', opener.requests[0].full_url)

    def test_inbox_is_bound_to_one_consumer_and_reopen_restores_committed_cursor(self):
        self.inbox.apply(3, TASK + ':3', 'task.completed', {'task_id': TASK})
        reopened = client.EventInbox(self.path, self.binding)
        try:
            self.assertEqual(3, reopened.cursor)
            self.assertFalse(reopened.apply(3, TASK + ':3', 'task.completed', {'task_id': TASK}))
        finally:
            reopened.close()
        with self.assertRaisesRegex(RuntimeError, 'another endpoint'):
            client.EventInbox(self.path, {**self.binding, 'consumer': 'other'})

    def test_missing_local_state_cannot_be_replaced_by_transport_cursor(self):
        self.args.last_event_id = TASK + ':3'
        opener = Opener([], checkpoint=3)
        with self.assertRaisesRegex(RuntimeError, 'Server ACK is ahead'):
            self.consume(opener)
        self.assertEqual([], opener.requests)
        self.assertEqual(1, len(opener.checkpoint_requests))

    def test_terminal_ack_lost_before_or_after_server_commit(self):
        for committed in [False, True]:
            with self.subTest(committed=committed):
                def lost(_):
                    raise urllib.error.URLError('terminal ACK response lost')
                terminal = frame(3, 'task.completed')
                resumed = ('event: task.snapshot\ndata: ' + json.dumps({'task': {'id': TASK, 'status': 'COMPLETED'}}) + '\n\n') if committed else terminal
                steps = [('GET', Response(terminal)), ('POST', lost), ('GET', Response(resumed))]
                if not committed:
                    steps.append(('POST', acknowledgement(3)))
                opener = Opener(steps)
                self.consume(opener)
                self.assertEqual(1, self.inbox.db.execute('SELECT COUNT(*) FROM events').fetchone()[0])
                self.assertEqual(3, self.inbox.cursor)

    def test_v3_durable_baseline_is_processed_before_parent_completion(self):
        self.args.protocol = '3'
        def parent_frame(number, event, status):
            value = {'protocol_version': '3', 'event_id': TASK + ':' + str(number), 'task_id': TASK,
                     'sequence': str(number), 'type': event, 'data': {'status': status}}
            return f'id: {TASK}:{number}\nevent: {event}\ndata: ' + json.dumps(value) + '\n\n'
        baseline = parent_frame(1, 'task.snapshot', 'RUNNING')
        complete = parent_frame(2, 'task.completed', 'COMPLETED')
        opener = Opener([('GET', Response(baseline + complete)), ('POST', acknowledgement(1)), ('POST', acknowledgement(2))])
        output = self.consume(opener)
        self.assertEqual(2, len(output.splitlines()))
        self.assertEqual(2, self.inbox.cursor)
        self.assertIn('/api/v3/tasks/', opener.requests[0].full_url)
        self.assertIn('/api/v3/tasks/', opener.requests[1].full_url)

    def test_v3_envelope_mismatch_never_reaches_the_business_transaction(self):
        self.args.protocol = '3'
        for changed in [{'event_id': TASK + ':2'}, {'sequence': '2'}, {'type': 'task.completed'},
                        {'task_id': 'foreign'}, {'protocol_version': '2'}, {'data': None}]:
            with self.subTest(changed=changed):
                value = {'protocol_version': '3', 'event_id': TASK + ':1', 'task_id': TASK,
                         'sequence': '1', 'type': 'task.running', 'data': {'status': 'RUNNING'}, **changed}
                raw = f'id: {TASK}:1\nevent: task.running\ndata: ' + json.dumps(value) + '\n\n'
                opener = Opener([('GET', Response(raw))])
                with self.assertRaises(RuntimeError):
                    self.consume(opener)
                self.assertEqual(0, self.inbox.cursor)
                self.assertEqual(['GET'], [request.get_method() for request in opener.requests])

    def test_v3_preview_is_rejected_before_network_access(self):
        self.args.protocol = '3'; self.args.preview = True
        with self.assertRaisesRegex(RuntimeError, 'progress only'):
            self.consume(Opener([]))


if __name__ == '__main__':
    unittest.main()
