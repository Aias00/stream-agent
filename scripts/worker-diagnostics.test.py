import importlib.util
from pathlib import Path
import unittest


def module(name, filename):
    spec = importlib.util.spec_from_file_location(name, Path(__file__).with_name(filename))
    result = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(result)
    return result


capture = module('capture', 'capture-worker-diagnostics.py')
summary = module('summary', 'summarize-worker-capacity.py')


class WorkerDiagnosticsTest(unittest.TestCase):
    def test_pressure_detects_new_timeout_and_does_not_treat_counter_reset_as_failure(self):
        key = 'hikaricp_connections_timeout_total{pool="main"}'
        pending = 'hikaricp_connections_pending{pool="main"}'
        self.assertEqual((True, True), capture.pressure({key: 4, pending: 2}, {key: 3}))
        self.assertEqual((False, False), capture.pressure({key: 0, pending: 0}, {key: 4}))
        self.assertEqual((False, False), capture.pressure({key: 10}, {}))

    def test_metrics_exclude_unrelated_and_histogram_buckets(self):
        text = '\n'.join(['hikaricp_connections_pending{pool="main"} 2',
                          'hikaricp_connections_acquire_seconds_bucket{le="1"} 42',
                          'agent_worker_phase_seconds_count{stage="output",outcome="success"} 3',
                          'untrusted_payload{body="secret"} 1'])
        values = capture.metrics(text)
        self.assertEqual(2, len(values))
        self.assertTrue(all('secret' not in key for key in values))

    def test_redirect_credentials_and_remote_origins_are_rejected(self):
        self.assertEqual('http://127.0.0.1:8081/actuator/prometheus', capture.local_url('http://127.0.0.1:8081/actuator/prometheus'))
        for url in ['http://user:password@localhost/', 'https://example.com/', 'http://localhost/?secret=x']:
            with self.assertRaises(ValueError):
                capture.local_url(url)

    def test_combined_latency_uses_observation_weights_instead_of_averaging_percentiles(self):
        result = summary.quantiles([{'latencyMs': {'observations': 100}, 'runLatencySampleMs': [1]},
                                    {'latencyMs': {'observations': 1}, 'runLatencySampleMs': [1000]}])
        self.assertEqual(1, result['p95'])
        self.assertTrue(result['estimated'])
        self.assertEqual(101, result['observations'])

    def test_missing_latency_evidence_cannot_produce_a_green_summary(self):
        with self.assertRaises(ValueError):
            summary.quantiles([{'latencyMs': {'observations': 5}}])

    def test_worker_peak_is_not_sum_of_peaks_from_different_times(self):
        rows = [{'at': 1, 'nodes': [{'index': 0, 'role': 'worker', 'metrics': {'agent_worker_active': 16}},
                                  {'index': 1, 'role': 'worker', 'metrics': {'agent_worker_active': 0}}]},
                {'at': 2, 'nodes': [{'index': 0, 'role': 'worker', 'metrics': {'agent_worker_active': 0}},
                                  {'index': 1, 'role': 'worker', 'metrics': {'agent_worker_active': 16}}]}]
        self.assertEqual(16, summary.worker_peak(rows, 0, 3)['simultaneousSampledPeak'])

    def test_intermediate_counter_reset_invalidates_stage_mean(self):
        key = 'agent_worker_phase_seconds_sum{stage="output",outcome="success"}'
        count = key.replace('_seconds_sum', '_seconds_count')
        rows = [{'at': i, 'nodes': [{'index': 0, 'role': 'worker', 'metrics': {key: v, count: v}}]}
                for i, v in enumerate([10, 0, 20])]
        result = summary.phase_means(rows, 0, 3)
        self.assertTrue(result['counterResetObserved'])
        self.assertEqual({}, result['meansMs'])


if __name__ == '__main__':
    unittest.main()
