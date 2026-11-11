package org.streamagent.domain.access;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.admin.AgentConfiguration;

import java.util.*;

/** One configuration surface; execution adapters and historical snapshots remain independent. */
@Component
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
@Deprecated
public final class AgentToolConfigurationService {
    public enum Executor {
        MODEL,
        ADAPTER
    }

    public record Binding(
            String tool,
            String version,
            Executor executor,
            Set<String> operations,
            Set<String> resources,
            Set<String> clients) {
        public Binding {
            if (tool == null || !tool.matches("[A-Za-z0-9_-]{1,64}") || executor == null)
                throw new IllegalArgumentException("invalid tool binding");
            operations = operations == null ? Set.of() : Set.copyOf(operations);
            resources = resources == null ? Set.of() : Set.copyOf(resources);
            clients = clients == null ? Set.of() : Set.copyOf(clients);
            if (executor == Executor.MODEL
                    && (version != null
                            || !operations.isEmpty()
                            || !resources.isEmpty()
                            || !clients.isEmpty()))
                throw new IllegalArgumentException(
                        "model tool authority is defined by its registered contract");
            if (executor == Executor.ADAPTER)
                new TaskDeliveryTools.Grant(tool, version, operations, resources, clients);
        }
    }

    public record Configuration(
            String agentId,
            long agentRevision,
            long adapterRevision,
            boolean adapterEnabled,
            List<Binding> tools) {
        public Configuration {
            if (agentRevision < 0 || adapterRevision < 0 || tools == null || tools.size() > 80)
                throw new IllegalArgumentException("invalid tool configuration");
            tools = List.copyOf(tools);
            if (tools.stream().map(Binding::tool).distinct().count() != tools.size())
                throw new IllegalArgumentException("duplicate tool binding");
        }
    }

    private final AgentConfiguration agents;
    private final TaskDeliveryTools adapters;
    private final TransactionTemplate tx;

    public AgentToolConfigurationService(
            AgentConfiguration agents, TaskDeliveryTools adapters, TransactionTemplate tx) {
        this.agents = agents;
        this.adapters = adapters;
        this.tx = tx;
    }

    public Configuration get(String agent) {
        return tx.execute(
                status -> {
                    var a = agents.get(agent);
                    var p = adapters.policy(agent);
                    var tools = new ArrayList<Binding>();
                    a.allowedTools()
                            .forEach(
                                    name ->
                                            tools.add(
                                                    new Binding(
                                                            name,
                                                            null,
                                                            Executor.MODEL,
                                                            Set.of(),
                                                            Set.of(),
                                                            Set.of())));
                    p.tools()
                            .forEach(
                                    g ->
                                            tools.add(
                                                    new Binding(
                                                            g.tool(),
                                                            g.version(),
                                                            Executor.ADAPTER,
                                                            g.operations(),
                                                            g.resources(),
                                                            g.clients())));
                    return new Configuration(agent, a.revision(), p.revision(), p.enabled(), tools);
                });
    }

    public Configuration save(String agent, Configuration input, String actor) {
        return tx.execute(
                status -> {
                    if (!agent.equals(input.agentId()))
                        throw new ApiProblem(400, "AGENT_ID_MISMATCH");
                    var a = agents.get(agent);
                    var p = adapters.policy(agent);
                    if (a.revision() != input.agentRevision()
                            || p.revision() != input.adapterRevision())
                        throw new ApiProblem(409, "REVISION_CONFLICT");
                    var model =
                            input.tools().stream()
                                    .filter(b -> b.executor() == Executor.MODEL)
                                    .map(Binding::tool)
                                    .toList();
                    var grants =
                            input.tools().stream()
                                    .filter(b -> b.executor() == Executor.ADAPTER)
                                    .map(
                                            b ->
                                                    new TaskDeliveryTools.Grant(
                                                            b.tool(),
                                                            b.version(),
                                                            b.operations(),
                                                            b.resources(),
                                                            b.clients()))
                                    .toList();
                    var bindings = new ArrayList<org.streamagent.domain.tools.AgentToolBinding>();
                    model.forEach(
                            name ->
                                    bindings.add(
                                            org.streamagent.domain.tools.AgentToolBinding.model(
                                                    name)));
                    grants.forEach(
                            g ->
                                    bindings.add(
                                            new org.streamagent.domain.tools.AgentToolBinding(
                                                    g.tool(),
                                                    g.version(),
                                                    input.adapterEnabled(),
                                                    g.operations(),
                                                    g.resources(),
                                                    g.clients())));
                    if (!Objects.equals(a.tools(), bindings))
                        agents.update(
                                new AgentConfiguration.Configuration(
                                        a.id(),
                                        a.revision(),
                                        a.name(),
                                        a.systemPrompt(),
                                        a.enabled(),
                                        a.contextMaxCharacters(),
                                        a.historyTurns(),
                                        a.ragTopK(),
                                        a.maxInputTokens(),
                                        a.maxOutputTokens(),
                                        a.maxRunTokens(),
                                        null,
                                        a.maxToolCalls(),
                                        a.maxToolRetries(),
                                        a.updatedAt(),
                                        a.processors(),
                                        bindings,
                                        a.modelBindingId(),
                                        a.providerBindingId()),
                                actor);
                    return get(agent);
                });
    }
}
