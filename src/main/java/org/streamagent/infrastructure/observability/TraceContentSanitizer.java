package org.streamagent.infrastructure.observability;

import com.fasterxml.jackson.databind.*;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.streamagent.domain.model.AiContentSanitizer;

import java.util.*;
import java.util.regex.Pattern;

/**
 * Conservative built-in credential redaction. Not a substitute for business-specific privacy
 * policy.
 */
@Component
@ConditionalOnProperty(name = "agent.observability.ai.sanitizer", havingValue = "builtin")
public final class TraceContentSanitizer implements AiContentSanitizer {
    private static final ObjectMapper JSON =
            new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Pattern
            KEY =
                    Pattern.compile(
                            "(?i).*(password|passwd|secret|credential|authorization|cookie|api[_-]?key|access[_-]?token|refresh[_-]?token|id[_-]?token|private[_-]?key).*"),
            ASSIGN =
                    Pattern.compile(
                            "(?i)([\\\"']?(?:password|passwd|client[_-]?secret|api[_-]?key|access[_-]?token|refresh[_-]?token|authorization|cookie)[\\\"']?\\s*[:=]\\s*)(?:\\\"[^\\\"]*\\\"|'[^']*'|[^\\s,;}]+)"),
            TOKEN =
                    Pattern.compile(
                            "(?i)\\b(?:Bearer\\s+[A-Za-z0-9._~+/-]+=*|GOCSPX-[A-Za-z0-9_-]+|(?:sk-|ghp_|github_pat_|gho_)[A-Za-z0-9_-]{8,}|eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+)"),
            PEM =
                    Pattern.compile(
                            "(?s)-----BEGIN [^-]*PRIVATE KEY-----.*?-----END [^-]*PRIVATE"
                                    + " KEY-----"),
            EMAIL =
                    Pattern.compile(
                            "[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}"),
            HIDDEN =
                    Pattern.compile(
                            "(?is)<(?:think|analysis|reasoning)>.*?</(?:think|analysis|reasoning)>");
    private static final Set<String> PRIVATE =
            Set.of("reasoning", "reasoning_content", "analysis", "thinking", "chain_of_thought");

    private String text(String value) {
        String s = PEM.matcher(value).replaceAll("[REDACTED_PRIVATE_KEY]");
        s = HIDDEN.matcher(s).replaceAll("[OMITTED_REASONING]");
        s = TOKEN.matcher(s).replaceAll("[REDACTED_TOKEN]");
        s = ASSIGN.matcher(s).replaceAll("$1[REDACTED]");
        return EMAIL.matcher(s).replaceAll("[REDACTED_EMAIL]");
    }

    private JsonNode clean(JsonNode n) {
        if (n.isObject()) {
            var out = JSON.createObjectNode();
            n.fields()
                    .forEachRemaining(
                            e -> {
                                String key = e.getKey();
                                out.set(
                                        key,
                                        KEY.matcher(key).matches()
                                                ? JSON.getNodeFactory().textNode("[REDACTED]")
                                                : PRIVATE.contains(key.toLowerCase(Locale.ROOT))
                                                        ? JSON.getNodeFactory()
                                                                .textNode("[OMITTED_REASONING]")
                                                        : clean(e.getValue()));
                            });
            return out;
        }
        if (n.isArray()) {
            var out = JSON.createArrayNode();
            n.forEach(v -> out.add(clean(v)));
            return out;
        }
        if (n.isTextual()) {
            String s = n.asText();
            try {
                var embedded = JSON.readTree(s);
                if (embedded != null && (embedded.isObject() || embedded.isArray()))
                    return JSON.getNodeFactory().textNode(clean(embedded).toString());
            } catch (Exception ignored) {
            }
            return JSON.getNodeFactory().textNode(text(s));
        }
        return n;
    }

    @Override
    public String sanitize(String direction, String content) {
        if (content == null || content.length() > 2000000) return null;
        if (Pattern.compile(
                        "(?is)<(?:think|analysis|reasoning)>(?:(?!</(?:think|analysis|reasoning)>).)*$")
                .matcher(content)
                .find()) return null;
        try {
            var n = JSON.readTree(content);
            if (n != null) return clean(n).toString();
        } catch (Exception ignored) {
        }
        return text(content);
    }
}
