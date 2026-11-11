package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.ApplicationTenants;
import org.streamagent.domain.model.Models;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.domain.security.TokenBudgetPolicy;
import org.streamagent.worker.model.CompatibleModels;
import org.streamagent.worker.model.ModelBudget;

import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.List;

class TokenBudgetPolicyTest {
    @Test
    void nativeTenantObservationUsesStoredOwnershipAndKeepsCounters() throws Exception {
        try (var x = new AccountConversationsTest.Fixture()) {
            var session = x.create(x.token("local", "alice"));
            var policy = new TokenBudgetPolicy(x.f.db, "", "local");
            assertTrue(policy.observeOnlySession(session.session_id()));
            assertFalse(policy.observeOnlySession("missing"));
            var other = x.create(x.token("other", "alice"));
            assertFalse(policy.observeOnlySession(other.session_id()));
            assertFalse(new TokenBudgetPolicy(x.f.db, "").observeOnlySession(session.session_id()));
            assertThrows(
                    IllegalArgumentException.class, () -> new TokenBudgetPolicy(x.f.db, "", "*"));
            var governance =
                    new TenantGovernance(
                            x.f.db,
                            new org.springframework.transaction.support.TransactionTemplate(
                                    new org.springframework.jdbc.datasource
                                            .DataSourceTransactionManager(x.f.db.getDataSource())),
                            true,
                            16,
                            1,
                            1);
            ReflectionTestUtils.setField(governance, "tokenBudgetPolicy", policy);
            governance.tenant(
                    "local",
                    () -> {
                        governance.reserve(session.session_id(), 200, 1704067200000L);
                        return null;
                    });
            assertEquals(
                    400,
                    x.f.db.queryForObject(
                            "SELECT SUM(reserved_tokens) FROM agent_tenant_usage WHERE"
                                    + " tenant_id='local'",
                            Long.class));
            ReflectionTestUtils.setField(
                    governance, "tokenBudgetPolicy", new TokenBudgetPolicy(x.f.db, ""));
            assertThrows(
                    TenantGovernance.Limited.class,
                    () ->
                            governance.tenant(
                                    "local",
                                    () -> {
                                        governance.reserve(session.session_id(), 1, 1704067200000L);
                                        return null;
                                    }));
        }
    }

    @Test
    void allowlistUsesPersistedTaskOwnershipAndDefaultsToEnforcement() throws Exception {
        try (var f = new ApplicationTenantsTest.Fixture()) {
            var policy = new TokenBudgetPolicy(f.base.db, " alpha ");
            String task = f.task(f.caller("", ""));
            assertTrue(policy.observeOnlySession(f.session(task)));
            assertFalse(policy.observeOnlySession("missing"));
            assertFalse(policy.observeOnlyClient("beta"));
            assertFalse(new TokenBudgetPolicy(f.base.db, "").observeOnlySession(f.session(task)));
            assertThrows(
                    IllegalArgumentException.class, () -> new TokenBudgetPolicy(f.base.db, "*"));
        }
    }

    @Test
    void dailyAndMonthlyReservationsStillAccumulateBeyondBothNestedLimits() throws Exception {
        try (var f = new ApplicationTenantsTest.Fixture()) {
            f.policy(
                    true,
                    false,
                    new ApplicationTenants.Limits(8, 2, 100, 1, 1),
                    new ApplicationTenants.Limits(4, 1, 100, 1, 1),
                    10,
                    10);
            String task = f.task(f.caller("tenant-a", "subject-a")), session = f.session(task);
            var policy = new TokenBudgetPolicy(f.base.db, "alpha");
            ReflectionTestUtils.setField(f.governance, "tokenBudgetPolicy", policy);
            ReflectionTestUtils.setField(f.tenants, "tokenBudgetPolicy", policy);
            f.governance.update("api:alpha", new TenantGovernance.Policy(16, 1, 1));
            f.reserve(session, 200, 1704067200000L);
            f.reserve(session, 300, 1704067200000L);
            assertEquals(
                    1000,
                    f.base.db.queryForObject(
                            "SELECT SUM(reserved_tokens) FROM agent_tenant_usage WHERE"
                                    + " tenant_id='api:alpha'",
                            Long.class));
            assertEquals(
                    2000,
                    f.base.db.queryForObject(
                            "SELECT SUM(reserved_tokens) FROM agent_api_business_usage WHERE"
                                    + " client_id='alpha'",
                            Long.class));
            ReflectionTestUtils.setField(
                    f.governance, "tokenBudgetPolicy", new TokenBudgetPolicy(f.base.db, "other"));
            assertThrows(
                    TenantGovernance.Limited.class, () -> f.reserve(session, 1, 1704067200000L));
        }
    }

