package com.banking.frauddetectionservice.config;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.record.TimestampType;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.Serializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.log.LogAccessor;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.support.serializer.ErrorHandlingDeserializer;
import org.springframework.kafka.support.serializer.JacksonJsonDeserializer;
import org.springframework.kafka.support.serializer.JacksonJsonSerializer;
import org.springframework.kafka.support.serializer.SerializationUtils;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The dead-letter path with in-memory producers, no broker. */
@SuppressWarnings("unchecked")
class KafkaErrorHandlingConfigTests {

    private static final String TOPIC = "some.topic";

    private final MockProducer<String, Object> jsonProducer = producer(new JacksonJsonSerializer<>());
    private final MockProducer<String, Object> bytesProducer = producer((Serializer<Object>) (Serializer<?>) new ByteArraySerializer());
    private final MessageListenerContainer container = mock(MessageListenerContainer.class);
    private DefaultErrorHandler errorHandler;

    @BeforeEach
    void setUp() {
        ProducerFactory<String, Object> jsonFactory = factory(jsonProducer);
        ProducerFactory<String, Object> bytesFactory = factory(bytesProducer);
        when(jsonFactory.copyWithConfigurationOverride(
                Map.of(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class))).thenReturn(bytesFactory);
        when(container.isRunning()).thenReturn(true);
        errorHandler = new KafkaErrorHandlingConfig().kafkaErrorHandler(new KafkaTemplate<>(jsonFactory), jsonFactory);
    }

    @Test
    void badPayloadGoesStraightToTheDeadLetterTopic() {
        Map<String, Object> value = Map.of("amount", "1");

        assertThat(handle(new IllegalArgumentException("no otp"), record(value, new RecordHeaders()))).isTrue();

        assertThat(jsonProducer.history()).singleElement().satisfies(sent -> {
            assertThat(sent.topic()).isEqualTo(TOPIC + "-dlt");
            assertThat(sent.key()).isEqualTo("key");
            assertThat(sent.value()).isEqualTo(value);
        });
    }

    @Test
    void unreadableRecordIsDeadLetteredWithItsOriginalBytes() {
        byte[] broken = "{not json".getBytes(StandardCharsets.UTF_8);
        RecordHeaders headers = new RecordHeaders();
        Object value;
        try (ErrorHandlingDeserializer<Object> deserializer = new ErrorHandlingDeserializer<>(new JacksonJsonDeserializer<>(Object.class))) {
            value = deserializer.deserialize(TOPIC, headers, broken);
        }
        assertThat(value).isNull();
        ConsumerRecord<String, Object> record = record(null, headers);
        Exception failure = SerializationUtils.getExceptionFromHeader(record,
                SerializationUtils.VALUE_DESERIALIZER_EXCEPTION_HEADER, new LogAccessor(getClass()));
        assertThat(failure).isNotNull();

        assertThat(handle(failure, record)).isTrue();

        assertThat(jsonProducer.history()).isEmpty();
        assertThat(bytesProducer.history()).singleElement().satisfies(sent -> {
            assertThat(sent.topic()).isEqualTo(TOPIC + "-dlt");
            assertThat((byte[]) sent.value()).isEqualTo(broken);
        });
    }

    @Test
    void temporaryFailureIsRetriedThreeTimesFirst() {
        ConsumerRecord<String, Object> record = record(Map.of("amount", "1"), new RecordHeaders());
        for (int attempt = 1; attempt <= 3; attempt++) {
            assertThat(handle(new IllegalStateException("down"), record)).isFalse();
            assertThat(jsonProducer.history()).isEmpty();
        }
        assertThat(handle(new IllegalStateException("down"), record)).isTrue();
        assertThat(jsonProducer.history()).hasSize(1);
    }

    private boolean handle(Exception cause, ConsumerRecord<?, ?> record) {
        return errorHandler.handleOne(new ListenerExecutionFailedException("listener failed", cause), record,
                mock(Consumer.class), container);
    }

    private static ConsumerRecord<String, Object> record(Object value, RecordHeaders headers) {
        return new ConsumerRecord<>(TOPIC, 0, 7L, 0L, TimestampType.CREATE_TIME, 0, 0, "key", value, headers, Optional.empty());
    }

    private static MockProducer<String, Object> producer(Serializer<Object> valueSerializer) {
        return new MockProducer<>(true, null, new StringSerializer(), valueSerializer);
    }

    private static ProducerFactory<String, Object> factory(MockProducer<String, Object> producer) {
        ProducerFactory<String, Object> factory = mock(ProducerFactory.class);
        when(factory.createProducer()).thenReturn(producer);
        when(factory.createProducer(any())).thenReturn(producer);
        return factory;
    }
}
