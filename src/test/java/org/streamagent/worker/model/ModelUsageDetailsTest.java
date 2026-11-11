package org.streamagent.worker.model;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.api.Test;

class ModelUsageDetailsTest {
    final ObjectMapper json = new ObjectMapper();

    @Test
    void totalsOnlyFramesKeepKnownCachesAndDoNotRetainProviderContent() throws Exception {
        var details = new ModelUsageDetails();
        var first =
                details.merge(
                        json.readTree(
                                "{\"prompt_tokens\":100,\"completion_tokens\":1,\"prompt_tokens_details\":{\"cached_tokens\":80},\"cache_write_input_tokens\":0,\"private_content\":\"secret\"}"));
        assertEquals(80, first.path("prompt_tokens_details").path("cached_tokens").asInt());
        var last = details.merge(json.readTree("{\"prompt_tokens\":100,\"completion_tokens\":2}"));
        assertEquals(80, last.path("prompt_tokens_details").path("cached_tokens").asInt());
        assertEquals(0, last.path("cache_write_input_tokens").asInt());
        assertEquals(2, last.path("completion_tokens").asInt());
        assertFalse(last.toString().contains("secret"));
        var independent =
                new ModelUsageDetails()
                        .merge(json.readTree("{\"prompt_tokens\":100,\"completion_tokens\":2}"));
        assertTrue(independent.path("prompt_tokens_details").isMissingNode());
    }

    @Test
    void explicitNewOrInvalidCountersTakePrecedenceOverOldValues() throws Exception {
        var details = new ModelUsageDetails();
        details.merge(
                json.readTree(
                        "{\"prompt_tokens\":100,\"completion_tokens\":1,\"prompt_cache_hit_tokens\":80}"));
        var changed =
                details.merge(
                        json.readTree(
                                "{\"prompt_tokens\":100,\"completion_tokens\":2,\"input_tokens_details\":{\"cached_tokens\":90}}"));
        assertEquals(90, changed.path("prompt_tokens_details").path("cached_tokens").asInt());
        var invalid =
                details.merge(
                        json.readTree(
                                "{\"prompt_tokens\":100,\"completion_tokens\":3,\"cache_read_input_tokens\":-1}"));
        assertTrue(invalid.path("prompt_tokens_details").path("cached_tokens").isNull());
        var after = details.merge(json.readTree("{\"prompt_tokens\":100,\"completion_tokens\":4}"));
        assertTrue(after.path("prompt_tokens_details").path("cached_tokens").isNull());
    }

    @Test
    void ticketAccumulatesDetailsOnTheSameCallAcrossFrames() throws Exception {
        var ticket = new ModelBudget.Ticket(null);
        ticket.usage(
                json.readTree(
                        "{\"prompt_tokens\":100,\"completion_tokens\":1,\"cache_read_input_tokens\":80}"));
        ticket.usage(json.readTree("{\"prompt_tokens\":100,\"completion_tokens\":2}"));
        var field = ModelBudget.Ticket.class.getDeclaredField("usageDetails");
        field.setAccessible(true);
        var merged =
                ((ModelUsageDetails) field.get(ticket))
                        .merge(json.readTree("{\"prompt_tokens\":100,\"completion_tokens\":3}"));
        assertEquals(80, merged.path("prompt_tokens_details").path("cached_tokens").asInt());
    }
}
