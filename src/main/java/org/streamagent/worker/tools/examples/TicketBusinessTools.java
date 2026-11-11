package org.streamagent.worker.tools.examples;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.streamagent.domain.tools.ToolFailure;
import org.streamagent.worker.tools.ToolRegistry;

/**
 * The business caller prepares immutable operations; the model may only select an authorized
 * operation.
 */
public final class TicketBusinessTools {
    private static final String OPERATION_INPUT =
            """
            {"type":"object","properties":{"operation_id":{"type":"string","pattern":"^[A-Za-z0-9_-]{1,64}$"}},"required":["operation_id"],"additionalProperties":false}
            """;
    private static final String RECEIPT =
            """
            {"type":"object","properties":{
              "schema_version":{"type":"integer","const":1},
              "operation_id":{"type":"string","pattern":"^[A-Za-z0-9_-]{1,64}$"},
              "resource_type":{"type":"string","const":"ticket"},
              "resource_id":{"type":"string","pattern":"^[A-Za-z0-9_-]{1,64}$"},
              "request_hash":{"type":"string","pattern":"^[a-f0-9]{64}$"},
              "outcome":{"type":"string","enum":["PREPARED","APPLIED"]},
              "receipt_id":{"type":"string","maxLength":128}},
             "required":["schema_version","operation_id","resource_type","resource_id","request_hash","outcome","receipt_id"],"additionalProperties":false}
            """;

    public TicketBusinessTools(
            ToolRegistry registry, ReferenceBusinessClient client, ObjectMapper json)
            throws Exception {
        registry.register(
                "example_ticket_get",
                "Read a ticket the verified caller is allowed to access.",
                json.readTree(
                        """
                        {"type":"object","properties":{"ticket_id":{"type":"string","pattern":"^[A-Za-z0-9_-]{1,64}$"}},"required":["ticket_id"],"additionalProperties":false}
                        """),
                false,
                (context, args) -> client.call(context, "/tickets/get", args, false),
                json.readTree(
                        """
                        {"type":"object","properties":{"ticket_id":{"type":"string","maxLength":64},"status":{"type":"string","maxLength":64},"summary":{"type":"string","maxLength":3000}},"required":["ticket_id","status","summary"],"additionalProperties":false}
                        """));
        var validator = new org.streamagent.domain.tools.ResultValidator(json.readTree(RECEIPT));
        registry.register(
                "example_ticket_operation_get",
                "Read an authorized operation receipt. APPLIED confirms the business write;"
                        + " PREPARED is not business success.",
                json.readTree(OPERATION_INPUT),
                false,
                (context, args) ->
                        checked(
                                client.call(context, "/operations/get", args, false),
                                args.path("operation_id").asText(),
                                validator,
                                json,
                                false),
                json.readTree(RECEIPT));
        registry.register(
                "example_ticket_add_note",
                "Apply a previously prepared, authorized note operation. Cannot create an operation"
                    + " or change its ticket/payload. Query the receipt after uncertain outcomes"
                    + " before deciding to retry.",
                json.readTree(OPERATION_INPUT),
                true,
                (context, args) -> {
                    String operation = args.path("operation_id").asText();
                    var before =
                            checked(
                                    client.call(context, "/operations/get", args, false),
                                    operation,
                                    validator,
                                    json,
                                    false);
                    if (before.path("outcome").asText().equals("APPLIED")) return before;
                    var after =
                            checked(
                                    client.applyTicketOperation(context, operation),
                                    operation,
                                    validator,
                                    json,
                                    true);
                    if (!after.path("outcome").asText().equals("APPLIED")
                            || !before.path("resource_id").equals(after.path("resource_id"))
                            || !before.path("request_hash").equals(after.path("request_hash")))
                        throw new ToolFailure("business_receipt_mismatch", true);
                    return after;
                },
                json.readTree(RECEIPT));
    }

    private static JsonNode checked(
            JsonNode receipt,
            String operation,
            org.streamagent.domain.tools.ResultValidator validator,
            ObjectMapper json,
            boolean uncertain) {
        try {
            validator.validate(receipt, json, 8000);
            boolean applied = receipt.path("outcome").asText().equals("APPLIED"),
                    missingReceipt = receipt.path("receipt_id").asText().isBlank();
            if (!operation.equals(receipt.path("operation_id").asText())
                    || applied && missingReceipt
                    || !applied && !missingReceipt) throw new IllegalArgumentException();
            return receipt;
        } catch (Exception invalid) {
            throw new ToolFailure("business_receipt_mismatch", uncertain);
        }
    }
}
