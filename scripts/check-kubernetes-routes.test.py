import copy
import importlib.util
import unittest
from pathlib import Path

import yaml


spec = importlib.util.spec_from_file_location('routes', Path(__file__).with_name('check-kubernetes-routes.py'))
routes = importlib.util.module_from_spec(spec)
spec.loader.exec_module(routes)
ROOT = Path(__file__).resolve().parents[1]


def resources_in(directory):
    directory = ROOT / directory
    configuration = yaml.safe_load((directory / 'kustomization.yaml').read_text())
    documents = []
    for name in configuration.get('resources', []):
        documents.extend(item for item in yaml.safe_load_all((directory / name).read_text()) if item)
    return documents


def resource(documents, kind, name):
    return next(item for item in documents if item['kind'] == kind and item['metadata']['name'] == name)


class RoutesTest(unittest.TestCase):
    def setUp(self):
        self.documents = resources_in('deploy/kubernetes')

    def mutate(self, kind, name, change):
        documents = copy.deepcopy(self.documents)
        change(resource(documents, kind, name))
        with self.assertRaises(ValueError):
            routes.verify(documents)

    def test_current_base_and_optional_scim(self):
        routes.verify(self.documents)
        scim = resources_in('deploy/kubernetes-scim/component')
        routes.verify(self.documents + scim, scim=True)
        with self.assertRaises(ValueError):
            routes.verify(self.documents, scim=True)
        with self.assertRaises(ValueError):
            routes.verify(self.documents + scim)

    def test_alternate_hostname_and_explicit_safe_defaults(self):
        documents = copy.deepcopy(self.documents)
        listener = resource(documents, 'Gateway', 'agent-edge')['spec']['listeners'][0]
        listener['hostname'] = 'agent.other.example'
        listener['tls']['certificateRefs'][0]['namespace'] = routes.NAMESPACE
        public = resource(documents, 'HTTPRoute', 'agent-public')['spec']
        public['hostnames'] = ['agent.other.example']
        public['parentRefs'][0].update(namespace=routes.NAMESPACE, group='gateway.networking.k8s.io', kind='Gateway')
        for rule in public['rules']:
            rule['backendRefs'][0].update(group='', kind='Service', namespace=routes.NAMESPACE, weight=1)
        traffic = resource(documents, 'ClientTrafficPolicy', 'agent-edge')['spec']
        traffic['headers']['earlyRequestHeaders']['remove'] = [header.lower() for header in routes.FORWARDED_HEADERS]
        traffic['clientIPDetection']['xForwardedFor'].pop('disableXForwardedForAppend', None)
        routes.verify(documents)

    def test_route_allowlist_and_match_limits_cannot_expand(self):
        for path in ['/', '/api', '/admin', '/actuator', '/streamagent.SessionService']:
            with self.subTest(path=path):
                self.mutate('HTTPRoute', 'agent-public', lambda item: item['spec']['rules'][0]['matches'].__setitem__(
                    0, {'path': {'type': 'PathPrefix', 'value': path}}))
        for change in [lambda item: item['spec']['rules'][0].pop('matches'),
                       lambda item: item['spec']['rules'][0]['matches'].append(copy.deepcopy(item['spec']['rules'][0]['matches'][0])),
                       lambda item: item['spec']['rules'][0].update(filters=[{'type': 'URLRewrite', 'urlRewrite': {'hostname': 'internal'}}]),
                       lambda item: item['spec']['rules'][0]['matches'][0].update(method='GET')]:
            with self.subTest(change=change):
                self.mutate('HTTPRoute', 'agent-public', change)

    def test_route_parent_backend_and_streaming_timeout_are_fenced(self):
        changes = [lambda item: item['spec']['parentRefs'][0].update(namespace='other'),
                   lambda item: item['spec']['parentRefs'][0].update(sectionName='http'),
                   lambda item: item['spec'].update(hostnames=['other.example']),
                   lambda item: item['spec']['rules'][0]['backendRefs'][0].update(port=9090),
                   lambda item: item['spec']['rules'][0]['backendRefs'][0].update(name='agent-runtime'),
                   lambda item: item['spec']['rules'][0]['backendRefs'][0].update(namespace='other'),
                   lambda item: item['spec']['rules'][0]['timeouts'].update(request='300s')]
        for change in changes:
            with self.subTest(change=change):
                self.mutate('HTTPRoute', 'agent-public', change)

    def test_gateway_requires_single_https_termination_and_local_routes(self):
        changes = [lambda item: item['spec']['listeners'].append({'name': 'http', 'protocol': 'HTTP', 'port': 80}),
                   lambda item: item['spec']['listeners'][0]['tls'].update(mode='Passthrough'),
                   lambda item: item['spec']['listeners'][0]['tls']['certificateRefs'][0].update(namespace='other'),
                   lambda item: item['spec']['listeners'][0]['allowedRoutes']['namespaces'].update({'from': 'All'}),
                   lambda item: item['spec']['listeners'][0].update(hostname='*.example.com'),
                   lambda item: item['spec']['infrastructure']['parametersRef'].update(name='unmanaged')]
        for change in changes:
            with self.subTest(change=change):
                self.mutate('Gateway', 'agent-edge', change)

    def test_client_policy_rejects_forged_forwarding_and_missing_idle_limit(self):
        changes = [lambda item: item['spec']['targetRefs'][0].update(name='other'),
                   lambda item: item['spec']['timeout']['http'].update(streamIdleTimeout='0s'),
                   lambda item: item['spec']['headers']['earlyRequestHeaders']['remove'].remove('Forwarded'),
                   lambda item: item['spec']['clientIPDetection']['xForwardedFor'].update(numTrustedHops=1),
                   lambda item: item['spec']['clientIPDetection']['xForwardedFor'].update(disableXForwardedForAppend=True)]
        for change in changes:
            with self.subTest(change=change):
                self.mutate('ClientTrafficPolicy', 'agent-edge', change)

    def test_envoy_pin_redundancy_and_source_ip_preservation(self):
        changes = [lambda item: item['spec']['provider']['kubernetes']['envoyDeployment'].update(replicas=1),
                   lambda item: item['spec']['provider']['kubernetes']['envoyDeployment']['container'].update(image='envoy:latest'),
                   lambda item: item['spec']['provider']['kubernetes']['envoyService'].update(externalTrafficPolicy='Cluster')]
        for change in changes:
            with self.subTest(change=change):
                self.mutate('EnvoyProxy', 'agent-edge', change)

    def test_network_peers_must_be_namespace_and_gateway_specific_pods(self):
        def split_peers(item):
            ingress = item['spec']['ingress'][0]
            peer = ingress['from'][0]
            ingress['from'] = [{'namespaceSelector': peer['namespaceSelector']}, {'podSelector': peer['podSelector']}]
        changes = [split_peers,
                   lambda item: item['spec']['ingress'][0]['from'][0]['podSelector']['matchLabels'].pop('gateway.envoyproxy.io/owning-gateway-name'),
                   lambda item: item['spec']['ingress'][0]['ports'][0].update(port=9090)]
        for change in changes:
            with self.subTest(change=change):
                self.mutate('NetworkPolicy', 'agent-gateway-ingress', change)
        self.mutate('NetworkPolicy', 'agent-default-deny', lambda item: item['spec'].update(ingress=[{}]))
        self.mutate('NetworkPolicy', 'agent-runtime-rpc', lambda item: item['spec']['ingress'][0].pop('from'))

    def test_no_legacy_or_additive_public_entry(self):
        for kind in ['Ingress', 'GRPCRoute', 'TCPRoute', 'TLSRoute', 'GatewayClass', 'HTTPRoute', 'NetworkPolicy']:
            with self.subTest(kind=kind):
                documents = copy.deepcopy(self.documents)
                documents.append({'apiVersion': 'example/v1', 'kind': kind,
                                  'metadata': {'name': 'bypass', 'namespace': routes.NAMESPACE}, 'spec': {}})
                with self.assertRaises(ValueError):
                    routes.verify(documents)
        self.mutate('Service', 'agent-gateway', lambda item: item['spec'].update(type='NodePort'))
        self.mutate('Service', 'agent-gateway', lambda item: item['spec'].update(externalIPs=['192.0.2.1']))

    def test_forwarded_header_processing_is_only_on_gateway(self):
        self.mutate('Deployment', 'agent-gateway', lambda item: item['spec']['template']['spec']['containers'][0].update(env=[]))
        self.mutate('Deployment', 'agent-worker', lambda item: item['spec']['template']['spec']['containers'][0]['env'].append(
            {'name': 'SERVER_FORWARD_HEADERS_STRATEGY', 'value': 'framework'}))
        self.mutate('ConfigMap', 'agent-config', lambda item: item['data'].update(SERVER_FORWARD_HEADERS_STRATEGY='framework'))


if __name__ == '__main__':
    unittest.main()
