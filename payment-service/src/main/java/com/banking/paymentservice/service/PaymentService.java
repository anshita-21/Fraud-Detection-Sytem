package com.banking.paymentservice.service;

import com.banking.paymentservice.dto.CreatePaymentRequest;
import com.banking.paymentservice.dto.PaymentOrderResponse;
import com.banking.paymentservice.respository.PaymentRepository;
import com.razorpay.RazorpayClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentService {
    
    private final PaymentRepository paymentRepository;
    
    private static final String PAYMENT_COMPLETED_TOPIC = "Payment.completed";
    private static final String PAYMENT_FAILED_TOPIC = "Payment.failed";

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
    public PaymentOrderResponse createPaymentOrder(CreatePaymentRequest request){
        log.info("Creating Payment Order for account : {} amount : {}", request.getAccountNumber(), request.getAmount());
        
        //get razorpay client
        RazorpayClient razorpayClient = new RazorpayClient();
    }

}
