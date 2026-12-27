# Study notes: the ideas behind this project

These notes explain the project one idea at a time. Each topic first explains the idea, then shows where this project uses it.

Interview questions and resume points are in [INTERVIEW_QA.md](INTERVIEW_QA.md).

**How to read file paths.** `...` stands for the long Java folder. For example, `transaction-service/.../service/OtpService.java` means `transaction-service/src/main/java/com/banking/transactionservice/service/OtpService.java`. The folder `respository` really is spelled that way in two services. Each service keeps its settings in `src/main/resources/application.yaml`.

**How to read code excerpts.** They are copied from the project. `// ...` means lines were left out.

## Contents

- [1. The project in 2 minutes](#1-the-project-in-2-minutes)
- [2. Follow one transfer](#2-follow-one-transfer)
- [3. Topics](#3-topics)
  - [3.1 Microservices and separate databases](#31-microservices-and-separate-databases)
  - [3.2 API gateway](#32-api-gateway)
  - [3.3 Rate limiting](#33-rate-limiting)
  - [3.4 REST, DTOs and validation](#34-rest-dtos-and-validation)
  - [3.5 Layers and dependency injection](#35-layers-and-dependency-injection)
  - [3.6 JPA and Hibernate](#36-jpa-and-hibernate)
  - [3.7 Feign](#37-feign)
  - [3.8 Kafka basics](#38-kafka-basics)
  - [3.9 At-least-once delivery, retries and dead-letter topics](#39-at-least-once-delivery-retries-and-dead-letter-topics)
  - [3.10 Saga and compensation](#310-saga-and-compensation)
  - [3.11 Idempotency and operationId](#311-idempotency-and-operationid)
  - [3.12 Transactional outbox](#312-transactional-outbox)
  - [3.13 Database transactions and row locks](#313-database-transactions-and-row-locks)
  - [3.14 Conditional status updates](#314-conditional-status-updates)
  - [3.15 Scheduled recovery job](#315-scheduled-recovery-job)
  - [3.16 Fraud rules](#316-fraud-rules)
  - [3.17 Redis](#317-redis)
  - [3.18 OTP verification](#318-otp-verification)
  - [3.19 Razorpay orders and signed webhooks](#319-razorpay-orders-and-signed-webhooks)
  - [3.20 Error handling with ProblemDetail](#320-error-handling-with-problemdetail)
  - [3.21 Configuration and secrets](#321-configuration-and-secrets)
  - [3.22 Actuator health](#322-actuator-health)
  - [3.23 Testing](#323-testing)
  - [3.24 CORS and the frontend proxy](#324-cors-and-the-frontend-proxy)
- [4. What this project does not do yet](#4-what-this-project-does-not-do-yet)
- [5. Glossary](#5-glossary)

## 1. The project in 2 minutes

This is a small bank backend. You can open an account and send money to another account.

Every transfer is checked for fraud. A normal transfer goes through. A strange one is paused, and the sender must enter a one-time password (OTP). If the OTP is wrong or late, the sender gets the money back.

The work is split over six small Spring Boot programs, called services. They talk in two ways:

- **REST call:** "do this now, I am waiting for your answer."
- **Kafka event:** "this has happened." The sender does not wait for the readers. Kafka is the program that stores and delivers these messages.

```text
                         +----------------------+
                         | frontend        5173 |
                         +----------+-----------+
                                    |
                                    v
                         +----------+-----------+
                         | api-gateway     8080 |
                         +----------+-----------+
                                    |
            +-----------------------+-----------------------+
            |                       |                       |
            v                       v                       v
   +--------+-------+      +--------+-------+      +--------+-------+
   | account        | REST | transaction    |      | payment        |
   | service   8081 |<-----| service   8082 |      | service   8083 |
   +--------+-------+      +--------+-------+      +--------+-------+
            ^                       ^                       |
            |                       |                       |
            v                       v                       v
   +--------+-----------------------+-----------------------+-------+
   |                       Kafka (events)                           |
   +--------+-----------------------------------------------+-------+
            ^                                               |
            |                                               |
            v                                               v
   +--------+-------+                              +--------+-------+
   | fraud-detection|                              | notification   |
   | service   8084 |                              | service   8085 |
   +----------------+                              +----------------+
```

Two arrows are left out to keep the picture simple. The fraud service also asks the account service for a balance over REST. The payment service also calls Razorpay, an outside payment company.

| Service | Port | Job | Stores data in |
|---|---|---|---|
| `api-gateway` | 8080 | Front door: passes requests on, limits their speed | Redis |
| `account-service` | 8081 | Accounts and balances | MySQL `account_db` |
| `transaction-service` | 8082 | Transfers and OTP check | MySQL `transaction_db`, Redis |
| `payment-service` | 8083 | Razorpay payment orders | MySQL `payment_db` |
| `fraud-detection-service` | 8084 | Decides: normal or suspicious | Redis |
| `notification-service` | 8085 | Writes customer alerts to its log | nothing |

These are the events:

| Kafka topic | Sent by | Read by |
|---|---|---|
| `transaction.initiated` | transaction | fraud |
| `fraud.check.clean` | fraud | transaction |
| `verification.required` | fraud | transaction |
| `transaction.otp.generated` | transaction | notification |
| `transaction.completed` | transaction | account, notification |
| `transaction.refunded` | transaction | notification |
| `fraud.detected` | transaction | account, notification |
| `payment.completed`, `payment.failed` | payment | notification |

## 2. Follow one transfer

Asha sends 1000 to Ravi. In all three stories the first part is the same: the money leaves Asha's account **before** the fraud check.

### a) A clean transfer

```text
 Asha        transaction        account          fraud
  |               |                |               |
  |-- transfer -->|                |               |
  |               |- Ravi active? >|               |
  |               |<---- yes ------|               |
  |               | save PENDING   |               |
  |               |- take 1000 --->|               |
  |               |<---- ok -------| Asha -1000    |
  |               | save PROCESSING|               |
  |<-- 201 -------|                |               |
  |               |                |               |
  |               |~ transaction.initiated ~~~~~~~>|
  |               |                |               | check rules
  |               |<~~~~~~~ fraud.check.clean ~~~~~|
  |               | save COMPLETED |               |
  |               |~ transaction ~>|               |
  |               |  .completed    | Ravi +1000    |

  --- REST call        ~~~ Kafka event
```

Asha gets her answer early, with status `PROCESSING`. She asks for the transfer again later to see how it ended.

### b) Suspicious, and the OTP is right

```text
 Asha        transaction        account          fraud
  |               |                |               |
  |      (money taken, status PROCESSING, as in a) |
  |               |                |               |
  |               |<~~~ verification.required ~~~~~|
  |               | make OTP, keep it 5 min        |
  |               | save PENDING_VERIFICATION      |
  |<~ OTP alert ~~|                |               |
  |               |                |               |
  |-- right OTP ->|                |               |
  |               | save COMPLETED |               |
  |<-- 200 -------|                |               |
  |               |~ transaction ~>|               |
  |               |  .completed    | Ravi +1000    |
```

The OTP alert travels through `notification-service`, which only writes it to its log.

### c) The OTP is wrong or too late

```text
                 +----------------------+
                 | PENDING_VERIFICATION |
                 +----------+-----------+
                            |
            +---------------+---------------+
            | wrong OTP                     | OTP expired
            v                               v
  +---------+----------+          +---------+----------+
  | save FLAGGED       |          | save FLAGGED       |
  | refundPending=true |          | refundPending=true |
  | block the sender   |          | do not block       |
  +---------+----------+          +---------+----------+
            |                               |
            +---------------+---------------+
                            |
                            v
              +-------------+-------------+
              | give 1000 back to Asha    |
              | (REST credit call)        |
              +-------------+-------------+
                            |
                            v
              +-------------+-------------+
              | refundPending=false       |
              | event transaction.refunded|
              +---------------------------+
```

There is only one try. A wrong OTP is treated as fraud. An expired OTP may just mean a slow person, so the account is not blocked. Ravi gets nothing in either case.

### All statuses in one picture

```text
                        +---------+
                        | PENDING |
                        +----+----+
                             |
              +--------------+--------------+
              | money refused               | money taken
              v                             v
         +----+---+                  +------+-----+
         | FAILED |                  | PROCESSING |
         +--------+                  +------+-----+
                                            |
            +-------------------------------+--------------+
            | clean               suspicious|              | no answer
            |                               |              | in 10 min
            v                               v              v
      +-----+-----+ right OTP +-------------+--------+ +---+-----+
      | COMPLETED |<----------| PENDING_VERIFICATION | | FLAGGED |
      +-----------+           +-------------+--------+ +---+-----+
                                            |              ^
                                            | wrong or     |
                                            | expired OTP  |
                                            +--------------+
```

- `FAILED` means no money moved.
- `FLAGGED` means the money was taken and must go back. `refundPending` tells you if that is still to be done.
- One rare step is not drawn: `FAILED` can become `FLAGGED` if two tries to take the money got different answers and one of them did take it.

### What if something crashes?

Suppose `transaction-service` stops right after the money was taken.

```text
  save PENDING ----> take 1000 ----> CRASH    (PROCESSING was never saved)
                                       |
                                       | service starts again
                                       v
                       +---------------+----------------+
                       | recovery job runs every 30 sec |
                       | finds: PENDING, over 2 min old |
                       +---------------+----------------+
                                       |
                                       v
                       +---------------+----------------+
                       | asks again: "take 1000",       |
                       | with the SAME operationId      |
                       +---------------+----------------+
                                       |
                                       v
                       +---------------+----------------+
                       | account-service: "I already    |
                       | did that one" and answers ok   |
                       +---------------+----------------+
                                       |
                                       v
                          save PROCESSING, carry on
```

The money is taken once, and the transfer continues. Topics 3.10 to 3.15 explain the parts that make this work.

## 3. Topics

### 3.1 Microservices and separate databases

**What is it?**
A microservice is a small program with one job. It runs on its own and can be restarted on its own. Each one owns its data, and the others must ask for it. Think of departments in a company: you ask the accounts department, you do not open its cupboard.

**Picture**

```text
  +-------------+   REST   +-------------+
  | transaction |--------->| account     |
  +------+------+          +------+------+
         |                        |
         v                        v
  +------+---------+       +------+-----+
  | transaction_db |       | account_db |
  +----------------+       +------------+

  transaction ----X----> account_db    (never directly)
```

**How we use it in this project**
There are six Maven projects, one per service. Three have a MySQL database. `docker/mysql/init/01-databases.sql` creates them:

```sql
CREATE DATABASE IF NOT EXISTS account_db;
CREATE DATABASE IF NOT EXISTS transaction_db;
CREATE DATABASE IF NOT EXISTS payment_db;
```

All three sit in one local MySQL server and share one database user, `fds_app`. So the separation is a rule we follow in code, not a wall.

If every service changed the balance table itself, each would need its own copy of the balance rules, and one would soon get them wrong.

**Remember**
Separate databases keep services independent. The price: one database transaction can no longer cover the whole transfer. That is why we need a saga (3.10).

### 3.2 API gateway

**What is it?**
A gateway is one front door for many services. Callers need only one address. The gateway looks at the path and passes the request to the right service. It is like a receptionist who sends visitors to the right room.

**Picture**

```text
                         +-------------+
  /api/v1/accounts ----->|             |-----> account-service      8081
  /api/v1/transactions ->| api-gateway |-----> transaction-service  8082
  /api/v1/payments ----->|    8080     |-----> payment-service      8083
                         |             |
  .../deduct, .../credit>|             |--X    404, not public
                         +-------------+
```

**How we use it in this project**
The routes are in the `application.yaml` of `api-gateway`. This one sends transactions on:

```yaml
            - id: transaction-service
              uri: http://localhost:8082
              predicates:
                - Path=/api/v1/transactions/**
```

A **predicate** is the test a request must pass to use a route.

The account route is stricter. It lists the allowed paths one by one. `deduct` and `credit` change balances, so they are not on the list. Without this list, anyone could add money to an account through the front door.

**Remember**
List what is allowed instead of what is forbidden. A new internal endpoint then stays private until you decide otherwise.

### 3.3 Rate limiting

**What is it?**
Rate limiting stops one caller from sending too many requests. A common way is the **token bucket**. Each request costs one token, and new tokens drip in at a steady speed. An empty bucket means "no, wait".

**Picture**

```text
     10 new tokens per second
                |
                v
        +-------+-------+
        | bucket, holds |
        | at most 20    |
        +-------+-------+
                |
     request takes one token
                |
        +-------+--------+
        |                |
        v                v
   token found      bucket empty
   pass it on       answer 429
```

**How we use it in this project**
It is a filter on each gateway route. The counters live in Redis.

```yaml
                - name: RequestRateLimiter
                  args:
                    redis-rate-limiter.replenishRate: 10
                    redis-rate-limiter.burstCapacity: 20
```

`replenishRate` is the drip speed and `burstCapacity` is the bucket size. The payment route allows half as much: 5 and 10.

`RateLimiterConfig` in `api-gateway/.../config/` decides whose bucket to use: the caller's IP address. Without a limit, one broken script could keep all services busy.

**Remember**
A token bucket allows short bursts but limits the average speed. HTTP 429 means "too many requests".

### 3.4 REST, DTOs and validation

**What is it?**
REST means using web addresses for things and HTTP verbs for actions: `GET` reads, `POST` creates, `PUT` changes. A **DTO** (data transfer object) is a simple class for the data going in or out. **Validation** checks incoming data before any real work starts.

**Picture**

```text
  JSON ---> request DTO ---> valid? ---yes---> service ---> response DTO
                               |
                               no
                               |
                               v
                    400 and a message per field
```

**How we use it in this project**
The rules sit on the DTO fields. This is from `TransferRequest` in `transaction-service/.../dto/`:

```java
    @NotNull(message = "Amount is required")
    @Positive(message = "Amount must be positive")
    @Digits(integer = 13, fraction = 2, message = "Amount can have at most 13 digits and 2 decimals")
    private BigDecimal amount;
```

`@Valid` in `TransactionController` switches the rules on:

```java
    @PostMapping("/transfer")
    public ResponseEntity<TransactionResponse> transfer(
            @Valid @RequestBody TransferRequest request) {
```

`@Positive` stops a transfer of -1000. Taking -1000 from the sender would *give* them money. The account service checks the amount again, in case someone calls it directly.

Money is a `BigDecimal`, never a `double`. A `double` cannot store 0.1 exactly.

A new transfer answers 201 (created). If the account service gave no clear answer, it is 202 (accepted, not finished yet).

**Remember**
DTOs separate what callers see from what the database stores. Validate at the edge, and use `BigDecimal` for money.

### 3.5 Layers and dependency injection

**What is it?**
Code is split into layers with one job each. The **controller** speaks HTTP. The **service** holds the business rules. The **repository** talks to the database.

**Dependency injection** means a class does not create its helpers with `new`. It asks for them in its constructor, and Spring passes them in. A cook who is handed ingredients does not need to know the shop.

**Picture**

```text
  HTTP request
       |
       v
  +----+--------------+   +----------------+   +-------------------+
  | AccountController |-->| AccountService |-->| AccountRepository |
  | paths, status code|   | rules          |   | database queries  |
  +-------------------+   +----------------+   +---------+---------+
                                                         |
                                                         v
                                                       MySQL
```

**How we use it in this project**
`AccountService` in `account-service/.../service/` declares what it needs:

```java
@RequiredArgsConstructor
public class AccountService {
    // ...
    private final AccountRepository accountRepository;
    private final BalanceOperationRepository balanceOperationRepository;
```

`@RequiredArgsConstructor` comes from Lombok, a tool that writes boring code for you. Here it writes the constructor for the `final` fields.

`RazorpayOrderClient` shows why this helps. It is the only class that talks to Razorpay, so a test can pass in a fake one. If `PaymentService` created the Razorpay client itself, tests would need the real Razorpay.

**Remember**
Constructor injection makes needs visible and fakes easy. Keep business rules out of controllers.

### 3.6 JPA and Hibernate

**What is it?**
A Java program has objects, and a database has rows. **JPA** is the Java standard for connecting the two. **Hibernate** is the library that does the work. A class marked `@Entity` becomes a table, and each object becomes a row.

**Picture**

```text
  Account object                         accounts table
  +------------------------+             +--------------+---------+
  | accountNumber = "0042" |  Hibernate  | account_no.. | balance |
  | balance = 1000.00      |<----------->| 0042         | 1000.00 |
  +------------------------+             +--------------+---------+
```

**How we use it in this project**
From `Account` in `account-service/.../entity/`:

```java
    @Enumerated(EnumType.STRING)
    @Column( nullable = false)
    private AccountStatus status;
    @Column( nullable = false, precision = 15, scale = 2)
    private BigDecimal balance;
```

`EnumType.STRING` stores the word `ACTIVE`. The other choice stores a position number, which breaks when someone reorders the enum.

Repositories are only interfaces. Spring Data reads the method name and writes the query:

```java
    boolean existsByEmail(String email);
```

`ddl-auto: update` lets Hibernate add missing tables and columns at startup. That is handy while learning. Real systems use versioned migration scripts, with tools such as Flyway.

**Remember**
JPA is the standard, Hibernate is the worker, and Spring Data saves you from writing simple queries.

### 3.7 Feign

**What is it?**
Feign lets you call another service as if it were a normal Java method. You write an interface, and Feign writes the HTTP code. The caller waits for the answer.

**Picture**

```text
  transaction-service                         account-service
  +-----------------------+                   +---------------------+
  | client.deductAccount( |  PUT .../deduct   |                     |
  |   account, amount, id)|------------------>| AccountController   |
  |                       |<------------------|                     |
  +-----------------------+  200, 4xx, 5xx    +---------------------+
                             or no answer
```

**How we use it in this project**
`AccountServiceClient` in `transaction-service/.../client/`:

```java
@FeignClient(name = "account-service" , url = "${account.service.url}")
public interface AccountServiceClient {
    // ...
    @PutMapping("/api/v1/accounts/{accountNumber}/deduct")
    String deductAccount(@PathVariable String accountNumber, @RequestParam BigDecimal amount, @RequestParam String operationId);
```

A call over a network has **three** results, not two:

| Result | Meaning | What we do |
|---|---|---|
| 200 | Money taken | `PROCESSING` |
| Clear 4xx "no" | Nothing taken | `FAILED` |
| Timeout or 5xx | **We do not know** | Stay `PENDING`, ask again later |

`AccountServiceErrors.isRefusal` tells the last two apart. If a timeout counted as "failed", the sender could lose money that was in fact taken.

Timeouts are set to 2 seconds for connecting and 5 seconds for reading. Without them, one slow service could make its callers hang.

The fraud service has its own Feign client to read a balance.

**Remember**
A timeout does not mean failure. It means the result is unknown.

### 3.8 Kafka basics

**What is it?**
Kafka stores messages in named lists called **topics**. One program adds messages and other programs read them. It works like a notice board: the writer does not need to know who reads, and notices stay up after someone reads them.

- **Partition:** a topic is split into one or more lists. Order is kept only inside one partition.
- **Key:** a label on the message. The same key goes to the same partition, so messages with that key stay in order.
- **Consumer group:** readers that share the work. Each group gets every message once in normal running. Two groups each get their own copy.
- **Offset:** a bookmark. It says how far a group has read.

**Picture**

```text
  topic transaction.completed, one partition

   offset:   0       1       2       3
          +-------+-------+-------+-------+
          | tx A  | tx B  | tx C  | tx D  |  <--- new ones added here
          +-------+-------+-------+-------+
                      ^               ^
                      |               |
          account-server-group     notification-service-group
          is at offset 1           is at offset 3
```

**How we use it in this project**
A method with `@KafkaListener` runs for each message. From `AccountEventConsumer` in `account-service/.../service/`:

```java
    @KafkaListener(topics = "transaction.completed")
    public void consumeTransactionCompleted(
            @Payload Map<String, Object> payload){
```

The account service and the notification service use different groups. So one event both credits the receiver and writes the alerts.

Transfer events use the transaction id as key. `fraud.detected` uses the account number.

Amounts travel as text, such as `"1000.00"`, so no digits are lost on the way.

Without Kafka, the transaction service would call every other service itself and wait for each. If notifications were down, transfers would suffer.

**Remember**
One message, many groups, each with its own offset. Order is only promised inside a partition.

### 3.9 At-least-once delivery, retries and dead-letter topics

**What is it?**
**At-least-once** means a message is not dropped, but it may come twice. That happens when a reader does the work and then crashes before moving its bookmark. After the restart it reads the same message again.

A **retry** tries a failed message again. A **dead-letter topic** is a side list for messages that keep failing, like the shelf for undeliverable letters.

**Picture**

```text
  message ---> listener ---ok-----------------------> next message
                  |
                error
                  |
        +---------+------------------+
        |                            |
        v                            v
  maybe temporary              bad content
  (database down)              (field missing)
        |                            |
        v                            |
  try again, waiting longer          |
        |                            |
   still failing                     |
        |                            |
        +-------------+--------------+
                      |
                      v
            topic "<name>-dlt" ---> next message
```

**How we use it in this project**
Four services read events, and each has a small error-handling class. From `KafkaConfig` in `account-service/.../config/`:

```java
        ExponentialBackOff backOff = new ExponentialBackOff(1000, 2);
        backOff.setMaxInterval(30_000);
        backOff.setMaxElapsedTime(Duration.ofHours(1).toMillis());
        return backOff;
```

It waits 1, 2, 4 seconds and so on, but never more than 30 seconds, and gives up after about an hour. The account service is this patient because its messages move money: a short database outage must not leave the receiver unpaid. The other services try 3 more times and then give up.

A missing field throws `IllegalArgumentException`, and an unknown account throws `AccountException`. Trying again cannot fix those, so the message goes straight to the side list. `ErrorHandlingDeserializer` does the same job for messages that are not valid JSON.

Our listeners do not catch and hide errors. If they did, Kafka would think all is well, and the message would be lost.

Nothing reads the `-dlt` topics yet. A person must look at them.

**Remember**
At-least-once means duplicates are normal. So every reader must be safe to run twice (3.11).

### 3.10 Saga and compensation

**What is it?**
A **saga** is a long job made of small steps, each in its own service and database. There is no single "undo everything" button. If a later step fails, you run a new step that reverses the earlier one. That step is called **compensation**.

Booking a trip works the same way. If the hotel is full, you cancel the flight you already bought.

**Picture**

```text
  step 1              step 2             step 3
  +--------------+    +-------------+    +-----------------+
  | take money   |--->| fraud check |--->| credit receiver |
  | from sender  |    |             |    |                 |
  +--------------+    +------+------+    +-----------------+
         ^                   |
         |                   | OTP wrong, OTP expired,
         |                   | or no fraud answer
         |                   v
         |            +------+---------------+
         +------------| COMPENSATE:          |
                      | give the money back  |
                      +----------------------+
```

**How we use it in this project**
`TransactionService` in `transaction-service/.../service/` leads the saga. Its main rule: **first save what you plan to do, then call the other service, then save the result.**

Here is the compensation:

```java
    private boolean cancelAndRefund(Transaction transaction, TransactionStatus expected, String reason, boolean blockSender){
        if(!stateService.markFlagged(transaction.getId(), expected, reason, blockSender)){
            return false;
        }
        refund(transaction);
        return true;
    }
```

`markFlagged` saves `refundPending = true` before the refund call. If that call fails, the note stays in the database and the recovery job tries again. Without the note, a crash could make us forget that we owe the sender money.

**Remember**
A saga does not roll back. It moves forward with a new step that undoes the old one.

### 3.11 Idempotency and operationId

**What is it?**
An action is **idempotent** if doing it twice has the same effect as doing it once. Pressing a lift button twice does not bring two lifts. "Take 1000" is not idempotent by nature, so we must make it so.

The trick is to give each money movement its own name. The receiver writes the name down and refuses to do it again.

**Picture**

```text
  "take 1000, operationId = tx7:debit"
                    |
                    v
          +---------+----------+
          | is tx7:debit in    |
          | balance_operations?|
          +----+----------+----+
               |          |
              no         yes
               |          |
               v          v
      change balance     change nothing
      and save the id         |
               |              |
               +------+-------+
                      |
                      v
                  answer ok
```

**How we use it in this project**
One transfer can use up to three names: `<id>:debit`, `<id>:credit` and `<id>:refund`. `AccountService` in `account-service/.../service/` checks the name first:

```java
        Account account = lockAccount(accountNumber);
        if(isAlreadyApplied(operationId, accountNumber, OperationType.CREDIT, amount)){
            return;
        }
        recordOperation(operationId, accountNumber, OperationType.CREDIT, amount);
        account.setBalance(account.getBalance().add(amount));
```

The name and the new balance are saved in the same database transaction, so you never get one without the other. The `operationId` column is also unique in the database.

If the same name comes with another amount or account, the answer is 409 `OPERATION_CONFLICT`. That is a mistake, not a repeat.

Without this, a repeated `transaction.completed` event would credit Ravi twice.

`operationId` is optional in the API. A caller who leaves it out gets no protection.

**Remember**
At-least-once delivery plus an idempotent receiver gives you "the effect happens once".

### 3.12 Transactional outbox

**What is it?**
Often we must do two things: save to the database *and* send a Kafka message. A crash in between leaves one done and one missing.

The **outbox** solves this. We save the message as a row in our own database, together with the change. A small job sends the waiting rows later. You put the letter in your out-tray, and the post is collected afterwards.

**Picture**

```text
      one database transaction
  +-----------------------------------+
  | transactions:   status=COMPLETED  |
  | outbox_events:  new row, not sent |
  +-----------------+-----------------+
                    |
                    v
  +-----------------+-----------------+
  | every second:                     |
  | 1. read unsent rows, oldest first |
  | 2. send to Kafka, wait for its ok |
  | 3. mark the row as sent           |
  +-----------------+-----------------+
                    |
                    v
                  Kafka
```

**How we use it in this project**
`OutboxService.add` in `transaction-service/.../service/` stores the row:

```java
    @Transactional(propagation = Propagation.MANDATORY)
    public void add(String topic, String key, Object event) {
```

`MANDATORY` means it refuses to run unless a database transaction is already open. Nobody can add an event separately from its status change by accident.

`publishWaitingEvents` sends the rows. It stops at the first failure, so the order is kept.

A crash after step 2 but before step 3 sends the message twice. That is fine, because readers can handle repeats.

One event skips the outbox: `transaction.otp.generated`. An OTP should not be stored in MySQL. If that message is lost, the OTP expires and the sender is refunded.

Without the outbox, a transfer could be `COMPLETED` in the database while Ravi never gets his money.

**Remember**
The outbox replaces "save and send" with "save both, send later". It can repeat messages but does not forget them.

### 3.13 Database transactions and row locks

**What is it?**
A **database transaction** groups changes: all are saved, or none are.

That does not stop two requests from reading the same old balance. Then the second save wipes out the first. This is a **lost update**. A **row lock** prevents it: the first request holds the row, and the second one waits.

**Picture**

```text
  WITHOUT A LOCK (balance 1000)       WITH A LOCK (balance 1000)

  request A        request B          request A        request B
  read 1000                           lock, read 1000
                   read 1000                           wants lock
  save 900                            save 900         ...waits
                   save 800           release          gets lock
                                                       reads 900
                                                       save 700
  ends at 800: WRONG                  ends at 700: right
```

A takes 100 and B takes 200, so 700 is correct. On the left, B overwrites A's change.

**How we use it in this project**
`AccountRepository` in `account-service/.../respository/` asks for the lock:

```java
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from Account a where a.accountNumber = :accountNumber")
    Optional<Account> findByAccountNumberForUpdate(@Param("accountNumber") String accountNumber);
```

In MySQL this becomes `SELECT ... FOR UPDATE`. Deduct, credit and block all take the lock first, inside a method marked `@Transactional`. The lock is released when that transaction ends.

After taking the lock, `deductBalance` checks four things: is it a repeat, is the account active, is there enough money, and is the daily limit respected. The limit is 100,000 for savings accounts and 500,000 for the others.

One Spring trap: `@Transactional` works only when the method is called from *another* class. That is why `TransactionStateService` is separate from `TransactionService`.

**Remember**
`@Transactional` alone does not prevent lost updates. You also need a lock, a version check, or a conditional update.

### 3.14 Conditional status updates

**What is it?**
This is a way to change a row only if it is still in the state you expect. You ask: "set it to COMPLETED **where** it is still PROCESSING". The database says how many rows changed. 1 means you won, 0 means someone was faster.

**Picture**

```text
  "clean" result arrives          10-minute timeout fires
          |                                 |
          v                                 v
  PROCESSING -> COMPLETED?        PROCESSING -> FLAGGED?
          |                                 |
          +----------------+----------------+
                           |
                           v
                  database lets one win
                           |
          +----------------+----------------+
          |                                 |
          v                                 v
     1 row changed                    0 rows changed
     carry on                         stop, do nothing
```

**How we use it in this project**
From `TransactionRepository` in `transaction-service/.../repository/`:

```java
    @Query("update Transaction t set t.status = :next where t.id = :id and t.status = :expected")
    int changeStatus(String id, TransactionStatus expected, TransactionStatus next);
```

Every status change after `PENDING` goes through this query, called by `TransactionStateService`.

Without it, the two events in the picture could both succeed. Ravi would get the money *and* Asha would get a refund. The bank would lose 1000.

**Remember**
Do not read, check and then save in separate steps. Put the check inside the `UPDATE` and look at the row count.

### 3.15 Scheduled recovery job

**What is it?**
A scheduled job runs by itself at a fixed interval. Ours looks for transfers that got stuck and pushes them on. Think of a clerk who checks the "unfinished" tray twice a minute.

**Picture**

```text
  every 30 seconds
        |
        +--> PENDING for over 2 min -----------> ask for the money again
        |
        +--> PENDING_VERIFICATION, time is up -> cancel and refund
        |
        +--> PROCESSING for over 10 min -------> cancel and refund
        |
        +--> refundPending = true -------------> try the refund again
```

**How we use it in this project**
`TransactionRecoveryJob` in `transaction-service/.../service/`:

```java
    @Scheduled(fixedDelayString = "${transaction.recovery.interval}")
    public void recover() {
```

The times are settings in `application.yaml`. Each transfer is handled separately, so one failure does not stop the rest.

The job may collide with a live request. That is safe, because `operationId` (3.11) stops double money and conditional updates (3.14) stop double status changes.

Without this job, a crash after taking the money could leave it missing forever.

**Remember**
Saving your intention first is only useful if something later reads it and finishes the work.

### 3.16 Fraud rules

**What is it?**
A fraud rule is a simple test for unusual behaviour. It does not prove theft. It only says "ask the customer to confirm".

**Picture**

```text
  transaction.initiated
           |
           v
  1. more than 5 transfers in 60 sec? ----yes---+
           | no                                 |
           v                                    |
  2. over 5 x the usual amount? ----------yes---+--> verification.required
           | no                                 |
           v                                    |
  3. over 90% of the balance? ------------yes---+
           | no
           v
     fraud.check.clean
```

The first rule that says yes decides.

**How we use it in this project**
All rules are in `FraudDetectionService` in `fraud-detection-service/.../service/`. The limits are settings in `application.yaml`.

**Rule 1: too many, too fast.** Asha makes 6 transfers in one minute. Numbers 1 to 5 pass this rule. Number 6 is suspicious. The 60 seconds start at the first transfer.

**Rule 2: much bigger than usual.** The service keeps an average per sender:

| Transfer | Limit (5 x average) | Result | New average |
|---|---|---|---|
| 1000 | none yet | normal | 1000 |
| 2000 | 5000 | normal | (1000 + 2000) / 2 = 1500 |
| 8000 | 7500 | suspicious | stays 1500 |

This is not a true average. It is "old average plus new amount, divided by 2", so recent transfers count more. Suspicious amounts are left out. Otherwise one huge transfer would make the next one look normal.

**Rule 3: nearly the whole balance.** Asha has 10,000 and sends 9,500. The limit is 90% of 10,000, which is 9,000. So it is suspicious.

The money has already been taken when this check runs, and her balance shows only 500. So the service adds the amount back first:

```java
        BigDecimal balanceBeforeDebit = accountServiceClient.getBalance(accountNumber).add(amount);
```

Without that, the limit would be 90% of 500, and far too many normal transfers would look suspicious.

The decision is kept in Redis for 24 hours. If the same event comes again, the service repeats its old answer and does not count the transfer twice.

**Remember**
Simple rules are easy to explain and test. Know the weak spot too: a new sender has no average, so rule 2 cannot help yet.

### 3.17 Redis

**What is it?**
Redis is a very fast store that keeps its data in memory. It works like a big map: a key and a value. A key can have a **TTL** (time to live). When the time is up, Redis deletes the key by itself.

**Picture**

```text
  key (shortened)          value           disappears after
  +----------------------+---------------+-------------------+
  | velocity, account    | 4             | 60 seconds        |
  | average, account     | 1500.00       | never             |
  | decision, transfer   | CLEAN         | 24 hours          |
  | OTP, transfer        | six digits    | 5 minutes         |
  +----------------------+---------------+-------------------+
```

**How we use it in this project**
Three services use Redis: the gateway (rate limits), the fraud service (counter, average, decision) and the transaction service (OTP).

The counter in `FraudDetectionService` uses a small script that runs inside Redis:

```java
            local count = redis.call('INCR', KEYS[1])
            if redis.call('TTL', KEYS[1]) < 0 then
                redis.call('EXPIRE', KEYS[1], ARGV[1])
            end
            return count
```

`INCR` adds 1. `EXPIRE` sets the time limit. The script runs as one step. With two separate calls, a crash in between could leave a counter that never disappears. The sender would then be suspicious forever.

**Remember**
Redis suits short-lived data that many programs share. The balance stays in MySQL, because it must not be lost.

### 3.18 OTP verification

**What is it?**
An OTP is a one-time password: a short code that works once and only for a few minutes. It checks that the person has access to the customer's phone or email, not only to the account number.

**Picture**

```text
  verification.required
           |
           v
  make 6 digits ---> Redis, 5 min ---> event ---> notification log
                                                        |
                                                        v
                                               customer reads it
                                                        |
  POST .../{transactionId}/verify?otp=...  <------------+
           |
           +-- not 6 digits -----> 400, the try is not used up
           +-- not waiting ------> 409 INVALID_STATE
           +-- right ------------> COMPLETED
           +-- wrong ------------> FLAGGED, refund, block sender
           +-- expired ----------> FLAGGED, refund
```

**How we use it in this project**
`OtpService` in `transaction-service/.../service/` creates and stores the code:

```java
        String newOtp = String.format("%06d", secureRandom.nextInt(1_000_000));
        redisTemplate.opsForValue().setIfAbsent(KEY_PREFIX + transactionId, newOtp, OTP_VALIDITY);
```

- `SecureRandom` is made for secrets. Numbers from `Math.random()` can be guessed.
- `setIfAbsent` stores the code only if there is none yet. If the event comes twice, the customer still has one valid code.

`TransactionService.verifyOTP` checks the code. If two requests with the right code arrive together, the conditional update lets only one complete the transfer.

The code is six digits, so a million guesses would find it. Allowing one try makes guessing useless. It is strict: one typing mistake blocks the account. Many real systems allow about three tries.

**Remember**
A good OTP is random, short-lived, tied to one transaction and limited in tries.

### 3.19 Razorpay orders and signed webhooks

**What is it?**
Razorpay is a company that handles card and bank payments. First we create an **order** there. The customer then pays on Razorpay's page. Afterwards Razorpay calls *us* to say what happened. Such a call is a **webhook**.

Anyone on the internet could send a fake "it is paid" message. So Razorpay adds a **signature**, computed from the message and a secret that only we and Razorpay know. It is like a wax seal on a letter.

**Picture**

```text
  customer       payment-service               Razorpay
     |                  |                          |
     |-- create order ->|-- create order --------->|
     |                  |<------- order id --------|
     |                  | save CREATED             |
     |<-- order id -----|                          |
     |                                             |
     |-------------- pays on Razorpay page ------->|
     |                  |                          |
     |                  |<-- webhook + signature --|
     |                  | 1. signature right?      |
     |                  | 2. amount and INR match? |
     |                  | 3. save COMPLETED,       |
     |                  |    send the event        |
     |                  |--------- 200 ----------->|
```

**How we use it in this project**
`WebhookSignatureVerifier` in `payment-service/.../service/` computes the signature itself and compares:

```java
        if (signature == null || !MessageDigest.isEqual(
                hmac(rawBody).getBytes(StandardCharsets.UTF_8), signature.getBytes(StandardCharsets.UTF_8))) {
```

**HMAC** is the formula that mixes a message with a secret. We use the raw bytes, because one changed space gives a different signature. `MessageDigest.isEqual` takes the same time for every wrong guess, so timing gives no hints.

Other protections in `PaymentService`:

- The paid amount and currency must match our order, or the answer is 422.
- Repeated webhooks change nothing. A late "failed" cannot undo a paid order.
- If the Kafka event cannot be sent, the save is undone and we answer with an error. Razorpay then sends the webhook again.

Razorpay counts in paise, and 1 rupee is 100 paise. So 499.50 becomes 49950.

Without the signature check, anyone who knew an order id and its amount could mark it as paid.

A paid order only changes the payment's own status. It does **not** add money to an account in `account-service`.

**Remember**
Never trust a webhook because it reached you. Verify the signature first, then the amount, and expect repeats.

### 3.20 Error handling with ProblemDetail

**What is it?**
Errors should look the same everywhere, so programs can understand them. **ProblemDetail** is Spring's class for a standard JSON error format (RFC 9457).

**Picture**

```text
  service throws AccountException
                |
                v
  +-------------+--------------+
  | GlobalExceptionHandler     |
  | (@RestControllerAdvice)    |
  +-------------+--------------+
                |
                v
  422  { "status": 422,
         "code":   "INSUFFICIENT_BALANCE",
         "detail": "Insufficient balance for account 0042" }
```

**How we use it in this project**
The account, transaction and payment services each have a `GlobalExceptionHandler` in their `exception` package. It catches exceptions from all controllers in one place:

```java
    @ExceptionHandler(AccountException.class)
    public ProblemDetail handleAccountException(AccountException e) {
        log.warn("{}: {}", e.getCode(), e.getMessage());
        return problem(e.getStatus(), e.getCode(), e.getMessage());
    }
```

`detail` is for people. `code` is for programs, because it does not change when someone rewords the text. Validation errors also list each wrong field.

| Status | Meaning | Example code |
|---|---|---|
| 400 | Your input is wrong | `VALIDATION_FAILED`, `SAME_ACCOUNT` |
| 404 | It does not exist | `ACCOUNT_NOT_FOUND` |
| 409 | It does not fit the current state | `INVALID_STATE`, `DUPLICATE_EMAIL` |
| 422 | Understood, but a rule says no | `INSUFFICIENT_BALANCE` |
| 503 | Something we need is not available | `ACCOUNT_SERVICE_UNAVAILABLE` |

Unknown errors give a plain 500 message. The details go to the log only, so callers do not see our internals.

This matters inside the system too. The transaction service must know if "take 1000" was refused (4xx) or unclear (5xx).

**Remember**
Give people a message, give programs a code, and keep stack traces in the log.

### 3.21 Configuration and secrets

**What is it?**
Settings that differ between computers, such as addresses and passwords, do not belong in the code. A **secret** is a setting that must stay private. An **environment variable** is a value given to a program from outside when it starts.

**Picture**

```text
  .env.example  (in git, placeholders only)
       |
       | copy, then fill in your own values
       v
  .env  (ignored by git)
       |
       | load into the terminal
       v
  environment variable DB_PASSWORD
       |
       v
  application.yaml:  password: ${DB_PASSWORD}
```

**How we use it in this project**
From the `application.yaml` of `transaction-service`:

```yaml
    username: ${DB_USERNAME:fds_app}
    password: ${DB_PASSWORD} # no default on purpose: set it in the environment
```

The part after `:` is a default value. The password has none. If you forget to set it, MySQL refuses the login and the service does not start. That is better than silently using a weak password.

The Razorpay values are empty by default. The payment service still starts, but creating an order answers 503 `PAYMENT_NOT_CONFIGURED`.

Docker Compose reads `.env` by itself. The Spring services do not, so load it in each terminal first. `.env.example` shows the command.

If a real key is ever committed, deleting it is not enough. Git keeps the old version, so the key must be replaced.

**Remember**
Same code everywhere, different environment variables. Secrets never go into git.

### 3.22 Actuator health

**What is it?**
Actuator is a Spring Boot add-on that gives every service some ready-made pages about itself. The best known is **health**, which answers "are you working?" with `UP` or `DOWN`.

**How we use it in this project**
Each service exposes two pages, `health` and `info`:

```yaml
management:
  endpoints:
    web:
      exposure:
        include: health, info
```

Try `http://localhost:8081/actuator/health`. The frontend calls the same address to show which services are running.

Spring also checks things it knows about, such as the database and Redis, and includes them in the result. It has no ready-made Kafka check, so `UP` does not prove that events are flowing.

Exposing every page would be a mistake. Some of them reveal settings or let a caller change things.

**Remember**
`UP` means "this program and the parts it checked look fine". It does not mean a transfer will work.

### 3.23 Testing

**What is it?**
A test runs your code and checks the result automatically. A **unit test** checks one class. An **integration test** checks several parts together. A **mock** is a stand-in for something real, like a stunt double.

**Picture**

```text
  what runs for real in the tests        what is replaced
  +-----------------------------+        +------------------------+
  | our controllers             |        | MySQL ----> H2 database|
  | our services                |        | Kafka ----> mock       |
  | our repositories            |        | Redis ----> mock       |
  | Spring itself               |        | Razorpay -> mock       |
  +-----------------------------+        +------------------------+
```

**H2** is a small database that lives in memory and is asked to imitate MySQL.

**How we use it in this project**
Tests are in `src/test/java` of each service. Good ones to read:

- `TransactionSagaTests` follows whole transfers: clean, wrong OTP, unclear answers, repeats and two things at once.
- `AccountServiceTests` runs many debits in parallel and checks that no update is lost.
- `FraudDetectionServiceTests` checks the edges of each rule.
- `WebhookSignatureVerifierTests` checks right and wrong signatures.
- `GatewayRoutesTests` checks that deduct and credit are not public.

What these tests **prove**: our own rules work, including repeats and many collisions.

What they do **not** prove: that real MySQL locks behave exactly like H2, that Kafka and Redis settings are right, or that all six services work together. Each service is tested alone. If one renames an event field, the tests of the others still pass.

The next step would be **Testcontainers**, a library that starts the real programs in Docker during a test.

**Remember**
Say clearly what a test proves. A green test with mocks shows that your logic is right, not that the whole system is.

### 3.24 CORS and the frontend proxy

**What is it?**
A web page has an **origin**: its protocol, host and port. Browsers do not let a page read answers from another origin unless that server allows it. The rules for this permission are called **CORS** (cross-origin resource sharing).

Only browsers enforce this. `curl` does not care, so CORS is not a login.

**Picture**

```text
  WITHOUT THE PROXY
  page on :5173 ----------------------------> gateway :8080
                <--- browser hides answer ---

  WITH THE PROXY
  page on :5173 ---> Vite on :5173 ---------> gateway :8080
                <--- same origin, fine <-----
```

**How we use it in this project**
The page calls `/proxy/<service>/...` on its own address. Vite, the frontend's development server, passes the call on. From `frontend/dev/proxy.ts`:

```ts
        target,
        changeOrigin: true,
        rewrite: (path) => path.slice(prefix.length),
```

`rewrite` cuts off the `/proxy/...` part before the call reaches the backend. The proxy also refuses calls made by other websites.

It exists only while you run Vite. If you host the built frontend somewhere else, you need another solution, such as CORS settings in the gateway.

Only the payment service has CORS settings of its own, in `payment-service/.../config/corsConfig.java`. They allow any origin.

**Remember**
CORS protects the browser user. It does not protect your API. For that you need login and permission checks.

## 4. What this project does not do yet

It is good to know the limits of your own project and to say them openly.

- **No login or permissions.** Anyone who can reach the gateway can create accounts, start transfers from any account, or block an account.
- **Deduct and credit are open on port 8081.** The gateway hides them, but anyone who can reach that port directly can change balances.
- **Notifications are only logged.** No email or SMS is sent. The OTP can be read in the log, which would not be acceptable in a real bank.
- **`COMPLETED` comes before the receiver is credited.** The credit follows shortly through Kafka. If it keeps failing, the event ends in a dead-letter topic. Nothing reads that topic, so a person would have to repeat it.
- **Payments do not add money to an account.** A paid Razorpay order only updates `payment_db` and sends an event.
- **Old outbox rows are never deleted.** The table grows forever.
- **Not yet tested with the real programs.** The tests use stand-ins for MySQL, Kafka, Redis and Razorpay.

## 5. Glossary

| Word | Meaning |
|---|---|
| Actuator | Spring Boot add-on with health and info pages |
| At-least-once | A message is not dropped, but may come twice |
| Compensation | A new step that reverses an earlier one, such as a refund |
| Conditional update | Change a row only if it still has the expected value |
| Consumer group | Kafka readers that share the work |
| CORS | Browser rules for calling another origin |
| Dead-letter topic | Side list for messages that keep failing |
| Dependency injection | Spring passes a class the objects it needs |
| DTO | Simple class for data going in or out of an API |
| Entity | Java class that maps to a database table |
| Environment variable | Setting given to a program from outside |
| Event | Message saying that something has happened |
| Feign | Library that turns a Java interface into HTTP calls |
| Gateway | One front door for many services |
| HMAC | Signature made from a message and a shared secret |
| Idempotent | Doing it twice has the same effect as once |
| JPA / Hibernate | The Java standard for database mapping / the library that does it |
| Key (Kafka) | Label that decides the partition of a message |
| Lost update | One save silently overwrites another |
| Mock | Stand-in for a real part in a test |
| Offset | Bookmark that shows how far a group has read |
| operationId | Unique name of one money movement |
| Origin | Protocol, host and port of a web page |
| OTP | One-time password |
| Outbox | Table of messages waiting to be sent |
| Paise | Smallest unit of the rupee; 100 paise are 1 rupee |
| Partition | Part of a topic; order is kept inside it |
| ProblemDetail | Spring's class for standard JSON errors |
| Rate limiting | Stopping a caller who sends too many requests |
| Repository | Class or interface that talks to the database |
| Row lock | Others must wait before changing this row |
| Saga | Long job of small steps across several services |
| Topic | Named list of messages in Kafka |
| Transaction (database) | Group of changes: all are saved or none |
| TTL | Time after which Redis deletes a key |
| Validation | Checking input before using it |
| Webhook | A call from an outside system to tell us something |
