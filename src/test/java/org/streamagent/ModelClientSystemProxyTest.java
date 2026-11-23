package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.resolver.AbstractAddressResolver;
import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Promise;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.admin.ExecutionCatalog;
import org.streamagent.domain.execution.ExecutionCancellation;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.model.Models;
import org.streamagent.domain.routing.*;
import org.streamagent.domain.security.*;
import org.streamagent.gateway.admin.AgentAssistant;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.worker.engine.RunModelProxy;
import org.streamagent.worker.model.CompatibleModels;

import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.HttpResources;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.server.HttpServer;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Real client requests, with DNS and all fixture sockets confined to loopback. */
@Isolated("JVM proxy properties and Reactor's default resolver are process-wide")
class ModelClientSystemProxyTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration WAIT = Duration.ofSeconds(5);
    private static final String TARGET = "model-system-proxy.invalid";
    private static final String STREAM =
            "data: {\"choices\":[{\"delta\":{\"content\":\"proxied\"},\"finish_reason\":null}]}\n\n"
                    + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                    + "data: [DONE]\n\n";

    // Public, disposable test-only certificate/key for the reserved .invalid hostname.
    private static final String CERTIFICATE =
            """
            -----BEGIN CERTIFICATE-----
            MIIC9jCCAd6gAwIBAgIJAJoux6K2VBMKMA0GCSqGSIb3DQEBCwUAMCUxIzAhBgNV
            BAMMGm1vZGVsLXN5c3RlbS1wcm94eS5pbnZhbGlkMB4XDTI2MTEyMzAyNDA0MFoX
            DTQ2MTExODAyNDA0MFowJTEjMCEGA1UEAwwabW9kZWwtc3lzdGVtLXByb3h5Lmlu
            dmFsaWQwggEiMA0GCSqGSIb3DQEBAQUAA4IBDwAwggEKAoIBAQDSgjnvJKa5otK5
            8El4oF4NDyvgIKwddaQ4CwGWFX4mIpbqgEYuP83vCvcnYhe0ZdYk5Lxu+a4HOPc/
            2BIUQy4xGY2xq18Xx1e2/fOrz6GojR1nu36Ln75VgGNXj2S7s1wXw9tK7bQdAVew
            yFP1Be4Ra6GCAbNHwlebFy+OBhJhLOlEGwpSUO40/FDq8ji/jd5Ien5QRMvQkAQg
            fXwx3vwSUHGfN6/maLTbCO8agjv0br4Zm/PIDETp8TsoJLVMQOVSU1DjXdCq+meY
            vRv/LJ9rsedL+5bCJV3TduwnsekJXHhtU1ZbB9iC0ad+h2rh0QeK3XFo3VI+Hybv
            P0E795uLAgMBAAGjKTAnMCUGA1UdEQQeMByCGm1vZGVsLXN5c3RlbS1wcm94eS5p
            bnZhbGlkMA0GCSqGSIb3DQEBCwUAA4IBAQAD/t6PNwMpqSTSY8vd83cS1U3sekRH
            bnkypiKYVY12PTKdRbPOMzTwHG3E39dorhh0ieJIWxXpHZV9C/jJtuLJM7AVApQr
            fFAOC/uqRdtGo6uRwIm2UmdK3LskCmNXvFftKFJBJEsel2TLyQ9zsd6qmO8qOfts
            ZWwsgQcENaggm7IKQ2wpDyuITJGL/oDZKJNXMqbqWBMPUKuKGgH3jjoxkyMGg1S3
            WgfLN2c7UbE6ffl4tmSxdr8XtJSSQNtWk5hTeV+7QrIKcVecPuYqrAF9UN+dAnPR
            uOG5zgT/DC+sxco5Won8vUIZDrhVF/zeQCZR+CjWkUIM53DqPzxsHbE8
            -----END CERTIFICATE-----
            """;
    private static final String PRIVATE_KEY =
            """
            -----BEGIN PRIVATE KEY-----
            MIIEvgIBADANBgkqhkiG9w0BAQEFAASCBKgwggSkAgEAAoIBAQDSgjnvJKa5otK5
            8El4oF4NDyvgIKwddaQ4CwGWFX4mIpbqgEYuP83vCvcnYhe0ZdYk5Lxu+a4HOPc/
            2BIUQy4xGY2xq18Xx1e2/fOrz6GojR1nu36Ln75VgGNXj2S7s1wXw9tK7bQdAVew
            yFP1Be4Ra6GCAbNHwlebFy+OBhJhLOlEGwpSUO40/FDq8ji/jd5Ien5QRMvQkAQg
            fXwx3vwSUHGfN6/maLTbCO8agjv0br4Zm/PIDETp8TsoJLVMQOVSU1DjXdCq+meY
            vRv/LJ9rsedL+5bCJV3TduwnsekJXHhtU1ZbB9iC0ad+h2rh0QeK3XFo3VI+Hybv
            P0E795uLAgMBAAECggEBAJRhjNqfWBITzjuYPwGS8Jh98Cxce1WMncOPJoAXCENz
            MDN9VXq2KL9tWEdfYlwbSDXbMWN8BQo8QjOzZxL3Q7ECVRk+NZo6Pf7TxJV/lnCL
            f4Wl6I4cfHoiNGP8xEF2LNznhkSrhsDHOHt4yY01r9iBqGdOMYPMXhoI3tFaQExT
            prThUc4Gr9WzF9CYny7czzWDSkayVay9TFz3Bgpra7YCbuMhstrNPomBb8NMK6Bv
            IUqHjfPss8jQ1vrvLfGlj9q4isYHnVlBovCqXFuWmjfkqaEowa4SYrDwpm6XIoGi
            BL8Pgqga55G9gOK1H0uxaMt0qh/VrCFjAwDwoIaHyJECgYEA+evJvcOy4AEAon0C
            YD4CGjdy+aJ3hULts37ooa9FnA0cbZcedjPA5a5l9bsWLREV9KYFG8YAcpPSX2P4
            YkNrqcqXjvr/9fZI2nLtQ0oxooYo4YFXFUrGXrtFfkdM3ILBxBa64jQiQ5KTulNF
            kO/TeWiKUyuJxYuNAU+KqO1tqsMCgYEA16EGXZcni+SN0cEOCGDZjf/p68ymNb0/
            qoh7GHhACq+7e9oIT+aaZBC2RkKWwITpYKo4bT52x041g6Bck6sp9QseuAYLwzzC
            dq93ePUSGRLUE6yxZvd6kV9AszxF/K2BGujcxg+Ot5CrPTIj18eMSm0QOe3FPmub
            ufh2uXv2b5kCgYEApiTKCQ2AbMo90cepPLH8U9Fo7evD6SOFQj6sCFCsxgExVOmR
            pqLhKc+2mJW3OF6TagC0hLIsuf7ra97Z0PlhKY81Eihq4OjJpe+hK4q3VIQ7yS5i
            5hS/q1pz6G8d+bozdlhmBNsDrEhVTRjutlu5Co0k6AWZoWoUYzqtw3+T2GECgYAV
            oTNwQ+9VmxGWztTHhl+MXPVsD9VEYr12L8aZR8a0y7f0zoQy76DhFMQT/C3/FdYL
            Okf6vV9Q0smPcJCYx3yn9fuY3hJj/T5MhYFogrzUAw1/A72v5HdJCdMFp7Aljon6
            1wz+WSUpyLtEojjyNjQeax5LkUxN3KF8YC4YoRSxUQKBgH+pi/vzu05pOkMCZnow
            q3nJ6JYNfhbUd+VACPEMIfeEBV4c8qMUPkt/brcRchirG8M7uGz5CdX68kYEJKNh
            8aMCFoGYYyQQB2B0QSLuPMYRbdxycxLCqC62cJ4hEWBckdMI3RRx8NpkRiCfhXig
            mwi0NIqRtH81Ns/4WuxrjBft
            -----END PRIVATE KEY-----
            """;

    private static InputStream pem(String value) {
        return new ByteArrayInputStream(value.getBytes(StandardCharsets.US_ASCII));
    }

    private static SslContext fixtureClientTls() {
        try {
            return SslContextBuilder.forClient().trustManager(pem(CERTIFICATE)).build();
        } catch (javax.net.ssl.SSLException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private enum ClientPath {
        RUN_PROXY,
        CHAT_TRANSPORT,
        MEDIA,
        ASSISTANT,
        ADVISOR
    }

    private ProxyProperties properties;
    private AtomicReference<AddressResolverGroup<?>> resolverSlot;
    private AddressResolverGroup<?> originalResolver;
    private final AtomicInteger deniedResolutions = new AtomicInteger();
    private final AddressResolverGroup<InetSocketAddress> loopbackResolver =
            new AddressResolverGroup<>() {
                @Override
                protected AddressResolver<InetSocketAddress> newResolver(EventExecutor executor) {
                    return new AbstractAddressResolver<>(executor, InetSocketAddress.class) {
                        @Override
                        protected boolean doIsResolved(InetSocketAddress address) {
                            return !address.isUnresolved()
                                    && address.getAddress().isLoopbackAddress();
                        }

                        @Override
                        protected void doResolve(
                                InetSocketAddress address, Promise<InetSocketAddress> promise) {
                            String host = address.getHostString();
                            if (host.equals("localhost") || host.equals("127.0.0.1")) {
                                try {
                                    promise.setSuccess(
                                            new InetSocketAddress(
                                                    InetAddress.getByAddress(
                                                            new byte[] {127, 0, 0, 1}),
                                                    address.getPort()));
                                } catch (UnknownHostException impossible) {
                                    promise.setFailure(impossible);
                                }
                            } else {
                                deniedResolutions.incrementAndGet();
                                promise.setFailure(
                                        new UnknownHostException(
                                                "offline test refuses resolution: " + host));
                            }
                        }

                        @Override
                        protected void doResolveAll(
                                InetSocketAddress address,
                                Promise<List<InetSocketAddress>> promise) {
                            Promise<InetSocketAddress> one = executor.newPromise();
                            doResolve(address, one);
                            if (one.isSuccess()) promise.setSuccess(List.of(one.getNow()));
                            else promise.setFailure(one.cause());
                        }
                    };
                }
            };

    @BeforeEach
    @SuppressWarnings("unchecked")
    void isolateJvmSettingsAndPreventExternalDns() {
        properties = new ProxyProperties();
        // Replace only the default resolver: explicit production proxy configuration still uses
        // Reactor's unresolved CONNECT target. Old code reaches this guard and fails without DNS.
        resolverSlot =
                (AtomicReference<AddressResolverGroup<?>>)
                        ReflectionTestUtils.getField(HttpResources.get(), "defaultResolver");
        originalResolver = resolverSlot.getAndSet(loopbackResolver);
    }

    @AfterEach
    void restoreJvmSettingsAndResolver() {
        try {
            if (resolverSlot != null) resolverSlot.set(originalResolver);
            loopbackResolver.close();
        } finally {
            if (properties != null) properties.close();
        }
    }

    @ParameterizedTest
    @EnumSource(ClientPath.class)
    void allFiveProductionPathsUseHttpSystemProxyForExternalHost(ClientPath path) throws Exception {
        try (var origin = new Origin(path == ClientPath.RUN_PROXY);
                var proxy = new ConnectProxy(origin.server.port(), origin.targetPort)) {
            useHttpProxy(proxy);
            origin.path = path;
            invoke(path, origin.scheme + "://" + TARGET + "/v1");
            assertFalse(proxy.authorities.isEmpty());
            assertTrue(
                    proxy.authorities.stream()
                            .allMatch((TARGET + ":" + origin.targetPort)::equals));
            assertEquals(path == ClientPath.MEDIA ? 2 : 1, origin.hits.get());
            assertTrue(proxy.failures.isEmpty(), proxy.failures.toString());
            assertEquals(0, deniedResolutions.get(), "CONNECT must not resolve its target locally");
        }
    }

    @ParameterizedTest
    @MethodSource("bypassCases")
    void nonProxyHostsBypassesProxyForEveryProductionPath(ClientPath path, String host)
            throws Exception {
        try (var origin = new Origin();
                var proxy = new ConnectProxy(origin.server.port())) {
            useHttpProxy(proxy);
            System.setProperty("http.nonProxyHosts", "127.0.0.1|localhost");
            origin.path = path;
            invoke(path, "http://" + host + ":" + origin.server.port() + "/v1");
            assertEquals(path == ClientPath.MEDIA ? 2 : 1, origin.hits.get());
            assertTrue(proxy.authorities.isEmpty(), "nonProxyHosts must bypass CONNECT");
            assertTrue(proxy.failures.isEmpty(), proxy.failures.toString());
            assertEquals(0, deniedResolutions.get());
        }
    }

    private static java.util.stream.Stream<Arguments> bypassCases() {
        return Arrays.stream(ClientPath.values())
                .flatMap(
                        path ->
                                java.util.stream.Stream.of("127.0.0.1", "localhost")
                                        .map(host -> Arguments.of(path, host)));
    }

    @ParameterizedTest
    @EnumSource(ClientPath.class)
    void httpsSystemProxyTakesPrecedenceOverHttpProxy(ClientPath path) throws Exception {
        // Reactor selects https.proxyHost before http.proxyHost, even for an HTTP URI.
        // All paths use loopback; RunModelProxy also verifies TLS with the fixture certificate.
        try (var origin = new Origin(path == ClientPath.RUN_PROXY);
                var httpProxy = new ConnectProxy(origin.server.port(), origin.targetPort);
                var httpsProxy = new ConnectProxy(origin.server.port(), origin.targetPort)) {
            useHttpProxy(httpProxy);
            System.setProperty("https.proxyHost", "127.0.0.1");
            System.setProperty("https.proxyPort", Integer.toString(httpsProxy.port()));
            origin.path = path;
            invoke(path, origin.scheme + "://" + TARGET + "/v1");
            assertTrue(httpProxy.authorities.isEmpty());
            assertFalse(httpsProxy.authorities.isEmpty());
            assertTrue(
                    httpsProxy.authorities.stream()
                            .allMatch((TARGET + ":" + origin.targetPort)::equals));
            assertEquals(path == ClientPath.MEDIA ? 2 : 1, origin.hits.get());
            assertTrue(httpsProxy.failures.isEmpty(), httpsProxy.failures.toString());
            assertEquals(0, deniedResolutions.get());
        }
    }

    @Test
    void runProxyRefusesRedirectWithoutSendingCredentialsToRedirectTarget() throws Exception {
        var targetHits = new AtomicInteger();
        var redirectTarget =
                HttpServer.create()
                        .host("127.0.0.1")
                        .port(0)
                        .handle(
                                (request, response) -> {
                                    targetHits.incrementAndGet();
                                    return response.sendString(Mono.just("must not be reached"));
                                })
                        .bindNow(WAIT);
        try (var origin = new Origin(true);
                var proxy = new ConnectProxy(origin.server.port(), origin.targetPort)) {
            useHttpProxy(proxy);
            origin.redirect = "http://127.0.0.1:" + redirectTarget.port() + "/stolen";
            assertEquals(302, runProxy("https://" + TARGET + "/v1").status());
            assertEquals(1, origin.hits.get());
            assertEquals(List.of(TARGET + ":443"), proxy.authorities);
            assertEquals(0, targetHits.get());
            assertEquals("Bearer fixture-key", origin.authorization.get());
            assertEquals(0, deniedResolutions.get());
        } finally {
            redirectTarget.disposeNow(WAIT);
        }
    }

    @Test
    void offlineGuardRejectsMissingProxyWithoutDnsOrOriginTraffic() throws Exception {
        try (var origin = new Origin()) {
            var models = new CompatibleModels(settings("http://" + TARGET + "/v1"), JSON);
            assertThrows(
                    RuntimeException.class,
                    () ->
                            models.chat(List.of(new Models.Message("user", "hello")))
                                    .collectList()
                                    .block(WAIT));
            assertTrue(deniedResolutions.get() > 0);
            assertEquals(0, origin.hits.get());
        }
    }

    private static void useHttpProxy(ConnectProxy proxy) {
        System.setProperty("http.proxyHost", "127.0.0.1");
        System.setProperty("http.proxyPort", Integer.toString(proxy.port()));
        System.setProperty("http.nonProxyHosts", "");
    }

    private static ModelSettings settings(String base) {
        var settings = new ModelSettings();
        settings.setMode("compatible");
        settings.setBaseUrl(base);
        settings.setChatModel("test-model");
        settings.setApiKey("fixture-key");
        settings.setAsrModel("fixture-asr");
        settings.setTtsEnabled(true);
        settings.setTtsModel("fixture-tts");
        return settings;
    }

    private static AgentConfiguration.Configuration config() {
        return new AgentConfiguration.Configuration(
                "default",
                1,
                "Fixture",
                "Read only",
                true,
                16000,
                2,
                4,
                8000,
                1000,
                16000,
                List.of(),
                3,
                1,
                0);
    }

    private static void invoke(ClientPath path, String base) throws Exception {
        switch (path) {
            case RUN_PROXY -> {
                var result = runProxy(base);
                assertEquals(200, result.status());
                assertTrue(result.body().contains("proxied"));
            }
            case CHAT_TRANSPORT ->
                    assertEquals(
                            List.of("proxied"),
                            new CompatibleModels(settings(base), JSON)
                                    .chat(List.of(new Models.Message("user", "hello")))
                                    .collectList()
                                    .block(WAIT));
            case MEDIA -> {
                var models = new CompatibleModels(settings(base), JSON);
                assertEquals("transcribed", models.transcribe(new byte[] {0, 0}).block(WAIT));
                // Both media operations share the production mediaHttp client.
                assertArrayEquals(
                        new byte[] {1, 2},
                        models.synthesize("hello").collectList().block(WAIT).getFirst());
            }
            case ASSISTANT -> {
                var assistant = new AgentAssistant(settings(base), JSON, true);
                assertEquals(
                        "Fixture",
                        assistant
                                .suggest(new AgentAssistant.Request("Help", config()))
                                .block(WAIT)
                                .configuration()
                                .name());
            }
            case ADVISOR -> advise(base);
        }
    }

    private record ProxyResult(int status, String body) {}

    private static ProxyResult runProxy(String base) {
        try (var proxy = new RunModelProxy(JSON);
                var grant =
                        proxy.grant(
                                RunModelProxyTest.context(new ExecutionCancellation()),
                                new RunModelProxy.Target(
                                        URI.create(base + "/chat/completions"),
                                        "fixture-key",
                                        "test-model"))) {
            var raw = (HttpClient) ReflectionTestUtils.getField(proxy, "client");
            assertEquals(
                    3000,
                    raw.configuration()
                            .options()
                            .get(io.netty.channel.ChannelOption.CONNECT_TIMEOUT_MILLIS));
            if (base.startsWith("https://")) {
                // Add trust for this fixture only; retain the production client's proxy, timeout,
                // redirect policy and hostname verification.
                ReflectionTestUtils.setField(
                        proxy, "client", raw.secure(spec -> spec.sslContext(fixtureClientTls())));
            }
            // Explicit no-proxy on this test driver: only the production upstream client is tested.
            return HttpClient.create()
                    .noProxy()
                    .headers(headers -> headers.set("Authorization", "Bearer " + grant.token()))
                    .post()
                    .uri(grant.baseUrl() + "/chat/completions")
                    .send(
                            Mono.just(
                                    io.netty.buffer.Unpooled.copiedBuffer(
                                            RunModelProxyTest.BODY, StandardCharsets.UTF_8)))
                    .responseSingle(
                            (response, bytes) ->
                                    bytes.asString()
                                            .map(
                                                    body ->
                                                            new ProxyResult(
                                                                    response.status().code(),
                                                                    body)))
                    .block(WAIT);
        }
    }

    private static void advise(String base) throws Exception {
        var database = new DatabaseTasks();
        try (var fixture = new AccountConversationsTest.Fixture()) {
            String bearer = fixture.token("tenant", "alice");
            var agents = mock(AgentConfiguration.class);
            when(agents.list()).thenReturn(List.of(config()));
            var policy = mock(ConversationPreflight.class);
            when(policy.settings())
                    .thenReturn(
                            new ConversationPreflight.Settings(
                                    0,
                                    new RuleRouter.Policy(
                                            "chat",
                                            "1",
                                            List.of(),
                                            new RuleRouter.Target("default", "current")),
                                    Map.of(),
                                    new ConversationPreflight.Router(true, null, 0.8, 3)));
            var factory = new StaticListableBeanFactory();
            var advisor =
                    new RouterAdvisor(
                            new AccountTasks(fixture.f.db, fixture.security, fixture.history),
                            fixture.security,
                            agents,
                            policy,
                            settings(base),
                            factory.getBeanProvider(ExecutionCatalog.class),
                            database,
                            fixture.f.db,
                            new TransactionTemplate(
                                    new DataSourceTransactionManager(fixture.f.db.getDataSource())),
                            JSON);
            var advice =
                    advisor.advise(bearer, new RouterAdvisor.Request("start a task")).block(WAIT);
            assertEquals("NEW_TASK", advice.action());
            assertEquals("MODEL", advice.source());
            assertEquals(
                    1,
                    fixture.f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_router_call WHERE state='COMPLETED'",
                            Integer.class));
        } finally {
            database.close();
        }
    }

    private static final class Origin implements AutoCloseable {
        final AtomicInteger hits = new AtomicInteger();
        final AtomicReference<String> authorization = new AtomicReference<>();
        volatile ClientPath path;
        volatile String redirect;
        final DisposableServer server;
        final int targetPort;
        final String scheme;

        Origin() {
            this(false);
        }

        Origin(boolean tls) {
            targetPort = tls ? 443 : 80;
            scheme = tls ? "https" : "http";
            var builder = HttpServer.create();
            if (tls) {
                try {
                    var context =
                            SslContextBuilder.forServer(pem(CERTIFICATE), pem(PRIVATE_KEY)).build();
                    builder = builder.secure(spec -> spec.sslContext(context));
                } catch (javax.net.ssl.SSLException failure) {
                    throw new IllegalStateException(failure);
                }
            }
            server =
                    builder.host("127.0.0.1")
                            .port(0)
                            .handle(
                                    (request, response) ->
                                            request.receive()
                                                    .aggregate()
                                                    .asString()
                                                    .flatMap(
                                                            body -> {
                                                                hits.incrementAndGet();
                                                                authorization.set(
                                                                        request.requestHeaders()
                                                                                .get(
                                                                                        "Authorization"));
                                                                if (redirect != null)
                                                                    return response.status(302)
                                                                            .header(
                                                                                    "Location",
                                                                                    redirect)
                                                                            .send()
                                                                            .then();
                                                                if (request.uri()
                                                                        .endsWith(
                                                                                "/audio/transcriptions"))
                                                                    return response.header(
                                                                                    "Content-Type",
                                                                                    "application/json")
                                                                            .sendString(
                                                                                    Mono.just(
                                                                                            "{\"text\":\"transcribed\"}"))
                                                                            .then();
                                                                if (request.uri()
                                                                        .endsWith("/audio/speech"))
                                                                    return response.header(
                                                                                    "Content-Type",
                                                                                    "application/octet-stream")
                                                                            .sendByteArray(
                                                                                    Mono.just(
                                                                                            new byte
                                                                                                    [] {
                                                                                                1, 2
                                                                                            }))
                                                                            .then();
                                                                if (path == ClientPath.RUN_PROXY
                                                                        || path
                                                                                == ClientPath
                                                                                        .CHAT_TRANSPORT)
                                                                    return response.header(
                                                                                    "Content-Type",
                                                                                    "text/event-stream")
                                                                            .sendString(
                                                                                    Mono.just(
                                                                                            STREAM))
                                                                            .then();
                                                                try {
                                                                    String content;
                                                                    if (path == ClientPath.ADVISOR)
                                                                        content =
                                                                                "{\"action\":\"NEW_TASK\",\"agentId\":\"default\",\"runId\":\"\",\"confidence\":0.95,\"question\":\"\"}";
                                                                    else {
                                                                        var form =
                                                                                JSON.valueToTree(
                                                                                        config());
                                                                        for (String key :
                                                                                List.of(
                                                                                        "revision",
                                                                                        "enabled",
                                                                                        "updatedAt",
                                                                                        "processors"))
                                                                            ((com.fasterxml.jackson
                                                                                                    .databind
                                                                                                    .node
                                                                                                    .ObjectNode)
                                                                                            form)
                                                                                    .remove(key);
                                                                        content = form.toString();
                                                                    }
                                                                    return response.header(
                                                                                    "Content-Type",
                                                                                    "application/json")
                                                                            .sendString(
                                                                                    Mono.just(
                                                                                            JSON
                                                                                                    .writeValueAsString(
                                                                                                            Map
                                                                                                                    .of(
                                                                                                                            "choices",
                                                                                                                            List
                                                                                                                                    .of(
                                                                                                                                            Map
                                                                                                                                                    .of(
                                                                                                                                                            "message",
                                                                                                                                                            Map
                                                                                                                                                                    .of(
                                                                                                                                                                            "content",
                                                                                                                                                                            content))),
                                                                                                                            "usage",
                                                                                                                            Map
                                                                                                                                    .of(
                                                                                                                                            "prompt_tokens",
                                                                                                                                            1,
                                                                                                                                            "completion_tokens",
                                                                                                                                            1)))))
                                                                            .then();
                                                                } catch (Exception failure) {
                                                                    return Mono.error(failure);
                                                                }
                                                            }))
                            .bindNow(WAIT);
        }

        public void close() {
            server.disposeNow(WAIT);
        }
    }

    /** CONNECT is acknowledged, then relayed only to the fixed numeric loopback origin. */
    private static final class ConnectProxy implements AutoCloseable {
        final ServerSocket listener;
        final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
        final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
        final List<String> authorities = new CopyOnWriteArrayList<>();
        final List<Throwable> failures = new CopyOnWriteArrayList<>();
        final AtomicBoolean closed = new AtomicBoolean();

        ConnectProxy(int originPort) throws IOException {
            this(originPort, 80);
        }

        ConnectProxy(int originPort, int targetPort) throws IOException {
            listener = new ServerSocket(0, 16, InetAddress.getByAddress(new byte[] {127, 0, 0, 1}));
            workers.submit(
                    () -> {
                        while (!closed.get()) {
                            try {
                                Socket socket = listener.accept();
                                sockets.add(socket);
                                workers.submit(() -> tunnel(socket, originPort, targetPort));
                            } catch (IOException failure) {
                                if (!closed.get()) failures.add(failure);
                            }
                        }
                    });
        }

        int port() {
            return listener.getLocalPort();
        }

        private void tunnel(Socket client, int originPort, int targetPort) {
            try {
                client.setSoTimeout(5000);
                var input = client.getInputStream();
                var header = new ByteArrayOutputStream();
                while (!header.toString(StandardCharsets.US_ASCII).endsWith("\r\n\r\n")) {
                    int next = input.read();
                    if (next < 0 || header.size() >= 8192)
                        throw new IOException("invalid CONNECT header");
                    header.write(next);
                }
                String firstLine = header.toString(StandardCharsets.US_ASCII).split("\r\n", 2)[0];
                if (!firstLine.equals("CONNECT " + TARGET + ":" + targetPort + " HTTP/1.1"))
                    throw new IOException("unexpected proxy request: " + firstLine);
                authorities.add(TARGET + ":" + targetPort);
                Socket origin =
                        new Socket(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), originPort);
                sockets.add(origin);
                client.getOutputStream()
                        .write(
                                "HTTP/1.1 200 Connection Established\r\n\r\n"
                                        .getBytes(StandardCharsets.US_ASCII));
                client.getOutputStream().flush();
                workers.submit(() -> relay(origin, client));
                relay(client, origin);
            } catch (IOException failure) {
                if (!closed.get()) failures.add(failure);
                closeSocket(client);
            }
        }

        private void relay(Socket source, Socket target) {
            try {
                source.getInputStream().transferTo(target.getOutputStream());
            } catch (IOException failure) {
                if (!closed.get() && !source.isClosed() && !target.isClosed())
                    failures.add(failure);
            } finally {
                closeSocket(source);
                closeSocket(target);
            }
        }

        private static void closeSocket(Socket socket) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }

        public void close() throws Exception {
            closed.set(true);
            listener.close();
            sockets.forEach(ConnectProxy::closeSocket);
            workers.shutdownNow();
            assertTrue(
                    workers.awaitTermination(5, TimeUnit.SECONDS),
                    "CONNECT fixture threads terminated");
        }
    }

    private static final class ProxyProperties implements AutoCloseable {
        private static final List<String> KEYS =
                List.of(
                        "http.proxyHost",
                        "http.proxyPort",
                        "http.nonProxyHosts",
                        "http.proxyUser",
                        "http.proxyPassword",
                        "https.proxyHost",
                        "https.proxyPort",
                        "https.nonProxyHosts",
                        "https.proxyUser",
                        "https.proxyPassword",
                        "socksProxyHost",
                        "socksProxyPort",
                        "socksProxyVersion",
                        "socksNonProxyHosts",
                        "java.net.socks.username",
                        "java.net.socks.password",
                        "java.net.useSystemProxies");
        final Map<String, String> saved = new LinkedHashMap<>();

        ProxyProperties() {
            for (String key : KEYS) {
                saved.put(key, System.getProperty(key));
                System.clearProperty(key);
            }
        }

        public void close() {
            saved.forEach(
                    (key, value) -> {
                        if (value == null) System.clearProperty(key);
                        else System.setProperty(key, value);
                    });
            saved.forEach(
                    (key, value) ->
                            assertEquals(value, System.getProperty(key), "restored " + key));
        }
    }
}
