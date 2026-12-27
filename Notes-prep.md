# Interview questions and answers

Preparation notes for talking about this project in a Java backend interview.

## Contents

1. [How to use this file](#1-how-to-use-this-file)
   - [60-second introduction](#60-second-introduction)
2. [Explain your project on a whiteboard](#2-explain-your-project-on-a-whiteboard)
   - [Drawing 1: the services](#drawing-1-the-services)
   - [Drawing 2: one transfer](#drawing-2-one-transfer)
3. [Questions and answers](#3-questions-and-answers)
   - [Project walkthrough](#project-walkthrough)
   - [Java and Spring Boot](#java-and-spring-boot)
   - [REST and the gateway](#rest-and-the-gateway)
   - [Database and transactions](#database-and-transactions)
   - [Kafka](#kafka)
   - [Saga, outbox and idempotency](#saga-outbox-and-idempotency)
   - [Redis, OTP and fraud rules](#redis-otp-and-fraud-rules)
   - [Payments and security](#payments-and-security)
   - [Testing](#testing)
   - [System design and crashes](#system-design-and-crashes)
4. [Bugs I found and fixed](#4-bugs-i-found-and-fixed)
5. [Quick revision table](#5-quick-revision-table)
6. [Resume points](#6-resume-points)
7. [Weak spots and honest answers](#7-weak-spots-and-honest-answers)

---

## 1. How to use this file

1. Learn the 60-second introduction and the two drawings first. Most interviews start there.
2. Read an answer, open the class it names, then close both and say the answer aloud in your own words.
3. Practise the "They may ask next" parts too. That is where an interviewer checks whether you really understand.
4. The questions go from easy to hard. If time is short, do the walkthrough, database, Kafka and saga groups, then section 7.
5. If you don't know something, say so, and then say how you would find out.

**Be ready for "Does it work end to end?"** The code is complete and its automated tests pass, but the tests replace MySQL, Kafka, Redis and Razorpay with stand-ins. The whole system has not yet been run together against the real ones. Say this plainly. If you do run it, update your answer.

### 60-second introduction

> "My project is a banking backend with fraud detection. It is made of six Spring Boot services behind an API gateway.
>
> When a customer sends money, the transaction service saves the transfer and debits the sender. Then it sends a Kafka event to the fraud service. That service checks three things: how many transfers the account made in the last minute, whether the amount is unusual, and how much of the balance is being sent. A clean transfer completes and the receiver is credited. A suspicious one waits for a one-time password. If the password is wrong or expires, the sender gets the money back.
>
> The interesting part was keeping the money correct when something fails halfway. I use the saga pattern, idempotent balance changes, an outbox table for events, and a recovery job.
>
> It is a learning project. It is tested with in-process tests, and it does not have user login yet."

---

## 2. Explain your project on a whiteboard

Practise until you can draw both without looking. Talk while you draw.

### Drawing 1: the services

```
                      client
                        |
                        v
               +-----------------+
               |   api-gateway   |   routing, rate limit
               |      8080       |
               +-----------------+
                 |      |      |
        +--------+      |      +---------+
        |               |                |
        v               v                v
  +-----------+  +-------------+  +-----------+
  |  account  |<-| transaction |  |  payment  |---> Razorpay
  |   8081    |  |    8082     |  |   8083    |
  +-----------+  +-------------+  +-----------+
        ^             |   ^              |
        |             v   |              v
  +-------------------------------------------+
  |               Kafka (events)              |
  +-------------------------------------------+
        |   ^                            |
        v   |                            v
  +-----------+                  +--------------+
  |   fraud   |                  | notification |
  |   8084    |                  | 8085, to log |
  +-----------+                  +--------------+

  MySQL: account, transaction, payment (one database each)
  Redis: gateway limits, fraud counters, OTPs
  Not drawn: fraud also calls account over HTTP to read a balance
```

**What to say:**

1. "The client only talks to the gateway. It sends each path to the right service and limits how fast one IP address can call."
2. "Three services have a REST API and their own MySQL database: account, transaction and payment."
3. "Transaction calls account directly, because the user must know at once if the debit was refused."
4. "Everything that can happen a moment later goes through Kafka: the fraud check, crediting the receiver, and notifications."
5. "Notifications are only written to a log. No SMS or email is sent."

### Drawing 2: one transfer

```
 POST /transfer
      |
      v
 [PENDING]  saved before any money moves
      |
      v
 debit sender --+-- refused ----> [FAILED]  no money moved
      |         |
      | ok      +-- no answer --> stays [PENDING], a job asks again
      v
 [PROCESSING]  + event transaction.initiated
      |
      v
 fraud rules ---+-- clean ------> [COMPLETED] --> receiver credited
                |                      ^
                |                      | right OTP
                |                      |
                +-- suspicious -> [PENDING_VERIFICATION]
                                       |
                                       | wrong OTP or 5 minutes over
                                       v
                                  [FLAGGED] ----> sender refunded
                                  (wrong OTP also blocks the sender)
```

**What to say:**

1. "I save the transfer first, so there is always a record, even if the service crashes."
2. "The debit has three possible results: yes, no, or no answer. *No answer* is the hard one, because the money may or may not have moved."
3. "After the debit the fraud service decides. Clean completes. Suspicious needs an OTP, a one-time password."
4. "Every waiting state has a way out. If nobody enters the OTP, or the fraud check never answers, a job refunds the sender."

---

## 3. Questions and answers

### Project walkthrough

#### Q1. What does each service do?

| Service | Port | Job | Stores data in |
|---|---|---|---|
| api-gateway | 8080 | One entry point, routing, rate limiting | Redis |
| account-service | 8081 | Accounts, balances, blocking | MySQL |
| transaction-service | 8082 | Transfers, OTP check, refunds | MySQL, Redis |
| payment-service | 8083 | Razorpay orders and webhook | MySQL |
| fraud-detection-service | 8084 | Three fraud rules | Redis |
| notification-service | 8085 | Writes alerts to its log | Nothing |

#### Q2. Walk me through a successful transfer.

`TransactionService.transfer` checks that the sender and receiver are different and that the receiver is active. It saves the transfer as `PENDING`, then calls account-service to debit the sender. After that it marks the transfer `PROCESSING` and stores a `transaction.initiated` event.

The fraud service reads the event and answers `fraud.check.clean`. The transfer becomes `COMPLETED`, and a `transaction.completed` event tells account-service to credit the receiver.

#### Q3. Why did you use microservices?

To learn how services work together: messaging, separate databases, and failures between them. The parts are also naturally different. Fraud checking needs fast counters in Redis, while accounts need a safe database.

**They may ask next: would you do it for a real small product?** No. I would start with one application split into clear modules. Then a transfer could be a single database transaction. I would separate a part only when it needed its own scaling, releases or team.

#### Q4. Why do you debit the sender before the fraud check?

So the same money can't be spent again while the check is running. The cost is that if the transfer is cancelled later, I must refund it. A more realistic design is a *hold*, where the money is reserved first and then either taken or released.

#### Q5. Why is the debit a direct call but the credit an event?

The debit can be refused, for example when the balance is too low, and the user needs that answer now. So it is a direct HTTP call. The credit should almost always work and can be repeated safely, so it can happen a moment later through Kafka.

#### Q6. Does the whole system work end to end?

The code for the full flow is there, and tests cover each service's part of it. But the tests run in-process, with H2 instead of MySQL and mocks for Kafka, Redis and Razorpay. I have not yet run all the services together against the real systems. That is my next step.

> Change this answer once you have done a full run and seen both balances change.

### Java and Spring Boot

#### Q7. What does `@SpringBootApplication` do?

It combines three annotations. `@SpringBootConfiguration` marks the main configuration class. `@ComponentScan` finds my classes in this package and below. `@EnableAutoConfiguration` creates common objects based on the libraries and settings present. That is why I can inject `KafkaTemplate` without creating it myself.

#### Q8. What is dependency injection, and why through the constructor?

Spring creates the objects a class needs and passes them in, so the class does not create them itself. With a constructor, the fields can be `final`, nothing is missing after creation, and a test can pass in mocks. I use Lombok's `@RequiredArgsConstructor`, which writes a constructor for all `final` fields without a value.

#### Q9. What is the difference between `@Component`, `@Service` and `@Repository`?

All three make a class a Spring bean, which is an object Spring creates and manages. `@Service` just shows it holds business logic. `@Repository` marks database access and also turns database errors into Spring's own exception types. My repositories extend `JpaRepository`, so Spring finds them without the annotation.

#### Q10. How is each service organised?

In layers. The controller handles HTTP, the service holds the rules, and the repository talks to the database. DTOs, which are simple classes for request and response data, keep the API separate from the database entity. For example, `CreateAccountRequest` has no `balance` or `status` field, so a client can't set them directly.

```
 AccountController --> AccountService --> AccountRepository --> MySQL
   HTTP and DTOs       business rules      database access
```

#### Q11. Why `BigDecimal` for money and not `double`?

A `double` cannot store many decimal values exactly, so small errors add up. `BigDecimal` is exact. I compare with `compareTo`, because `equals` says 10.0 and 10.00 are different. In the database it is `precision = 15, scale = 2`.

**They may ask next: how do you create one?** From a string, like `new BigDecimal("0.10")`. Creating it from a `double` brings the error in with it.

#### Q12. How does `@Transactional` work?

Spring puts a *proxy*, a wrapper object, around my class. The proxy starts a database transaction before the method, commits it after, and rolls back if a runtime exception is thrown. It covers only that one database, not HTTP calls.

**They may ask next: what is the common trap?** Calling the method from inside the same class skips the proxy, so there is no transaction. That is why `TransactionStateService` is a separate class from `TransactionService`.

#### Q13. Do you put `@Transactional` on the whole transfer?

No. The transfer calls another service over HTTP. A transaction around it would hold a database connection while waiting, and a rollback would not undo the debit in the other service. So each status change is its own short transaction in `TransactionStateService`, and the remote call happens between them.

```
 save PENDING        debit over HTTP        save PROCESSING + event
 [ transaction ]     (no transaction)       [ transaction ]
```

#### Q14. How do you handle configuration and secrets?

Settings are in `application.yaml`, and secrets come from environment variables. `${DB_PASSWORD}` has no default, so the service won't start without it. `.env.example` lists the names with placeholder values only, and the real `.env` is ignored by Git.

### REST and the gateway

#### Q15. What does the API gateway do?

It gives clients one address. It uses Spring Cloud Gateway to send `/api/v1/accounts` to account-service, `/api/v1/transactions` to transaction-service and `/api/v1/payments` to payment-service. It also limits the request rate. The routes are in `api-gateway/src/main/resources/application.yaml`.

#### Q16. How does the rate limiter work?

It uses a *token bucket*. Each client IP has a bucket of tokens, and each request takes one. For accounts and transfers it refills 10 per second and holds at most 20. With no tokens left the client gets 429, Too Many Requests.

```
  refill 10 per second
        |
        v
   +---------+
   | bucket  |  max 20
   +---------+
        |
        v
  token left? --+-- yes --> forward to the service
                |
                +-- no ---> 429 Too Many Requests
```

**They may ask next: why keep the tokens in Redis?** So several gateway instances share the same count.

#### Q17. Which status codes do you use, and when?

- **201**: account, transfer or payment order created
- **202**: transfer accepted, but the debit result is not known yet
- **400**: the input is invalid
- **401**: the webhook signature is wrong
- **404**: the account, transfer or order does not exist
- **409**: it conflicts with the current state, such as a duplicate email or a blocked account
- **422**: the request is valid but a rule refuses it, such as too little balance
- **502 and 503**: something we depend on failed or is not available

#### Q18. How do you handle errors?

I throw a specific exception with a status and a code, such as `AccountException.insufficientBalance`. A `GlobalExceptionHandler` with `@RestControllerAdvice` turns it into a `ProblemDetail`, a standard JSON error format. The user gets a readable `detail`, and a program can use the `code`, for example `INSUFFICIENT_BALANCE`. Unexpected errors are logged, and the client sees only a general message.

#### Q19. How do you validate input?

With annotations on the DTO, such as `@NotBlank`, `@Positive` and `@Digits(integer = 13, fraction = 2)`, and `@Valid` in the controller. A bad request returns 400 and names each wrong field. `AccountService.toMoney` checks the amount again, because Kafka events reach the service without going through the controller.

#### Q20. Why does a transfer sometimes return 202 instead of 201?

Because sometimes we don't know if the debit happened, for example after a timeout. Returning an error would make the user try again and maybe pay twice. So `TransactionController` returns 202 with the saved transfer still `PENDING`, and the recovery job finishes it.

#### Q21. The debit and credit endpoints move money. Can a client call them?

Not through the gateway. It has an *allow-list*, which means only the listed paths are routed, and `deduct` and `credit` are not listed. They return 404. `GatewayRoutesTests` also tries tricks such as an encoded slash.

**They may ask next: is that enough?** No. Anyone who can reach port 8081 directly can still call them. A real system needs a private network and service-to-service authentication.

### Database and transactions

#### Q22. What is the difference between JPA, Hibernate and Spring Data JPA?

JPA is the standard, a set of rules and annotations like `@Entity`. Hibernate is the library that does the work and creates the SQL. Spring Data JPA sits on top and writes simple queries from method names, such as `findByAccountNumber`.

#### Q23. What is a database transaction, and where do you need one?

It is a group of changes that all succeed or all fail. In `AccountService.deductBalance`, the new balance and the row that records the debit are saved in one transaction. So there can't be a changed balance without a record, or a record without the change.

#### Q24. Two debits arrive at the same moment. What stops both from spending the same money?

A row lock. `deductBalance` first loads the account with `PESSIMISTIC_WRITE`, which becomes `SELECT ... FOR UPDATE`. The second debit waits until the first has committed, and then it reads the new balance.

```
 balance 1000, two debits of 700

 debit A: lock --> read 1000 --> save 300 --> commit
 debit B: wait ----------------------------> read 300 --> refused
```

**They may ask next: would `@Transactional` alone be enough?** No. A normal `SELECT` does not lock the row, so both could read 1000.

#### Q25. What is the difference between optimistic and pessimistic locking?

*Pessimistic* locks the row first, so others wait. *Optimistic* does not lock. It keeps a version number and fails if someone else changed the row. Optimistic suits rare conflicts. I chose pessimistic for balances because a clash means real money, and waiting is simpler than retrying.

**They may ask next: can it deadlock?** Each operation locks only one account, so two transfers can't hold one account each and wait for the other. If I ever lock two accounts, I would always lock them in the same order.

#### Q26. How do you stop two threads from changing the same transfer?

With a conditional update. It changes the status only if it is still the expected one:

Now, in `transaction-service/src/main/java/com/banking/transactionservice/repository/TransactionRepository.java`:

```java
    @Query("update Transaction t set t.status = :next where t.id = :id and t.status = :expected")
    int changeStatus(String id, TransactionStatus expected, TransactionStatus next);
```

The result is the number of rows changed. The thread that gets 1 won and continues. The one that gets 0 must do nothing. For example, the OTP request and the timeout job may run together, but only one can act.

#### Q27. Why must the lock be the first query in the transaction?

Because of how MySQL reads by default (`REPEATABLE READ`). The first plain read fixes a snapshot, and later plain reads see the data as it was then. If I read before getting the lock, I could miss a debit that was just committed. So `lockAccount` runs first, and only then do I check whether the operation was already done.

#### Q28. What does "one database per service" mean, and what does it cost?

Each service reads and writes only its own tables. Others must use its API or events. This lets a service change its tables freely. The cost is no joins and no shared transaction across services, which is why I need a saga.

**They may ask next: are they really separate?** They are separate databases on one MySQL server with one user, `fds_app`. So the split is by design, not physical.

#### Q29. What is `ddl-auto: update`, and would you use it in production?

Hibernate compares the entities with the tables at startup and adds what is missing. It is handy while developing. In production I would use Flyway, where each change is a reviewed, numbered SQL file. `update` does not rename or remove columns, and nobody reviews what it runs.

### Kafka

#### Q30. What is Kafka, and why did you use it?

Kafka stores messages, called events, that services publish and read. I use it when the sender does not need an answer immediately. If the fraud service is down for a minute, the events wait in Kafka and are processed when it comes back.

#### Q31. Explain topic, partition, offset and consumer group.

A *topic* is a named stream, such as `transaction.completed`. It is split into *partitions*, so work can be shared. An *offset* is a message's position in a partition. A *consumer group* is a team of consumers that share the work.

```
 transaction.completed
        |
        +--> account-server-group        --> credits the receiver
        |
        +--> notification-service-group  --> writes the alerts
```

Both groups get every event. Two copies of account-service would be in the same group and split the events between them.

#### Q32. Does Kafka keep messages in order?

Only inside one partition. Messages with the same key go to the same partition, and I use the transaction ID as the key for transfer events. There is no order between different topics. So each consumer checks the transfer's current status instead of trusting the order.

#### Q33. Can a message be delivered twice?

Yes. The position is saved after the message is processed. If the service crashes in between, the message comes again. This is called *at least once* delivery. So processing must be safe to repeat. See [idempotency](#saga-outbox-and-idempotency).

#### Q34. What happens when a consumer fails to process a message?

It is tried again, waiting a little longer each time. The account service keeps trying for about an hour, because its messages move money; the other services try 3 more times. If it still fails, it goes to a *dead-letter topic*, for example `transaction.completed-dlt`, so it is not lost and does not block the messages behind it. A message with missing fields goes there straight away, because trying again won't help. This is set up in each consumer's Kafka configuration with `DefaultErrorHandler`.

**They may ask next: who reads the dead-letter topic?** Today nobody does automatically. A person must look at it and send the message again. I would add an alert and a small replay tool.

#### Q35. What is a poison pill?

A message that fails every time, such as one that is not valid JSON. It fails before my listener is even called, so a `try/catch` there doesn't help, and the consumer could be stuck on it forever. `ErrorHandlingDeserializer` catches the problem, and the message goes to the dead-letter topic with its original bytes.

#### Q36. How do services agree on the event format?

By agreed field names, checked in tests. Events are JSON, and each consumer reads them as a `Map` and fails clearly if a field is missing. Amounts are sent as text, such as `"250.00"`, so no service changes the number by accident.

**They may ask next: how would you improve it?** I would use a shared schema, such as Avro with a schema registry, so a wrong field is caught before release.

#### Q37. Doesn't Kafka's "exactly once" solve duplicates?

Not here. It covers reading from Kafka and writing back to Kafka. My credit is a change in MySQL, which is outside that. So I make the credit itself safe to repeat.

### Saga, outbox and idempotency

#### Q38. What is a saga?

A way to do one business action across several services without one big transaction. Each step is a small local transaction. If a later step fails, you run an opposite step to fix it, called *compensation*. Here, if the OTP is wrong, the opposite of the debit is a refund.

**They may ask next: why not two-phase commit?** It locks data in all services until everyone agrees, so one slow service blocks the rest. A plain HTTP service or a Kafka consumer does not take part in it anyway.

#### Q39. Is your saga orchestration or choreography?

A mix. *Orchestration* means one service gives the orders. transaction-service owns the status and directly orders the debit and the refund. *Choreography* means services react to events. The fraud check and the receiver's credit work that way.

#### Q40. What does idempotent mean, and how did you do it?

Doing it twice has the same result as doing it once. Each money movement has an operation ID, such as `<transactionId>:debit`, `:credit` or `:refund`. account-service saves it in the `balance_operations` table, where it must be unique.

```
 credit(account, amount, "T1:credit")
        |
        v
 lock the account row
        |
        v
 "T1:credit" already saved? --+-- yes --> answer OK, change nothing
                              |
                              +-- no ---> save the ID + new balance
                                          in one transaction
```

**They may ask next: what if the same ID comes with a different amount?** It returns 409 `OPERATION_CONFLICT`, because that is a mistake and not a repeat.

#### Q41. What is the dual-write problem?

Saving to the database and sending to Kafka are two separate actions. If the service crashes between them, you have one without the other. For example, the transfer says `COMPLETED` but the event was never sent, so the receiver is never credited.

#### Q42. How does the outbox pattern solve it?

I don't send the event right away. I save it in an `outbox_events` table, in the same transaction as the status change. So both are saved or neither is. A scheduled method in `OutboxService` then sends the waiting rows and marks each one after Kafka confirms it.

```
 one database transaction
 +-------------------------------+
 | status = COMPLETED            |
 | outbox row: "tell the others" |
 +-------------------------------+
                |
                v   every second
        OutboxService --> Kafka --> confirmed? mark as sent
```

**They may ask next: can it send twice?** Yes, if it crashes after sending but before marking. That is fine for the money, because the credit is idempotent. The alert in the notification log could appear twice.

#### Q43. Is every event sent through the outbox?

No. In transaction-service the OTP event is sent directly, so that the OTP is never written to MySQL. If that message is lost, the OTP expires and the sender is refunded. payment-service also has no outbox. It sends the event while handling the webhook and returns an error if that fails, so Razorpay sends the webhook again.

#### Q44. What does the recovery job do?

`TransactionRecoveryJob` runs every 30 seconds and finishes stuck transfers:

| What it finds | What it does |
|---|---|
| `PENDING` for over 2 minutes | Repeats the debit with the same operation ID |
| `PENDING_VERIFICATION` after the OTP expired | Refunds the sender |
| `PROCESSING` for over 10 minutes | Cancels and refunds |
| A refund that was not confirmed | Repeats the refund |

If one transfer fails, it is logged and the job goes on to the next.

#### Q45. What if the refund itself fails?

The transfer is marked `FLAGGED` with `refundPending = true` before the refund call. If the call fails, that mark stays and the job tries again. The API shows `refundPending`, so it never says the money is back before account-service has confirmed it.

### Redis, OTP and fraud rules

#### Q46. What do you use Redis for?

Three things: rate-limit tokens in the gateway, fraud counters and averages, and OTPs. Redis is fast, can count safely when many requests come at once, and can delete a key by itself after a set time. Accounts and transfers stay in MySQL, because they must never be lost.

#### Q47. What are your fraud rules?

There are three, checked in this order in `FraudDetectionService`:

1. **Too fast:** more than 5 transfers in 60 seconds.
2. **Unusual amount:** more than 5 times the account's running average.
3. **Nearly everything:** more than 90% of the balance before the debit.

If one matches, the transfer needs an OTP. The limits are settings in `application.yaml`.

**They may ask next: how is the average calculated?** It is (old average + new amount) / 2, so recent transfers count more. Suspicious amounts are left out. Otherwise one large transfer would raise the average and make the next one look normal.

#### Q48. How do you count transfers per minute?

With a Redis counter for each account that disappears after 60 seconds. Adding one and setting the expiry must happen together. If the service crashed between them, the counter would never reset. So a small Lua script does both, because Redis runs a script as one step.

**They may ask next: what is the weakness?** The window starts at the first transfer. Someone can send 5 at the end of one window and 5 at the start of the next. A *sliding window*, using a Redis sorted set of times, fixes that.

#### Q49. The balance is read after the debit. Doesn't that break the 90% rule?

It would, so I add the amount back first. Without that, sending 50% would already look like 100% of what is left. It is still an estimate, because another transfer could change the balance in between.

#### Q50. How does the OTP flow work?

```
 verification.required
        |
        v
 create a 6-digit OTP --> store in Redis for 5 minutes
        |
        v
 status = PENDING_VERIFICATION
        |
        v
 transaction.otp.generated --> notification-service log
        |
        v
 POST /{transactionId}/verify --+-- right ----> COMPLETED
                                +-- expired --> FLAGGED + refund
                                +-- wrong ----> FLAGGED + refund + block
```

The OTP comes from `SecureRandom`, because `Math.random()` can be predicted.

**They may ask next: what if the user types only 5 digits?** That returns 400 and does not use up the single attempt.

#### Q51. What happens if Redis is down?

- **Gateway:** Spring's limiter lets requests through, so the system stays open without limits.
- **Fraud check:** it throws an error, is tried again, and then goes to the dead-letter topic. The transfer is refunded after 10 minutes. It is never approved unchecked.
- **Entering the OTP:** the user gets an error and the attempt is not used up.

### Payments and security

#### Q52. How does the Razorpay payment flow work?

The client asks for an order. `PaymentService` creates it at Razorpay, saves it as `CREATED` and returns the order ID. The customer pays on Razorpay's page. Razorpay then calls our *webhook*, which is a URL it uses to tell us the result.

**They may ask next: why not trust the browser to say it was paid?** The user controls the browser and could fake it.

**They may also ask: does the payment add money to the account?** Not yet. It is recorded as completed and an event is published, but only the notification service reads that event.

#### Q53. How do you know a webhook really comes from Razorpay?

Razorpay signs the message with a secret that only we share. `WebhookSignatureVerifier` calculates the same signature, an HMAC-SHA256 of the body, and compares the two. If they differ, it returns 401. This happens before the JSON is even read.

**They may ask next: why use the raw body?** The signature covers the exact bytes. Reading the JSON and writing it again can change a space or the order, and then the signature no longer matches.

**And why `MessageDigest.isEqual` instead of `equals`?** `equals` stops at the first difference, and that tiny time difference could help an attacker guess.

#### Q54. What if the same webhook comes twice, or in the wrong order?

`PaymentService` locks the payment row and checks its status. If it is already completed, a repeat does nothing. A late "failed" message never replaces "completed". A failed payment can still become completed, because the customer may try again. It also checks that the amount and currency match the order.

#### Q55. There was a password in your Git history. What do you do about it?

Change it at the source first. Deleting it from the current file does not remove it from older commits, so it must be treated as leaked. The current files read secrets from environment variables. Cleaning the history is an extra step and does not replace changing the password.

> The old commits do contain a database password and Razorpay keys. Replace them before you share the repository.

#### Q56. How would you add login?

With Spring Security and JWT, a signed token that says who the user is. The user logs in and sends the token with each request. The gateway and each service check it. Then I would add an ownership check, so you can only send from your own account. Login says who you are, and the ownership check says what you may do.

### Testing

#### Q57. How did you test the project?

With JUnit 5, Mockito and Spring's test tools, all in-process. `MockMvc` calls the controllers without a real server. H2, an in-memory database, replaces MySQL. Kafka, Redis and Razorpay are replaced by mocks. There is also a small React console in `frontend/` for trying the endpoints by hand.

**They may ask next: what do these tests not prove?** That the services work together over real Kafka, MySQL, Redis and Razorpay. For that I would use Testcontainers, which starts the real programs in Docker for a test.

#### Q58. How did you test two requests at the same time?

`AccountServiceTests` starts 30 threads together. Each one debits 5 from an account with 100. Exactly 20 must succeed, 10 must be refused, and the balance must be 0. H2's locks are not the same as MySQL's, so I would repeat this test on real MySQL.

#### Q59. How would you test that a listener is connected to its topic?

Some tests ask Spring which topics are registered. `FraudDetectionEventConsumerTests` does this for `transaction.initiated`. A plain unit test calls the method directly, so it would pass even if `@KafkaListener` were missing.

### System design and crashes

For every "what if it crashes" question, say three things: what is already saved, who notices, and why it is safe to repeat.

#### Q60. What if transaction-service crashes right after the debit?

The transfer is already saved as `PENDING`. After 2 minutes the recovery job repeats the debit with the same operation ID. account-service sees it was done, changes nothing and answers OK. The transfer then continues normally.

```
 save PENDING --> debit sent --> CRASH
                                   |
                          job, after 2 minutes
                                   |
                                   v
                 same debit, same ID --> "already done"
                                   |
                                   v
                              PROCESSING
```

#### Q61. What if Kafka is down?

The transfer is still accepted and debited, and its event waits in the outbox table. When Kafka returns, the event is sent. If it takes more than 10 minutes, the job cancels the transfer and refunds the sender. If a "clean" result arrives after that, it is ignored, because the transfer is no longer `PROCESSING`.

#### Q62. What if account-service is down?

- **Before anything is saved:** the receiver check fails and the user gets 503. No money moved.
- **During the debit:** the transfer stays `PENDING`, the user gets 202, and the job tries again.
- **During a refund:** `refundPending` stays true and the job tries again.
- **Before the credit:** the event waits in Kafka until the service is back.

#### Q63. What if the receiver's credit keeps failing?

The account service keeps trying for about an hour, so a short outage fixes itself. After that the event goes to the dead-letter topic. The transfer says `COMPLETED` but the receiver has no money yet, until someone sends the event again. That repeat is safe. To improve it, I would add an alert, and use a separate status until the credit is confirmed.

#### Q64. What if account-service becomes very slow?

The HTTP client gives up after 5 seconds, so requests don't wait forever. But many waiting requests can still use up the threads. I would add a *circuit breaker*, for example Resilience4j. After several failures it stops calling for a while and answers with an error straight away.

#### Q65. The user clicks "Send" twice. What happens?

Today, two transfers. The operation ID protects one transfer from being repeated inside the system, but each `POST /transfer` creates a new transfer. I would let the client send an `Idempotency-Key` header, save it with a unique rule, and return the first transfer when the same key comes again.

#### Q66. How would you handle much more traffic?

I would measure first to find the slow part. The services keep no state in memory, so I can run more copies. For Kafka I would add partitions, so more consumers can work in parallel. Busy accounts would still queue on their row lock, so I would keep that transaction short.

**They may ask next: can you run two copies of transaction-service today?** The money stays correct, because status changes are conditional and debits are idempotent. But both copies would send the same outbox rows. That is wasted work and can cause duplicate alerts, so I would let only one copy send at a time.

#### Q67. How would you prove that no money was lost?

With *reconciliation*, a regular check that the records agree. Every balance change after the opening deposit has a row in `balance_operations`. For each transfer I would check that there is one debit and exactly one matching credit or refund, and raise an alert if not. I don't have this check yet.

---

## 4. Bugs I found and fixed

**Read this first.** These fixes were made with AI assistance. Most of the bugs were found by reading the code, not by watching a running system. That is fine to say. What is not fine is claiming work you can't explain. For each story, open the old and new code, and study it until you can explain it without notes. If you can't explain one yet, leave it out.

An honest opening: *"I reviewed the project with an AI assistant and we found several bugs. I'll explain one that I studied closely."*

To see the old code, use `git show b32f820:<path>`.

### Bug 1: the listener that never listened

- **Problem:** The method that should read `transaction.initiated` had no `@KafkaListener`, so Kafka never called it.
- **How it showed:** There was no error at all. The transfer would stay `PROCESSING` forever, with the sender already debited.
- **Fix:** Add the annotation, and a test that checks the topic is registered.
- **Lesson:** Code that compiles is not always connected. Test the connection too.

Before, in `fraud-detection-service/src/main/java/com/banking/frauddetectionservice/service/FraudDetectionEventConsumer.java`:

```java
    public void consumeTransactionInitiated ( @Payload Map<String, Object> payload){
```

Now, in `fraud-detection-service/src/main/java/com/banking/frauddetectionservice/service/FraudDetectionEventConsumer.java`:

```java
    @KafkaListener(topics = "transaction.initiated")
    public void consumeTransactionInitiated(@Payload Map<String, Object> payload) {
```

### Bug 2: two services, two names for one field

- **Problem:** The sender wrote `receiverAccountNumber`, but account-service read `receiverAccount`. It also treated the amount as text when it was a number.
- **How it showed:** The name gave `null` and the amount threw a `ClassCastException`. The transfer would say `COMPLETED`, but the receiver would get nothing.
- **Fix:** Use the right name, accept text or a number, and reject an event with a missing field.
- **Lesson:** An event is a contract, just like an API. The compiler can't check it, so tests must.

Before, in `account-service/src/main/java/com/banking/accountservice/service/AccountEventConsumer.java`:

```java
            String receiverAccount = (String) payload.get("receiverAccount");
            BigDecimal amount = new BigDecimal((String) payload.get("amount"));
```

Now, in `account-service/src/main/java/com/banking/accountservice/service/AccountEventConsumer.java`:

```java
        String receiverAccountNumber = required(payload, "receiverAccountNumber");
        BigDecimal amount = new BigDecimal(required(payload, "amount"));
```

### Bug 3: errors that disappeared

- **Problem:** Listeners caught every exception. Most only logged it, and the fraud listener's `catch` block was empty.
- **How it showed:** Kafka saw a normal return and moved on, so a failed event was lost. This also made Bug 2 easy to miss.
- **Fix:** Remove the `catch`. The error handler tries again, and then moves the event to a dead-letter topic.
- **Lesson:** Catching an error is not the same as handling it.

Before, in `fraud-detection-service/src/main/java/com/banking/frauddetectionservice/service/FraudDetectionEventConsumer.java`:

```java
        catch (Exception e){}
```

### Bug 4: a typo that hid a worse bug

- **Problem:** The OTP path said `{transactionIdr}`, but the parameter was called `transactionId`. Behind it, `verifyOTP` never checked the transfer's status.
- **How it showed:** Every OTP request would fail with a 500. Fixing only the typo would have exposed the second bug. A finished transfer has no OTP in Redis, so verifying it again would count as "expired" and refund the sender, who had already paid. The receiver would keep the money too.
- **Fix:** Correct the name, and allow verification only when the status is `PENDING_VERIFICATION`. Otherwise return 409.
- **Lesson:** After fixing a bug, look at the code it was protecting.

Before, in `transaction-service/src/main/java/com/banking/transactionservice/controller/TransactionController.java`:

```java
    @PostMapping("/{transactionIdr}/verify")
```

Now, in `transaction-service/src/main/java/com/banking/transactionservice/service/TransactionService.java`:

```java
        if(transaction.getStatus() != TransactionStatus.PENDING_VERIFICATION){
            throw notWaitingForOtp(transactionId);
        }
```

### Bug 5: the guard that was backwards

- **Problem:** A check meant to skip repeated events used `==` instead of `!=`, and it had no `return`.
- **How it showed:** It logged "skipping" for good transfers and then completed every transfer anyway. A repeated event would publish a second completion, and a second credit.
- **Fix:** One conditional update from `PROCESSING` to `COMPLETED`. If no row changes, nothing else happens.
- **Lesson:** Test what a check must block, not only what it must allow.

Before, in `transaction-service/src/main/java/com/banking/transactionservice/service/TransactionService.java`:

```java
        if(transaction.getStatus() == TransactionStatus.PROCESSING){
            log.warn("Transaction {} not processing - skipping", transactionId);
        }
        completeTransaction(transaction);
```

Now, in `transaction-service/src/main/java/com/banking/transactionservice/service/TransactionService.java`:

```java
        stateService.markCompleted(transactionId, TransactionStatus.PROCESSING);
```

### Bug 6: two debits, one balance

- **Problem:** The balance was read, changed in Java and saved without a lock. This is called a *lost update*.
- **How it showed:** With one user it looks fine. With two debits at the same moment, both read 1000 and both save 300. 1400 has left, but the balance fell by only 700.
- **Fix:** Lock the row first with `PESSIMISTIC_WRITE`, inside `@Transactional`. A test with 30 threads checks the result.
- **Lesson:** "Read, check, write" is not safe when two requests run together.

Now, in `account-service/src/main/java/com/banking/accountservice/respository/AccountRepository.java`:

```java
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from Account a where a.accountNumber = :accountNumber")
```

### Bug 7: a webhook that trusted everyone

- **Problem:** The webhook secret was in the settings, but no code used it. The amount was not checked either.
- **How it showed:** Nothing failed. But anyone who knew an order ID could send a fake message and mark the order as paid.
- **Fix:** Check the signature on the raw body first, and then check the amount and currency.
- **Lesson:** A secret in a settings file protects nothing until the code checks it.

Before, in `payment-service/src/main/java/com/banking/paymentservice/controller/PaymentController.java`:

```java
    public ResponseEntity<String> handleWebhook(@RequestBody Map<String, Object> payload){
        paymentService.handleWebhook(payload);
```

Now, in `payment-service/src/main/java/com/banking/paymentservice/service/WebhookService.java`:

```java
        signatureVerifier.verify(rawBody, signature);
        JsonNode webhook = parse(rawBody);
```

### Bug 8: money gone, no record

- **Problem:** The transfer debited the sender first and saved the record afterwards.
- **How it showed:** Only in a crash or a database error between the two steps. The money would be gone, with no transfer in the database to explain it.
- **Fix:** Save `PENDING` first, give the debit an operation ID, and let the recovery job repeat it. The next event is saved in the outbox together with the status.
- **Lesson:** For every two lines, ask: what if it crashes between them?

```
 Before:  debit --> CRASH --> no record, money missing
 Now:     save PENDING --> debit --> CRASH --> job repeats safely
```

---

## 5. Quick revision table

| Term | In one line | Where in this project |
|---|---|---|
| API gateway | One front door for all services | `api-gateway` |
| Token bucket | Each request uses a token, and tokens refill over time | Gateway `application.yaml`, `RateLimiterConfig` |
| DTO | A simple class for API data | `TransferRequest`, `AccountResponse` |
| ProblemDetail | A standard JSON error format | `GlobalExceptionHandler` |
| Feign client | Call another service through a Java interface | `AccountServiceClient` |
| Transaction | Changes that all succeed or all fail | `TransactionStateService`, `AccountService` |
| Pessimistic lock | Lock the row first, so others wait | `AccountRepository.findByAccountNumberForUpdate` |
| Lost update | Two writers, and one change disappears | Prevented in `AccountService` |
| Conditional update | Change a row only if it is in the expected state | `TransactionRepository.changeStatus` |
| Saga | One action across services, in small steps | `TransactionService` |
| Compensation | An opposite step that repairs an earlier one | `TransactionService.refund` |
| Idempotent | Twice has the same result as once | `BalanceOperation` |
| Outbox | Save the event with the data, send it later | `OutboxEvent`, `OutboxService` |
| Recovery job | Finishes stuck transfers | `TransactionRecoveryJob` |
| Topic | A named stream of events | `transaction.completed` |
| Consumer group | Consumers that share the work | `group-id` in `application.yaml` |
| At least once | A message may come more than once | All `@KafkaListener` methods |
| Dead-letter topic | A place for messages that keep failing | `KafkaConfig`, `KafkaErrorHandlingConfig` |
| Poison pill | A message that can never be processed | `ErrorHandlingDeserializer` settings |
| TTL | Time until Redis deletes a key | `OtpService`, 5 minutes |
| Lua script | Several Redis commands as one step | `FraudDetectionService` |
| Webhook | Another system calls us with news | `PaymentController`, `WebhookService` |
| HMAC | A signature made with a shared secret | `WebhookSignatureVerifier` |
| Eventual consistency | The data agrees after a short delay | The receiver's credit |

---

## 6. Resume points

Use only the points you can explain with the code open. Three or four bullets are enough.

**One line:** Banking backend with six Spring Boot services, using Kafka and the saga pattern for transfers with rule-based fraud checks and OTP verification.

**Tech stack:** Java 17, Spring Boot, Spring Cloud Gateway, OpenFeign, Spring Data JPA, MySQL, Apache Kafka, Redis, Razorpay SDK, JUnit 5, Mockito, Docker Compose (MySQL, Redis and Kafka only).

### Bullets that are true of the code today

- Built a banking backend of six Spring Boot services with REST APIs, bean validation, clear error responses and a separate database for each service that stores records.
- Designed a money-transfer saga with OpenFeign and Kafka, with automatic refunds when OTP verification fails or a fraud check times out.
- Made balance changes safe to repeat and safe under parallel requests, using unique operation IDs and database row locks, covered by multi-threaded tests on H2.
- Added a transactional outbox, a scheduled recovery job, and dead-letter topics, so that crashes and failed events do not silently lose a transfer.
- Implemented fraud rules for transfer speed, unusual amounts and share of balance, with counters and OTPs that expire in Redis.
- Implemented Razorpay order creation and a webhook with HMAC signature, amount and duplicate checks, tested with mocks.

If asked, say which parts you built with AI assistance.

### Only after a successful live run

| Bullet | First you must |
|---|---|
| "Ran complete transfers across six services with real Kafka, MySQL and Redis" | Run a clean, a wrong-OTP and an expired-OTP transfer, and check both balances each time |
| "Integrated Razorpay test-mode payments" | Finish one test payment and receive its signed webhook |
| "Checked that transfers recover after a crash" | Stop a service in the middle of a transfer and see it finish or refund |
| "Tested parallel debits on MySQL" | Run the multi-threaded test on real MySQL |

### Don't say this

| Don't say | Because |
|---|---|
| "Production-ready" or "deployed" | It is a learning project and has not been deployed |
| "Secure" or "has login" | There is no login |
| "Sends SMS and email" | Alerts are only written to a log |
| "Exactly-once processing" | Messages can repeat. The balance change is safe to repeat |
| "AI" or "machine learning" fraud detection | It is three fixed rules |
| "Handles thousands of requests" or any speed figure | Nothing was measured |
| "Processes real payments" | It has only been tested with mocks |

---

## 7. Weak spots and honest answers

Don't hide these. Name the problem, explain why it matters, and say what you would do. That usually makes a better impression than a perfect story.

#### "There is no login. Anyone can send money from any account?"

Yes, anyone who can reach the API can, and they can also block any account. I kept the first version to the money flow. It must not be exposed to the internet like this. I would add Spring Security with JWT, and check that the sender's account belongs to the logged-in user.

#### "You say COMPLETED before the receiver has the money?"

Yes, for a short time. The credit happens when account-service reads the event. It is tried again if it fails, and it can't happen twice. A better design is a status such as `CREDITING`, with `COMPLETED` only after account-service confirms.

#### "Only one OTP attempt, and then you block the account?"

It is strict and simple, but not friendly. A small typing mistake cancels the transfer and blocks the account. There is also no unblock endpoint. And without login, someone else could enter a wrong OTP on purpose. I would allow three attempts, count them in Redis, and block only after that.

#### "The OTP is in your logs and in Kafka?"

Yes. Notifications are only written to a log, so in a demo that log is the only place to read the OTP. It also passes through Kafka as plain text. In a real system it must never be logged. I would send it through an SMS provider, encrypt the Kafka connection, and limit who can read that topic.

#### "All services use one MySQL server. Is that really separate?"

Only partly. Each service has its own database, and no service reads another's tables. But they share one server and one user, so if the server fails, all three stop. I would start with one user per service, and then separate servers if needed.

#### "You use ddl-auto: update?"

Yes, for local development only. It changes tables without a review, and it can't rename columns or undo a change. For production I would use Flyway and set Hibernate to `validate`, so it only checks that the tables match.

#### "How do you follow one transfer through six services?"

Today, by searching the logs for the transaction ID. Most log lines have it, but not all, and there is no tracing. I would add Micrometer Tracing with OpenTelemetry. It gives each request a trace ID that travels through HTTP and Kafka.

#### "What happens to messages in the dead-letter topic?"

They wait for a person. Nothing raises an alert or sends them again. This matters most for the receiver's credit, because a transfer can say `COMPLETED` while its credit is waiting there. I would add an alert and a way to replay the message. A replay is safe, because the credit is idempotent.

#### "Has it ever run for real?"

Not end to end yet. The logic is tested in-process with H2 and mocks. That proves the rules, but not the connections to real MySQL, Kafka, Redis and Razorpay. My next step is to start everything with Docker Compose, and then write one end-to-end test with Testcontainers.
