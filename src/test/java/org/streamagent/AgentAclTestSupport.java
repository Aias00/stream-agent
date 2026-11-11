package org.streamagent;

import org.streamagent.domain.security.AgentAcl;

import java.util.*;

/** Explicit fixture authorization, separate from tool installation and publication. */
public final class AgentAclTestSupport {
    private AgentAclTestSupport() {}

    public static void grant(
            AgentAcl acl, String agent, String client, String tenant, Collection<String> tools) {
        var previous = acl.get(agent, client, tenant);
        var merged = new TreeMap<String, AgentAcl.Permission>();
        previous.permissions().forEach(p -> merged.put(p.resource(), p));
        tools.stream()
                .distinct()
                .forEach(
                        name ->
                                merged.put(
                                        "tool:" + name,
                                        new AgentAcl.Permission("tool:" + name, Set.of("invoke"))));
        acl.save(
                agent,
                new AgentAcl.Policy(
                        agent, client, tenant, previous.revision(), List.copyOf(merged.values())),
                "test");
    }

    public static void data(
            AgentAcl acl,
            String agent,
            String client,
            String tenant,
            AgentAcl.Permission... permissions) {
        var previous = acl.get(agent, client, tenant);
        var merged = new TreeMap<String, AgentAcl.Permission>();
        previous.permissions().forEach(p -> merged.put(p.resource(), p));
        for (var permission : permissions) merged.put(permission.resource(), permission);
        acl.save(
                agent,
                new AgentAcl.Policy(
                        agent, client, tenant, previous.revision(), List.copyOf(merged.values())),
                "test");
    }
}
