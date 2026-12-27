package com.banking.transactionservice.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

//Starts the @Scheduled methods (OutboxService, TransactionRecoveryJob). Tests can switch them off.
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "transaction.scheduling.enabled", havingValue = "true", matchIfMissing = true)
public class SchedulingConfig {
}
