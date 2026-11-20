package org.streamagent.worker.engine;

import java.util.Locale;

/** Wire protocols supported by the host-side keyless {@link RunModelProxy}. */
public enum ProxyProtocol {
    OPENAI_CHAT("openai-chat", "/v1"),
    OPENAI_RESPONSES("openai-responses", "/v1"),
    ANTHROPIC_MESSAGES("anthropic", "/v1"),
    GEMINI_GENERATE("gemini", "/v1beta");

    private final String id;
    private final String localBasePath;

    ProxyProtocol(String id, String localBasePath) {
        this.id = id;
        this.localBasePath = localBasePath;
    }

    public String id() {
        return id;
    }

    public String localBasePath() {
        return localBasePath;
    }

    public static ProxyProtocol fromModelProtocol(String protocol) {
        if (protocol == null)
            throw new IllegalArgumentException("engine proxy protocol unavailable");
        return switch (protocol.trim().toLowerCase(Locale.ROOT)) {
            case "openai-chat" -> OPENAI_CHAT;
            case "openai-responses" -> OPENAI_RESPONSES;
            case "anthropic" -> ANTHROPIC_MESSAGES;
            case "gemini" -> GEMINI_GENERATE;
            default -> throw new IllegalArgumentException("engine proxy protocol unavailable");
        };
    }
}
