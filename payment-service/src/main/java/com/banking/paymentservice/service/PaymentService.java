package com.banking.paymentservice.service;

import com.banking.paymentservice.client.RazorpayOrderClient;
import com.banking.paymentservice.dto.CreatePaymentRequest;
import com.banking.paymentservice.dto.PaymentOrderResponse;
import com.banking.paymentservice.entity.Payment;
import com.banking.paymentservice.entity.PaymentStatus;
import com.banking.paymentservice.exception.PaymentException;
import com.banking.paymentservice.respository.PaymentRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentService {

    private final PaymentRepository paymentRepository;
    private final KafkaTemplate<String, Object> kafkaTemplate;
    private final RazorpayOrderClient razorpayOrderClient;

    private static final String CURRENCY = "INR";
    private static final String PAYMENT_COMPLETED_TOPIC = "payment.completed";
    private static final String PAYMENT_FAILED_TOPIC = "payment.failed";
    private static final String FAILURE_REASON = "Payment Failed via Razorpay";

    /**
     * create razorpay payment order
     * FLOW:
     * 1. create order in razorpay (bank page)
     * 2. save payment record in db
     * 3. return order details to frontend
     * 4. user pays
     * 5. razorpay calls webhook (webhook captures the status - success/fail)
     * @param request
     * @return
     */
    public PaymentOrderResponse createPaymentOrder(CreatePaymentRequest request) {
        log.info("Creating Payment Order for account : {} amount : {}", request.getAccountNumber(), request.getAmount());

        String receipt = "rcpt_" + System.currentTimeMillis() +
                UUID.randomUUID().toString().replace("-","").substring(0 , 10);
        String razorpayOrderId = razorpayOrderClient.createOrder(toPaise(request.getAmount()), CURRENCY, receipt);
        log.info("Razorpay order created: {}", razorpayOrderId);

        //2. save payment in record
        Payment payment = new Payment();
        payment.setRazorpayOrderId(razorpayOrderId);
        payment.setAccountNumber(request.getAccountNumber());
        payment.setAmount(request.getAmount());
        payment.setCurrency(CURRENCY);
        payment.setStatus(PaymentStatus.CREATED);
        payment.setDescription(request.getDescription());

        Payment savedPayment = paymentRepository.save(payment);

        return new PaymentOrderResponse(
                savedPayment.getId(),
                razorpayOrderId,
                request.getAmount(),
                CURRENCY,
                PaymentStatus.CREATED.name(),
                razorpayOrderClient.getKeyId()
                );
    }

    /**
     * payment.captured: the customer has paid.
     * Row lock, save and acknowledged kafka send are one unit: if the send fails, the save is
     * rolled back and razorpay gets a 5xx, so it sends the webhook again.
     */
    @Transactional
    public void completePayment(String orderId, String razorpayPaymentId, Long paise, String currency) {
        Payment payment = lockPayment(orderId);

        if (paise == null || paise != toPaise(payment.getAmount()) || !payment.getCurrency().equals(currency)) {
            throw new PaymentException(HttpStatus.UNPROCESSABLE_CONTENT, "AMOUNT_MISMATCH",
                    "The paid amount or currency does not match order " + orderId);
        }
        if (isPaid(payment)) {
            log.info("Payment {} is already {}, nothing to do", payment.getId(), payment.getStatus());
            return;
        }

        //a FAILED payment can still complete: the customer tried again on the same order
        payment.setRazorpayPaymentId(razorpayPaymentId);
        payment.setStatus(PaymentStatus.COMPLETED);
        payment.setFailureReason(null);
        paymentRepository.saveAndFlush(payment);

        //publish payment completed event
        Map<String, Object> event = event(payment);
        event.put("razorpayPaymentId", razorpayPaymentId);
        publish(PAYMENT_COMPLETED_TOPIC, payment.getId(), event);
    }

    /**
     * payment.failed: one attempt to pay failed. Same transaction rules as completePayment.
     */
    @Transactional
    public void failPayment(String orderId) {
        Payment payment = lockPayment(orderId);

        //webhooks can arrive late or twice: a paid order never becomes failed
        if (isPaid(payment) || payment.getStatus() == PaymentStatus.FAILED) {
            log.info("Payment {} is already {}, nothing to do", payment.getId(), payment.getStatus());
            return;
        }

        payment.setStatus(PaymentStatus.FAILED);
        payment.setFailureReason(FAILURE_REASON);
        paymentRepository.saveAndFlush(payment);

        Map<String, Object> event = event(payment);
        event.put("reason", FAILURE_REASON);
        publish(PAYMENT_FAILED_TOPIC, payment.getId(), event);
        log.warn("Payment Failed : {}", payment.getId());
    }

    private Payment lockPayment(String orderId) {
        return paymentRepository.findWithLockByRazorpayOrderId(orderId)
                .orElseThrow(() -> new PaymentException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND",
                        "No payment found for order " + orderId));
    }

    private static boolean isPaid(Payment payment) {
        return payment.getStatus() == PaymentStatus.COMPLETED || payment.getStatus() == PaymentStatus.REFUNDED;
    }

    //razorpay wants the lowest unit: 1 rs = 100 paise. Exact: throws instead of rounding or overflowing
    private static long toPaise(BigDecimal rupees) {
        return rupees.movePointRight(2).longValueExact();
    }

    private static Map<String, Object> event(Payment payment) {
        Map<String, Object> event = new HashMap<>();
        event.put("paymentId", payment.getId());
        event.put("accountNumber", payment.getAccountNumber());
        event.put("amount", payment.getAmount().toPlainString());
        return event;
    }

    private void publish(String topic, String paymentId, Map<String, Object> event) {
        try {
            kafkaTemplate.send(topic, paymentId, event).orTimeout(15, TimeUnit.SECONDS).join();
        } catch (KafkaException | CompletionException e) {
            throw new PaymentException(HttpStatus.SERVICE_UNAVAILABLE, "EVENT_NOT_PUBLISHED",
                    "The payment update could not be processed now. Please send it again.", e);
        }
    }

}
