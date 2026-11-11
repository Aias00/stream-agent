package org.streamagent.domain.model;

/**
 * Application-owned redaction policy. Return null to omit content; never return credentials or raw
 * private data.
 */
@FunctionalInterface
public interface AiContentSanitizer {
    String sanitize(String direction, String content);
}
