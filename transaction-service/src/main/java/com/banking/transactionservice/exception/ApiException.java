package com.banking.transactionservice.exception;

import lombok.Getter;
import org.springframework.http.HttpStatusCode;

//An expected problem: the message is shown to the user, the code is for programs
@Getter
public class ApiException extends RuntimeException {

    private final HttpStatusCode status;
    private final String code;
    private final String transactionId; //null when no transaction was saved

    public ApiException(HttpStatusCode status, String code, String message) {
        this(status, code, message, null);
    }

    public ApiException(HttpStatusCode status, String code, String message, String transactionId) {
        super(message);
        this.status = status;
        this.code = code;
        this.transactionId = transactionId;
    }
}
