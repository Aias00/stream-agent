package org.streamagent.infrastructure.execution;

/** Advisory notification for committed terminal runs. Implementations must return immediately. */
public interface TerminalRunHints {
    void committed();
}
