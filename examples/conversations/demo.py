#!/usr/bin/env python3
"""Backend-only conversation example. Does not provision credentials or enable server features."""
import argparse
import json
import os
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--origin', required=True)
    parser.add_argument('--tenant', required=True)
    parser.add_argument('--subject', required=True)
    parser.add_argument('--capability', default='chat')
    parser.add_argument('--version', default='1')
    parser.add_argument('--conversation')
    parser.add_argument('--request-key', default=str(uuid.uuid4()))
    parser.add_argument('--allow-insecure-loopback', action='store_true')
    parser.add_argument('text', nargs='+')
    args = parser.parse_args()
    origin = urllib.parse.urlsplit(args.origin)
    if origin.username or origin.password or origin.query or origin.fragment or origin.path not in ('', '/'):
        parser.error('origin must contain only scheme and host')
    if origin.scheme != 'https' and not (args.allow_insecure_loopback and origin.scheme == 'http' and origin.hostname in ('127.0.0.1', 'localhost', '::1')):
        parser.error('HTTPS is required except explicit loopback development')
    key = os.environ.get('STREAM_AGENT_API_KEY')
    if not key:
        parser.error('set STREAM_AGENT_API_KEY in the backend environment')
    http = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())

    def request(path, body=None, idem=None):
        headers = {'X-API-Key': key, 'X-Agent-Tenant': args.tenant, 'X-Agent-Subject': args.subject, 'Accept': 'application/json'}
        if idem:
            headers['Idempotency-Key'] = idem
        data = None if body is None else json.dumps(body).encode()
        if data is not None:
            headers['Content-Type'] = 'application/json'
        with http.open(urllib.request.Request(args.origin.rstrip('/') + path, data=data, headers=headers), timeout=15) as response:
            raw = response.read(1048577)
            if len(raw) > 1048576:
                raise ValueError('response byte limit exceeded')
            return json.loads(raw)

    conversation = args.conversation or request('/api/v1/conversations', {'capability_id': args.capability, 'capability_version': args.version}, args.request_key)['id']
    print(json.dumps({'conversation_id': conversation, 'request_key': args.request_key}), flush=True)
    for number, text in enumerate(args.text):
        turn = request('/api/v1/conversations/' + conversation + '/turns', {'text': text}, args.request_key + '.turn.' + str(number))
        path = '/api/v1/conversations/' + conversation + '/turns/' + turn['turn_id']
        until = time.monotonic() + 310
        while True:
            result = request(path)
            if result['status'] not in ('CREATED', 'RUNNING'):
                print(json.dumps(result, ensure_ascii=False), flush=True)
                break
            if time.monotonic() >= until:
                raise TimeoutError('turn observation timed out; query the same turn instead of creating another')
            time.sleep(1)


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, request, response, code, message, headers, target):
        return None


if __name__ == '__main__':
    try:
        main()
    except urllib.error.HTTPError as error:
        raise SystemExit('application HTTP error: ' + str(error.code))
