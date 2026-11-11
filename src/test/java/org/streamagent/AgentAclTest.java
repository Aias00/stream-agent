package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.security.AgentAcl;

import java.util.*;

class AgentAclTest {
    @Test
    void aclIsIndependentOfToolsAndNewPermissionsNeverAuthorizeOldRuns() throws Exception {
        try (var f = new TaskDeliveryToolsTest.Fixture()) {
            // Existing tool binding alone cannot authorize resource access.
            var p = f.tools.policy("generate");
            f.tools.save(
                    "generate",
                    new org.streamagent.domain.access.TaskDeliveryTools.Policy(
                            "generate",
                            p.revision(),
                            true,
                            List.of(
                                    new org.streamagent.domain.access.TaskDeliveryTools.Grant(
                                            "example_submit",
                                            "1",
                                            Set.of("WRITE"),
                                            Set.of("resource:one"),
                                            Set.of("alpha")))),
                    "test");
            String task = f.completed("before-acl"), run = f.run(task);
            assertThrows(
                    AgentAcl.Denied.class,
                    () -> f.acl.require(run, "example_submit@1", "resource:one", "write"));
            var before = f.agents.get("generate");
            f.acl.save(
                    "generate",
                    new AgentAcl.Policy(
                            "generate",
                            "alpha",
                            "",
                            0,
                            List.of(new AgentAcl.Permission("resource:one", Set.of("write")))),
                    "test");
            assertEquals(before, f.agents.get("generate"));
            assertThrows(
                    AgentAcl.Denied.class,
                    () -> f.acl.require(run, "example_submit@1", "resource:one", "write"));
            String next = f.completed("after-acl");
            assertDoesNotThrow(
                    () -> f.acl.require(f.run(next), "example_submit@1", "resource:one", "write"));
        }
    }

    @Test
    void actionResourceApplicationAndTenantAllMatchExactly() throws Exception {
        try (var f = new TaskDeliveryToolsTest.Fixture()) {
            f.grant();
            String task = f.completed("exact"), run = f.run(task);
            assertDoesNotThrow(
                    () -> f.acl.require(run, "example_submit@1", "resource:one", "write"));
            assertThrows(
                    AgentAcl.Denied.class,
                    () -> f.acl.require(run, "example_submit@1", "resource:two", "write"));
            assertThrows(
                    AgentAcl.Denied.class,
                    () -> f.acl.require(run, "example_submit@1", "resource:one", "delete"));
            assertTrue(f.acl.get("generate", "alpha", "TenantA").permissions().isEmpty());
            f.acl.save(
                    "generate",
                    new AgentAcl.Policy(
                            "generate",
                            "alpha",
                            "TenantA",
                            0,
                            List.of(new AgentAcl.Permission("resource:two", Set.of("delete")))),
                    "test");
            assertTrue(f.acl.get("generate", "alpha", "tenanta").permissions().isEmpty());
            f.client("beta");
            assertTrue(f.acl.get("generate", "beta", "").permissions().isEmpty());
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new AgentAcl.Permission("resource:*", Set.of("write")));
        }
    }

    @Test
    void revocationAppliesImmediatelyAndStaleWritesDoNotOverwrite() throws Exception {
        try (var f = new TaskDeliveryToolsTest.Fixture()) {
            f.grant();
            String run = f.run(f.completed("revoke"));
            var p = f.acl.get("generate", "alpha", "");
            f.acl.save(
                    "generate",
                    new AgentAcl.Policy("generate", "alpha", "", p.revision(), List.of()),
                    "test");
            assertThrows(
                    AgentAcl.Denied.class,
                    () -> f.acl.require(run, "example_submit@1", "resource:one", "write"));
            assertThrows(
                    AgentConfiguration.Conflict.class, () -> f.acl.save("generate", p, "test"));
            assertTrue(f.acl.get("generate", "alpha", "").permissions().isEmpty());
        }
    }

    @Test
    void newScopesAreDefaultDenyAndUnknownApplicationsCannotReceiveGrants() throws Exception {
        try (var f = new TaskDeliveryToolsTest.Fixture()) {
            assertTrue(f.acl.get("generate", "", "native-tenant").permissions().isEmpty());
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            f.acl.save(
                                    "generate",
                                    new AgentAcl.Policy(
                                            "generate",
                                            "unknown",
                                            "",
                                            0,
                                            List.of(
                                                    new AgentAcl.Permission(
                                                            "resource:one", Set.of("write")))),
                                    "test"));
        }
    }
}
