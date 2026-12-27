package com.banking.transactionservice.config;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.serialization.Deserializer;
import org.apache.kafka.common.serialization.Serializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.listener.AbstractMessageListenerContainer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.support.serializer.DeserializationException;
import org.springframework.kafka.support.serializer.SerializationUtils;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@SpringBootTest
class KafkaConfigTests {

    private static final String TOPIC = "fraud.check.clean";

    @Autowired DefaultErrorHandler errorHandler;
    @Autowired KafkaListenerEndpointRegistry listeners;
    @Autowired ConsumerFactory<?, ?> consumerFactory;
    @Autowired ProducerFactory<?, ?> producerFactory;
    @MockitoBean KafkaTemplate<String, Object> kafkaTemplate;

    @BeforeEach
    void setUp() {
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(CompletableFuture.completedFuture(null));
    }

    @Test
    void bothListenersUseTheErrorHandler() {
        assertThat(listeners.getAllListenerContainers())
                .flatExtracting(container -> List.of(container.getContainerProperties().getTopics()))
                .containsExactlyInAnyOrder("verification.required", TOPIC);
        assertThat(listeners.getAllListenerContainers()).allSatisfy(container ->
                assertThat(((AbstractMessageListenerContainer<?, ?>) container).getCommonErrorHandler()).isSameAs(errorHandler));
    }

    @Test
    void invalidEventGoesStraightToTheDeadLetterTopic() {
        handle(new ConsumerRecord<>(TOPIC, 0, 0, "key", Map.of()), new IllegalArgumentException("Event has no transactionId"));
        assertThat(deadLetter().topic()).isEqualTo(TOPIC + "-dlt");
    }

    @Test
    void otherFailuresAreTriedFourTimesFirst() {
        ConsumerRecord<String, Object> record = new ConsumerRecord<>(TOPIC, 0, 0, "key", Map.of("transactionId", "t1"));
        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> handle(record, new IllegalStateException("database down")))
                    .isInstanceOf(RuntimeException.class); //"deliver it again"
        }
        verify(kafkaTemplate, never()).send(any(ProducerRecord.class));
        handle(record, new IllegalStateException("database down"));
        assertThat(deadLetter().value()).isEqualTo(Map.of("transactionId", "t1"));
    }

    @Test
    void unreadableMessageReachesTheDeadLetterTopicUnchanged() {
        byte[] garbage = "{not json".getBytes(StandardCharsets.UTF_8);
        Deserializer<Object> deserializer = configuredDeserializer();
        RecordHeaders headers = new RecordHeaders();
        assertThat(deserializer.deserialize(TOPIC, headers, garbage)).isNull();

        ConsumerRecord<String, Object> record = new ConsumerRecord<>(TOPIC, 0, 0, "key", null);
        headers.forEach(record.headers()::add);
        DeserializationException exception = SerializationUtils.getExceptionFromHeader(
                record, SerializationUtils.VALUE_DESERIALIZER_EXCEPTION_HEADER,
                new org.springframework.core.log.LogAccessor(KafkaConfigTests.class));
        assertThat(exception).isNotNull();
        handle(record, exception);

        Object value = deadLetter().value();
        assertThat(value).isEqualTo(garbage);
        assertThat(producerSerializer().serialize(TOPIC, value)).isEqualTo(garbage);
    }

    @Test
    void eventsAreSentAsJson() {
        assertThat(producerSerializer().serialize("t", new RecordHeaders(), Map.of("amount", "1.00")))
                .asString().isEqualTo("{\"amount\":\"1.00\"}");
    }

    private void handle(ConsumerRecord<?, ?> record, Exception cause) {
        errorHandler.handleRemaining(new ListenerExecutionFailedException("failed", cause),
                List.of(record), mock(Consumer.class), mock(MessageListenerContainer.class));
    }

    @SuppressWarnings("unchecked")
    private ProducerRecord<Object, Object> deadLetter() {
        ArgumentCaptor<ProducerRecord<String, Object>> sent = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafkaTemplate).send(sent.capture());
        return (ProducerRecord<Object, Object>) (ProducerRecord<?, ?>) sent.getValue();
    }

    @SuppressWarnings("unchecked")
    private Serializer<Object> producerSerializer() {
        return (Serializer<Object>) ((DefaultKafkaProducerFactory<?, ?>) producerFactory).getValueSerializerSupplier().get();
    }

    //built from application.yaml, the same way the Kafka client does it
    @SuppressWarnings("unchecked")
    private Deserializer<Object> configuredDeserializer() {
        Map<String, Object> properties = consumerFactory.getConfigurationProperties();
        Class<?> type = (Class<?>) properties.get(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG);
        Deserializer<Object> deserializer = (Deserializer<Object>) BeanUtils.instantiateClass(type);
        deserializer.configure(properties, false);
        return deserializer;
    }
}
