package com.banking.accountservice.config;

import com.banking.accountservice.exception.AccountException;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.Serializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.AbstractMessageListenerContainer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.mock.MockProducerFactory;
import org.springframework.kafka.support.serializer.ErrorHandlingDeserializer;
import org.springframework.kafka.support.serializer.JsonDeserializer;
import org.springframework.kafka.support.serializer.SerializationUtils;
import org.springframework.util.backoff.BackOffExecution;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/** Runs the real error handler against Kafka's MockProducer, without a broker. */
@SpringBootTest
class KafkaConfigTests {

    @Autowired
    private DefaultKafkaProducerFactory<?, ?> producerFactory;
    @Autowired
    private DefaultErrorHandler configuredErrorHandler;
    @Autowired
    private KafkaListenerEndpointRegistry listeners;

    private MockProducer<Object, Object> producer;
    private DefaultErrorHandler errorHandler;

    @BeforeEach
    @SuppressWarnings({"unchecked", "rawtypes"})
    void setUp() {
        Serializer valueSerializer = producerFactory.getValueSerializer();
        producer = new MockProducer<>(true, null, (Serializer) new StringSerializer(), valueSerializer);
        errorHandler = new KafkaConfig().kafkaErrorHandler(new KafkaTemplate<>(new MockProducerFactory<>(() -> producer)));
    }

    @Test
    void bothListenersUseOurErrorHandler() {
        assertThat(listeners.getListenerContainers()).hasSize(2).allSatisfy(container ->
                assertThat(((AbstractMessageListenerContainer<?, ?>) container).getCommonErrorHandler())
                        .isSameAs(configuredErrorHandler));
    }

    @Test
    void invalidEventGoesToTheDeadLetterTopicWithoutRetries() {
        ConsumerRecord<String, Object> record = new ConsumerRecord<>("transaction.completed", 0, 0, "k", Map.of("a", "b"));

        handle(new IllegalArgumentException("Event has no amount"), record);

        assertThat(sent().topic()).isEqualTo("transaction.completed-dlt");
        assertThat(serialized()).isEqualTo("{\"a\":\"b\"}");
    }

    @Test
    void eventForAnUnknownAccountGoesToTheDeadLetterTopicWithoutRetries() {
        ConsumerRecord<String, Object> record = new ConsumerRecord<>("transaction.completed", 0, 0, "k", Map.of("a", "b"));

        handle(AccountException.accountNotFound("000000000000"), record);

        assertThat(sent().topic()).isEqualTo("transaction.completed-dlt");
    }

    @Test
    void otherFailureIsRetriedAndNotDeadLettered() {
        ConsumerRecord<String, Object> record = new ConsumerRecord<>("transaction.completed", 0, 0, "k", Map.of("a", "b"));

        assertThatThrownBy(() -> handle(new IllegalStateException("database down"), record))
                .hasMessageContaining("Record in retry");

        assertThat(producer.history()).isEmpty();
    }

    /** Reads the waiting times without actually waiting. */
    @Test
    void retriesLastAboutAnHourAndThenStop() {
        BackOffExecution execution = KafkaConfig.retryForAnHour().start();
        List<Long> waits = new ArrayList<>();
        for (long wait = execution.nextBackOff(); wait != BackOffExecution.STOP && waits.size() < 1000; wait = execution.nextBackOff()) {
            waits.add(wait);
        }

        assertThat(waits).startsWith(1000L, 2000L, 4000L, 8000L, 16000L, 30000L).allMatch(wait -> wait <= 30_000);
        assertThat(waits.stream().mapToLong(Long::longValue).sum()).isBetween(3_600_000L, 3_660_000L);
    }

    @Test
    void unreadableEventReachesTheDeadLetterTopicAsItsOriginalBytes() {
        ConsumerRecord<String, Object> record = new ConsumerRecord<>("transaction.completed", 0, 0, "k", null);
        try (ErrorHandlingDeserializer<?> deserializer = new ErrorHandlingDeserializer<>(new JsonDeserializer<>(Map.class))) {
            Object value = deserializer.deserialize(record.topic(), record.headers(), "not json".getBytes(StandardCharsets.UTF_8));
            assertThat(value).isNull();
        }
        Exception failure = SerializationUtils.byteArrayToDeserializationException(null,
                record.headers().lastHeader(SerializationUtils.VALUE_DESERIALIZER_EXCEPTION_HEADER));

        handle(failure, record);

        assertThat(sent().topic()).isEqualTo("transaction.completed-dlt");
        assertThat(serialized()).isEqualTo("not json");
    }

    private void handle(Exception cause, ConsumerRecord<String, Object> record) {
        errorHandler.handleRemaining(new ListenerExecutionFailedException("listener failed", cause),
                List.of(record), mock(Consumer.class), mock(MessageListenerContainer.class));
    }

    private ProducerRecord<Object, Object> sent() {
        assertThat(producer.history()).hasSize(1);
        return producer.history().get(0);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private String serialized() {
        Serializer serializer = producerFactory.getValueSerializer();
        return new String(serializer.serialize("topic", sent().value()), StandardCharsets.UTF_8);
    }
}
