#!/usr/bin/env python3
"""Compare rendered repository workloads to the declared offline connection envelope."""
import argparse
import json
import math
import subprocess
import sys
from pathlib import Path
import yaml


def verify(plan, resources):
    def require(value):
        if not value:
            raise ValueError('manifest_outside_database_budget')

    def surge(value, replicas):
        if isinstance(value, str) and value.endswith('%'):
            return math.ceil(replicas * int(value[:-1]) / 100)
        require(type(value) is int and value >= 0)
        return value

    grants = {row['name']: row for row in plan['workloads']}
    maps = {(r.get('metadata', {}).get('namespace', 'default'), r['metadata']['name']): r
            for r in resources if r and r.get('kind') == 'ConfigMap'}
    seen = set()
    for resource in resources:
        if not resource or resource.get('kind') != 'Deployment':
            continue
        metadata = resource['metadata']
        pod = resource['spec']['template']
        if pod.get('metadata', {}).get('labels', {}).get('app') != 'stream-agent':
            continue
        role = pod['metadata']['labels']['component']
        require(role in grants and role not in seen)
        seen.add(role)
        grant = grants[role]
        replicas = resource['spec'].get('replicas', 1)
        for hpa in resources:
            if not hpa or hpa.get('kind') != 'HorizontalPodAutoscaler':
                continue
            if hpa.get('metadata', {}).get('namespace', 'default') != metadata.get('namespace', 'default'):
                continue
            target = hpa['spec']['scaleTargetRef']
            if target.get('kind') == 'Deployment' and target.get('name') == metadata['name']:
                replicas = max(replicas, hpa['spec']['maxReplicas'])
        require(type(replicas) is int and 0 <= replicas <= grant['maxReplicas'])
        container = next(c for c in pod['spec']['containers'] if c['name'] == 'agent')
        environment = {}
        for source in container.get('envFrom', []):
            require('configMapRef' in source and not source.get('prefix'))
            config = maps[(metadata.get('namespace', 'default'), source['configMapRef']['name'])]
            environment.update(config.get('data', {}))
        for entry in container.get('env', []):
            if entry['name'] == 'AGENT_DB_POOL_MAX_SIZE':
                require('value' in entry)
            if 'value' in entry:
                environment[entry['name']] = entry['value']
        pool = int(environment['AGENT_DB_POOL_MAX_SIZE'])
        require(1 <= pool <= grant['poolMax'])
        strategy = resource['spec'].get('strategy', {})
        require(strategy.get('type', 'RollingUpdate') in ['RollingUpdate', 'Recreate'])
        actual = 0 if strategy.get('type') == 'Recreate' else surge(strategy.get('rollingUpdate', {}).get('maxSurge', '25%'), replicas)
        require(actual <= surge(grant['maxSurge'], grant['maxReplicas']))
    require(seen == set(grants))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--plan', required=True)
    parser.add_argument('--manifest', required=True)
    args = parser.parse_args()
    try:
        calculator = Path(__file__).with_name('check-database-budget.mjs')
        result = subprocess.run(['node', str(calculator), '--plan', args.plan], capture_output=True)
        if result.returncode:
            raise ValueError('invalid_or_insufficient_plan')
        verify(json.loads(Path(args.plan).read_text()), list(yaml.safe_load_all(Path(args.manifest).read_text())))
        print('kubernetes_database_budget: within_declared_envelope')
        return 0
    except Exception:
        print('kubernetes_database_budget: invalid_or_outside_envelope', file=sys.stderr)
        return 1


if __name__ == '__main__':
    sys.exit(main())
