package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;

import java.util.*;

class ContextResourceExecutionsTest {
    @Test
    void everyWorkflowLeafInheritsFrozenResourcesAfterDeleteAndKeyRotation() throws Exception {
        try (var f = new ExecutionTasksTest.Fixture()) {
            var resources = ContextResourcesTest.resources(f);
            ReflectionTestUtils.setField(f.executions, "contextResources", resources);
            f.publish(f.workflow());
            var ref =
                    ContextResourcesTest.ref(
                            resources.upload(
                                    f.caller,
                                    "resume",
                                    ContextResourcesTest.text("frozen interview resume")));
            var input = ExecutionTasksTest.JSON.valueToTree(Map.of("text", "hello"));
            var request =
                    new ExecutionTasks.Request("chain", "1", input, null, null, null, List.of(ref));
            String workflow =
                    (String) f.executions.submit(f.caller, "interview", request, "").get("id");
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_workflow_context", Integer.class));
            resources.delete(f.caller, ref.resource_id());
            assertEquals(
                    workflow, f.executions.submit(f.caller, "interview", request, "").get("id"));
            f.access.revoke("alpha", f.credential.credential().id(), "test");
            f.flows.scan();
            assertEquals(
                    "frozen interview resume",
                    resources
                            .forRun(f.base.store.run(f.run(f.child(workflow, "first"))))
                            .getFirst()
                            .text());
            f.complete(workflow, "first", "{\"answer\":\"next\"}");
            f.flows.scan();
            var second = ContextResourcesTest.resources(f);
            assertEquals(
                    ref,
                    second.forRun(f.base.store.run(f.run(f.child(workflow, "result"))))
                            .getFirst()
                            .ref());
            assertEquals(
                    2,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_task_context", Integer.class));
            var fresh = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            assertEquals(
                    410,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.executions.submit(fresh, "new-interview", request, ""))
                            .status);
            long revision =
                    ((Number) f.executions.view(fresh, workflow).get("revision")).longValue();
            f.executions.cancel(fresh, workflow, revision, "cancel");
            assertEquals(
                    1, second.forRun(f.base.store.run(f.run(f.child(workflow, "result")))).size());
        }
    }

    @Test
    void missingAndEmptyReferencesKeepLegacyV3RequestFingerprintAndPayload() throws Exception {
        try (var f = new ExecutionTasksTest.Fixture()) {
            var resources = ContextResourcesTest.resources(f);
            ReflectionTestUtils.setField(f.executions, "contextResources", resources);
            f.publish(f.single("1"));
            var plain = f.request("answer", "1", "hello");
            var legacy =
                    ExecutionTasksTest.JSON.valueToTree(
                            Map.of(
                                    "capabilityId",
                                    "answer",
                                    "capabilityVersion",
                                    "1",
                                    "input",
                                    Map.of("text", "hello"),
                                    "businessReference",
                                    Map.of()));
            assertEquals(legacy, ExecutionTasksTest.JSON.valueToTree(plain));
            String id = (String) f.executions.submit(f.caller, "old", plain, "").get("id");
            var body =
                    ExecutionTasksTest.JSON.valueToTree(
                            Map.of(
                                    "capability_id",
                                    "answer",
                                    "capability_version",
                                    "1",
                                    "input",
                                    Map.of("text", "hello"),
                                    "context_refs",
                                    List.of()));
            assertEquals(
                    id,
                    f.executions.submit(f.caller, "old", f.executions.request(body), "").get("id"));
            var ref =
                    ContextResourcesTest.ref(
                            resources.upload(
                                    f.caller, "new", ContextResourcesTest.text("context")));
            assertEquals(
                    409,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.executions.submit(
                                                    f.caller,
                                                    "old",
                                                    new ExecutionTasks.Request(
                                                            "answer",
                                                            "1",
                                                            plain.input(),
                                                            null,
                                                            null,
                                                            null,
                                                            List.of(ref)),
                                                    ""))
                            .status);
        }
    }
}
