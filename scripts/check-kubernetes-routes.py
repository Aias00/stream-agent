#!/usr/bin/env python3
"""Check the rendered Gateway API edge against the repository's public route contract."""
import argparse
import re
import sys
from pathlib import Path

import yaml


NAMESPACE = 'stream-agent'
EXACT_PATHS = {
    '/', '/api/config', '/api/identity', '/ws', '/invite.html', '/invite.js', '/invite.css',
    '/chat-controller.js', '/client-ownership.js', '/account-storage.js',
    '/third-party-notices.txt', '/app.js', '/durable-client.js', '/pcm-worklet.js',
}
PREFIX_PATHS = {'/api/v1', '/api/v2', '/api/v3', '/api/sessions', '/api/login', '/api/tenant-admin', '/assets'}
FORWARDED_HEADERS = {'forwarded', *('x-forwarded-' + suffix for suffix in ['for', 'host', 'port', 'proto', 'prefix', 'ssl'])}
ENVOY_LABELS = {
    'app.kubernetes.io/name': 'envoy',
    'app.kubernetes.io/component': 'proxy',
    'app.kubernetes.io/managed-by': 'envoy-gateway',
    'gateway.envoyproxy.io/owning-gateway-namespace': NAMESPACE,
    'gateway.envoyproxy.io/owning-gateway-name': 'agent-edge',
}


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def expected_network_policies():
    def policy(labels, ingress=None):
        result = {'podSelector': {'matchLabels': labels}, 'policyTypes': ['Ingress']}
        if ingress is not None:
            result['ingress'] = ingress
        return result

    def rule(peer, port):
        return {'from': [peer], 'ports': [{'protocol': 'TCP', 'port': port}]}

    app = {'app': 'stream-agent'}
    gateway = {**app, 'component': 'gateway'}
    return {
        'agent-default-deny': policy(app),
        'agent-runtime-rpc': policy({**app, 'component': 'runtime'}, [rule({'podSelector': {'matchLabels': gateway}}, 9090)]),
        'agent-gateway-ingress': policy(gateway, [rule({
            'namespaceSelector': {'matchLabels': {'kubernetes.io/metadata.name': 'envoy-gateway-system'}},
            'podSelector': {'matchLabels': ENVOY_LABELS},
        }, 8080)]),
        'agent-metrics': policy(app, [rule({
            'namespaceSelector': {'matchLabels': {'kubernetes.io/metadata.name': 'monitoring'}},
        }, 8081)]),
    }


