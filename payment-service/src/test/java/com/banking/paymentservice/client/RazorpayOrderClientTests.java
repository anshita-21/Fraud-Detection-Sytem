package com.banking.paymentservice.client;

import com.banking.paymentservice.exception.PaymentException;
import com.razorpay.Order;
import com.razorpay.RazorpayException;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class RazorpayOrderClientTests {

    /** Replaces the network call. */
    private static class FakeRazorpay extends RazorpayOrderClient {
        private JSONObject sent;
        private JSONObject answer = new JSONObject().put("id", "order_1");
        private RazorpayException failure;

        FakeRazorpay(String keyId, String keySecret) {
            super(keyId, keySecret);
        }

        @Override
        protected Order send(JSONObject orderRequest) throws RazorpayException {
            sent = orderRequest;
            if (failure != null) {
                throw failure;
            }
            return new Order(answer);
        }
    }

    @Test
    void sendsPaiseCurrencyAndReceipt() {
        FakeRazorpay client = new FakeRazorpay("key", "secret");

        assertThat(client.createOrder(999999999999999L, "INR", "rcpt_1")).isEqualTo("order_1");

        assertThat(client.sent.getLong("amount")).isEqualTo(999999999999999L);
        assertThat(client.sent.getString("currency")).isEqualTo("INR");
        assertThat(client.sent.getString("receipt")).isEqualTo("rcpt_1");
    }

    @ParameterizedTest
    @CsvSource({"'',''", "key,''", "'',secret", "' ',secret"})
    void missingKeysAre503AndRazorpayIsNotCalled(String keyId, String keySecret) {
        FakeRazorpay client = new FakeRazorpay(keyId, keySecret);

        PaymentException e = catchThrowableOfType(PaymentException.class, () -> client.createOrder(100, "INR", "r"));

        assertThat(e.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(e.getCode()).isEqualTo("PAYMENT_NOT_CONFIGURED");
        assertThat(client.sent).isNull();
    }

    @Test
    void razorpayFailureIs502() {
        FakeRazorpay client = new FakeRazorpay("key", "secret");
        client.failure = new RazorpayException("BAD_REQUEST_ERROR: internal text");

        PaymentException e = catchThrowableOfType(PaymentException.class, () -> client.createOrder(100, "INR", "r"));

        assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(e.getCode()).isEqualTo("PAYMENT_PROVIDER_ERROR");
        assertThat(e.getMessage()).doesNotContain("internal text");
    }

    @Test
    void answerWithoutAnOrderIdIs502() {
        FakeRazorpay client = new FakeRazorpay("key", "secret");
        client.answer = new JSONObject();

        PaymentException e = catchThrowableOfType(PaymentException.class, () -> client.createOrder(100, "INR", "r"));

        assertThat(e.getCode()).isEqualTo("PAYMENT_PROVIDER_ERROR");
    }
}
