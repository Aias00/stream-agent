package org.streamagent.domain.model;

/** Finite wire diagnostics only; never contains provider text, arguments or reasoning. */
public final class ModelProtocolViolation extends IllegalStateException {
    private final String reason;

    public ModelProtocolViolation(String reason) {
        super("invalid model protocol");
        if (!java.util.Set.of(
                        "CONFLICTING_FINISH_REASON",
                        "UNSUPPORTED_FINISH_REASON",
                        "DELTA_AFTER_COMPLETION",
                        "MISSING_TURN_COMPLETION",
                        "INCOMPLETE_TOOL_TURN",
                        "MISSING_TOOL_INDEX",
                        "INVALID_TOOL_INDEX_TYPE",
                        "TOOL_INDEX_OUT_OF_RANGE",
                        "AMBIGUOUS_TOOL_INDEX")
                .contains(reason)) throw new IllegalArgumentException();
        this.reason = reason;
    }

    public String reason() {
        return reason;
    }
}
