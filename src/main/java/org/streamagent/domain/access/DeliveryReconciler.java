package org.streamagent.domain.access;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Objects;

/**
 * Trusted deployment SPI for strictly read-only external delivery reconciliation. Implementations
 * may only query external systems to confirm whether an already-started delivery took effect; they
 * must never re-issue or retry external writes.
 */
public interface DeliveryReconciler {
    /**
     * Registered delivery tool key in {@code tool@version} form, e.g. {@code
     * github_review_submit@1}.
     */
    String toolKey();

    /**
     * Strictly read-only remote lookup executed outside any database transaction. Never perform
     * external write requests here.
     */
    Outcome reconcile(Context ctx);

    /**
     * Optional business-side projection hook invoked inside the short settlement transaction right
     * before {@code agent_delivery_tool_call} transitions to {@code COMPLETED}. Return {@code null}
     * to proceed with committing {@code COMPLETED}/{@code RECONCILED}, or a non-blank hold code to
     * abort settlement and transition reconciliation to {@code HELD} without modifying {@code
     * agent_delivery_tool_call}.
     */
    default String onMatched(Context ctx, JsonNode receiptJson) {
        return null;
    }

    record Context(
            String operationId,
            String taskId,
            String clientId,
            String tool,
            String version,
            String operation,
            String resource,
            JsonNode requestJson,
            long startedAt) {}

    sealed interface Outcome {
        record Matched(JsonNode receiptJson) implements Outcome {
            public Matched {
                Objects.requireNonNull(receiptJson, "receiptJson");
            }
        }

        record NotFound(String code) implements Outcome {
            public NotFound {
                Objects.requireNonNull(code, "code");
            }
        }

        record RetryLater(String code) implements Outcome {
            public RetryLater {
                Objects.requireNonNull(code, "code");
            }
        }

        record Hold(String code) implements Outcome {
            public Hold {
                Objects.requireNonNull(code, "code");
            }
        }
    }
}
