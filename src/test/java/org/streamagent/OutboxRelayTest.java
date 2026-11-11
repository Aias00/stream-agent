package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.*;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.*;
import org.springframework.kafka.test.EmbeddedKafkaKraftBroker;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.streamagent.worker.execution.OutboxRelay;

import java.time.Duration;
import java.util.*;

class OutboxRelayTest {
    @Test
    void sendsToRealBrokerAndAckLossReplaysSameEventId() throws Exception {
        String topic = "agent.session.events.v1";
        var broker = new EmbeddedKafkaKraftBroker(1, 1, topic);
        broker.afterPropertiesSet();
        var factory =
                new DefaultKafkaProducerFactory<String, String>(
                        Map.of(
                                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG,
                                broker.getBrokersAsString(),
                                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG,
                                StringSerializer.class,
                                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG,
                                StringSerializer.class,
                                ProducerConfig.ACKS_CONFIG,
                                "all",
                                ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG,
                                true));
        var kafka = new KafkaTemplate<>(factory);
        try (var fixture = new DurableStoreTest.Fixture("h2");
                var consumer =
                        new KafkaConsumer<String, String>(
                                Map.of(
                                        ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG,
                                        broker.getBrokersAsString(),
                                        ConsumerConfig.GROUP_ID_CONFIG,
                                        UUID.randomUUID().toString(),
                                        ConsumerConfig.AUTO_OFFSET_RESET_CONFIG,
                                        "earliest",
                                        ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG,
                                        StringDeserializer.class,
                                        ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG,
                                        StringDeserializer.class))) {
            var binding = DurableStoreTest.bind(fixture.store);
            fixture.store.accept(binding, DurableStoreTest.command(1, "outbox"));
            var store = spy(fixture.store);
            doThrow(new IllegalStateException("simulate crash after broker ACK"))
                    .doCallRealMethod()
                    .when(store)
                    .published(anyString());
            var relay = new OutboxRelay(store, kafka, topic);
            consumer.subscribe(List.of(topic));
            relay.publish();
            var first = KafkaTestUtils.getSingleRecord(consumer, topic, Duration.ofSeconds(10));
            assertEquals(binding.sessionId(), first.key());
            assertEquals(
                    0,
                    fixture.db.queryForObject("SELECT published FROM agent_outbox", Integer.class));
            fixture.db.update("UPDATE agent_outbox SET available_at=0");
            relay.publish();
            var duplicate = KafkaTestUtils.getSingleRecord(consumer, topic, Duration.ofSeconds(10));
            var json = new ObjectMapper();
            assertEquals(
                    json.readTree(first.value()).path("event_id"),
                    json.readTree(duplicate.value()).path("event_id"));
            assertEquals(
                    1,
                    fixture.db.queryForObject("SELECT published FROM agent_outbox", Integer.class));
            relay.publish();
            assertTrue(consumer.poll(Duration.ofMillis(300)).isEmpty());
        } finally {
            factory.destroy();
            broker.destroy();
        }
    }
}
