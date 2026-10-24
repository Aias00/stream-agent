import http.server
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import unittest


class CollectorTest(unittest.TestCase):
    def test_partial_failure_histograms_and_preservation(self):
        class Handler(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                if self.path == '/failed':
                    self.send_error(503)
                    return
                self.send_response(200)
                self.end_headers()
                self.wfile.write(b'agent_gateway_ready_wait_seconds_bucket{le="0.1"} 3\n'
                                 b'jvm_threads_live_threads 8\nunselected_secret 42\n')

            def log_message(self, *_):
                pass

        server = http.server.ThreadingHTTPServer(('127.0.0.1', 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            with tempfile.TemporaryDirectory() as folder:
                output = Path(folder) / 'metrics.jsonl'
                url = f'http://127.0.0.1:{server.server_port}'
                command = [sys.executable, str(Path(__file__).with_name('collect-load-metrics.py')),
                           '--target', f'gateway-0={url}', '--target', f'runtime-0={url}/failed',
                           '--output', str(output), '--duration', '1']
                subprocess.run(command, check=True, timeout=8)
                original = output.read_bytes()
                row = json.loads(original.splitlines()[0])
                self.assertEqual(row['missingTargets'], 1)
                self.assertEqual(len(row['targets'][0]['lines']), 2)
                self.assertIn('_bucket{', row['targets'][0]['lines'][0])
                self.assertEqual(row['targets'][1]['error'], 'HTTPError')
                self.assertNotIn('lines', row['targets'][1])
                self.assertEqual(os.stat(output).st_mode & 0o777, 0o600)
                repeat = subprocess.run(command, capture_output=True, timeout=8)
                self.assertNotEqual(repeat.returncode, 0)
                self.assertEqual(output.read_bytes(), original)
        finally:
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)


if __name__ == '__main__':
    unittest.main()
