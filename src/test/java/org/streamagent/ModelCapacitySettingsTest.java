package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.streamagent.domain.model.ExecutionSelection;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.worker.model.ModelCapacitySettings;

import java.util.LinkedHashMap;
import java.util.Map;

class ModelCapacitySettingsTest {
    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties({ModelSettings.class, ModelCapacitySettings.class})
    static class Settings {}

    private final ApplicationContextRunner runner =
            new ApplicationContextRunner().withUserConfiguration(Settings.class);

    @Test
    void defaultsPreserveCompatibilityAndShareOneBucket() {
        runner.run(
                context -> {
                    assertNull(context.getStartupFailure());
                    var settings = context.getBean(ModelCapacitySettings.class);
                    assertFalse(settings.isEnabled());
                    assertEquals(120, settings.getMaxCallSeconds());
                    assertEquals(5000, settings.getExpiryGraceMs());
                    assertEquals(java.util.Set.of("default"), settings.getBuckets().keySet());
                    var bucket = settings.getBuckets().get("default");
                    assertEquals(32, bucket.getMaxConcurrent());
                    assertEquals(0, bucket.getRequestsPerMinute());
                    assertEquals(0, bucket.getTokensPerMinute());
                    assertEquals(
                            "default", context.getBean(ModelSettings.class).getCapacityBucket());
                    assertEquals("default", new ModelSettings.Route().getCapacityBucket());
                });
    }

    @Test
    void explicitOverridesBindAndPublishedRoutesKeepTheirCapacityIdentity() {
        runner.withPropertyValues(
                        "agent.models.mode=compatible",
                        "agent.models.capacity.enabled=true",
                        "agent.models.capacity.max-call-seconds=90",
                        "agent.models.capacity.expiry-grace-ms=7000",
                        "agent.models.capacity.buckets.default.max-concurrent=3",
                        "agent.models.capacity.buckets.default.requests-per-minute=17",
                        "agent.models.capacity.buckets.default.tokens-per-minute=98765",
                        "agent.models.capacity.buckets.shared.max-concurrent=2",
                        "agent.models.capacity-bucket=shared",
                        "agent.models.routes.native.capacity-bucket=shared",
                        "agent.models.routes.native.base-url=https://provider.example/v1",
                        "agent.models.routes.native.protocol=anthropic")
                .run(
                        context -> {
                            assertNull(context.getStartupFailure());
                            var settings = context.getBean(ModelCapacitySettings.class);
                            assertTrue(settings.isEnabled());
                            assertEquals(90, settings.getMaxCallSeconds());
                            assertEquals(7000, settings.getExpiryGraceMs());
                            var limits = settings.getBuckets().get("default");
                            assertEquals(3, limits.getMaxConcurrent());
                            assertEquals(17, limits.getRequestsPerMinute());
                            assertEquals(98765, limits.getTokensPerMinute());
                            assertEquals(2, settings.getBuckets().get("shared").getMaxConcurrent());
                            assertEquals(
                                    0, settings.getBuckets().get("shared").getTokensPerMinute());
                            var models = context.getBean(ModelSettings.class);
                            var named =
                                    models.forBinding(
                                            new ExecutionSelection.ModelBinding(
                                                    "binding", 1, "Named", true, "native",
                                                    "model"));
                            assertEquals("native", named.getRouteId());
                            assertEquals("shared", named.getCapacityBucket());
                            assertEquals("anthropic", named.getProtocol());
                            var fallback =
                                    models.forBinding(
                                            new ExecutionSelection.ModelBinding(
                                                    "fallback",
                                                    1,
                                                    "Default",
                                                    true,
                                                    "default",
                                                    "model"));
                            assertEquals("default", fallback.getRouteId());
                            assertEquals("shared", fallback.getCapacityBucket());
                        });
    }

    @Test
    void gatewayRouteMetadataDoesNotNeedSecretsAndKeepsTheDefaultSelectedRoute() {
        runner.withPropertyValues(
                        "agent.models.routes.native.enabled=true",
                        "agent.models.routes.native.capacity-bucket=shared")
                .run(
                        context -> {
                            assertNull(context.getStartupFailure());
                            var settings = context.getBean(ModelSettings.class);
                            assertEquals("default", settings.getRouteId());
                            assertTrue(settings.routeNames().contains("native"));
                            assertEquals("", settings.getRoutes().get("native").getApiKey());
                            assertEquals("", settings.getRoutes().get("native").getBaseUrl());
                        });
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "agent.models.capacity.max-call-seconds=0",
                        "agent.models.capacity.max-call-seconds=3601",
                "agent.models.capacity.expiry-grace-ms=999",
                        "agent.models.capacity.expiry-grace-ms=60001",
                "agent.models.capacity.buckets.default.max-concurrent=0",
                        "agent.models.capacity.buckets.default.max-concurrent=1025",
                "agent.models.capacity.buckets.default.requests-per-minute=-1",
                        "agent.models.capacity.buckets.default.requests-per-minute=1000000001",
                "agent.models.capacity.buckets.default.tokens-per-minute=-1",
                        "agent.models.capacity.buckets.default.tokens-per-minute=1000000000001",
                "agent.models.capacity-bucket=UPPER",
                        "agent.models.routes.native.capacity-bucket=UPPER"
            })
    void invalidOverridesFailStartupEvenWhenAdmissionIsDisabled(String invalid) {
        runner.withPropertyValues(invalid)
                .run(
                        context -> {
                            assertNotNull(context.getStartupFailure());
                            Throwable cause = context.getStartupFailure();
                            while (cause.getCause() != null) cause = cause.getCause();
                            assertInstanceOf(IllegalArgumentException.class, cause);
                        });
    }

    @Test
    void bucketNamesAndCountsAreBoundedAndNullableConfigurationIsRejected() {
        var settings = new ModelCapacitySettings();
        for (var name :
                new String[] {
                    "UPPER", "with.dot", "https://provider.example", "", "a".repeat(65)
                }) {
            settings.setBuckets(Map.of(name, new ModelCapacitySettings.Bucket()));
            assertThrows(IllegalArgumentException.class, settings::validate);
        }
        settings.setBuckets(null);
        assertThrows(IllegalArgumentException.class, settings::validate);
        settings.setBuckets(Map.of());
        assertThrows(IllegalArgumentException.class, settings::validate);
        var buckets = new LinkedHashMap<String, ModelCapacitySettings.Bucket>();
        buckets.put("default", null);
        settings.setBuckets(buckets);
        assertThrows(IllegalArgumentException.class, settings::validate);
        buckets.clear();
        for (int i = 0; i < 32; i++) buckets.put("bucket-" + i, new ModelCapacitySettings.Bucket());
        assertDoesNotThrow(settings::validate);
        buckets.put("overflow", new ModelCapacitySettings.Bucket());
        assertThrows(IllegalArgumentException.class, settings::validate);
    }
}
