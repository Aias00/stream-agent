package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.streamagent.GenericContextRetentionTest.*;
import static org.streamagent.domain.access.ContextResourceUsage.*;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.review.ClosedPrEvidenceRetention;
import org.streamagent.domain.security.TenantGovernance;

import java.util.*;

class GenericReviewContextUsageTest {
    @Test
    void
            closedPrCleanupCannotBypassActiveUnknownOrMissingGenericOwnersAndPreservesLongerClientGrace()
                    throws Exception {
        try (var x = new ClosedPrEvidenceRetentionTest.F()) {
            var provider = new OwnerProvider(x.f.base.db);
            var policy = policy(x.p.clientId(), 1000, 24 * 3600000, 1000, 1000, Set.of(PROVIDER));
            var policies = registry(List.of(policy), provider);
            var references =
                    new ContextResourceReferences(
                            x.f.base.db,
                            x.resources,
                            x.f.access,
                            (TenantGovernance)
                                    ReflectionTestUtils.getField(x.f.tasks, "governance"),
                            policies,
                            x.f.base.store);
            var owner =
                    provider.create(
                            x.p, Kind.ARTIFACT, "owned-result", x.f.base.store.now() - 3 * 3600000);
            references.bind(x.p, x.ref, owner);
            var gc = x.gc(false);
            ReflectionTestUtils.setField(gc, "resourcePolicies", policies);
            assertEquals(
                    ClosedPrEvidenceRetention.Reason.GENERIC_USAGE,
                    gc.inspect(x.p, ClosedPrEvidenceRetentionTest.REPO, x.ref.resource_id())
                            .reason());
            assertEquals(0, x.gets.get());
            provider.finish(owner, "UNKNOWN", x.f.base.store.now() - 2 * 3600000);
            assertEquals(
                    ClosedPrEvidenceRetention.Reason.GENERIC_USAGE,
                    gc.inspect(x.p, ClosedPrEvidenceRetentionTest.REPO, x.ref.resource_id())
                            .reason());
            provider.finish(owner, "COMPLETED", x.f.base.store.now() - 2 * 3600000);
            assertEquals(
                    ClosedPrEvidenceRetention.Reason.NOT_DUE,
                    gc.inspect(x.p, ClosedPrEvidenceRetentionTest.REPO, x.ref.resource_id())
                            .reason());
            var absent = x.gc(false);
            assertEquals(
                    ClosedPrEvidenceRetention.Reason.GENERIC_USAGE,
                    absent.inspect(x.p, ClosedPrEvidenceRetentionTest.REPO, x.ref.resource_id())
                            .reason());
            var laterFloor =
                    new ContextRetentionPolicy(
                            x.p.clientId(),
                            x.f.base.store.now() - 3600000,
                            1000,
                            1000,
                            1000,
                            1000,
                            Set.of(PROVIDER));
            ReflectionTestUtils.setField(
                    gc, "resourcePolicies", registry(List.of(laterFloor), provider));
            assertEquals(
                    ClosedPrEvidenceRetention.Reason.GENERIC_USAGE,
                    gc.inspect(x.p, ClosedPrEvidenceRetentionTest.REPO, x.ref.resource_id())
                            .reason(),
                    "a closure adapter cannot bypass the additional owner's deployment cohort");
            var shortPolicy =
                    registry(
                            List.of(
                                    policy(
                                            x.p.clientId(),
                                            1000,
                                            1000,
                                            1000,
                                            1000,
                                            Set.of(PROVIDER))),
                            provider);
            ReflectionTestUtils.setField(gc, "resourcePolicies", shortPolicy);
            assertEquals(
                    1,
                    gc.inspect(x.p, ClosedPrEvidenceRetentionTest.REPO, x.ref.resource_id())
                            .retired());
            assertEquals(
                    1,
                    x.f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_context_reference", Integer.class));
            assertNull(ContextResourceRetentionTest.body(x.f, x.ref));
        }
    }
}
