package com.banking.paymentservice.exception;

import lombok.Getter;
import org.springframework.http.HttpStatus;

/** An expected failure: the message is shown to the user, the code is for programs. */
@Getter
public class PaymentException extends RuntimeException {

    private final HttpStatus status;
    private final String code;

    public PaymentException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public PaymentException(HttpStatus status, String code, String message, Throwable cause) {
        super(message, cause);
        this.status = status;
        this.code = code;
    }
}
