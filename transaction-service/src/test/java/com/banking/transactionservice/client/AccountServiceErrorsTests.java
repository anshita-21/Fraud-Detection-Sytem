package com.banking.transactionservice.client;

import com.banking.transactionservice.FakeAccounts;
import com.banking.transactionservice.exception.ApiException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class AccountServiceErrorsTests {

    @ParameterizedTest
    @ValueSource(ints = {400, 404, 409, 422})
    void clientErrorsAreRefusals(int status) {
        assertThat(AccountServiceErrors.isRefusal(FakeAccounts.error(status, ""))).isTrue();
    }

    @ParameterizedTest
    @ValueSource(ints = {408, 425, 429, 500, 502, 503, 504})
    void everythingElseIsUnknown(int status) {
        assertThat(AccountServiceErrors.isRefusal(FakeAccounts.error(status, ""))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "<html>not json</html>", "[]"})
    void unexpectedBodyStillGivesAReadableError(String body) {
        ApiException e = AccountServiceErrors.toApiException(FakeAccounts.error(404, body), "t1");
        assertThat(e.getCode()).isEqualTo("DEBIT_REFUSED");
        assertThat(e.getMessage()).isEqualTo("The account service refused the debit.");
        assertThat(e.getStatus().value()).isEqualTo(404);
    }

    @Test
    void codeAndDetailArePassedOn() {
        ApiException e = AccountServiceErrors.toApiException(
                FakeAccounts.problem(422, "DAILY_LIMIT_EXCEEDED", "Limit reached"), "t1");
        assertThat(e.getCode()).isEqualTo("DAILY_LIMIT_EXCEEDED");
        assertThat(e.getMessage()).isEqualTo("Limit reached");
        assertThat(e.getTransactionId()).isEqualTo("t1");
    }
}
