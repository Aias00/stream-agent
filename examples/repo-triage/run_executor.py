#!/usr/bin/env python3
"""Portable entry point for the centrally scheduled repository executor."""
import argparse
import json
import os
from pathlib import Path
import sys
import scheduler
import triage

def command(config,environment,database):
    path=Path(config)
    if path.stat().st_size>16384:
        raise ValueError('Executor arguments file is too large')
    arguments=json.loads(path.read_text())
    if not isinstance(arguments,list) or len(arguments)>128 or any(not isinstance(a,str) or len(a)>4096 or '\x00' in a for a in arguments):
        raise ValueError('Expected a JSON array of scheduler arguments')
    # Deployment paths and central scheduling are controlled by this entry point.
    forbidden={'--db','--env-file','--platform-managed','--once','--help','-h'}
    if any(a.split('=',1)[0] in forbidden for a in arguments):
        raise ValueError('Configure data and credentials through the executor entry point; scheduling is platform-managed')
    args=['--platform-managed','--db',database,'--env-file',environment,*arguments]
    scheduler.parse_arguments(args) # Reuse the actual CLI parser, without starting jobs or making API calls.
    return [sys.executable,str(Path(__file__).with_name('scheduler.py')),*args]

def main(argv=None):
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--config',default='/etc/repo-triage/scheduler-args.json')
    parser.add_argument('--environment',default='/run/secrets/adapter-env.json')
    parser.add_argument('--database',default='/data/inbox.sqlite')
    parser.add_argument('--check',action='store_true',help='Validate deployment files without network requests or executing jobs')
    args=parser.parse_args(argv)
    import _sdk  # Fail before claiming work if the shared capacity/backpressure SDK is absent.
    cmd=command(args.config,args.environment,args.database)
    triage.load_environment(args.environment)
    triage.api_from_env() # Validate origin and scoped application credentials locally.
    if not os.environ.get('AGENT_SCHEDULE_API_KEY'):
        raise ValueError('A schedules:execute credential is required')
    if not (os.environ.get('GH_TOKEN') or os.environ.get('GITHUB_TOKEN')):
        raise ValueError('An explicit GH_TOKEN or GITHUB_TOKEN is required; host keychains are not used')
    if args.check:
        print(json.dumps({'ok':True,'mode':'platform-managed','configuration':'valid'}))
        return 0
    os.execv(sys.executable,cmd)
    return 0

if __name__=='__main__':
    try:sys.exit(main())
    except (OSError,ValueError) as error:
        # JSON parser errors can include source input; only return a finite failure class.
        print(json.dumps({'ok':False,'error':'EXECUTOR_CONFIGURATION_INVALID','category':type(error).__name__}),file=sys.stderr)
        sys.exit(2)
