package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.streamagent.GenericContextRetentionTest.*;
import static org.streamagent.domain.access.ContextResourceUsage.*;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.security.TenantGovernance;

import java.util.*;

/** Also executed with only ContextResources replaced by the proven predecessor class. */
class ContextDeleteOwnerRegressionTest {
    @Test
    void logicalDeleteRetainsAnActiveAdditionalOwnerEvenWhenItsProviderIsTemporarilyAbsent()
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            dropReview(f.base.db);
            var caller = ContextResourceRetentionTest.caller(f, "alpha");
            var resources = ContextResourcesTest.resources(f);
            var ref = ContextResourceRetentionTest.upload(resources, caller, "active-owner");
            var provider = new OwnerProvider(f.base.db);
            var policies =
                    registry(
                            List.of(policy("alpha", 1000, 1000, 1000, 1000, Set.of(PROVIDER))),
                            provider);
            var owner = provider.create(caller, Kind.ARTIFACT, "active-owner", f.base.store.now());
            var binder =
                    new ContextResourceReferences(
                            f.base.db,
                            resources,
                            f.access,
                            (TenantGovernance) ReflectionTestUtils.getField(f.tasks, "governance"),
                            policies,
                            f.base.store);
            binder.bind(caller, ref, owner);
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_context_reference", Integer.class));
            // This instance intentionally has no provider registry: outage cannot prove absence.
            var deleted = resources.delete(caller, ref.resource_id());
            assertEquals(
                    true,
                    deleted.get("body_retained"),
                    "logical deletion must retain registered active owner's bytes");
            assertNotNull(resources.content(caller, ref.resource_id()).get("text"));
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_context_reference", Integer.class));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_context_retirement", Integer.class));
        }
    }
}
