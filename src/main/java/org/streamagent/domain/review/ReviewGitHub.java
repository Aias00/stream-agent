package org.streamagent.domain.review;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Only the business adapter has credentials; models never receive an HTTP client or write token.
 */
public interface ReviewGitHub {
    JsonNode get(String path);

    JsonNode post(String path, JsonNode body);
}
