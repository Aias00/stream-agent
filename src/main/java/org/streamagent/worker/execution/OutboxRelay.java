package org.streamagent.worker.execution;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.streamagent.infrastructure.output.EventJson;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.proto.ServerEvent;

import java.util.concurrent.TimeUnit;

@Component
@ConditionalOnProperty(name = "agent.kafka.enabled", havingValue = "true")
@org.streamagent.bootstrap.deployment.EnabledRole("worker")
public class OutboxRelay {
    private final DurableStore store;
    private final KafkaTemplate<String, String> kafka;
    private final String topic;

    public OutboxRelay(
            DurableStore store,
            KafkaTemplate<String, String> kafka,
            @Value("${agent.kafka.topic}") String topic) {
        this.store = store;
        this.kafka = kafka;
        this.topic = topic;
    }

    @Scheduled(fixedDelay = 1000)
    public void publish() {
        for (var row : store.pendingOutbox(32)) {
            String id = row.id();
            try {
                var event = ServerEvent.parseFrom(row.payload());
                kafka.send(topic, event.getSessionId(), store.json(EventJson.fields(event)))
                        .get(3, TimeUnit.SECONDS);
                store.published(id);
            } catch (Exception ex) {
                store.retryOutbox(id);
                break;
            }
        }
    }
}
