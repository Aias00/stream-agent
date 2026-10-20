package org.streamagent;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
@org.springframework.scheduling.annotation.EnableScheduling
@org.springframework.boot.context.properties.EnableConfigurationProperties({TransportSettings.class,org.streamagent.tools.ToolSettings.class,org.streamagent.tools.SandboxSettings.class,org.streamagent.deployment.DeploymentSettings.class,org.streamagent.deployment.GrpcSettings.class})
public class Application {
    public static void main(String[] args) { SpringApplication.run(Application.class, args); }
}