def verify(resources, scim=False):
    objects = {}
    for resource in resources:
        if resource is None:
            continue
        require(isinstance(resource, dict), 'resource_must_be_object')
        kind = resource.get('kind', '')
        require(kind not in {'Ingress', 'IngressClass', 'GatewayClass', 'List'} and
                (not kind.endswith('Route') or kind == 'HTTPRoute'), 'unexpected_edge_resource')
        metadata = resource.get('metadata', {})
        key = (kind, metadata.get('namespace', 'default'), metadata.get('name'))
        require(key not in objects, 'duplicate_resource')
        objects[key] = resource

    def one(kind, name, version=None):
        resource = objects.get((kind, NAMESPACE, name))
        require(resource is not None, 'missing_' + kind + '_' + name)
        if version:
            require(resource.get('apiVersion') == version, 'unsupported_' + kind + '_version')
        return resource

    def names(kind, expected):
        actual = {(namespace, name) for (item_kind, namespace, name) in objects if item_kind == kind}
        require(actual == {(NAMESPACE, name) for name in expected}, 'unexpected_' + kind + '_set')

    names('Gateway', {'agent-edge'})
    names('HTTPRoute', {'agent-public', 'agent-scim'} if scim else {'agent-public'})
    names('ClientTrafficPolicy', {'agent-edge'})
    names('EnvoyProxy', {'agent-edge'})
    gateway = one('Gateway', 'agent-edge', 'gateway.networking.k8s.io/v1')['spec']
    require(gateway.get('gatewayClassName') == 'stream-agent-envoy', 'unexpected_gateway_class')
    require(gateway.get('infrastructure', {}).get('parametersRef') == {
        'group': 'gateway.envoyproxy.io', 'kind': 'EnvoyProxy', 'name': 'agent-edge',
    }, 'missing_envoy_parameters')
    listeners = gateway.get('listeners', [])
    require(len(listeners) == 1, 'https_only_listener_required')
    listener = listeners[0]
    require(listener.get('name') == 'https' and listener.get('protocol') == 'HTTPS' and
            listener.get('port') == 443, 'https_only_listener_required')
    hostname = listener.get('hostname')
    require(isinstance(hostname, str) and re.fullmatch(r'[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?', hostname), 'explicit_hostname_required')
    tls = listener.get('tls', {})
    require(tls.get('mode') == 'Terminate' and len(tls.get('certificateRefs', [])) == 1, 'tls_termination_required')
    certificate = tls['certificateRefs'][0]
    require(certificate.get('name') == 'agent-ingress-tls' and certificate.get('group', '') == '' and
            certificate.get('kind', 'Secret') == 'Secret' and certificate.get('namespace', NAMESPACE) == NAMESPACE,
            'unexpected_tls_certificate')
    allowed = listener.get('allowedRoutes', {})
    require(allowed.get('namespaces') == {'from': 'Same'}, 'same_namespace_routes_required')
    require(allowed.get('kinds') == [{'group': 'gateway.networking.k8s.io', 'kind': 'HTTPRoute'}], 'http_routes_only')

    def route(name, expected):
        spec = one('HTTPRoute', name, 'gateway.networking.k8s.io/v1')['spec']
        require(set(spec) <= {'parentRefs', 'hostnames', 'rules'}, 'unexpected_route_option')
        parents = spec.get('parentRefs', [])
        require(len(parents) == 1, 'single_https_parent_required')
        parent = parents[0]
        require(set(parent) <= {'name', 'sectionName', 'group', 'kind', 'namespace'} and
                parent.get('name') == 'agent-edge' and parent.get('sectionName') == 'https' and
                parent.get('group', 'gateway.networking.k8s.io') == 'gateway.networking.k8s.io' and
                parent.get('kind', 'Gateway') == 'Gateway' and parent.get('namespace', NAMESPACE) == NAMESPACE,
                'unexpected_route_parent')
        require(spec.get('hostnames') == [hostname], 'route_hostname_mismatch')
        matches = []
        rules = spec.get('rules', [])
        require(0 < len(rules) <= 16, 'route_rules_required')
        for rule in rules:
            require(set(rule) <= {'matches', 'backendRefs', 'timeouts'}, 'route_filters_or_extensions_forbidden')
            require(rule.get('timeouts') == {'request': '0s', 'backendRequest': '0s'}, 'streaming_timeouts_required')
            backends = rule.get('backendRefs', [])
            require(len(backends) == 1, 'single_gateway_backend_required')
            backend = backends[0]
            require(set(backend) <= {'name', 'port', 'group', 'kind', 'namespace', 'weight'} and
                    backend.get('name') == 'agent-gateway' and backend.get('port') == 8080 and
                    backend.get('group', '') == '' and backend.get('kind', 'Service') == 'Service' and
                    backend.get('namespace', NAMESPACE) == NAMESPACE and backend.get('weight', 1) == 1,
                    'unexpected_route_backend')
            entries = rule.get('matches', [])
            require(0 < len(entries) <= 8, 'explicit_bounded_path_matches_required')
            for match in entries:
                require(set(match) == {'path'} and set(match['path']) == {'type', 'value'}, 'path_only_match_required')
                matches.append((match['path']['type'], match['path']['value']))
        require(len(matches) == len(expected) and set(matches) == expected, 'public_path_allowlist_mismatch')

    route('agent-public', {('Exact', path) for path in EXACT_PATHS} | {('PathPrefix', path) for path in PREFIX_PATHS})
    if scim:
        route('agent-scim', {('PathPrefix', '/api/scim/v2')})

    traffic = one('ClientTrafficPolicy', 'agent-edge', 'gateway.envoyproxy.io/v1alpha1')['spec']
    require(set(traffic) == {'targetRefs', 'timeout', 'headers', 'clientIPDetection'}, 'unexpected_client_policy_option')
    require(traffic['targetRefs'] == [{'group': 'gateway.networking.k8s.io', 'kind': 'Gateway', 'name': 'agent-edge'}], 'unexpected_client_policy_target')
    require(traffic['timeout'] == {'http': {'streamIdleTimeout': '90s'}}, 'stream_idle_timeout_required')
    headers = traffic['headers']
    require(set(headers) == {'earlyRequestHeaders'} and set(headers['earlyRequestHeaders']) == {'remove'}, 'early_header_sanitization_required')
    removed = headers['earlyRequestHeaders']['remove']
    require(isinstance(removed, list) and len(removed) == 7 and all(isinstance(header, str) for header in removed) and
            {header.lower() for header in removed} == FORWARDED_HEADERS, 'forwarded_header_sanitization_required')
    detection = traffic['clientIPDetection']
    require(set(detection) == {'xForwardedFor'}, 'untrusted_client_hops_required')
    forwarded = detection['xForwardedFor']
    require(set(forwarded) <= {'numTrustedHops', 'disableXForwardedForAppend'} and
            type(forwarded.get('numTrustedHops')) is int and forwarded['numTrustedHops'] == 0 and
            forwarded.get('disableXForwardedForAppend', False) is False, 'untrusted_client_hops_required')

    proxy = one('EnvoyProxy', 'agent-edge', 'gateway.envoyproxy.io/v1alpha1')['spec']
    provider = proxy.get('provider', {})
    require(provider.get('type') == 'Kubernetes', 'kubernetes_envoy_provider_required')
    deployment = provider.get('kubernetes', {}).get('envoyDeployment', {})
    require(deployment.get('replicas') == 2 and deployment.get('container', {}).get('image') ==
            'docker.io/envoyproxy/envoy:distroless-v1.39.6', 'pinned_redundant_envoy_required')
    service = provider.get('kubernetes', {}).get('envoyService', {})
    require(service.get('type') == 'LoadBalancer' and service.get('externalTrafficPolicy') == 'Local', 'local_envoy_load_balancer_required')

    policies = expected_network_policies()
    names('NetworkPolicy', set(policies))
    for name, expected in policies.items():
        actual = one('NetworkPolicy', name, 'networking.k8s.io/v1')['spec']
        # Both omitted ingress and an explicit empty list represent default deny.
        if name == 'agent-default-deny' and actual.get('ingress') == []:
            actual = {key: value for key, value in actual.items() if key != 'ingress'}
        require(actual == expected, 'network_policy_boundary_changed_' + name)

    gateway_service = one('Service', 'agent-gateway')['spec']
    require(gateway_service.get('selector') == {'app': 'stream-agent', 'component': 'gateway'}, 'gateway_service_selector_changed')
    require({(port.get('name'), port.get('port'), port.get('targetPort')) for port in gateway_service.get('ports', [])} ==
            {('http', 8080, 'http'), ('metrics', 8081, 'metrics')}, 'gateway_service_ports_changed')
    for (kind, _, _), resource in objects.items():
        if kind == 'Service':
            spec = resource['spec']
            require(spec.get('type', 'ClusterIP') == 'ClusterIP' and not spec.get('externalIPs') and
                    not any('nodePort' in port for port in spec.get('ports', [])), 'application_service_must_stay_internal')
        if kind == 'ConfigMap':
            require('SERVER_FORWARD_HEADERS_STRATEGY' not in resource.get('data', {}), 'forwarded_headers_must_be_gateway_local')
    for role in ['gateway', 'runtime', 'worker']:
        pod = one('Deployment', 'agent-' + role)['spec']['template']['spec']
        container = next(item for item in pod['containers'] if item['name'] == 'agent')
        values = [item for item in container.get('env', []) if item['name'] == 'SERVER_FORWARD_HEADERS_STRATEGY']
        require(values == ([{'name': 'SERVER_FORWARD_HEADERS_STRATEGY', 'value': 'framework'}] if role == 'gateway' else []),
                'forwarded_headers_must_be_gateway_local')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--manifest', required=True)
    parser.add_argument('--scim', action='store_true', help='Require the optional SCIM route')
    args = parser.parse_args()
    try:
        verify(list(yaml.safe_load_all(Path(args.manifest).read_text())), args.scim)
        print('kubernetes_routes: allowlist_tls_and_network_policy_verified')
        return 0
    except (ValueError, KeyError, TypeError, AttributeError, StopIteration, OSError, yaml.YAMLError) as error:
        reason = str(error) if isinstance(error, ValueError) else 'invalid_manifest'
        print('kubernetes_routes: rejected: ' + reason, file=sys.stderr)
        return 1


if __name__ == '__main__':
    sys.exit(main())
