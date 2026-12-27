package com.banking.accountservice;

import com.banking.accountservice.dto.CreateAccountRequest;
import com.banking.accountservice.entity.AccountType;

import java.math.BigDecimal;
import java.util.UUID;

public class TestAccounts {

    //a new email every time, because the tests share one in-memory database
    public static CreateAccountRequest request(String initialDeposit) {
        return new CreateAccountRequest("Test User", UUID.randomUUID() + "@example.com", "9999999999",
                AccountType.SAVINGS, new BigDecimal(initialDeposit));
    }
}
