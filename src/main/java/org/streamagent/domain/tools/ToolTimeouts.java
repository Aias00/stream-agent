package org.streamagent.domain.tools;

/** Shared attempt boundary; caller/run deadlines may shorten every invocation. */
public final class ToolTimeouts {
    private ToolTimeouts() {}

    public static final long MAX_ATTEMPT_MS = 600000;

    /** Defaults remain short; long tools require explicit overrides. */
    public static final long MAX_DEFAULT_MS = 60000;
}