    @Test
    void observeOnlySkipsInputEstimateAndRunCostButPersistsProviderUsageAndOutputLimit()
            throws Exception {
        String frames =
                "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":null}]}\n\n"
                    + "data:"
                    + " {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":500,\"completion_tokens\":5}}\n\n"
                    + "data: [DONE]\n\n";
        try (var f = new ApplicationTenantsTest.Fixture();
                var upstream =
                        new CompatibleSseBudgetTest.Upstream(
                                Flux.just(CompatibleSseBudgetTest.bytes(frames)))) {
            String task = f.task(f.caller("", ""));
            var run = f.base.store.claim(f.run(task), "worker", 60000);
            var settings = upstream.settings(16384);
            settings.setMaxInputTokens(64);
            settings.setMaxOutputTokens(16);
            settings.setMaxRunTokens(16);
            var budget = new ModelBudget(f.base.db, f.base.store, settings);
            var policy = new TokenBudgetPolicy(f.base.db, "alpha");
            ReflectionTestUtils.setField(budget, "tokenBudgetPolicy", policy);
            ReflectionTestUtils.setField(budget, "governance", f.governance);
            ReflectionTestUtils.setField(f.governance, "tokenBudgetPolicy", policy);
            var messages = List.of(new Models.Message("user", "x".repeat(2000)));
            var models = new CompatibleModels(settings, ApiPlatformTest.JSON);
            assertThrows(ModelBudget.Exceeded.class, () -> models.chat(messages));
            try (var scope = budget.open(run)) {
                assertFalse(ModelBudget.enforcesTokenBudget());
                var request =
                        org.streamagent.worker.model.ChatRequestBudget.body(
                                settings, messages, List.of());
                assertFalse(
                        request.containsKey("max_completion_tokens"),
                        "observation must not set optional provider output cap");
                settings.setProtocol("anthropic");
                assertTrue(
                        org.streamagent.worker.model.ChatRequestBudget.body(
                                        settings, messages, List.of())
                                .containsKey("max_completion_tokens"),
                        "mandatory protocol parameter remains");
                settings.setProtocol("openai-chat");
                assertEquals(
                        "ok",
                        String.join(
                                "",
                                models.chat(messages).collectList().block(Duration.ofSeconds(10))));
                scope.finish();
            }
            assertTrue(
                    ModelBudget.enforcesTokenBudget(),
                    "Observe-only scope must not leak to other work");
            assertEquals(
                    500,
                    f.base.db.queryForObject(
                            "SELECT actual_input_tokens FROM agent_model_usage WHERE run_id=?",
                            Long.class,
                            run.id()));
            assertEquals(
                    5,
                    f.base.db.queryForObject(
                            "SELECT actual_output_tokens FROM agent_model_usage WHERE run_id=?",
                            Long.class,
                            run.id()));
            assertTrue(
                    f.base.db.queryForObject(
                                    "SELECT reserved_tokens FROM agent_model_usage WHERE run_id=?",
                                    Long.class,
                                    run.id())
                            > 16);
            assertEquals(16, org.streamagent.worker.model.ChatRequestBudget.maxOutput(settings));
        }
    }

    @Test
    void globalObservationCoversAllApplicationsAndKeepsNestedUsage() throws Exception {
        try (var f = new ApplicationTenantsTest.Fixture()) {
            var policy = new TokenBudgetPolicy(f.base.db, "", "", "observe-only");
            assertTrue(policy.observeAll());
            assertTrue(policy.observeOnlyClient("alpha"));
            assertTrue(policy.observeOnlyClient("new-app"));
            assertTrue(policy.observeOnlyTenant("native"));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new TokenBudgetPolicy(f.base.db, "", "", "unlimited-typo"));
            f.policy(
                    true,
                    false,
                    new ApplicationTenants.Limits(8, 2, 100, 1, 1),
                    new ApplicationTenants.Limits(4, 1, 100, 1, 1),
                    10,
                    10);
            String task = f.task(f.caller("tenant-a", "subject-a"));
            String session = f.session(task);
            ReflectionTestUtils.setField(f.governance, "tokenBudgetPolicy", policy);
            ReflectionTestUtils.setField(f.tenants, "tokenBudgetPolicy", policy);
            f.governance.update("api:alpha", new TenantGovernance.Policy(16, 1, 1));
            f.reserve(session, 200, 1704067200000L);
            f.reserve(session, 300, 1704067200000L);
            assertEquals(
                    1000,
                    f.base.db.queryForObject(
                            "SELECT SUM(reserved_tokens) FROM agent_tenant_usage WHERE"
                                    + " tenant_id='api:alpha'",
                            Long.class));
            assertEquals(
                    2000,
                    f.base.db.queryForObject(
                            "SELECT SUM(reserved_tokens) FROM agent_api_business_usage WHERE"
                                    + " client_id='alpha'",
                            Long.class));
        }
    }
}
