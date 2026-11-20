package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** Explicitly selected by the Linux harness; normal Maven discovery excludes this fixture. */
class PiContainerFaultFixture extends PiHttpIntegrationTest {
    @Autowired JdbcTemplate db;

    @Test
    void killedPiPublishesTypedFailureAndWorkerAcceptsNextTask() throws Exception {
        fault(false);
    }

    @Test
    void realOomIsClassifiedAndWorkerAcceptsNextTask() throws Exception {
        fault(true);
    }

    void fault(boolean oom) throws Exception {
        var client = client();
        waiting = new CountDownLatch(1);
        int before = cancelled.get();
        String task = submit(client, "fault-container", "wait-cancel");
        assertTrue(waiting.await(15, TimeUnit.SECONDS));
        var physical =
                db.queryForMap(
                        "SELECT e.execution_id,e.container_id FROM agent_sandbox_execution e JOIN"
                                + " agent_api_task t ON t.run_id=e.run_id WHERE t.task_id=? AND"
                                + " e.status='RUNNING'",
                        task);
        String container = physical.get("container_id").toString();
        var docker = new EngineContainerRecoveryTest();
        Process events = null, injector = null;
        try {
            if (oom) {
                assertEquals(
                        "536870912|536870912||false",
                        docker.docker(
                                "inspect",
                                "--format",
                                "{{.HostConfig.Memory}}|{{.HostConfig.MemorySwap}}|{{.HostConfig.PidMode}}|{{.HostConfig.Privileged}}",
                                container));
                events =
                        new ProcessBuilder(
                                        "docker",
                                        "events",
                                        "--since",
                                        "30s",
                                        "--filter",
                                        "container=" + container,
                                        "--filter",
                                        "event=oom",
                                        "--format",
                                        "{{.Action}}")
                                .redirectError(ProcessBuilder.Redirect.DISCARD)
                                .start();
                Process observer = events;
                var observed =
                        new FutureTask<String>(
                                () ->
                                        new java.io.BufferedReader(
                                                        new java.io.InputStreamReader(
                                                                observer.getInputStream(),
                                                                java.nio.charset.StandardCharsets
                                                                        .UTF_8))
                                                .readLine());
                Thread.ofVirtual().start(observed);
                String pressure =
                        "const"
                            + " fs=require('node:fs');fs.writeFileSync('/proc/1/oom_score_adj','1000');const"
                            + " chunks=[];setInterval(()=>chunks.push(Buffer.alloc(8*1024*1024,1)),10);";
                injector =
                        new ProcessBuilder("docker", "exec", container, "node", "-e", pressure)
                                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                                .redirectError(ProcessBuilder.Redirect.DISCARD)
                                .start();
                assertEquals(
                        "oom",
                        observed.get(15, TimeUnit.SECONDS),
                        "requires kernel OOM evidence, not exit 137 alone");
            } else docker.docker("kill", "--signal", "KILL", container);
            org.awaitility.Awaitility.await()
                    .atMost(Duration.ofSeconds(15))
                    .until(
                            () ->
                                    "FAILED"
                                            .equals(
                                                    JSON.readTree(
                                                                    send(
                                                                                    client,
                                                                                    "GET",
                                                                                    "/api/v2/tasks/"
                                                                                            + task,
                                                                                    null,
                                                                                    null)
                                                                            .body())
                                                            .path("status")
                                                            .asText()));
            var failed =
                    JSON.readTree(send(client, "GET", "/api/v2/tasks/" + task, null, null).body());
            assertEquals(
                    oom ? "EXECUTION_ENGINE_OOM" : "EXECUTION_ENGINE_EXITED",
                    failed.path("error").asText(),
                    failed.toString());
            org.awaitility.Awaitility.await()
                    .atMost(Duration.ofSeconds(8))
                    .until(
                            () ->
                                    "CLEANED"
                                            .equals(
                                                    db.queryForObject(
                                                            "SELECT status FROM"
                                                                + " agent_sandbox_execution WHERE"
                                                                + " execution_id=?",
                                                            String.class,
                                                            physical.get("execution_id"))));
            org.awaitility.Awaitility.await()
                    .atMost(Duration.ofSeconds(5))
                    .until(() -> cancelled.get() > before);
            String next = submit(client, "healthy-after-fault", "hello");
            org.awaitility.Awaitility.await()
                    .atMost(Duration.ofSeconds(15))
                    .until(
                            () ->
                                    "COMPLETED"
                                            .equals(
                                                    JSON.readTree(
                                                                    send(
                                                                                    client,
                                                                                    "GET",
                                                                                    "/api/v2/tasks/"
                                                                                            + next,
                                                                                    null,
                                                                                    null)
                                                                            .body())
                                                            .path("status")
                                                            .asText()));
            assertEquals(
                    200,
                    send(client, "GET", "/api/v2/tasks/" + next + "/result", null, null)
                            .statusCode());
            System.out.println(
                    oom
                            ? "LINUX_PI_OOM kernel_event=true typed_failure=true cleaned=true"
                                    + " next_task_completed=true"
                            : "LINUX_PI_CONTAINER_KILL typed_failure=true cleaned=true"
                                    + " next_task_completed=true");
        } finally {
            if (events != null) events.destroyForcibly();
            if (injector != null) injector.destroyForcibly();
            new ProcessBuilder("docker", "rm", "-f", container)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
                    .waitFor(5, TimeUnit.SECONDS);
        }
    }
}
