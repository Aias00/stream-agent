package org.streamagent.gateway.api;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.ApiAccess;
import org.streamagent.domain.access.ApiProblem;

@Component
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
public class ApiTransport {
    private final boolean loopback;
    @Value("${agent.login.trusted-http-origins:}")
    private String trustedHttpOrigins = "";

    public ApiTransport(@Value("${agent.api.allow-insecure-loopback:false}") boolean loopback) {
        this.loopback = loopback;
    }

    /** Application keys authenticate a trusted backend; scope headers never replace that key. */
    public ApiAccess.Principal authenticate(
            ServerHttpRequest request, ApiAccess access, String scope) {
        return authenticate(request, access, scope, false);
    }

    public ApiAccess.Principal authenticateControlPlane(
            ServerHttpRequest request, ApiAccess access, String scope) {
        return authenticate(request, access, scope, true);
    }

    private ApiAccess.Principal authenticate(
            ServerHttpRequest request, ApiAccess access, String scope, boolean controlPlane) {
        require(request);
        var keys = request.getHeaders().get("X-API-Key");
        if (keys == null || keys.size() != 1 || request.getHeaders().containsKey("Authorization"))
            throw new ApiProblem(401, "INVALID_API_KEY");
        var tenants = request.getHeaders().get("X-Agent-Tenant");
        var subjects = request.getHeaders().get("X-Agent-Subject");
        if ((tenants != null || subjects != null)
                && (tenants == null
                        || subjects == null
                        || tenants.size() != 1
                        || subjects.size() != 1
                        || !identifier(tenants.getFirst())
                        || !identifier(subjects.getFirst())))
            throw new ApiProblem(400, "INVALID_BUSINESS_SCOPE");
        String tenant = tenants == null ? "" : tenants.getFirst();
        String subject = subjects == null ? "" : subjects.getFirst();
        return controlPlane
                ? access.authenticateControlPlane(keys.getFirst(), scope, tenant, subject)
                : access.authenticate(keys.getFirst(), scope, tenant, subject);
    }

    private static boolean identifier(String value) {
        return value != null && value.matches("[A-Za-z0-9][A-Za-z0-9._:@/-]{0,127}");
    }

    public void require(ServerHttpRequest request) {
        if ("https".equalsIgnoreCase(request.getURI().getScheme())) return;
        var address = request.getRemoteAddress();
        String host = request.getURI().getHost();
        if (loopback
                && address != null
                && address.getAddress() != null
                && address.getAddress().isLoopbackAddress()
                && java.util.Set.of("127.0.0.1", "localhost", "::1", "[::1]").contains(host))
            return;
        // Match the already-authorized browser login origin only for the admin console.
        // The request must arrive from the local ingress; forwarded headers are not trusted.
        if (address != null && address.getAddress() != null
                && address.getAddress().isLoopbackAddress()
                && "http".equalsIgnoreCase(request.getURI().getScheme())
                && request.getURI().getRawPath().startsWith("/api/admin/console/")
                && java.util.Arrays.stream(trustedHttpOrigins.split(","))
                    .map(String::strip).filter(value -> !value.isEmpty())
                    .anyMatch(value -> value.equals("http://" + request.getURI().getRawAuthority())))
            return;
        throw new ApiProblem(403, "HTTPS_REQUIRED");
    }
}
