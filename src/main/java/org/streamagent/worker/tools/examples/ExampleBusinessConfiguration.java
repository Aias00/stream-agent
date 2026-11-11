package org.streamagent.worker.tools.examples;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.worker.tools.ToolRegistry;

@Configuration
@EnabledRole("worker")
@ConditionalOnProperty(prefix = "agent.examples.business", name = "enabled", havingValue = "true")
public class ExampleBusinessConfiguration {
    @Bean
    ReferenceBusinessClient referenceBusinessClient(
            @Value("${agent.examples.business.base-url:}") String url,
            @Value("${agent.examples.business.service-token:}") String token,
            @Value("${agent.auth.enabled:false}") boolean authenticated,
            ObjectMapper json) {
        if (!authenticated)
            throw new IllegalArgumentException(
                    "business examples require verified caller authentication");
        return new ReferenceBusinessClient(url, token, json);
    }

    @Bean
    KnowledgeBusinessTools knowledgeBusinessTools(
            ToolRegistry registry, ReferenceBusinessClient client, ObjectMapper json)
            throws Exception {
        return new KnowledgeBusinessTools(registry, client, json);
    }

    @Bean
    TicketBusinessTools ticketBusinessTools(
            ToolRegistry registry, ReferenceBusinessClient client, ObjectMapper json)
            throws Exception {
        return new TicketBusinessTools(registry, client, json);
    }

    @Bean
    ScenarioBusinessTools scenarioBusinessTools(
            ToolRegistry registry, ReferenceBusinessClient client, ObjectMapper json)
            throws Exception {
        return new ScenarioBusinessTools(registry, client, json);
    }
}
