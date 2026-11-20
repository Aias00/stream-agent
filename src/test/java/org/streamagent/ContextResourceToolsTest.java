package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.access.ApiProblem;
import org.streamagent.domain.access.ContextResources;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.worker.tools.ContextResourceTools;
import org.streamagent.worker.tools.ToolRegistry;

import java.util.*;

/**
 * Verifies generic non-Git context_resource_read and context_resource_search tools and isolation.
 */
class ContextResourceToolsTest {

    @Test
    void paginatesUnicodeTextAndSearchesBoundAttachmentsWhileBlockingUnboundResources()
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var resources = ContextResourcesTest.resources(f);

            // Upload one bound large unicode document and one unbound document.
            String boundText =
                    "Header line\n"
                            + "汉".repeat(5000)
                            + "\nNeedle target line alpha\n"
                            + "Middle text\n"
                            + "Needle target line beta\n";
            var boundMeta =
                    resources.upload(
                            caller,
                            "bound-doc",
                            new ContextResources.Upload("report.md", "text/markdown", boundText));
            var unboundMeta =
                    resources.upload(
                            caller,
                            "unbound-doc",
                            new ContextResources.Upload(
                                    "secret.txt", "text/plain", "Secret unbound content"));

            var ref =
                    new ContextResources.Ref(
                            (String) boundMeta.get("resource_id"),
                            ((Number) boundMeta.get("revision")).longValue(),
                            (String) boundMeta.get("sha256"));
            String taskId =
                    (String)
                            f.tasks
                                    .submit(
                                            caller,
                                            "ctx-tools-task",
                                            ContextResourcesTest.request(f, ref))
                                    .get("id");
            var run = ContextResourcesTest.run(f, taskId);

            // 1. Register ContextResourceTools and confirm both are service-scoped read-only tools.
            var registry =
                    new ToolRegistry(
                            new ToolSettings(
                                    true,
                                    false,
                                    List.of("context_resource_read", "context_resource_search"),
                                    8,
                                    3,
                                    20000,
                                    8000,
                                    24000,
                                    ""),
                            f.base.store,
                            null,
                            null,
                            ApiPlatformTest.JSON);
            new ContextResourceTools(registry, resources, ApiPlatformTest.JSON);
            assertTrue(registry.isReadOnly("context_resource_read"));
            assertTrue(registry.isReadOnly("context_resource_search"));

            // 2. Paginate through the entire bound document via readPage without losing unicode.
            int offset = 0;
            var reassembled = new StringBuilder();
            while (true) {
                var page = resources.readPage(run, ref.resource_id(), offset, 2000, () -> {});
                assertEquals(ref.resource_id(), page.get("resource_id"));
                assertEquals(ref.sha256(), page.get("sha256"));
                assertEquals("report.md", page.get("name"));
                assertTrue(
                        ApiPlatformTest.JSON.writeValueAsBytes(page).length <= 15000,
                        "page must stay within direct MCP UTF-8 budget");
                reassembled.append(page.get("text"));
                int next = ((Number) page.get("next_offset")).intValue();
                assertTrue(next > offset);
                if (!Boolean.TRUE.equals(page.get("has_more"))) break;
                offset = next;
            }
            assertEquals(boundText, reassembled.toString());

            // 3. Search literal text in the bound document.
            var found = resources.searchText(run, ref.resource_id(), "Needle target", () -> {});
            assertEquals(false, found.get("truncated"));
            @SuppressWarnings("unchecked")
            var matches = (List<Map<String, Object>>) found.get("matches");
            assertEquals(2, matches.size());
            assertEquals(3, ((Number) matches.get(0).get("line")).intValue());
            assertTrue(((String) matches.get(0).get("text")).contains("Needle target line alpha"));
            assertEquals(5, ((Number) matches.get(1).get("line")).intValue());
            assertTrue(((String) matches.get(1).get("text")).contains("Needle target line beta"));

            // 4. Unbound attachment must be refused with 404 CONTEXT_RESOURCE_NOT_FOUND.
            String unboundId = (String) unboundMeta.get("resource_id");
            assertEquals(
                    "CONTEXT_RESOURCE_NOT_FOUND",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> resources.readPage(run, unboundId, 0, 1000, () -> {}))
                            .code);
            assertEquals(
                    "CONTEXT_RESOURCE_NOT_FOUND",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> resources.searchText(run, unboundId, "Secret", () -> {}))
                            .code);
        }
    }
}
