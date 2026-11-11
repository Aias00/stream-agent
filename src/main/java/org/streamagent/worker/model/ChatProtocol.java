package org.streamagent.worker.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.http.codec.ServerSentEvent;

import java.util.List;
import java.util.Map;

/** Protocol conversion only. Each prepared request owns its decoder and conversion context. */
interface ChatProtocol {
    Prepared prepare(Map<String, Object> canonicalRequest, ObjectMapper mapper);

    record Prepared(String path, Map<String, String> headers, JsonNode body, Decoder decoder) {}

    interface Decoder {
        List<JsonNode> accept(ServerSentEvent<String> frame);

        List<JsonNode> finish();

        /**
         * Validated provider usage, including a failed terminal frame; never implies successful
         * completion.
         */
        default JsonNode usage() {
            return com.fasterxml.jackson.databind.node.MissingNode.getInstance();
        }

        /** Legacy Chat completion marker, kept out of untrusted provider JSON. */
        default boolean completed() {
            return false;
        }

        /** Transport stop marker, not a substitute for validating a successful source turn. */
        boolean terminalFrame(ServerSentEvent<String> frame);
    }
}
