package com.banking.accountservice.service;

/*
Our transaction service will publish a transaction.initiated event this event will be
consumed by our accountEventConsumer so that it will hit a method to deduct balance(AccountService)
All money movement method will be under account service
*/
public class AccountEventConsumer {
}
