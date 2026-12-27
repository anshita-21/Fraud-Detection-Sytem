package com.banking.paymentservice.client;

import com.banking.paymentservice.exception.PaymentException;
import com.razorpay.Order;
import com.razorpay.RazorpayClient;
import com.razorpay.RazorpayException;
import lombok.Getter;
import org.json.JSONException;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** The only class that talks to Razorpay, so tests can replace it. */
@Component
public class RazorpayOrderClient {

    @Getter
    private final String keyId;
    private final String keySecret;

    public RazorpayOrderClient(@Value("${razorpay.key-id}") String keyId,
                               @Value("${razorpay.key-secret}") String keySecret) {
        this.keyId = keyId;
        this.keySecret = keySecret;
    }

    /**
     * Creates an order in Razorpay and returns its id (order_...)
     */
    public String createOrder(long amountInPaise, String currency, String receipt) {
        if (keyId.isBlank() || keySecret.isBlank()) {
            throw new PaymentException(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENT_NOT_CONFIGURED",
                    "Payments are not available: the Razorpay keys are not configured");
        }

        JSONObject orderRequest = new JSONObject();
        orderRequest.put("amount", amountInPaise);
        orderRequest.put("currency", currency);
        orderRequest.put("receipt", receipt);

        try {
            if (send(orderRequest).get("id") instanceof String orderId) {
                return orderId;
            }
            throw providerError(null);
        } catch (RazorpayException | JSONException e) { // JSONException: the answer was not JSON
            throw providerError(e);
        }
    }

    private static PaymentException providerError(Exception cause) {
        return new PaymentException(HttpStatus.BAD_GATEWAY, "PAYMENT_PROVIDER_ERROR",
                "Razorpay could not create the payment order. Please try again later.", cause);
    }

    // the network call
    protected Order send(JSONObject orderRequest) throws RazorpayException {
        return new RazorpayClient(keyId, keySecret).orders.create(orderRequest);
    }
}
