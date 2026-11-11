package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.access.AgentTaskPolicy;
import org.streamagent.domain.context.*;
import org.streamagent.domain.resources.ResourceSnapshots;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.worker.tools.*;

import java.nio.file.Path;
import java.util.*;

class ResourceToolContractTest {
    @Test
    void publishedReviewContractsMatchInstalledReadOnlyTools() throws Exception {
        var json = new ObjectMapper();
        var settings =
                new ToolSettings(
                        true,
                        false,
                        List.of(
                                "resource_list",
                                "resource_read",
                                "resource_search",
                                "resource_diff"),
                        256,
                        256,
                        3000000,
                        16000,
                        64000,
                        "");
        var registry =
                new ToolRegistry(
                        settings,
                        mock(DurableStore.class),
                        mock(KnowledgeService.class),
                        mock(MemoryService.class),
                        json);
        new ResourceTools(registry, mock(ResourceSnapshots.class), json);
        var policy =
                json.readValue(
                        Path.of("examples/repo-triage/tool-policy-v10.json").toFile(),
                        AgentTaskPolicy.class);
        for (var contract : policy.tools())
            assertEquals(
                    contract.contractHash(),
                    registry.catalog().stream()
                            .filter(d -> d.name().equals(contract.name()))
                            .findFirst()
                            .orElseThrow()
                            .contractHash());
    }
}
