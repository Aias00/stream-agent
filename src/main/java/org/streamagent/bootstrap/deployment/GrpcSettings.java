package org.streamagent.bootstrap.deployment;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("agent.grpc")
public record GrpcSettings(
        @DefaultValue("127.0.0.1") String bindHost,
        @DefaultValue("") String target,
        @DefaultValue("") String serviceKey,
        @DefaultValue("false") boolean tlsEnabled,
        @DefaultValue("") String certificate,
        @DefaultValue("") String privateKey,
        @DefaultValue("") String trustCertificate) {
    public GrpcSettings {
        if (tlsEnabled
                && (certificate.isBlank() || privateKey.isBlank() || trustCertificate.isBlank()))
            throw new IllegalArgumentException(
                    "gRPC mTLS requires certificate, private-key and trust-certificate");
    }

    @Override
    public String toString() {
        return "GrpcSettings[bindHost="
                + bindHost
                + ",target="
                + target
                + ",serviceKey=redacted,tlsEnabled="
                + tlsEnabled
                + "]";
    }
}
