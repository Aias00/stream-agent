import contextlib
import json
import threading
import unittest
from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer
import triage

class Handler(BaseHTTPRequestHandler):
    protocol_version='HTTP/1.1'
    def setup(self):
        super().setup()
        with self.server.lock:self.server.connections+=1
    def log_message(self,*args):pass
    def do_GET(self):
        if self.path=='/redirect':
            body=b'{}';self.send_response(302);self.send_header('Location','http://untrusted.example/')
        else:
            body=json.dumps({'path':self.path,'identity':self.headers.get('X-API-Key')}).encode();self.send_response(200)
        self.send_header('Content-Length',str(len(body)));self.end_headers();self.wfile.write(body)

class Tests(unittest.TestCase):
    def test_reuses_socket_without_crossing_identity_and_never_follows_redirects(self):
        server=ThreadingHTTPServer(('127.0.0.1',0),Handler);server.daemon_threads=True;server.connections=0;server.lock=threading.Lock()
        thread=threading.Thread(target=server.serve_forever,daemon=True);thread.start()
        origin='http://127.0.0.1:'+str(server.server_address[1])
        a=triage.Http(origin,{'X-API-Key':'alice'},keep_alive=True);b=triage.Http(origin,{'X-API-Key':'bob'},keep_alive=True)
        try:
            for _ in range(3):self.assertEqual('alice',a.request('GET','/one')['identity'])
            self.assertEqual(1,server.connections)
            self.assertEqual('bob',b.request('GET','/two')['identity']);self.assertEqual(2,server.connections)
            with self.assertRaises(triage.RemoteError) as error:a.request('GET','/redirect')
            self.assertEqual(302,error.exception.status)
            self.assertEqual('alice',a.request('GET','/after')['identity'])
            self.assertEqual(3,server.connections)
        finally:
            a._disconnect();b._disconnect();server.shutdown();server.server_close();thread.join(2)
    def test_threads_have_separate_connections(self):
        server=ThreadingHTTPServer(('127.0.0.1',0),Handler);server.daemon_threads=True;server.connections=0;server.lock=threading.Lock()
        thread=threading.Thread(target=server.serve_forever,daemon=True);thread.start()
        api=triage.Http('http://127.0.0.1:'+str(server.server_address[1]),{},keep_alive=True)
        errors=[]
        def run():
            try:
                for _ in range(3):self.assertEqual('/parallel',api.request('GET','/parallel')['path'])
            except BaseException as e:errors.append(e)
            finally:api._disconnect()
        workers=[threading.Thread(target=run) for _ in range(2)]
        try:
            for t in workers:t.start()
            for t in workers:t.join(3)
            self.assertFalse(errors);self.assertEqual(2,server.connections)
        finally:server.shutdown();server.server_close();thread.join(2)
