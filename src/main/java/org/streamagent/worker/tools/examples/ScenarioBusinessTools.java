package org.streamagent.worker.tools.examples;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.streamagent.domain.tools.ResultValidator;
import org.streamagent.domain.tools.ToolFailure;
import org.streamagent.worker.tools.*;

import java.util.List;

/**
 * Three reference domains; the execution kernel still only sees ordinary tools and verified
 * receipts.
 */
public final class ScenarioBusinessTools {
    private record Binding(
            String tool,
            String query,
            String kind,
            String resource,
            String success,
            String rejection) {}

    private static final String INPUT =
            """
            {"type":"object","properties":{"operation_id":{"type":"string","pattern":"^[A-Za-z0-9_-]{1,64}$"}},"required":["operation_id"],"additionalProperties":false}
            """;
    private static final String RECEIPT =
            """
            {"type":"object","properties":{
              "schema_version":{"type":"integer","const":1},"operation_id":{"type":"string","pattern":"^[A-Za-z0-9_-]{1,64}$"},
              "operation_kind":{"type":"string"},"resource_type":{"type":"string"},
              "resource_id":{"type":"string","pattern":"^[A-Za-z0-9_-]{1,64}$"},"request_hash":{"type":"string","pattern":"^[a-f0-9]{64}$"},
              "outcome":{"type":"string"},"receipt_id":{"type":"string","maxLength":128},"reason":{"type":"string","maxLength":64}},
             "required":["schema_version","operation_id","operation_kind","resource_type","resource_id","request_hash","outcome","receipt_id","reason"],"additionalProperties":false}
            """;

    public ScenarioBusinessTools(
            ToolRegistry registry, ReferenceBusinessClient client, ObjectMapper json)
            throws Exception {
        for (var binding :
                List.of(
                        new Binding(
                                "example_resource_reserve",
                                "example_resource_operation_get",
                                "resource_reserve",
                                "resource",
                                "APPLIED",
                                "resource_unavailable"),
                        new Binding(
                                "example_notification_send",
                                "example_notification_operation_get",
                                "notification_send",
                                "recipient",
                                "QUEUED",
                                ""),
                        new Binding(
                                "example_quota_consume",
                                "example_quota_operation_get",
                                "quota_consume",
                                "quota",
                                "APPLIED",
                                "quota_exceeded"))) {
            ObjectNode schema = (ObjectNode) json.readTree(RECEIPT);
            var properties = (ObjectNode) schema.path("properties");
            ((ObjectNode) properties.path("operation_kind")).put("const", binding.kind());
            ((ObjectNode) properties.path("resource_type")).put("const", binding.resource());
            ((ObjectNode) properties.path("outcome"))
                    .putArray("enum")
                    .add("PREPARED")
                    .add(binding.success())
                    .add("REJECTED");
            var validator = new ResultValidator(schema);
            registry.register(
                    binding.query(),
                    "Query an authorized "
                            + binding.kind()
                            + " operation receipt. PREPARED is not success; QUEUED never means"
                            + " delivered.",
                    json.readTree(INPUT),
                    false,
                    (context, args) ->
                            checked(
                                    client.scenarioOperation(
                                            context,
                                            args.path("operation_id").asText(),
                                            binding.kind(),
                                            false),
                                    args.path("operation_id").asText(),
                                    binding,
                                    validator,
                                    json,
                                    false),
                    schema);
            registry.register(
                    binding.tool(),
                    "Apply only an explicitly requested, previously prepared "
                            + binding.kind()
                            + " operation. No model-defined payload. Reconcile uncertain results; "
                            + binding.success()
                            + " is the positive business outcome.",
                    json.readTree(INPUT),
                    true,
                    (context, args) -> {
                        String operation = args.path("operation_id").asText();
                        var before =
                                checked(
                                        client.scenarioOperation(
                                                context, operation, binding.kind(), false),
                                        operation,
                                        binding,
                                        validator,
                                        json,
                                        false);
                        if (!before.path("outcome").asText().equals("PREPARED")) return before;
                        var after =
                                checked(
                                        client.scenarioOperation(
                                                context, operation, binding.kind(), true),
                                        operation,
                                        binding,
                                        validator,
                                        json,
                                        true);
                        if (after.path("outcome").asText().equals("PREPARED")
                                || !before.path("resource_id").equals(after.path("resource_id"))
                                || !before.path("request_hash").equals(after.path("request_hash")))
                            throw new ToolFailure("business_receipt_mismatch", true);
                        return after;
                    },
                    schema);
        }
    }

    private static JsonNode checked(
            JsonNode value,
            String operation,
            Binding binding,
            ResultValidator validator,
            ObjectMapper json,
            boolean uncertain) {
        try {
            validator.validate(value, json, 8000);
            boolean pending = value.path("outcome").asText().equals("PREPARED"),
                    rejected = value.path("outcome").asText().equals("REJECTED");
            String reason = value.path("reason").asText();
            if (!operation.equals(value.path("operation_id").asText())
                    || pending != value.path("receipt_id").asText().isBlank()
                    || rejected
                            && (binding.rejection().isEmpty()
                                    || !reason.equals(binding.rejection()))
                    || !rejected && !reason.isEmpty()) throw new IllegalArgumentException();
            return value;
        } catch (Exception invalid) {
            throw new ToolFailure("business_receipt_mismatch", uncertain);
        }
    }
}
