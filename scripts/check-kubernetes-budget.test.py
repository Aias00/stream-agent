import copy
import importlib.util
import json
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location('budget', Path(__file__).with_name('check-kubernetes-budget.py'))
budget = importlib.util.module_from_spec(spec)
spec.loader.exec_module(budget)


class BudgetTest(unittest.TestCase):
    def setUp(self):
        self.plan = json.loads(Path('deploy/database/budget.example.json').read_text())
        self.resources = [{'kind': 'ConfigMap', 'metadata': {'name': 'agent-config'}, 'data': {'AGENT_DB_POOL_MAX_SIZE': '12'}}]
        for role in ['gateway', 'runtime', 'worker']:
            self.resources.append({'kind': 'Deployment', 'metadata': {'name': 'agent-' + role}, 'spec': {
                'replicas': 2, 'template': {'metadata': {'labels': {'app': 'stream-agent', 'component': role}},
                'spec': {'containers': [{'name': 'agent', 'envFrom': [{'configMapRef': {'name': 'agent-config'}}]}]}}}})

    def test_current_envelope(self):
        budget.verify(self.plan, self.resources)

    def test_replica_pool_and_rollout_drift(self):
        changes = [lambda r: r[1]['spec'].update(replicas=3),
                   lambda r: r[0]['data'].update(AGENT_DB_POOL_MAX_SIZE='13'),
                   lambda r: r[1]['spec'].update(strategy={'rollingUpdate': {'maxSurge': 2}})]
        for change in changes:
            resources = copy.deepcopy(self.resources)
            change(resources)
            with self.assertRaises(ValueError):
                budget.verify(self.plan, resources)

    def test_hpa_maximum_overrides_current_replicas(self):
        self.resources.append({'kind': 'HorizontalPodAutoscaler', 'spec': {'scaleTargetRef': {'kind': 'Deployment', 'name': 'agent-gateway'}, 'maxReplicas': 3}})
        with self.assertRaises(ValueError):
            budget.verify(self.plan, self.resources)

    def test_literal_pool_override_cannot_hide_drift(self):
        self.resources[1]['spec']['template']['spec']['containers'][0]['env'] = [{'name': 'AGENT_DB_POOL_MAX_SIZE', 'value': '13'}]
        with self.assertRaises(ValueError):
            budget.verify(self.plan, self.resources)

    def test_missing_or_duplicate_roles_rejected(self):
        with self.assertRaises(ValueError):
            budget.verify(self.plan, self.resources[:-1])
        with self.assertRaises(ValueError):
            budget.verify(self.plan, self.resources + [self.resources[1]])


if __name__ == '__main__':
    unittest.main()
