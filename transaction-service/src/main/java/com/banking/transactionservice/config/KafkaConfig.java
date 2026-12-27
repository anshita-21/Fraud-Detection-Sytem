package com.banking.transactionservice.config;

import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.Serializer;
import org.springframework.boot.kafka.autoconfigure.DefaultKafkaProducerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.serializer.DelegatingByTypeSerializer;
import org.springframework.kafka.support.serializer.JsonSerializer;
import org.springframework.util.backoff.FixedBackOff;

import java.util.LinkedHashMap;
import java.util.Map;

@Configuration
public class KafkaConfig {

    /**
     * Used by Spring Boot for every @KafkaListener. A listener that throws is called again
     * 3 times, one second apart. After that the message goes to the dead-letter topic
     * (original topic name + "-dlt"), so it is not lost and does not block the ones behind it.
     */
    @Bean
    public DefaultErrorHandler kafkaErrorHandler(KafkaTemplate<String, Object> kafkaTemplate) {
        DefaultErrorHandler errorHandler = new DefaultErrorHandler(
                new DeadLetterPublishingRecoverer(kafkaTemplate), new FixedBackOff(1000, 3));
        //a message with missing fields will not get better by trying again
        errorHandler.addNotRetryableExceptions(IllegalArgumentException.class);
        return errorHandler;
    }

    /**
     * Events are sent as JSON. An unreadable message, however, reaches the dead-letter topic
     * as its original bytes, and those must be copied unchanged.
     */
    @Bean
    public DefaultKafkaProducerFactoryCustomizer rawBytesCustomizer() {
        return this::useSerializerPerType;
    }

    @SuppressWarnings("unchecked")
    private void useSerializerPerType(DefaultKafkaProducerFactory<?, ?> producerFactory) {
        Map<Class<?>, Serializer<?>> serializers = new LinkedHashMap<>();
        serializers.put(byte[].class, new ByteArraySerializer());
        serializers.put(Object.class, new JsonSerializer<>());
        ((DefaultKafkaProducerFactory<String, Object>) producerFactory)
                .setValueSerializer(new DelegatingByTypeSerializer(serializers, true));
    }
}
