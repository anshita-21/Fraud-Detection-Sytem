package com.banking.accountservice.config;

import com.banking.accountservice.exception.AccountException;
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
import org.springframework.util.backoff.ExponentialBackOff;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

@Configuration
public class KafkaConfig {

    /**
     * These events move customers' money, so a failure that may pass (e.g. database down) is retried for about an hour:
     * after 1s, 2s, 4s ... and then every 30s. Only after that the event is moved to "<topic>-dlt" for a human to look at.
     * Later events of the same partition wait meanwhile, but with the database down they would fail as well.
     * An event with missing or invalid fields, or for an unknown account, can never succeed: it goes there without retries.
     */
    @Bean
    public DefaultErrorHandler kafkaErrorHandler(KafkaTemplate<?, ?> kafkaTemplate) {
        DefaultErrorHandler errorHandler =
                new DefaultErrorHandler(new DeadLetterPublishingRecoverer(kafkaTemplate), retryForAnHour());
        errorHandler.addNotRetryableExceptions(IllegalArgumentException.class, AccountException.class);
        return errorHandler;
    }

    static ExponentialBackOff retryForAnHour() {
        ExponentialBackOff backOff = new ExponentialBackOff(1000, 2);
        backOff.setMaxInterval(30_000);
        backOff.setMaxElapsedTime(Duration.ofHours(1).toMillis());
        return backOff;
    }

    /**
     * An event that could not be read as JSON reaches the dead-letter topic as its original bytes,
     * everything else is written as JSON.
     */
    @Bean
    public DefaultKafkaProducerFactoryCustomizer deadLetterValueSerializer() {
        return KafkaConfig::useBytesOrJson;
    }

    @SuppressWarnings("unchecked")
    private static void useBytesOrJson(DefaultKafkaProducerFactory<?, ?> producerFactory) {
        //the first matching type wins, so byte[] must come before Object
        Map<Class<?>, Serializer<?>> serializers = new LinkedHashMap<>();
        serializers.put(byte[].class, new ByteArraySerializer());
        serializers.put(Object.class, new JsonSerializer<>());
        ((DefaultKafkaProducerFactory<Object, Object>) producerFactory)
                .setValueSerializer(new DelegatingByTypeSerializer(serializers, true));
    }
}
