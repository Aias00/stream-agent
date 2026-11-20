package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.streamagent.worker.engine.ProxyUsageParser;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

class ProxyUsageParserTest {
    ProxyUsageParser parse(String text) {
        var p = new ProxyUsageParser(new ObjectMapper());
        for (byte b : text.getBytes(StandardCharsets.UTF_8))
            p.accept(ByteBuffer.wrap(new byte[] {b}));
        return p;
    }

    String usage =
            "data:"
                + " {\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":3,\"prompt_tokens_details\":{\"cached_tokens\":2}}}\r\n\r\n";

    @Test
    void splitUtf8CrLfAndContentDoNotAffectUsage() {
        var result =
                parse(
                                "data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\n\n"
                                        + usage
                                        + "data: [DONE]\n\n")
                        .finish();
        assertTrue(result.valid());
        assertTrue(result.done());
        assertEquals(10L, result.input());
        assertEquals(3L, result.output());
        assertEquals(2L, result.cacheRead());
    }

    @Test
    void missingUsageNeverBecomesZero() {
        var result = parse("data: [DONE]\n\n").finish();
        assertTrue(result.valid());
        assertNull(result.input());
        assertNull(result.output());
    }

    @Test
    void duplicateMalformedAndTruncatedUsageAreNotAuthoritative() {
        for (String text :
                new String[] {
                    usage + usage,
                    usage + "data: {",
                    "data: {\"usage\":{\"prompt_tokens\":-1,\"completion_tokens\":3}}\n\n",
                    usage + "data: [DONE]\n\ndata: {}\n\n"
                }) assertFalse(parse(text).finish().valid());
    }

    @Test
    void oversizedRecordsAreBounded() {
        assertFalse(parse("data: " + "x".repeat(70000) + "\n\n").finish().valid());
    }

    @Test
    void diagnosticObservationsWhitelistOnlyAndNeverConvertInvalidUsageIntoSuccess() {
        var parser =
                parse(
                        "data:"
                            + " {\"choices\":[{\"finish_reason\":\"SECRET_REASON\",\"delta\":{\"content\":\"SECRET_BODY\"}}]}\n\n");
        assertEquals("other", parser.observation().finishReason());
        assertFalse(parser.observation().toString().contains("SECRET"));
        assertNull(parser.finish().input());
        assertNull(parser.finish().output());
        var error = parse("data: {\"error\":{\"message\":\"SECRET_ERROR\"}}\n\n");
        assertTrue(error.observation().errorKey());
        assertFalse(error.observation().valid());
        assertFalse(error.observation().toString().contains("SECRET"));
        assertFalse(parse("data: {\"choices\":").observation().valid());
    }
}
