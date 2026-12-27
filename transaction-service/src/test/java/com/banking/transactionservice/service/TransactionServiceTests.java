package com.banking.transactionservice.service;

import com.banking.transactionservice.client.AccountServiceClient;
import com.banking.transactionservice.dto.AccountSummary;
import com.banking.transactionservice.dto.TransactionResponse;
import com.banking.transactionservice.dto.TransferRequest;
import com.banking.transactionservice.entity.Transaction;
import com.banking.transactionservice.entity.TransactionStatus;
import com.banking.transactionservice.repository.TransactionRepository;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class TransactionServiceTests {

    private final TransactionStateService stateService = mock(TransactionStateService.class);
    private final AccountServiceClient accountServiceClient = mock(AccountServiceClient.class);
    private final TransactionService transactionService = new TransactionService(
            mock(TransactionRepository.class), stateService, accountServiceClient, mock(OtpService.class));

    //the money is already debited, so the user must not see an error and transfer again
    @Test
    void databaseFailureAfterTheDebitAnswersPending() {
        Transaction pending = new Transaction();
        pending.setId("t1");
        pending.setSenderAccountNumber("1");
        pending.setAmount(BigDecimal.TEN);
        pending.setStatus(TransactionStatus.PENDING);
        when(accountServiceClient.getAccount("2")).thenReturn(new AccountSummary("2", "ACTIVE"));
        when(stateService.createPending(any())).thenReturn(pending);
        when(stateService.markProcessing("t1")).thenThrow(new DataAccessResourceFailureException("db down"));

        TransactionResponse response = transactionService.transfer(new TransferRequest("1", "2", BigDecimal.TEN, null));

        assertThat(response.getStatus()).isEqualTo(TransactionStatus.PENDING);
        verify(accountServiceClient).deductAccount("1", BigDecimal.TEN, "t1:debit");
        verify(accountServiceClient, never()).creditBalance(any(), any(), any());
    }
}
