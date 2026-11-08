#!/usr/bin/env python3
"""Read an existing task through scoped SSE. Never creates work or treats previews as validated results."""
import argparse
import json
import sys
import time
import urllib.error
import urllib.request
import triage


def frames(response, deadline):
    event, cursor, data, size = 'message', None, [], 0
    while time.monotonic() < deadline:
        raw=response.readline(131073)
        if not raw:return
        if len(raw)>131072:raise ValueError('SSE line budget exceeded')
        line=raw.decode('utf-8').rstrip('\r\n')
        if not line:
            if data:yield event,cursor,json.loads('\n'.join(data))
            event,cursor,data,size='message',None,[],0
            continue
        if line.startswith(':'):continue
        field,_,value=line.partition(':');value=value.removeprefix(' ')
        size+=len(raw)
        if size>131072:raise ValueError('SSE frame budget exceeded')
        if field=='event':event=value
        elif field=='id':cursor=value
        elif field=='data':data.append(value)


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--env-file',default='data/repo-triage/adapter-env.json')
    parser.add_argument('--task',required=True)
    parser.add_argument('--protocol',type=int,choices=(1,2),default=1)
    parser.add_argument('--timeout',type=int,default=180)
    args=parser.parse_args()
    if not triage.re.fullmatch(r'[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}',args.task) or args.timeout<1:raise ValueError('Invalid task or timeout')
    triage.load_environment(args.env_file);api=triage.api_from_env();deadline=time.monotonic()+args.timeout;cursor=None
    while time.monotonic()<deadline:
        headers={**api.headers,'Accept':'text/event-stream'}
        if cursor:headers['Last-Event-ID']=cursor
        request=urllib.request.Request(api.origin+'/api/v'+str(args.protocol)+'/tasks/'+args.task+'/events?preview=true',headers=headers)
        try:
            with api.opener.open(request,timeout=min(20,max(1,deadline-time.monotonic()))) as response:
                for event,event_id,value in frames(response,deadline):
                    if event_id and not triage.re.fullmatch(triage.re.escape(args.task)+r':[1-9][0-9]*',event_id):raise ValueError('Foreign SSE event cursor')
                    if event=='stream.error':raise ValueError('SSE rejected; inspect stream error and retry original subscription')
                    print(triage.encoded({'event':event,'id':event_id,'data':value}),flush=True)
                    if event_id:cursor=event_id
                    if event in ('task.completed','task.failed','task.cancelled','task.expired') or event=='task.snapshot' and value.get('status') in ('COMPLETED','FAILED','CANCELLED','EXPIRED'):return 0
        except urllib.error.HTTPError as error:
            raise ValueError(f'SSE HTTP {error.code}; verify scope/credential before reconnecting') from None
        except (urllib.error.URLError,TimeoutError):
            pass
        time.sleep(min(1,max(0,deadline-time.monotonic())))
    raise ValueError('Subscription timeout; existing task continues and may be subscribed again')


if __name__=='__main__':
    try:sys.exit(main())
    except (OSError,ValueError,RuntimeError) as error:print(str(error),file=sys.stderr);sys.exit(1)
