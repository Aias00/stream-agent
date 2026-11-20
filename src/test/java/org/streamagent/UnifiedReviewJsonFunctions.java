package org.streamagent;

import com.fasterxml.jackson.databind.ObjectMapper;

/** MySQL JSON scalar functions for the isolated H2 controller fixture only. */
public final class UnifiedReviewJsonFunctions {
    private static final ObjectMapper JSON = new ObjectMapper();

    public static String extract(String value, String path) throws Exception {
        if (value == null) return null;
        var node = JSON.readTree(value).path(path.substring(2));
        return node.isMissingNode() ? null : node.toString();
    }

    public static String sha2(String value, int bits) throws Exception {
        if (bits != 256) throw new IllegalArgumentException("fixture supports SHA256");
        return value == null
                ? null
                : java.util.HexFormat.of()
                        .formatHex(
                                java.security.MessageDigest.getInstance("SHA-256")
                                        .digest(
                                                value.getBytes(
                                                        java.nio.charset.StandardCharsets.UTF_8)));
    }

    public static String unquote(String value) throws Exception {
        return value == null ? null : JSON.readTree(value).asText();
    }
}
