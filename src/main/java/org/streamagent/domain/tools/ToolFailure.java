package org.streamagent.domain.tools;

public final class ToolFailure extends RuntimeException {
    private final String code;
    private final boolean uncertain;

    public ToolFailure(String code, boolean uncertain) {
        super(code);
        if (!code.matches("[a-z_]{1,64}"))
            throw new IllegalArgumentException("invalid tool error category");
        this.code = code;
        this.uncertain = uncertain;
    }

    public String code() {
        return code;
    }

    public boolean uncertain() {
        return uncertain;
    }
}
