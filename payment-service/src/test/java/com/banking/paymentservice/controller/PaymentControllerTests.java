package com.banking.paymentservice.controller;

import com.banking.paymentservice.client.RazorpayOrderClient;
import com.banking.paymentservice.entity.Payment;
import com.banking.paymentservice.entity.PaymentStatus;
import com.banking.paymentservice.exception.PaymentException;
import com.banking.paymentservice.respository.PaymentRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** HTTP to database, with H2. Only Razorpay and Kafka are replaced. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PaymentControllerTests {

    private static final String SECRET = "dummy-webhook-secret";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private PaymentRepository paymentRepository;
    @MockitoBean
    private RazorpayOrderClient razorpayOrderClient;
    @MockitoBean
    private KafkaTemplate<String, Object> kafkaTemplate;

    @BeforeEach
    void setUp() {
        paymentRepository.deleteAll();
        kafkaWorks();
    }

    // ---------- create-order ----------

    @ParameterizedTest
    @CsvSource({"1,100", "0.01,1", "19.99,1999", "1234.5,123450", "9999999999999.99,999999999999999"})
    void createOrderSendsExactPaiseInInr(String amount, long paise) throws Exception {
        when(razorpayOrderClient.createOrder(eq(paise), eq("INR"), anyString())).thenReturn("order_new");
        when(razorpayOrderClient.getKeyId()).thenReturn("dummy-key-id");

        createOrder("{\"accountNumber\":\"000000000001\",\"amount\":" + amount + "}")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.razorpayOrderId").value("order_new"))
                .andExpect(jsonPath("$.currency").value("INR"))
                .andExpect(jsonPath("$.status").value("CREATED"))
                .andExpect(jsonPath("$.razorpayKeyId").value("dummy-key-id"));

        Payment saved = paymentRepository.findAll().get(0);
        assertThat(saved.getCurrency()).isEqualTo("INR");
        assertThat(saved.getAmount()).isEqualByComparingTo(amount);
        assertThat(saved.getStatus()).isEqualTo(PaymentStatus.CREATED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "1.001", "10000000000000", "null"})
    void invalidAmountIs400WithFieldErrors(String amount) throws Exception {
        createOrder("{\"accountNumber\":\"000000000001\",\"amount\":" + amount + "}")
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.detail").isNotEmpty())
                .andExpect(jsonPath("$.errors.amount").isNotEmpty());
        verifyNoInteractions(razorpayOrderClient);
    }

    @Test
    void unreadableBodyIs400() throws Exception {
        createOrder("{").andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("MALFORMED_REQUEST"));
    }

    @Test
    void wrongMethodIs405WithACode() throws Exception {
        mockMvc.perform(get("/api/v1/payments/create-order"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"));
    }

    @ParameterizedTest
    @CsvSource({"SERVICE_UNAVAILABLE,PAYMENT_NOT_CONFIGURED", "BAD_GATEWAY,PAYMENT_PROVIDER_ERROR"})
    void razorpayProblemsAreReportedAndNothingIsSaved(HttpStatus status, String code) throws Exception {
        when(razorpayOrderClient.createOrder(anyLong(), any(), any()))
                .thenThrow(new PaymentException(status, code, "readable text"));

        createOrder("{\"accountNumber\":\"000000000001\",\"amount\":10}")
                .andExpect(status().is(status.value()))
                .andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.detail").value("readable text"));
        assertThat(paymentRepository.count()).isZero();
    }

    // ---------- webhook ----------

    @Test
    void capturedCompletesThePaymentAndPublishes() throws Exception {
        Payment payment = savedOrder(PaymentStatus.CREATED);

        webhook(captured("order_1", "50050", "INR")).andExpect(status().isOk())
                .andExpect(content().string("webhook succeeded"));

        Payment after = reload(payment);
        assertThat(after.getStatus()).isEqualTo(PaymentStatus.COMPLETED);
        assertThat(after.getRazorpayPaymentId()).isEqualTo("pay_1");
        verify(kafkaTemplate).send("payment.completed", payment.getId(), Map.of(
                "paymentId", payment.getId(), "accountNumber", "000000000001",
                "amount", "500.50", "razorpayPaymentId", "pay_1"));
    }

    @Test
    void failedMarksThePaymentFailedAndPublishes() throws Exception {
        Payment payment = savedOrder(PaymentStatus.CREATED);

        webhook(failed("order_1")).andExpect(status().isOk());

        assertThat(reload(payment).getStatus()).isEqualTo(PaymentStatus.FAILED);
        verify(kafkaTemplate).send("payment.failed", payment.getId(), Map.of(
                "paymentId", payment.getId(), "accountNumber", "000000000001",
                "amount", "500.50", "reason", "Payment Failed via Razorpay"));
    }

    @Test
    void missingSignatureIs401() throws Exception {
        Payment payment = savedOrder(PaymentStatus.CREATED);
        mockMvc.perform(post("/api/v1/payments/webhook").contentType(MediaType.APPLICATION_JSON)
                        .content(captured("order_1", "50050", "INR")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_SIGNATURE"));
        assertUnchanged(payment);
    }

    @Test
    void signatureCoversTheRawBytes() throws Exception {
        Payment payment = savedOrder(PaymentStatus.CREATED);
        String body = captured("order_1", "50050", "INR");

        // the same JSON with one more space is a different body
        webhook(body + " ", sign(body)).andExpect(status().isUnauthorized());
        assertUnchanged(payment);

        // odd spacing and non-ASCII text are fine as long as the bytes are the signed ones
        webhook(" " + body.replace("\"event\"", "\"note\" : \"\u20b9 caf\u00e9\",  \"event\"")).andExpect(status().isOk());
        assertThat(reload(payment).getStatus()).isEqualTo(PaymentStatus.COMPLETED);
    }

    @Test
    void signatureIsCheckedBeforeParsing() throws Exception {
        webhook("not json", "00").andExpect(status().isUnauthorized());
    }

    @ParameterizedTest
    @ValueSource(strings = {"not json", "[]", "null", "{}", "{\"event\":\"payment.captured\"}",
            "{\"event\":\"payment.failed\",\"payload\":{\"payment\":{\"entity\":{\"id\":\"pay_1\"}}}}"})
    void malformedWebhookIs400(String body) throws Exception {
        webhook(body).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("MALFORMED_WEBHOOK"));
    }

    @Test
    void otherEventsAreIgnored() throws Exception {
        webhook("{\"event\":\"refund.created\"}").andExpect(status().isOk());
        verifyNoInteractions(kafkaTemplate);
    }

    @Test
    void unknownOrderIs404() throws Exception {
        webhook(captured("order_other", "50050", "INR")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ORDER_NOT_FOUND"));
        webhook(failed("order_other")).andExpect(status().isNotFound());
    }

    @ParameterizedTest
    @CsvSource({"50049,INR", "50050.5,INR", "\"50050\",INR", "null,INR", "50050,USD"})
    void amountOrCurrencyMismatchIs422(String amount, String currency) throws Exception {
        Payment payment = savedOrder(PaymentStatus.CREATED);
        webhook(captured("order_1", amount, currency)).andExpect(status().is(422))
                .andExpect(jsonPath("$.code").value("AMOUNT_MISMATCH"));
        assertUnchanged(payment);
    }

    @Test
    void repeatsPublishNothingNew() throws Exception {
        savedOrder(PaymentStatus.CREATED);
        webhook(failed("order_1")).andExpect(status().isOk());
        webhook(failed("order_1")).andExpect(status().isOk());
        verify(kafkaTemplate).send(eq("payment.failed"), any(), any()); // once

        webhook(captured("order_1", "50050", "INR")).andExpect(status().isOk());
        webhook(captured("order_1", "50050", "INR")).andExpect(status().isOk());
        verify(kafkaTemplate).send(eq("payment.completed"), any(), any()); // once
    }

    @Test
    void failedNeverOverwritesCompleted() throws Exception {
        Payment payment = savedOrder(PaymentStatus.COMPLETED);
        webhook(failed("order_1")).andExpect(status().isOk());
        assertThat(reload(payment).getStatus()).isEqualTo(PaymentStatus.COMPLETED);
        verifyNoInteractions(kafkaTemplate);
    }

    @Test
    void failedPaymentCanStillComplete() throws Exception {
        Payment payment = savedOrder(PaymentStatus.CREATED);
        webhook(failed("order_1")).andExpect(status().isOk());
        webhook(captured("order_1", "50050", "INR")).andExpect(status().isOk());

        Payment after = reload(payment);
        assertThat(after.getStatus()).isEqualTo(PaymentStatus.COMPLETED);
        assertThat(after.getFailureReason()).isNull();
    }

    @Test
    void kafkaFailureRollsBackAndTheRepeatSucceeds() throws Exception {
        Payment payment = savedOrder(PaymentStatus.CREATED);
        String body = captured("order_1", "50050", "INR");

        // the broker does not acknowledge
        when(kafkaTemplate.send(any(), any(), any()))
                .thenReturn(CompletableFuture.failedFuture(new KafkaException("no ack")));
        webhook(body).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("EVENT_NOT_PUBLISHED"));
        assertUnchangedStatus(payment);

        // the send itself throws
        when(kafkaTemplate.send(any(), any(), any())).thenThrow(new KafkaException("no broker"));
        webhook(body).andExpect(status().isServiceUnavailable());
        assertUnchangedStatus(payment);

        kafkaWorks();
        webhook(body).andExpect(status().isOk());
        assertThat(reload(payment).getStatus()).isEqualTo(PaymentStatus.COMPLETED);
    }

    // ---------- helpers ----------

    private void kafkaWorks() {
        reset(kafkaTemplate);
        when(kafkaTemplate.send(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));
        clearInvocations(kafkaTemplate);
    }

    private Payment savedOrder(PaymentStatus status) {
        Payment payment = new Payment();
        payment.setRazorpayOrderId("order_1");
        payment.setAccountNumber("000000000001");
        payment.setAmount(new BigDecimal("500.50"));
        payment.setCurrency("INR");
        payment.setStatus(status);
        return paymentRepository.save(payment);
    }

    private Payment reload(Payment payment) {
        return paymentRepository.findById(payment.getId()).orElseThrow();
    }

    private void assertUnchangedStatus(Payment payment) {
        assertThat(reload(payment).getStatus()).isEqualTo(PaymentStatus.CREATED);
        assertThat(reload(payment).getRazorpayPaymentId()).isNull();
    }

    private void assertUnchanged(Payment payment) {
        assertUnchangedStatus(payment);
        verifyNoInteractions(kafkaTemplate);
    }

    private ResultActions createOrder(String body) throws Exception {
        return mockMvc.perform(post("/api/v1/payments/create-order")
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions webhook(String body) throws Exception {
        return webhook(body, sign(body));
    }

    private ResultActions webhook(String body, String signature) throws Exception {
        return mockMvc.perform(post("/api/v1/payments/webhook").contentType(MediaType.APPLICATION_JSON)
                .header("X-Razorpay-Signature", signature).content(body.getBytes(StandardCharsets.UTF_8)));
    }

    private static String sign(String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
    }

    private static String captured(String orderId, String amount, String currency) {
        return """
                {"event":"payment.captured","payload":{"payment":{"entity":
                {"id":"pay_1","order_id":"%s","amount":%s,"currency":"%s"}}}}""".formatted(orderId, amount, currency);
    }

    private static String failed(String orderId) {
        return """
                {"event":"payment.failed","payload":{"payment":{"entity":{"id":"pay_1","order_id":"%s"}}}}"""
                .formatted(orderId);
    }
}
