package com.banking.transactionservice.client;

import com.banking.transactionservice.exception.ApiException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import feign.FeignException;
import org.springframework.http.HttpStatusCode;

import java.util.Set;

//Explains what a failed call to account-service means for the transfer
public final class AccountServiceErrors {

    private static final ObjectMapper objectMapper = new ObjectMapper();

    //4xx answers that say "try again" (timeout, too early, too many requests), not "no"
    private static final Set<Integer> TEMPORARY = Set.of(408, 425, 429);

    private AccountServiceErrors() {
    }

    /**
     * true: account-service said no, so the balance did not change.
     * false: we do not know (timeout, 5xx, connection lost). The balance may have changed.
     */
    public static boolean isRefusal(FeignException e) {
        return e instanceof FeignException.FeignClientException && !TEMPORARY.contains(e.status());
    }

    //passes on account-service's status, code and detail
    public static ApiException toApiException(FeignException e, String transactionId) {
        String code = "DEBIT_REFUSED";
        String detail = "The account service refused the debit.";
        try {
            JsonNode problem = objectMapper.readTree(e.contentUTF8());
            code = problem.path("code").asText(code);
            detail = problem.path("detail").asText(detail);
        }
        catch (JsonProcessingException notJson) {
            //keep the general text
        }
        return new ApiException(HttpStatusCode.valueOf(e.status()), code, detail, transactionId);
    }
}
