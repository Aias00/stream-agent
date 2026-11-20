import json
import pathlib
import re
import sys
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))
from stream_agent import Client, Identity, StreamAgentError, TaskDeliveryTools

SHARED = json.loads((pathlib.Path(__file__).resolve().parents[2] / 'conformance' / 'v2-platform.json').read_text())


class PlatformConformanceTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def handle_case(self):
                server = self.server
                server.requests += 1
                try:
                    c = server.case
                    expected = c['request']
                    server.test.assertEqual(self.command, expected['method'])
                    server.test.assertEqual(self.path, expected['path'])
                    for name, value in expected['headers'].items():
                        server.test.assertEqual(self.headers.get(name), value, name)
                    for name in ('Idempotency-Key', 'Last-Event-ID', 'Content-Type'):
                        if name not in expected['headers']:
                            server.test.assertIsNone(self.headers.get(name), name)
                    body = self.rfile.read(int(self.headers.get('Content-Length', 0)))
                    server.test.assertEqual(json.loads(body) if body else None, expected['body'])
                    response = c['response']
                    raw = (b''.join(bytes.fromhex(x) for x in response['chunks_hex']) if 'chunks_hex' in response
                           else response['raw_body'].encode() if 'raw_body' in response
                           else json.dumps(response['body'], ensure_ascii=False).encode())
                    self.send_response(response['status'])
                    for name, value in response['headers'].items():
                        self.send_header(name, value)
                    self.send_header('Content-Length', str(len(raw)))
                    self.end_headers()
                    self.wfile.write(raw)
                except BaseException as failure:
                    server.failures.append(failure)
                    self.send_response(500)
                    self.end_headers()
            do_GET = do_POST = do_DELETE = handle_case
        cls.server = HTTPServer(('127.0.0.1', 0), Handler)
        cls.thread = threading.Thread(target=cls.server.serve_forever)
        cls.thread.start()

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()
        cls.thread.join()

    def test_shared_cases(self):
        for c in SHARED['cases']:
            with self.subTest(case=c['id']):
                self.server.case, self.server.test = c, self
                self.server.requests, self.server.failures = 0, []
                client = Client('http://127.0.0.1:%d' % self.server.server_port, SHARED['api_key'], Identity(**SHARED['identity']), allow_insecure_loopback=True, timeout=3)
                group = {'ContextResources': client.context_resources, 'V2Tasks': client.tasks, 'WorkItems': client.work_items,
                         'TaskDeliveryTools': TaskDeliveryTools(client, c.get('protocol', 2)), 'ApplicationConversations': client.conversations}[c['group']]
                operation = re.sub(r'(?<!^)(?=[A-Z])', '_', c['operation']).lower()
                failure = result = None
                try:
                    result = getattr(group, operation)(*c['args'])
                    if c['operation'] == 'events':
                        result = [dict(event=f.event, id=f.id, data=f.data) for f in result]
                except StreamAgentError as error:
                    failure = error
                self.assertEqual(self.server.failures, [])
                self.assertEqual(self.server.requests, 1 if 'request' in c else 0)
                expected = c['expect']
                if 'error' in expected or 'local_error' in expected:
                    self.assertIsNotNone(failure)
                    self.assertEqual(failure.code, expected.get('error', expected.get('local_error')))
                    for name in ('status', 'reason', 'retryable', 'retry_after_seconds'):
                        if name in expected:
                            self.assertEqual(getattr(failure, name), expected[name])
                    self.assertNotIn(SHARED['api_key'], str(failure))
                    self.assertNotIn('sensitive', str(failure))
                else:
                    self.assertIsNone(failure, str(failure))
                    self.assertEqual(result, expected.get('frames', expected.get('body')))

    def test_safe_origin_and_identity(self):
        for origin in ('https://example.com/path', 'https://user:secret@example.com', 'http://example.com', 'https://example.com#', 'https://example.com?'):
            with self.assertRaises(StreamAgentError):
                Client(origin, 'key')
        with self.assertRaises(StreamAgentError):
            Identity('tenant\nInjected: bad', 'user')
        client = Client('https://example.com', 'key')
        with self.assertRaises(StreamAgentError) as caught:
            client.conversations.get('10000000-0000-4000-8000-000000000001')
        self.assertEqual(caught.exception.code, 'INVALID_IDENTITY')


class TransportSafetyTest(unittest.TestCase):
    def serve(self, responder):
        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass
            def do_GET(self):
                self.server.calls += 1
                responder(self)
            do_POST = do_GET
        server = HTTPServer(('127.0.0.1', 0), Handler)
        server.calls = 0
        thread = threading.Thread(target=server.serve_forever)
        thread.start()
        self.addCleanup(thread.join)
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        return server, 'http://127.0.0.1:%d' % server.server_port

    def test_redirect_never_forwards_credential(self):
        def response(handler):
            handler.send_response(302)
            handler.send_header('Location', 'https://untrusted.invalid/secret')
            handler.send_header('Content-Length', '0')
            handler.end_headers()
        server, origin = self.serve(response)
        client = Client(origin, 'synthetic-key', allow_insecure_loopback=True)
        with self.assertRaises(StreamAgentError) as caught:
            client.tasks.capabilities()
        self.assertEqual(caught.exception.status, 302)
        self.assertEqual(server.calls, 1)

    def test_non_keyed_uncertain_delivery_is_sent_once(self):
        server, origin = self.serve(lambda handler: handler.connection.shutdown(2))
        client = Client(origin, 'key', allow_insecure_loopback=True)
        with self.assertRaises(StreamAgentError) as caught:
            client.delivery_tools.start('10000000-0000-4000-8000-000000000001', '20000000-0000-4000-8000-000000000002')
        self.assertEqual(caught.exception.code, 'TRANSPORT_INTERRUPTED')
        self.assertEqual(server.calls, 1)

    def test_response_is_bounded_before_decoding(self):
        def response(handler):
            handler.send_response(200)
            handler.send_header('Content-Type', 'application/json')
            raw = json.dumps({'large': 'x' * 2048}).encode()
            handler.send_header('Content-Length', str(len(raw)))
            handler.end_headers()
            handler.wfile.write(raw)
        _, origin = self.serve(response)
        client = Client(origin, 'key', allow_insecure_loopback=True, max_response_bytes=1024)
        with self.assertRaises(StreamAgentError) as caught:
            client.tasks.capabilities()
        self.assertEqual(caught.exception.code, 'RESPONSE_TOO_LARGE')

    def test_event_body_is_chunked_and_only_complete_frames_are_delivered(self):
        source = next(c for c in SHARED['cases'] if c['id'] == 'ApplicationConversations.events.None')
        def response(handler):
            handler.send_response(200)
            handler.send_header('Content-Type', 'text/event-stream')
            handler.send_header('Transfer-Encoding', 'chunked')
            handler.end_headers()
            for value in source['response']['chunks_hex']:
                chunk = bytes.fromhex(value)
                handler.wfile.write(('%x\r\n' % len(chunk)).encode() + chunk + b'\r\n')
                handler.wfile.flush()
            handler.wfile.write(b'0\r\n\r\n')
            handler.wfile.flush()
        server, origin = self.serve(response)
        client = Client(origin, 'key', Identity(**SHARED['identity']), allow_insecure_loopback=True)
        frames = [dict(event=f.event, id=f.id, data=f.data) for f in client.conversations.events(*source['args'])]
        self.assertEqual(frames, source['expect']['frames'])
        self.assertEqual(server.calls, 1)


if __name__ == '__main__':
    unittest.main()
