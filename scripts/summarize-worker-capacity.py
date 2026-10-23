#!/usr/bin/env python3
"""Offline summary; never averages client percentile values."""
import argparse
from datetime import datetime
import json
from pathlib import Path
import re


def phase_means(samples, start, end):
    nodes = {}
    for row in samples:
        if start <= row['at'] <= end:
            for node in row['nodes']:
                if node.get('role') == 'worker' and 'metrics' in node:
                    nodes.setdefault(node['index'], []).append(node['metrics'])
    totals, resets = {}, False
    for series in nodes.values():
        reset = any(value < previous[key] for previous, current in zip(series, series[1:])
                    for key, value in current.items() if key in previous and ('_seconds_sum' in key or '_seconds_count' in key))
        if reset:
            resets = True
            continue
        first, last = series[0], series[-1]
        for key, value in last.items():
            if '_seconds_sum' not in key or key not in first:
                continue
            if key.startswith('agent_worker_phase_') and 'outcome="success"' in key:
                stage = re.search(r'stage="([a-z_]+)"', key)
                if not stage:
                    continue
                name = stage.group(1)
            elif key.startswith(('hikaricp_connections_acquire_', 'hikaricp_connections_usage_')):
                name = 'jdbc_acquire' if '_acquire_' in key else 'jdbc_usage'
            else:
                continue
            count_key = key.replace('_seconds_sum', '_seconds_count')
            if count_key not in last or count_key not in first:
                continue
            duration, count = value - first[key], last[count_key] - first[count_key]
            if duration < 0 or count < 0:
                resets = True
                continue
            sums = totals.setdefault(name, [0, 0])
            sums[0] += duration
            sums[1] += count
    return {'meansMs': {name: duration * 1000 / count for name, (duration, count) in totals.items() if count},
            'counterResetObserved': resets, 'boundary': 'counter deltas between discrete worker samples; overlapping phases are not additive'}


def pool_health(samples, start, end):
    previous, increments, pending, resets, points = {}, 0, 0, False, []
    for row in samples:
        if not start <= row['at'] <= end:
            continue
        points.append(row['at'])
        for node in row['nodes']:
            values = node.get('metrics', {})
            prior = previous.get(node['index'], {})
            for key, value in values.items():
                if key.startswith('hikaricp_connections_pending{'):
                    pending = max(pending, value)
                if key.startswith('hikaricp_connections_timeout_total{') and key in prior:
                    if value < prior[key]:
                        resets = True
                    else:
                        increments += value - prior[key]
            previous[node['index']] = values
    return {'observedTimeoutIncrements': increments, 'maximumObservedPending': pending,
            'counterResetObserved': resets, 'samples': len(points),
            'maximumSampleGapSeconds': max((b - a for a, b in zip(points, points[1:])), default=None)}


def timestamp(value):
    return datetime.fromisoformat(value.replace('Z', '+00:00')).timestamp()


def quantiles(phases):
    weighted = []
    observations = 0
    for phase in phases:
        values = phase.get('runLatencySampleMs', [])
        count = phase['latencyMs'].get('observations', len(values))
        if count < len(values) or count and not values:
            raise ValueError('missing_or_invalid_latency_sample')
        observations += count
        weighted.extend((value, count / len(values)) for value in values)
    weighted.sort()
    output = {'observations': observations, 'samples': len(weighted), 'estimated': observations != len(weighted)}
    for name, fraction in [('p95', .95), ('p99', .99)]:
        cumulative = 0
        output[name] = None
        for value, weight in weighted:
            cumulative += weight
            if cumulative >= observations * fraction:
                output[name] = value
                break
    return output


def worker_peak(samples, start, end):
    peaks, maximum = {}, 0
    for row in samples:
        if not start <= row['at'] <= end:
            continue
        total = 0
        for node in row['nodes']:
            if node.get('role') == 'worker' and 'metrics' in node:
                value = node['metrics'].get('agent_worker_active')
                if value is not None:
                    key = str(node['index'])
                    peaks[key] = max(peaks.get(key, 0), value)
                    total += value
        maximum = max(maximum, total)
    return {'perWorker': peaks, 'simultaneousSampledPeak': maximum, 'continuousMaximumProven': False}


