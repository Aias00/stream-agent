package org.streamagent.worker.conversation;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.conversation.*;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.worker.tools.*;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Tools operate solely on platform-prepared identities; LLM arguments cannot choose credentials or
 * URLs.
 */
@Component
@EnabledRole("worker")
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.conversations-enabled"},
        havingValue = "true")
public class ConversationTools {
    public ConversationTools(
            ToolRegistry registry,
            UserMemories memories,
            BusinessOperations business,
            DurableStore store,
            ObjectMapper json)
            throws Exception {
        var query =
                json.readTree(
                        "{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\",\"maxLength\":4000}},\"required\":[\"query\"],\"additionalProperties\":false}");
        registry.register(
                "user_memory_search",
                "Read explicitly stored user facts across this application's sessions; not live"
                        + " business state.",
                query,
                false,
                (context, args) -> {
                    context.checkActive();
                    return memories.forSession(
                            context.run().sessionId(), args.path("query").asText(), 4, 2000);
                },
                json.readTree("{\"type\":\"array\",\"maxItems\":4}"));
        var write =
                json.readTree(
                        "{\"type\":\"object\",\"properties\":{\"key\":{\"type\":\"string\",\"pattern\":\"^[A-Za-z0-9][A-Za-z0-9_.-]{0,79}$\"},\"text\":{\"type\":\"string\",\"minLength\":1,\"maxLength\":4000},\"expected_version\":{\"type\":\"integer\",\"minimum\":0,\"maximum\":9007199254740990},\"ttl_seconds\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":31536000}},\"required\":[\"key\",\"text\",\"expected_version\",\"ttl_seconds\"],\"additionalProperties\":false}");
        registry.register(
                "user_memory_put",
                "Store a user fact only on clear user request. expected_version=0 creates; updates"
                        + " require the last read version.",
                write,
                true,
                (context, args) -> {
                    var result = new AtomicReference<UserMemories.Item>();
                    if (!store.fenced(
                            context.run(),
                            () -> {
                                context.checkActive();
                                result.set(
                                        memories.putForSession(
                                                context.run().sessionId(),
                                                args.path("key").asText(),
                                                args.path("text").asText(),
                                                args.path("expected_version").asLong(),
                                                args.path("ttl_seconds").asLong()));
                            }))
                        throw new java.util.concurrent.CancellationException("user memory fenced");
                    return result.get();
                },
                json.readTree("{\"type\":\"object\",\"required\":[\"key\",\"version\",\"text\"]}"));
        var operation =
                json.readTree(
                        "{\"type\":\"object\",\"properties\":{\"operation_id\":{\"type\":\"string\",\"pattern\":\"^[a-f0-9-]{36}$\"}},\"required\":[\"operation_id\"],\"additionalProperties\":false}");
        var result =
                json.readTree(
                        "{\"type\":\"object\",\"required\":[\"operation_id\",\"request_hash\",\"status\"]}");
        registry.register(
                "business_read",
                "Execute a backend-prepared read operation, without changing its target or"
                        + " parameters.",
                operation,
                false,
                (context, args) ->
                        business.invoke(context, args.path("operation_id").asText(), false, false),
                result);
        registry.register(
                "business_apply",
                "Apply an explicitly authorized, backend-prepared write operation. Never claim"
                        + " success unless status APPLIED has a validated receipt. UNKNOWN requires"
                        + " business_receipt, not another write.",
                operation,
                true,
                (context, args) ->
                        business.invoke(context, args.path("operation_id").asText(), true, false),
                result);
        registry.register(
                "business_receipt",
                "Query a prepared operation's upstream receipt after uncertain effects; querying"
                        + " never replays a write. PREPARED/UNKNOWN is not success.",
                operation,
                false,
                (context, args) ->
                        business.invoke(context, args.path("operation_id").asText(), false, true),
                result);
    }
}
