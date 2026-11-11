package org.streamagent.domain.access;

/** Fixed public codes only; never expose credentials, SQL or schema validation data. */
public final class ApiProblem extends RuntimeException {
    public final int status;
    public final String code;
    public final java.util.Map<String, Object> capacity;

    public ApiProblem(int status, String code) {
        this(status, code, null);
    }

    public ApiProblem(int status, String code, java.util.Map<String, Object> capacity) {
        super(code);
        this.status = status;
        this.code = code;
        this.capacity = capacity == null ? null : java.util.Map.copyOf(capacity);
    }
}
