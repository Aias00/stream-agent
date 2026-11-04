package org.streamagent.gateway.api;

import org.springframework.web.bind.annotation.*;
import org.springframework.http.*;
import org.streamagent.domain.access.ApiProblem;
import org.streamagent.domain.admin.AdminSecurity;
import org.streamagent.domain.security.TenantGovernance;
import java.util.*;

@RestControllerAdvice(assignableTypes={ConversationController.class,ConversationAdminController.class,ResourceSnapshotsController.class,WorkItemsAdminController.class,WorkItemsController.class,TaskApiController.class,TaskApiV2Controller.class,WorkflowApiController.class,ClientAdminController.class,ExecutionApiController.class,ExecutionAdminController.class,ExecutionGovernanceController.class,AdminExecutionTrialsController.class,ApplicationDelegationsController.class,DelegationAdminController.class,BusinessTenantsAdminController.class,ContextResourcesController.class,ApplicationKnowledgeAdminController.class})
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
public class ApiProblems {
    private ResponseEntity<Map<String,Object>> response(int status,String code) {
        var headers=new HttpHeaders();headers.setContentType(MediaType.valueOf("application/problem+json"));headers.setCacheControl("no-store");
        if(status==429 || status==503)headers.set("Retry-After","1");
        return new ResponseEntity<>(Map.of("type","urn:stream-agent:problem:"+code.toLowerCase(Locale.ROOT).replace('_','-'),"title",code,"status",status,"code",code,"request_id",UUID.randomUUID().toString()),headers,status);
    }
    @ExceptionHandler(org.streamagent.domain.admin.AgentConfiguration.Missing.class) public ResponseEntity<Map<String,Object>> missing(Exception ignored){return response(404,"AGENT_NOT_FOUND");}
    @ExceptionHandler(ApiProblem.class) public ResponseEntity<Map<String,Object>> problem(ApiProblem problem){return response(problem.status,problem.code);}
    @ExceptionHandler(AdminSecurity.Rejected.class) public ResponseEntity<Map<String,Object>> admin(AdminSecurity.Rejected problem){return response(problem.status.value(),problem.code);}
    @ExceptionHandler({IllegalArgumentException.class,org.springframework.web.server.ServerWebInputException.class}) public ResponseEntity<Map<String,Object>> invalid(Exception ignored){return response(400,"INVALID_REQUEST");}
    @ExceptionHandler(org.streamagent.gateway.http.DatabaseTasks.Rejected.class) public ResponseEntity<Map<String,Object>> busy(Exception ignored){return response(503,"REQUEST_LIMITED");}
    @ExceptionHandler(TenantGovernance.Limited.class) public ResponseEntity<Map<String,Object>> limited(Exception ignored){return response(429,"QUOTA_EXCEEDED");}
    @ExceptionHandler(org.streamagent.infrastructure.persistence.DurableStore.ProtocolException.class) public ResponseEntity<Map<String,Object>> denied(Exception ignored){return response(403,"EXECUTION_NOT_ALLOWED");}
    @ExceptionHandler({org.springframework.dao.DataAccessException.class,org.springframework.transaction.TransactionException.class}) public ResponseEntity<Map<String,Object>> unavailable(Exception ignored){return response(503,"DATABASE_UNAVAILABLE");}
}
