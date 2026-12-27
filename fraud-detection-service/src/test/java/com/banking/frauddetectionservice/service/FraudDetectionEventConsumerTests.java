package com.banking.frauddetectionservice.service;

import com.banking.frauddetectionservice.client.AccountServiceClient;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.listener.AbstractMessageListenerContainer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.serializer.ErrorHandlingDeserializer;
import org.springframework.kafka.support.serializer.JacksonJsonSerializer;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

/** Wiring of the real application context: topic, error handler and (de)serializers from application.yaml. */
@SpringBootTest
@ActiveProfiles("test")
class FraudDetectionEventConsumerTests {

    @Autowired
    private KafkaListenerEndpointRegistry registry;
    @Autowired
    private ConsumerFactory<?, ?> consumerFactory;
    @Autowired
    private ProducerFactory<?, ?> producerFactory;
    @Autowired
    private FraudDetectionEventConsumer consumer;
    @Value("${account.service.url}")
    private String accountServiceUrl;
    @MockitoBean
    private FraudDetectionService fraudDetectionService;
    @MockitoBean
    private AccountServiceClient accountServiceClient;

    @Test
    void listensToTransactionInitiatedWithTheErrorHandler() {
        assertThat(registry.getListenerContainers()).singleElement().satisfies(container -> {
            assertThat(container.getContainerProperties().getTopics()).containsExactly("transaction.initiated");
            assertThat(container.getGroupId()).isEqualTo("fraud-service-group");
            assertThat(((AbstractMessageListenerContainer<?, ?>) container).getCommonErrorHandler())
                    .isInstanceOf(DefaultErrorHandler.class);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"1500.00\"", "1500.00", "1500"})
    void readsTheExactEventOfTransactionService(String amount) {
        String json = """
                {"transactionId":"tx-1","senderAccountNumber":"000000000001",
                 "receiverAccountNumber":"000000000002","amount":%s,"description":null}""".formatted(amount);

        Map<String, Object> payload = deserialize(json);
        consumer.consumeTransactionInitiated(payload);

        verify(fraudDetectionService).checkTransaction(payload);
        assertThat(payload).containsEntry("transactionId", "tx-1").containsEntry("senderAccountNumber", "000000000001");
        assertThat(new BigDecimal(payload.get("amount").toString())).isEqualByComparingTo("1500");
    }

    @Test
    void writesPlainJson() {
        try (JacksonJsonSerializer<Object> serializer = new JacksonJsonSerializer<>()) {
            assertThat(producerFactory.getConfigurationProperties().get("value.serializer"))
                    .isEqualTo(JacksonJsonSerializer.class);
            serializer.configure(producerFactory.getConfigurationProperties(), false);
            byte[] json = serializer.serialize("fraud.check.clean", Map.of("isFraud", false));
            assertThat(new String(json, StandardCharsets.UTF_8)).isEqualTo("{\"isFraud\":false}");
        }
    }

    @Test
    void failuresAreNotSwallowed() {
        doThrow(new IllegalStateException("redis is down")).when(fraudDetectionService).checkTransaction(any());
        assertThatThrownBy(() -> consumer.consumeTransactionInitiated(Map.of("transactionId", "tx-1")))
                .hasMessage("redis is down");
    }

    @Test
    void accountServiceRunsOnPort8081() {
        assertThat(accountServiceUrl).isEqualTo("http://localhost:8081");
    }

    private Map<String, Object> deserialize(String json) {
        assertThat(consumerFactory.getConfigurationProperties().get("value.deserializer"))
                .isEqualTo(ErrorHandlingDeserializer.class);
        try (ErrorHandlingDeserializer<Map<String, Object>> deserializer = new ErrorHandlingDeserializer<>()) {
            deserializer.configure(consumerFactory.getConfigurationProperties(), false);
            return deserializer.deserialize("transaction.initiated", new RecordHeaders(),
                    json.getBytes(StandardCharsets.UTF_8));
        }
    }
}
