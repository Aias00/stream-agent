package org.streamagent.domain.access;

/** Fixed public codes only; never expose credentials, SQL or schema validation data. */
public final class ApiProblem extends RuntimeException {
    public final int status;
    public final String code;
    public ApiProblem(int status,String code){super(code);this.status=status;this.code=code;}
}
