package org.streamagent.worker.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import java.util.Map;

@Component
@EnabledRole("worker")
public class SandboxTools {
    public SandboxTools(SandboxSettings settings,ToolRegistry registry,ObjectMapper json,ExecutionTelemetry telemetry) {
        if(!settings.enabled())return;
        var sandbox=new DockerSandbox(settings);
        registry.register("sandbox_execute","Execute bounded Python code in an isolated, read-only container without network or host access. No packages can be installed.",ToolRegistry.schema(json,"{\"code\":{\"type\":\"string\",\"minLength\":1,\"maxLength\":8192}}","[\"code\"]"),true,(context,args)-> {
            try(var span=telemetry.detached("agent.sandbox.run",context.traceParent(),Map.of("run.id",context.run().id(),"session.id",context.run().sessionId()))) {
                try{return sandbox.execute(args.path("code").asText(),context);}catch(Exception ex){span.error("sandbox_failed");throw ex;}
            }
        });
    }
}