def summarize(reports, samples):
    if not reports:
        raise ValueError('reports_required')
    names = [p['name'] for p in reports[0]['activityPhases']]
    if any([p['name'] for p in r['activityPhases']] != names for r in reports):
        raise ValueError('client_phase_sets_differ_or_incomplete')
    phases = []
    for index, name in enumerate(names):
        group = [r['activityPhases'][index] for r in reports]
        start = min(timestamp(p['startedAt']) for p in group)
        end = max(timestamp(p['commandsFinishedAt']) for p in group)
        overlap_start = max(timestamp(p['startedAt']) for p in group)
        overlap_end = min(timestamp(p['commandsFinishedAt']) for p in group)
        completed = sum(p['completed'] for p in group)
        phases.append({'name': name, 'completed': completed,
                       'clientConcurrencySum': sum(p['clientConcurrency'] for p in group),
                       'throughputPerSecond': completed / max(.001, end - start),
                       'activeWindowSeconds': end - start,
                       'allClientsOverlapSeconds': max(0, overlap_end - overlap_start),
                       'endToEndLatencyMs': quantiles(group),
                       'workerActivity': worker_peak(samples, start, end),
                       'workerPhaseTiming': phase_means(samples, start, end),
                       'poolHealth': pool_health(samples, start, end)})
    submitted = sum(r.get('submitted', 0) for r in reports)
    errors = sum(r.get('clientTaskErrors', 0) for r in reports)
    healthy = all(r.get('status') == 'passed' and r.get('unexpectedClose') == 0 and r.get('protocolErrors') == 0
                  and r.get('completed') == r.get('submitted') for r in reports)
    return {'format': 1, 'clientsPassed': healthy,
            'connections': sum(r['connections'] for r in reports),
            'submitted': submitted, 'completed': sum(r['completed'] for r in reports),
            'clientTaskErrors': errors, 'clientTaskErrorRate': errors / submitted if submitted else None,
            'phases': phases,
            'limitations': ['closed-loop finite batches within timed phases, not constant arrival rate',
                            'pool and worker peaks are discrete observations',
                            'client error rate is not a server task-state failure rate',
                            'this report does not infer a root cause or automatically approve a sustainable operating point']}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--report', action='append', required=True)
    parser.add_argument('--samples', required=True)
    parser.add_argument('--output', required=True)
    parser.add_argument('--capture-summary', help='Defaults to summary.json next to the diagnostics samples')
    args = parser.parse_args()
    reports = [json.loads(Path(p).read_text()) for p in args.report]
    with Path(args.samples).open() as source:
        samples = [json.loads(line) for line in source]
    try:
        result = summarize(reports, samples)
    except (ValueError, KeyError, TypeError):
        result = {'format': 1, 'clientsPassed': False, 'error': 'incomplete_or_incompatible_evidence',
                  'clientStatus': [{'status': r.get('status'), 'completed': r.get('completed'),
                                    'submitted': r.get('submitted'), 'clientTaskErrors': r.get('clientTaskErrors'),
                                    'incompletePhase': r.get('incompletePhase')} for r in reports]}
    capture = json.loads(Path(args.capture_summary or str(Path(args.samples).with_name('summary.json'))).read_text())
    result['diagnosticsComplete'] = capture.get('complete') is True and not capture.get('sampleErrors') and not capture.get('captureErrors')
    result['measurementIncomplete'] = any(not p['workerActivity']['perWorker'] or p['poolHealth']['samples'] < 2
                                          or p['poolHealth']['counterResetObserved'] or p['workerPhaseTiming']['counterResetObserved']
                                          for p in result.get('phases', []))
    result['diagnosticsComplete'] &= not result['measurementIncomplete']
    result['poolTimeoutObserved'] = any(p['poolHealth']['observedTimeoutIncrements'] > 0 for p in result.get('phases', []))
    with Path(args.output).open('x') as output:
        output.write(json.dumps(result, indent=2) + '\n')
    return 0 if result.get('clientsPassed') and result['diagnosticsComplete'] and not result['poolTimeoutObserved'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
