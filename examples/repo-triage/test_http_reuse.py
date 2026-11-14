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

class BrokenResponseTests(unittest.TestCase):
    def test_truncated_or_invalid_reads_reconnect_but_writes_are_not_replayed(self):
        class BrokenHandler(BaseHTTPRequestHandler):
            protocol_version='HTTP/1.1'
            def log_message(self,*args):pass
            def reply(self):
                with self.server.lock:
                    count=self.server.counts.get((self.command,self.path),0)+1
                    self.server.counts[(self.command,self.path)]=count
                body=b'{"ok":true}' if count>1 and self.path!='/permanent' else b'{"unfinished":'
                self.send_response(200);self.send_header('Content-Length',str(len(body)+(20 if self.path=='/truncated' and count==1 else 0)));self.send_header('Connection','close');self.end_headers();self.wfile.write(body);self.close_connection=True
            do_GET=reply
            do_POST=reply
        server=ThreadingHTTPServer(('127.0.0.1',0),BrokenHandler);server.daemon_threads=True;server.counts={};server.lock=threading.Lock()
        thread=threading.Thread(target=server.serve_forever,daemon=True);thread.start()
        try:
            for pooled in (False,True):
                server.counts.clear();api=triage.Http('http://127.0.0.1:'+str(server.server_address[1]),{},keep_alive=pooled)
                try:
                    self.assertEqual({'ok':True},api.request('GET','/truncated'))
                    self.assertEqual({'ok':True},api.request('GET','/json'))
                    with self.assertRaises(triage.AdapterError) as error:api.request('GET','/permanent')
                    self.assertEqual('REMOTE_INVALID_JSON',error.exception.code)
                    self.assertEqual(2,server.counts[('GET','/permanent')])
                    with self.assertRaises(triage.AdapterError):api.request('POST','/json',{})
                    self.assertEqual(1,server.counts[('POST','/json')])
                finally:api._disconnect()
        finally:server.shutdown();server.server_close();thread.join(2)
