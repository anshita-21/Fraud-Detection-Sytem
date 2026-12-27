package com.banking.transactionservice;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.scheduling.config.ScheduledTaskHolder;

import static org.assertj.core.api.Assertions.assertThat;

//scheduling is on here (as in production); with an empty database the jobs find nothing to do
@SpringBootTest(properties = "transaction.scheduling.enabled=true")
class TransactionServiceApplicationTests {

	@Autowired
	ScheduledTaskHolder scheduledTasks;

	@Test
	void contextLoads() {
		assertThat(scheduledTasks.getScheduledTasks()).hasSize(2); //outbox publisher and recovery job
	}

}
