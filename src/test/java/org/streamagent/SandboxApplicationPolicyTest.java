package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.domain.tools.*;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;
import java.util.stream.Stream;

class SandboxApplicationPolicyTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String IMAGE = "python@sha256:" + "a".repeat(64);

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static SandboxPolicy policy() {
        return new SandboxPolicy("python", "1", IMAGE, "", 3000, 8192);
    }

    static SandboxPolicyCatalog catalog(boolean sandbox, boolean applications) {
        return new SandboxPolicyCatalog(
                sandbox, applications, "python", "1", IMAGE, "", 3000, 8192);
    }

    static AgentTaskPolicy tools(SandboxPolicyCatalog catalog) {
        return new AgentTaskPolicy(List.of(catalog.contract(policy())));
    }

    static ToolSettings settings(boolean writes) {
        return new ToolSettings(
                true,
                writes,
                List.of("lookup_public", "lookup_other", "sandbox_execute"),
                2,
                3,
                20000,
                16000,
                24000,
                "");
    }

    static void configure(ApiAgentTaskAccessTest.Fixture f) {
        var settings = settings(true);
        ReflectionTestUtils.setField(f.access, "toolSettings", settings);
        ReflectionTestUtils.setField(f.agents, "tools", settings);
        ReflectionTestUtils.setField(f.access, "sandboxPolicies", catalog(true, true));
        f.agents.create(
                ApiAgentTaskAccessTest.agent("executor", List.of("sandbox_execute"), 0), "admin");
    }

    static ApiAccess.Capability capability(String id) {
        return new ApiAccess.Capability(
                id,
                "1",
                "executor",
                ApiAgentTaskAccessTest.INPUT,
                ApiAgentTaskAccessTest.OUTPUT,
                120);
    }

    static ApiAccess.Definition publish(ApiAgentTaskAccessTest.Fixture f) {
        var definition =
                f.access.registerAgentTask(
                        capability("execute.python"), tools(catalog(true, true)), "admin");
        f.grants(Set.of("generate.text@1", "read.public@2", "execute.python@1"));
        return definition;
    }

    @Test
    void applicationsNeedTwoSwitchesAndAnExactDigestPinnedPolicy() {
        assertTrue(catalog(false, false).policies().isEmpty());
        assertTrue(catalog(true, false).policies().isEmpty());
        assertTrue(catalog(false, true).policies().isEmpty());
        assertEquals(List.of(policy()), catalog(true, true).policies());
        assertThrows(
                IllegalArgumentException.class,
                () -> new SandboxPolicy("python", "1", "python:3.12-alpine", "", 3000, 8192));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new SandboxPolicy(
                                "python", "1", "python@sha256:" + "A".repeat(64), "", 3000, 8192));
        assertDoesNotThrow(
                () ->
                        new SandboxPolicy(
                                "python",
                                "1",
                                "a".repeat(129) + "@sha256:" + "a".repeat(64),
                                "",
                                3000,
                                8192));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new SandboxPolicy(
                                "python",
                                "1",
                                "a".repeat(130) + "@sha256:" + "a".repeat(64),
                                "",
                                3000,
                                8192));
        assertThrows(
                IllegalArgumentException.class,
                () -> new SandboxPolicy("python", "1", IMAGE, "../runtime", 3000, 8192));
        assertThrows(
                IllegalArgumentException.class,
                () -> new SandboxPolicy("python", "1", IMAGE, "", 10001, 8192));
        assertThrows(
                IllegalArgumentException.class,
                () -> new SandboxPolicy("python", "1", IMAGE, "", 3000, 65537));
        assertDoesNotThrow(
                () ->
                        new SandboxPolicyCatalog(
                                true, false, "python", "1", "python:3.12-alpine", "", 3000, 8192));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new SandboxPolicyCatalog(
                                false, true, "python", "1", "python:3.12-alpine", "", 3000, 8192));
        assertEquals(
                "SANDBOX_POLICY_UNAVAILABLE",
                assertThrows(ApiProblem.class, () -> catalog(false, true).require(policy())).code);
        assertEquals(
                "SANDBOX_POLICY_UNAVAILABLE",
                assertThrows(
                                ApiProblem.class,
                                () ->
                                        catalog(true, true)
                                                .require(
                                                        new SandboxPolicy(
                                                                "python", "1", IMAGE, "", 2999,
                                                                8192)))
                        .code,
                "No silent narrowing or rebinding of a frozen policy");
    }

    @Test
    void oldReadOnlyJsonAndFingerprintsRemainUnchanged() throws Exception {
        var policy = ApiAgentTaskAccessTest.policy();
        var contract = policy.tools().getFirst();
        assertEquals(
                "81f8950a3e82fb908d1c24a9c7cb4d1011691dcb8f1ebd0d62276a226360a99b",
                contract.contractHash());
        assertEquals(
                "8fa21055bf979cdb647384cd6843c49243148cfde64a5af520c75a7739e50c75",
                policy.fingerprint());
        String legacy = JSON.writeValueAsString(policy);
        assertFalse(legacy.contains("sandboxPolicy"));
        assertEquals(
                policy.fingerprint(), JSON.readValue(legacy, AgentTaskPolicy.class).fingerprint());
        assertEquals(
                contract.contractHash(),
                new AgentTaskPolicy.ToolContract(
                                contract.name(),
                                contract.version(),
                                contract.inputSchema(),
                                contract.resultSchema(),
                                null)
                        .contractHash());
    }

    @Test
    void sandboxContractsFreezePolicyIsolationAndExactSchemas() throws Exception {
        var catalog = catalog(true, true);
        var contract = catalog.contract(policy());
        var frozen = new AgentTaskPolicy(List.of(contract));
        assertEquals(
                policy(),
                JSON.readValue(JSON.writeValueAsString(frozen), AgentTaskPolicy.class)
                        .tools()
                        .getFirst()
                        .sandboxPolicy());
        assertEquals(
                frozen.fingerprint(),
                JSON.readValue(JSON.writeValueAsString(frozen), AgentTaskPolicy.class)
                        .fingerprint());
        assertNotEquals(
                AgentTaskPolicy.contractHash(
                        contract.name(),
                        contract.version(),
                        contract.inputSchema(),
                        contract.resultSchema()),
                contract.contractHash());
        var different =
                new SandboxPolicy("python", "2", "python@sha256:" + "b".repeat(64), "", 3000, 8192);
        assertNotEquals(
                contract.contractHash(),
                new AgentTaskPolicy.ToolContract(
                                contract.name(),
                                contract.version(),
                                contract.inputSchema(),
                                contract.resultSchema(),
                                null,
                                different)
                        .contractHash());
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new AgentTaskPolicy.ToolContract(
                                contract.name(),
                                contract.version(),
                                contract.inputSchema(),
                                contract.resultSchema(),
                                contract.contractHash(),
                                different));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new AgentTaskPolicy.ToolContract(
                                "sandbox_execute",
                                "1",
                                contract.inputSchema(),
                                contract.resultSchema()));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new AgentTaskPolicy.ToolContract(
                                "sandbox_other",
                                "1",
                                contract.inputSchema(),
                                contract.resultSchema()));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new AgentTaskPolicy.ToolContract(
                                "memory_put",
                                "1",
                                contract.inputSchema(),
                                contract.resultSchema(),
                                null,
                                policy()));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new AgentTaskPolicy.ToolContract(
                                "sandbox_execute",
                                "1",
                                ApiAgentTaskAccessTest.TOOL_INPUT,
                                contract.resultSchema(),
                                null,
                                policy()));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new AgentTaskPolicy.ToolContract(
                                "sandbox_execute",
                                "1",
                                contract.inputSchema(),
                                ApiAgentTaskAccessTest.TOOL_OUTPUT,
                                null,
                                policy()));
    }

    @ParameterizedTest
    @MethodSource("databases")
    void applicationIdentityOnlyGainsItsFrozenIsolatedSandbox(String backend) throws Exception {
        try (var f = new ApiAgentTaskAccessTest.Fixture(backend)) {
            configure(f);
            var definition = publish(f);
            var key = f.key();
            var caller = f.access.authenticate(key.apiKey(), "tasks:create");
            String session = f.session(f.submit(caller, "execute.python", "1", 2));
            var identity = f.security.identity(session);
            assertEquals(
                    Set.of("runs:read", "runs:execute", "runs:cancel", "tool:sandbox_execute"),
                    identity.permissions());
            assertDoesNotThrow(() -> f.security.requireTool(session, "sandbox_execute", true));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> f.security.requireTool(session, "lookup_public", true));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> f.security.requireTool(session, "memory_put", true));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> f.security.requireTool(session, "sandbox_other", true));
            assertEquals(
                    policy(),
                    f.access
                            .published(session)
                            .agentTaskPolicy()
                            .tools()
                            .getFirst()
                            .sandboxPolicy());
            assertEquals(
                    definition.agentTaskPolicy().fingerprint(),
                    identity.profile().get("api_tool_policy_hash"));
            f.access.revoke("alpha", key.credential().id(), "admin");
            assertDoesNotThrow(
                    () -> f.security.requireTool(session, "sandbox_execute", true),
                    "Key rotation does not revoke accepted work");
            var extra = new HashSet<>(identity.permissions());
            extra.add("tools:write");
            assertFalse(
                    f.access.allowsServiceSandbox(
                            identity.withPermissions(extra), "sandbox_execute"));
            var metadata = new HashMap<>(identity.profile());
            metadata.put("api_tool_policy_hash", "forged");
            assertFalse(
                    f.access.allowsServiceSandbox(
                            new SessionSecurity.Identity(
                                    identity.tenant(),
                                    identity.user(),
                                    identity.permissions(),
                                    metadata,
                                    identity.expiresAt()),
                            "sandbox_execute"));
            String plain = f.session(f.submit(f.caller(), "read.public", "2", 2));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> f.security.requireTool(plain, "sandbox_execute", true));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void publicationRejectsForgedOrDisabledPolicyAndWriteSwitch(String backend) throws Exception {
        try (var f = new ApiAgentTaskAccessTest.Fixture(backend)) {
            configure(f);
            var other =
                    new SandboxPolicy(
                            "python", "1", "python@sha256:" + "b".repeat(64), "", 3000, 8192);
            var forged =
                    new AgentTaskPolicy(
                            List.of(
                                    new AgentTaskPolicy.ToolContract(
                                            "sandbox_execute",
                                            "1",
                                            SandboxPolicy.inputSchema(),
                                            SandboxPolicy.resultSchema(8192),
                                            null,
                                            other)));
            assertEquals(
                    "SANDBOX_POLICY_UNAVAILABLE",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.access.registerAgentTask(
                                                    capability("forged"), forged, "admin"))
                            .code);
            ReflectionTestUtils.setField(f.access, "sandboxPolicies", catalog(true, false));
            assertEquals(
                    "SANDBOX_POLICY_UNAVAILABLE",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.access.registerAgentTask(
                                                    capability("disabled"),
                                                    tools(catalog(true, true)),
                                                    "admin"))
                            .code);
            ReflectionTestUtils.setField(f.access, "sandboxPolicies", catalog(true, true));
            ReflectionTestUtils.setField(f.access, "toolSettings", settings(false));
            assertEquals(
                    "TOOL_POLICY_DENIED",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.access.registerAgentTask(
                                                    capability("writes_disabled"),
                                                    tools(catalog(true, true)),
                                                    "admin"))
                            .code);
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_capability WHERE capability_id IN"
                                    + " ('forged','disabled','writes_disabled')",
                            Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void localDeploymentAvailabilityDoesNotRevokeAcceptedSandboxAuthority(String backend)
            throws Exception {
        try (var f = new ApiAgentTaskAccessTest.Fixture(backend)) {
            configure(f);
            publish(f);
            String session = f.session(f.submit(f.caller(), "execute.python", "1", 2));
            assertTrue(
                    f.access.capabilities(f.access.client("alpha"), 2).stream()
                            .anyMatch(value -> value.capability().id().equals("execute.python")));
            ReflectionTestUtils.setField(f.access, "sandboxPolicies", catalog(true, false));
            assertDoesNotThrow(() -> f.security.identity(session));
            assertDoesNotThrow(
                    () -> f.access.requireGrant(f.access.client("alpha"), "execute.python", "1"));
            assertEquals(
                    List.of("read.public"),
                    f.access.capabilities(f.access.client("alpha"), 2).stream()
                            .map(value -> value.capability().id())
                            .toList());
            ReflectionTestUtils.setField(
                    f.access,
                    "sandboxPolicies",
                    new SandboxPolicyCatalog(true, true, "python", "1", IMAGE, "", 2000, 8192));
            assertDoesNotThrow(() -> f.security.identity(session));
            ReflectionTestUtils.setField(f.access, "sandboxPolicies", catalog(true, true));
            assertDoesNotThrow(() -> f.security.requireTool(session, "sandbox_execute", true));
            ReflectionTestUtils.setField(f.access, "toolSettings", settings(false));
            assertDoesNotThrow(() -> f.security.identity(session));
            ReflectionTestUtils.setField(f.access, "toolSettings", settings(true));
            f.grants(Set.of("generate.text@1", "read.public@2"));
            assertThrows(DurableStore.ProtocolException.class, () -> f.security.identity(session));
        }
    }
}
