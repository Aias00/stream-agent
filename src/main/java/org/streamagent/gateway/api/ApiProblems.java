package org.streamagent.gateway.api;

import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.domain.access.ApiProblem;
import org.streamagent.domain.admin.AdminSecurity;
import org.streamagent.domain.security.TenantGovernance;

import java.util.*;

@RestControllerAdvice(
        assignableTypes = {
            ReviewBusinessController.class,
            ReviewConsoleController.class,
            ApplicationSchedulesController.class,
            ApplicationSchedulesAdminController.class,
            RoutedIncidentAdminController.class,
            RoutedIncidentController.class,
            TaskRoutingController.class,
            TaskRoutingAdminController.class,
            org.streamagent.gateway.admin.ModelBindingsController.class,
            TaskDeliveryToolsController.class,
            ConversationController.class,
            ConversationAdminController.class,
            ResourceSnapshotsController.class,
            WorkItemsAdminController.class,
            WorkItemsController.class,
            TaskApiController.class,
            TaskApiV2Controller.class,
            WorkflowApiController.class,
            ClientAdminController.class,
            ExecutionApiController.class,
            ExecutionAdminController.class,
            ExecutionGovernanceController.class,
            AdminExecutionTrialsController.class,
            ApplicationDelegationsController.class,
            DelegationAdminController.class,
            BusinessTenantsAdminController.class,
            ContextResourcesController.class,
            ApplicationKnowledgeAdminController.class
        })
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
public class ApiProblems {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.micrometer.core.instrument.MeterRegistry meters;

    private ResponseEntity<Map<String, Object>> response(int status, String code) {
        return response(status, code, null);
    }

    private ResponseEntity<Map<String, Object>> response(
            int status, String code, Map<String, Object> capacity) {
        if (meters != null && (status == 401 || status == 403))
            try {
                meters.counter(
                                "agent.security.denials",
                                "boundary",
                                "application_api",
                                "reason",
                                status == 401 ? "unauthenticated" : "forbidden")
                        .increment();
            } catch (RuntimeException ignored) {
            }
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.valueOf("application/problem+json"));
        headers.setCacheControl("no-store");
        boolean retryable =
                status == 503
                        || status == 429
                                && Set.of(
                                                "QUEUE_LIMITED",
                                                "WORKFLOW_QUEUE_LIMITED",
                                                "EXECUTION_QUEUE_LIMITED",
                                                "RATE_LIMITED",
                                                "STREAM_LIMITED",
                                                "REQUEST_LIMITED")
                                        .contains(code);
        if (retryable) headers.set("Retry-After", "1");
        var body = new java.util.LinkedHashMap<String, Object>();
        body.put(
                "type",
                "urn:stream-agent:problem:" + code.toLowerCase(Locale.ROOT).replace('_', '-'));
        body.put("title", code);
        body.put("status", status);
        body.put("code", code);
        body.put("request_id", UUID.randomUUID().toString());
        if (status == 429 || status == 503) {
            body.put("retryable", retryable);
            if (retryable) body.put("retry_after_seconds", 1);
        }
        if (capacity != null) body.put("capacity", capacity);
        return new ResponseEntity<>(body, headers, status);
    }

    @ExceptionHandler(org.streamagent.domain.admin.AgentConfiguration.Missing.class)
    public ResponseEntity<Map<String, Object>> missing(Exception ignored) {
        return response(404, "AGENT_NOT_FOUND");
    }

    @ExceptionHandler(ApiProblem.class)
    public ResponseEntity<Map<String, Object>> problem(ApiProblem problem) {
        return response(problem.status, problem.code, problem.capacity);
    }

    @ExceptionHandler(AdminSecurity.Rejected.class)
    public ResponseEntity<Map<String, Object>> admin(AdminSecurity.Rejected problem) {
        return response(problem.status.value(), problem.code);
    }

    @ExceptionHandler({
        IllegalArgumentException.class,
        org.springframework.web.server.ServerWebInputException.class
    })
    public ResponseEntity<Map<String, Object>> invalid(Exception ignored) {
        return response(400, "INVALID_REQUEST");
    }

    @ExceptionHandler(org.streamagent.gateway.http.DatabaseTasks.Rejected.class)
    public ResponseEntity<Map<String, Object>> busy(Exception ignored) {
        return response(503, "REQUEST_LIMITED");
    }

    @ExceptionHandler(TenantGovernance.Limited.class)
    public ResponseEntity<Map<String, Object>> limited(Exception ignored) {
        return response(429, "QUOTA_EXCEEDED");
    }

    @ExceptionHandler(
            org.streamagent.infrastructure.persistence.DurableStore.ProtocolException.class)
    public ResponseEntity<Map<String, Object>> denied(Exception ignored) {
        return response(403, "EXECUTION_NOT_ALLOWED");
    }

    @ExceptionHandler({
        org.springframework.dao.DataAccessException.class,
        org.springframework.transaction.TransactionException.class
    })
    public ResponseEntity<Map<String, Object>> unavailable(Exception ignored) {
        return response(503, "DATABASE_UNAVAILABLE");
    }
}
