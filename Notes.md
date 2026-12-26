# Concepts, interview questions and resume points

This guide explains the ideas behind the project, using its own code as the example, and then turns them into interview preparation. It covers six Spring Boot services that together model a bank transfer with fraud screening.

Three labels keep the claims honest throughout:

- **Implemented**: the code exists and reads as correct.
- **Intended, currently broken**: the design is visible in the code, but a defect stops it from working.
- **Absent**: a real system would need it, and this one does not have it.

Everything here comes from reading the source. The system was not run end to end while writing it, so there are no latency, throughput or accuracy figures. Do not add any to a resume unless you measure them yourself.

## Contents

- [1. Project in one minute](#1-project-in-one-minute)
- [2. End-to-end transfer walkthrough](#2-end-to-end-transfer-walkthrough)
- [3. Concepts in depth](#3-concepts-in-depth)
  - [3.1 Microservices and database-per-service](#31-microservices-and-database-per-service)
  - [3.2 API gateway and reactive routing](#32-api-gateway-and-reactive-routing)
  - [3.3 Token-bucket rate limiting with Redis](#33-token-bucket-rate-limiting-with-redis)
  - [3.4 REST, DTOs and bean validation](#34-rest-dtos-and-bean-validation)
  - [3.5 Layers, constructor injection and Lombok](#35-layers-constructor-injection-and-lombok)
  - [3.6 JPA, Hibernate and entities](#36-jpa-hibernate-and-entities)
  - [3.7 OpenFeign and synchronous calls](#37-openfeign-and-synchronous-calls)
  - [3.8 Kafka fundamentals](#38-kafka-fundamentals)
  - [3.9 Kafka delivery semantics](#39-kafka-delivery-semantics)
  - [3.10 Serialization and event contracts](#310-serialization-and-event-contracts)
  - [3.11 Saga and compensation](#311-saga-and-compensation)
  - [3.12 Fraud rules](#312-fraud-rules)
  - [3.13 Redis counters, TTL and OTP](#313-redis-counters-ttl-and-otp)
  - [3.14 Idempotency](#314-idempotency)
  - [3.15 Concurrent balance updates](#315-concurrent-balance-updates)
  - [3.16 Dual writes and the transactional outbox](#316-dual-writes-and-the-transactional-outbox)
  - [3.17 Razorpay orders and webhook signatures](#317-razorpay-orders-and-webhook-signatures)
  - [3.18 Error handling](#318-error-handling)
  - [3.19 Configuration and secrets](#319-configuration-and-secrets)
  - [3.20 Actuator and observability](#320-actuator-and-observability)
  - [3.21 Testing strategy](#321-testing-strategy)
  - [3.22 CORS and the dev proxy](#322-cors-and-the-dev-proxy)
- [4. Bugs found and what each teaches](#4-bugs-found-and-what-each-teaches)
- [5. Interview questions with model answers](#5-interview-questions-with-model-answers)
  - [5.1 Project-specific](#51-project-specific)
  - [5.2 Spring Boot and Java](#52-spring-boot-and-java)
  - [5.3 Microservices](#53-microservices)
  - [5.4 Kafka](#54-kafka)
  - [5.5 Redis](#55-redis)
  - [5.6 Database and transactions](#56-database-and-transactions)
  - [5.7 Security and payments](#57-security-and-payments)
  - [5.8 System design follow-ups](#58-system-design-follow-ups)
  - [5.9 Find the bug](#59-find-the-bug)
- [6. Resume points](#6-resume-points)
  - [6.1 Defensible today](#61-defensible-today)
  - [6.2 True only after specific fixes](#62-true-only-after-specific-fixes)
  - [6.3 Summary, tech stack and spoken pitch](#63-summary-tech-stack-and-spoken-pitch)
  - [6.4 What not to claim](#64-what-not-to-claim)

**Paths.** In citations, `...` stands for the Java package folder. For example, `transaction-service/.../service/TransactionService.java` means `transaction-service/src/main/java/com/banking/transactionservice/service/TransactionService.java`. The other services use `accountservice`, `frauddetectionservice`, `notificationservice`, `paymentservice` and `apigateway`. The folder name `respository` in the account and payment services is spelled that way in the repo. Each `application.yaml` is in that service's `src/main/resources/`.

**Code blocks.** Blocks starting with `// Sketch` are suggested fixes that are not in the repo. All other Java blocks are excerpts, sometimes with lines left out, shown by `// ...`.

---

## 1. Project in one minute

A customer sends money from one account to another. The sender is debited first, then a separate service checks whether the transfer looks fraudulent. A clean transfer completes and the receiver is credited. A suspicious one is held until the customer enters a one-time password (OTP). If the OTP is wrong or has expired, the sender is refunded, and a wrong OTP also blocks the account. A separate payment service creates Razorpay orders and receives payment results through a webhook.

| Service | Port | Responsibility | Storage |
|---|---|---|---|
| api-gateway | 8080 | Single entry point, routing, rate limiting | Redis (limiter state) |
| account-service | 8081 | Accounts, balances, blocking | MySQL `account_db` |
| transaction-service | 8082 | Transfers, OTP check, refunds, transfer status | MySQL `transaction_db`, Redis (OTP) |
| payment-service | 8083 | Razorpay orders and webhook | MySQL `payment_db` |
| fraud-detection-service | 8084 | Three fraud rules; no REST API | Redis (counters, averages) |
| notification-service | 8085 | Turns events into alerts, written to the log only; no REST API | None |

```mermaid
flowchart LR
    Client["Client"] --> GW["api-gateway"]
    GW --> ACC["account-service"]
    GW --> TXN["transaction-service"]
    GW --> PAY["payment-service"]
    GW -.->|"rate limit state"| REDIS[("Redis")]
    TXN -->|"Feign: deduct, refund"| ACC
    FRD["fraud-detection-service"] -->|"Feign: get balance"| ACC
    TXN <-->|"events"| KAFKA{{"Kafka"}}
    FRD <-->|"events"| KAFKA
    KAFKA -->|"events"| ACC
    KAFKA -->|"events"| NOT["notification-service"]
    PAY -->|"events"| KAFKA
    PAY -->|"create order"| RZP["Razorpay"]
    TXN -.->|"OTP"| REDIS
    FRD -.->|"counters"| REDIS
    ACC --> ADB[("account_db")]
    TXN --> TDB[("transaction_db")]
    PAY --> PDB[("payment_db")]
```

**The honest current state.** The pieces are there, but the full flow does not work as committed:

- `POST /api/v1/transactions/transfer` debits the sender, stores a `PROCESSING` transaction and publishes an event. The fraud consumer has no `@KafkaListener`, so nothing reads that event. The transfer never completes and the sender stays debited.
- If that were fixed alone, the fraud code would misread the event and call the wrong port, and the receiver credit would also fail on a payload mismatch.
- OTP verification always fails because the URL variable and the method parameter have different names.
- Payment notifications listen to topics whose names differ in case from the published ones, and the order request uses an invalid currency code.

[Section 4](#4-bugs-found-and-what-each-teaches) lists all the defects. They are open, not fixed. Knowing them well is an advantage: "here is what I found when I reviewed it, and why it happens" is a stronger interview answer than a claim that fails when someone clones the repo.

---

## 2. End-to-end transfer walkthrough

The diagram shows the intended design. `BREAK` notes mark where the committed code departs from it, with the bug number from section 4.

```mermaid
sequenceDiagram
    participant C as Client
    participant T as transaction-service
    participant A as account-service
    participant K as Kafka
    participant F as fraud-detection-service
    participant N as notification-service

    C->>T: POST /transfer
    T->>A: PUT /deduct (Feign, synchronous)
    A-->>T: sender debited
    T->>T: save PROCESSING
    T->>K: transaction.initiated
    T-->>C: 201 PROCESSING
    Note over K,F: BREAK B1 - no listener, flow stops here
    K->>F: transaction.initiated
    F->>A: GET /balance (Feign)
    Note over F,A: BREAK B2 and B3 - payload mismatch, wrong port
    F->>F: velocity, amount and balance rules

    alt Clean transfer
        F->>K: fraud.check.clean
        K->>T: fraud.check.clean
        T->>T: save COMPLETED
        T->>K: transaction.completed
        K->>A: credit receiver
        Note over K,A: BREAK B4 - payload mismatch, credit fails
        K->>N: debit and credit alerts
    else Suspicious, correct OTP
        F->>K: verification.required
        K->>T: verification.required
        T->>T: OTP in Redis for 5 min, save PENDING_VERIFICATION
        T->>K: transaction.otp.generated
        K->>N: OTP alert
        Note over K,N: BREAK B6 - formatting throws, OTP never logged
        C->>T: POST /verify with OTP
        Note over C,T: BREAK B5 - path variable mismatch, HTTP 500
        T->>T: save COMPLETED
        T->>K: transaction.completed
        K->>A: credit receiver (same BREAK B4)
    else Suspicious, wrong OTP
        C->>T: POST /verify with wrong OTP (same BREAK B5)
        T->>K: fraud.detected
        K->>A: block sender
        T->>A: PUT /credit refund (Feign)
        T->>T: save FLAGGED
        T->>K: transaction.refunded
        K->>N: refund and fraud alerts
    end
```

Step by step:

1. **Start.** `TransactionService.transfer` calls account-service to deduct the money, saves a row with status `PROCESSING`, then publishes `transaction.initiated`. The caller gets `201` with `PROCESSING`. That means "accepted", not "finished", so the caller has to look the transaction up again later.
2. **Screen.** `FraudDetectionService.checkTransaction` should fetch the balance and apply three rules, then publish either `fraud.check.clean` or `verification.required`.
3. **Clean path.** `TransactionService.processCleanResult` marks the transaction `COMPLETED` and publishes `transaction.completed`. account-service should then credit the receiver, and notification-service logs the alerts.
4. **Suspicious path.** `TransactionEventConsumer.consumeVerificationRequired` generates a six-digit OTP, stores it in Redis for five minutes, moves the transaction to `PENDING_VERIFICATION`, and publishes the OTP event.
5. **Verification.** `TransactionService.verifyOTP` has three outcomes. A correct OTP completes the transfer. A wrong OTP, on the first attempt, publishes `fraud.detected` and refunds the sender. A missing OTP is treated as expired and refunds the sender without blocking the account.

Two subtleties are worth remembering. First, `COMPLETED` is saved *before* the receiver is credited, and nothing reports back whether the credit succeeded. Second, expiry is only noticed when someone calls `verify`. If the customer never does, the money stays deducted, because no scheduled job looks for stale transfers.

`TransactionStatus` also declares `PENDING` and `FAILED`, but no code ever sets them.

---

## 3. Concepts in depth

### 3.1 Microservices and database-per-service

**Problem.** In one large application, every feature shares a codebase, a release and a database. A change to notifications can break transfers, and all parts must scale together.

**How it works.** A microservice owns one business capability and runs as its own process. *Database-per-service* means only the owning service touches its tables; others must use its API or its events. This stops one team's schema change from silently breaking another service.

**In this project. Implemented.** Each service has its own `pom.xml` and port, and there is no parent build tying them together. account-service, transaction-service and payment-service point to `account_db`, `transaction_db` and `payment_db`. transaction-service never reads the `accounts` table; it asks account-service.

The separation is *logical*. All three databases live on one MySQL server and use the same database user, so the server is a shared point of failure and nothing in the database's permissions enforces ownership.

**Trade-offs.** Splitting the data means giving up a single ACID transaction (all-or-nothing, isolated and durable) across debit, transfer record and credit. Most of the hard topics below, such as saga, idempotency and outbox, exist to compensate for that. For a project this size, a well-structured single application would be simpler and safer. The justification here is learning, and saying so is a good answer.

**Production would add** separate database users per service, container images and deployment manifests (`docker-compose.yml` starts only Redis, MySQL, ZooKeeper and Kafka, not the services), service discovery, and distributed tracing.

### 3.2 API gateway and reactive routing

**Problem.** Without a gateway, clients must know every service's address, and shared concerns such as rate limiting and authentication get repeated in each service.

**How it works.** A gateway receives each request, matches it to a *route* using *predicates* (conditions such as the path), runs *filters* (such as rate limiting), and forwards it. Spring Cloud Gateway's WebFlux version is *reactive*: a few event-loop threads handle many connections, because a thread is not held while waiting for a downstream reply. A `Mono` represents a value that will arrive later.

**In this project. Implemented.** Routes are declared in `api-gateway`'s `application.yaml`:

```yaml
            - id: account-service
              uri: http://localhost:8081
              predicates:
                - Path=/api/v1/accounts,/api/v1/accounts/**
```

Fraud and notification services have no route because they expose no business API.

**Limits.** The addresses are fixed, so there is no load balancing or discovery. The gateway does no authentication. The account route also covers `/deduct` and `/credit`, which are meant for internal use, so any caller can change a balance through the public entry point. And a gateway only protects traffic that goes through it: the service ports are still directly reachable.

Blocking code must never run on the event loop, since one blocked thread stalls many requests. That is why the gateway uses the reactive Redis starter, while the other services use the ordinary servlet stack, with one thread per request.

**Production would add** token validation, separate internal and public APIs, timeouts, circuit breakers, more than one gateway instance, and network rules that prevent bypassing it.

### 3.3 Token-bucket rate limiting with Redis

**Problem.** One client, faulty or hostile, can consume all the capacity.

**How it works.** Picture a bucket of tokens for each client. Each request takes one, tokens refill at a steady rate, and an empty bucket means `429 Too Many Requests`. The bucket's size sets how large a burst is allowed; the refill rate sets the long-term average. Spring's `RedisRateLimiter` keeps the state in Redis and updates it with a Lua script. Redis runs a script atomically, so concurrent requests, even from several gateway instances, cannot spend the same token.

**In this project. Implemented.**

```yaml
                    redis-rate-limiter.replenishRate: 10
                    redis-rate-limiter.burstCapacity: 20
```

Accounts and transactions use 10 per second with a burst of 20; payments use 5 and 10. *Worked example:* a client that has been idle sends 25 requests at once to an account URL. Twenty pass and five get `429`. One second later about ten more tokens are available.

`api-gateway/.../config/RateLimiterConfig.java`, method `keyResolver`, decides whose bucket to use:

```java
        return exchange -> Mono.just(
                exchange.getRequest()
                        .getRemoteAddress()
                        .getAddress()
                        .getHostAddress()
        );
```

**Limits.** An IP address is a weak identity. People behind one office network share a bucket, and if the gateway sits behind a load balancer or dev proxy, everyone appears to come from that proxy. Trusting `X-Forwarded-For` blindly is no better, because clients can forge it. Also, Spring's limiter is designed to let requests through if Redis fails (*fail open*), which favours availability over protection.

**Production would add** a key based on the authenticated user, stricter limits on `/verify` and `/transfer`, and an alert on Redis failure.

### 3.4 REST, DTOs and bean validation

**Problem.** Exposing database entities directly ties the public API to the schema, and lets clients set fields they should not control. Unchecked input spreads errors deep into the system.

**How it works.** A *DTO* (data transfer object) defines exactly what goes in or out. *Bean validation* declares rules as annotations, and `@Valid` makes Spring apply them before the controller method runs, returning `400` on failure.

**In this project. Implemented.** `transaction-service/.../dto/TransferRequest.java`:

```java
    @NotNull(message = "Amount is required")
    @Positive(message = "Amount mjust be positive")
    private BigDecimal amount;
```

`CreateAccountRequest` has no `status` or `accountNumber`, so a client cannot choose them; the server does. Creation endpoints return `201`, and account numbers are strings, because a 12-digit number may start with zero.

Two details matter. `@NotNull` is needed as well as `@Positive`, since most constraints treat `null` as valid. And money uses `BigDecimal`, because `double` cannot represent values such as 0.1 exactly.

**Limits.** Validation covers only the request bodies. `AccountController.deductBalance` and `creditBalance` take `amount` as an unchecked query parameter, so `deduct?amount=-100` *adds* 100: the balance check passes, and subtracting a negative number increases the balance. Those endpoints also use `PUT`, which HTTP defines as idempotent (repeating it has the same effect as doing it once), yet each repeat moves money again. A better model is `POST /accounts/{id}/debits` with a unique operation ID.

Validation messages such as "Amount is required" are not returned to the client with the default error response, because there is no exception handler ([3.18](#318-error-handling)).

### 3.5 Layers, constructor injection and Lombok

**Problem.** When HTTP handling, business rules and SQL are mixed, none can be tested or changed separately.

**How it works.** The *controller* translates HTTP, the *service* holds business rules, and the *repository* handles storage. *Dependency injection* means Spring creates the objects and passes each one what it needs, rather than classes calling `new`.

**In this project. Implemented.** `account-service/.../controller/AccountController.java`:

```java
@RequiredArgsConstructor
public class AccountController {
    private final AccountService accountService;
```

Lombok's `@RequiredArgsConstructor` generates, at compile time, a constructor for the `final` fields that have no initial value. Spring uses a class's only constructor automatically, so `@Autowired` is unnecessary. In `AccountService`, the `secureRandom` field is `final` but already initialised, so it is not a constructor parameter.

Constructor injection is preferred because dependencies can be `final`, an object can never exist half-built, and a unit test can simply pass mocks to `new`. The `@Value` settings in `FraudDetectionService` and `PaymentService` use field injection instead, which makes them harder to set in plain unit tests. A typed `@ConfigurationProperties` class would solve that.

**Limits.** Lombok's `@Data` on an `@Entity` is a known trap. It generates `equals` and `hashCode` from every field, so an entity's hash changes when its ID is assigned or its balance changes, which can lose it inside a `HashSet`. With relationships it can also trigger lazy loading or endless recursion. These entities have no relationships, so the risk is small, but `@Getter` and `@Setter` with ID-based equality is safer. For DTOs, Java records are a good alternative.

### 3.6 JPA, Hibernate and entities

**Problem.** Writing SQL and copying rows to objects by hand is repetitive.

**How it works.** *JPA* is a specification for mapping objects to tables. *Hibernate* implements it. *Spring Data JPA* sits on top and generates repository implementations, including queries derived from method names.

**In this project. Implemented.** From `transaction-service/.../repository/TransactionRepository.java`:

```java
    List<Transaction> findBySenderAccountNumberOrderByCreatedAtDesc(String accountNumber);
```

Spring Data turns the name into a query. It matches the sender only, so a receiver sees no incoming transfers in their history. From `account-service/.../entity/Account.java`:

```java
    @Enumerated(EnumType.STRING)
    @Column( nullable = false)
    private AccountStatus status;
    @Column( nullable = false, precision = 15, scale = 2)
    private BigDecimal balance;
```

`EnumType.STRING` stores `ACTIVE` rather than a position number, so reordering the enum cannot corrupt old rows. `precision = 15, scale = 2` gives an exact decimal column.

**Entity state.** Within a *persistence context* (Hibernate's working set of loaded entities), changes to a managed entity are detected and written automatically; this is *dirty checking*. Outside it, the entity is *detached*, and `save` merges its state back. By default, Hibernate's `UPDATE` writes *all* columns, not just the changed ones. That matters in [3.15](#315-concurrent-balance-updates).

**Limits.**

- `ddl-auto: update` alters the schema at startup. It is convenient in development, but it does not handle renames or drop old columns, and leaves no reviewed history. Production uses Flyway or Liquibase migrations, with `ddl-auto: validate`.
- Duplicate emails are rejected by calling `existsByEmail` and then `save`. Two simultaneous requests can both pass the check, and `email` has no unique constraint. Only a database constraint can guarantee uniqueness. `accountNumber` does have one.
- `senderAccountNumber` has no declared index, although history queries filter on it, and the list is not paginated.
- `show-sql: true` is useful for learning but noisy in production.

### 3.7 OpenFeign and synchronous calls

**Problem.** Calling another service by hand means building URLs, sending requests and parsing replies.

**How it works.** With OpenFeign you declare an interface annotated like a controller, and Spring generates an HTTP client for it.

**In this project. Implemented** in transaction-service (`AccountServiceClient`):

```java
    @PutMapping("/api/v1/accounts/{accountNumber}/deduct")
    String deductAccount( @PathVariable String accountNumber, @RequestParam BigDecimal amount );
```

The debit is synchronous for a good reason: the caller needs to know immediately if the account is blocked or short of money. In fraud-detection-service the client exists, but `account.service.url` points to port 8001 while account-service listens on 8081, so it is **currently broken**.

**Limits.** It looks like a local method call but is not. It can be slow, fail, or, worst of all, *time out with an unknown result*: the money may have been debited even though the caller saw an error. A blind retry could then debit twice. Synchronous calls also couple availability: when account-service is down, no transfer can start.

**Production would add** short, explicit timeouts, a circuit breaker (which stops calling a failing service for a while, for example with Resilience4j), an `ErrorDecoder` that turns remote errors into meaningful exceptions, and retries only for operations made safe by an idempotency key.

### 3.8 Kafka fundamentals

**Problem.** If transaction-service had to call fraud, account and notification services directly, it would depend on all of them being up, and adding a new consumer would mean changing the producer.

**How it works.** Kafka is a durable, append-only log.

- A *topic* is a named stream, split into *partitions*. Order is guaranteed only within a partition.
- A record's *key* selects its partition, so records with the same key in one topic stay in order, as long as the partition count does not change.
- In a *consumer group*, each partition is read by one member, so members share the work. Different groups each receive every record.
- An *offset* is a position in a partition. A group commits offsets to remember its progress.

**In this project.**

| Topic | Producer | Consumers | State |
|---|---|---|---|
| `transaction.initiated` | transaction | fraud | Broken: no listener (B1) |
| `fraud.check.clean` | fraud | transaction | Wired, but never reached because of B1 |
| `verification.required` | fraud | transaction | Wired, but never reached because of B1 |
| `transaction.otp.generated` | transaction | notification | Broken: formatting error (B6) |
| `transaction.completed` | transaction | account, notification | Account broken (B4); notification correct |
| `transaction.refunded` | transaction | notification | Wired, but published only from OTP verification, which B5 blocks |
| `fraud.detected` | transaction | account, notification | Wired, but blocked by B5 in the same way |
| `Payment.completed`, `Payment.failed` | payment | none | Broken: consumers use lower-case names (B7) |

`transaction.completed` shows groups in action. account-service uses `account-server-group` and notification-service uses `notification-service-group`, so both get every event.

Most events use the transaction ID as the key:

```java
        kafkaTemplate.send(TRANSACTION_INITIATED_TOPIC, savedTransaction.getId(), event);
```

`fraud.detected` uses the account number. Keying `transaction.initiated` by sender account instead would let one consumer see an account's transfers in order, which suits the velocity rule better. The cost is that a very busy account makes one partition "hot".

**Limits.** Topics are auto-created by the broker, so a mistyped name silently creates a new topic instead of failing. That is exactly why the payment topic bug is quiet. There is one broker, so no replication. Production would declare topics explicitly, with a chosen partition count and a replication factor of at least three.

`auto-offset-reset: earliest` means a group *with no committed offset* starts from the oldest retained record. It does not replay everything on each restart.

### 3.9 Kafka delivery semantics

**Problem.** A consumer can crash between doing its work and recording that it did it. The order of those steps decides what goes wrong.

**How it works.**

- *At most once*: commit first, then process. A crash loses work.
- *At least once*: process first, then commit. A crash repeats work.
- *Exactly once*: Kafka transactions provide this for read-process-write flows *inside Kafka*. They do not cover a MySQL update or an HTTP call.

The practical goal is therefore at-least-once delivery with idempotent processing, sometimes called *effectively once*.

**In this project.** Spring Kafka by default commits offsets after the listener returns, which gives at-least-once delivery. But every listener catches its exceptions, as in `AccountEventConsumer.consumeTransactionCompleted`:

```java
        catch (Exception e){
            log.error("Error while processing transaction completed : {}", e.getMessage());
        }
```

Spring sees a normal return and commits. A *failed* event is therefore logged and lost, not retried. So the code has the drawbacks of both models: duplicates are possible after a crash, and failures are dropped. In this case the lost event is a customer's credit.

**Production would add** letting exceptions escape to Spring Kafka's `DefaultErrorHandler`, with a limited number of retries and backoff, then a *dead-letter topic* where failed records are kept for inspection. It would also need `ErrorHandlingDeserializer`. The current configuration lacks it, so a record that is not valid JSON fails before the listener is called, and can block its partition by failing repeatedly (a *poison pill*).

On the producing side, `KafkaTemplate.send` is asynchronous and returns a future. The code ignores it, so a failed publish goes unnoticed by the business logic.

### 3.10 Serialization and event contracts

**Problem.** Kafka stores bytes. Producer and consumer must agree on their meaning, without a compiler to check it.

**How it works.** Spring's `JsonSerializer` writes JSON and, by default, adds a header with the Java class name. A consumer using that header would need the same class on its classpath, which ties the services together.

**In this project. Implemented.** The four consuming services ignore those headers and read every event as a map:

```yaml
            use:
              type:
                headers: false
            value:
              default:
                type: java.util.HashMap
```

This keeps the services independent, but moves every mistake from compile time to runtime. The producer sends `TransactionInitiatedEvent`, with fields `senderAccountNumber` and a numeric `amount`. The consumer in `FraudDetectionService.checkTransaction` does this:

```java
        String accountNumber = (String) payload.get("accountNumber");
        BigDecimal amount = new BigDecimal((String) payload.get("amount"));
```

The first line returns `null`, because no such key exists. The second throws `ClassCastException`: a JSON number becomes an `Integer` or `Double` in the map, never a `String`. A small local fix is:

```java
// Sketch: not in the repo
String accountNumber = (String) payload.get("senderAccountNumber");
BigDecimal amount = new BigDecimal(payload.get("amount").toString());
```

**Production would add** a typed event class in each consumer, amounts sent as strings (to avoid passing through a `Double`), an event ID, version and timestamp, and either a schema registry with Avro, Protobuf or JSON Schema, or consumer-driven contract tests. The setting `trusted.packages: "*"` should also be narrowed. It matters less while type headers are ignored, but it is a poor default because it permits any class to be deserialized if that changes.

### 3.11 Saga and compensation

**Problem.** Debit, transfer record and credit live in two databases, so one ACID transaction cannot cover them. *Two-phase commit* could, but it holds locks while waiting for all participants, and neither Kafka nor HTTP services fit it naturally.

**How it works.** A *saga* is a series of local transactions. If a later step fails, *compensating* actions undo the earlier ones in business terms. A refund is not a rollback: the debit really happened and others could see it. Sagas therefore lack isolation, and intermediate states such as `PROCESSING` need to be visible and named.

There are two styles. In *orchestration*, one coordinator tells each participant what to do. In *choreography*, services react to each other's events with no central controller.

**Which is this? A hybrid.** The code supports that conclusion:

- *Orchestration traits:* transaction-service owns the state in `TransactionStatus`. It directly commands the debit in `transfer` and the refund in `compensateTransaction`, and decides between completing and compensating.
- *Choreography traits:* it never commands a fraud check or the receiver's credit. It announces `transaction.initiated` and `transaction.completed`, and other services decide how to react. There is no saga definition or command/reply channel.

A precise summary is "a choreographed, event-driven saga in which transaction-service acts as a partial coordinator, with synchronous debit and refund steps."

**Compensation in the code.** `TransactionService.compensateTransaction` begins:

```java
        accountServiceClient.creditBalance(transaction.getSenderAccountNumber(), transaction.getAmount());

        transaction.setStatus(TransactionStatus.FLAGGED);
```

This is implemented, but its only entry point is `verifyOTP`, which cannot be reached over HTTP because of B5.

**Limits.**

- *Failure at the start:* if the debit succeeds and saving the transaction fails, there is no record of the debit and no compensation. Saving a `PENDING` row first fixes this, and gives the unused status a purpose.
- *Failure at the end:* if the receiver's credit fails, the transfer already says `COMPLETED`. A `CREDIT_PENDING` state and a success or failure reply from account-service would fix it.
- *No timeout:* a scheduled job should find transfers stuck in `PROCESSING` or `PENDING_VERIFICATION`.
- *Compensation can fail too:* refunds need to be idempotent and retried until they succeed.

### 3.12 Fraud rules

**Problem.** Decide quickly whether a transfer looks unusual, balancing missed fraud against annoying genuine customers.

**How it works.** `FraudDetectionService.performFraudChecks` applies three rules in order and stops at the first match. The limits come from `application.yaml`: 5 transactions, 5 times the average, and 0.90 of the balance. The rules are **implemented but unreachable** until B1 to B3 are fixed.

**Rule 1: velocity.** It counts an account's transfers in a 60-second window.

```java
        Long count = redisTemplate.opsForValue().increment(key);
        
        if(count != null && count == 1){
            redisTemplate.expire(key, 60, TimeUnit.SECONDS);
        }
```

It returns true when `count > 5`, so the *sixth* transfer is flagged, although the code comment suggests five.

This is a *fixed window*, which has an edge weakness. Suppose one transfer happens at t=0, four at t=58 to 59, and five at t=60 to 64. The key expires at t=60, so no window exceeds five. Yet nine transfers occurred in about seven seconds. A *sliding window*, for example a Redis sorted set of timestamps, avoids this.

**Rule 2: unusual amount.** It compares the amount with five times a stored average, then updates that average as `(old + amount) / 2`.

| Transfer | Average before | Limit (5x) | Result | Average after |
|---|---|---|---|---|
| 1,000 | none | none | clean, sets baseline | 1,000 |
| 1,200 | 1,000 | 5,000 | clean | 1,100 |
| 6,000 | 1,100 | 5,500 | **suspicious** | 3,550 |
| 6,000 | 3,550 | 17,750 | clean | 4,775 |

This is not a true mean. It is an *exponentially weighted moving average* in which the newest transfer always has half the weight. The table shows the weakness: the average is updated even by a suspicious transfer, so one large attempt makes the next look normal. Only confirmed transfers should update it. The first transfer is never judged by this rule. The message also says "3x" while the setting is 5.

**Rule 3: share of balance.** It flags an amount above 90% of the balance. But the sender has *already been debited* when the balance is read. With 10,000 in the account and a transfer of 4,800:

- Intended: 4,800 is below 90% of 10,000 (9,000), so it is clean.
- Actual: the remaining balance is 5,200, and 90% of that is 4,680. Since 4,800 is greater, it is suspicious.

In general the rule fires above about 47% of the original balance (0.9 / 1.9). The simplest fix is to include the pre-debit balance in the event.

**Production would add** more signals (device, location, new payee), a combined risk score, rules that analysts can change without a release, measured false-positive rates, and an audit record of each decision. These are hand-written rules, not machine learning.

### 3.13 Redis counters, TTL and OTP

**Problem.** Some data is short-lived, updated often, and must be shared between service instances. A relational table is a poor fit, and a Java map is not shared.

**How it works.** Redis holds data in memory and runs commands one at a time, so a single command such as `INCR` is atomic. A *TTL* (time to live) makes a key delete itself.

**In this project.**

| Key | Purpose | TTL |
|---|---|---|
| `fraud:velocity` + account | Transfer count | 60 seconds |
| `fraud:avg_amount` + account | Moving average | None |
| `verification:otp` + transaction ID | OTP | 5 minutes |

The names have no separator before the ID; `fraud:velocity:<account>` would be clearer. The OTP is stored with its expiry in one command, which is the right approach:

```java
            redisTemplate.opsForValue().set(otpKey, otp, OTP_EXPIRY_MINUTE, TimeUnit.MINUTES);
```

The velocity counter instead uses `INCR` followed by `EXPIRE`. If the service dies between them, the key never expires, and after five transfers that account would be flagged every time. A Lua script makes both steps atomic. The average has a similar gap: `GET`, calculate, `SET` can lose an update when two run together.

**OTP weaknesses.**

- It is generated with `Math.random()`, which is predictable. `SecureRandom` is the correct choice, and `AccountService` already uses it for account numbers.
- It is stored in plain text and published to Kafka in plain text. A production system would store a keyed hash and limit who can read the topic.
- One wrong attempt blocks the account, so a typing mistake is treated as fraud. Three attempts with a counter is more usual. One attempt does stop guessing.
- Reading and deleting the OTP are separate commands, so two simultaneous correct requests could both succeed. Redis `GETDEL` or a compare-and-delete script closes that gap.
- No SMS or email is sent. `NotificationService.sendAlert` only writes to the log, although the mail starter is in its `pom.xml`.

`RedisConfig` in transaction-service is an empty class. The `RedisTemplate<String, String>` it uses comes from Spring Boot's auto-configuration.

### 3.14 Idempotency

**Problem.** Networks retry, users double-click, and Kafka can redeliver. Repeating "add 500" adds 1,000.

**How it works.** An operation is *idempotent* if doing it twice has the same effect as doing it once. Setting a status to `BLOCKED` is naturally idempotent; adding to a balance is not. The usual solution is a unique operation ID, stored in the *same database transaction* as the effect. A repeated ID hits a unique constraint and is skipped.

**In this project.** `consumeVerificationRequired` has a correct status guard:

```java
            if(transaction.getStatus() != TransactionStatus.PROCESSING) {
                log.warn("transaction: {} not processing - skipping", transactionId);
                return;
            }
```

`TransactionService.processCleanResult` tries to do the same but gets it wrong. The condition is reversed and there is no `return`:

```java
        if(transaction.getStatus() == TransactionStatus.PROCESSING){
            log.warn("Transaction {} not processing - skipping", transactionId);
        }
        completeTransaction(transaction);
```

The normal case would still work, with a misleading log line, which is why this is easy to miss. But a duplicate event completes the transaction again and publishes a second credit, and a late one could complete a transfer that was already refunded.

`verifyOTP` has no status guard at all. It treats a missing OTP as expired. After a successful verification the OTP has been deleted, so calling `verify` again would *refund a completed transfer*. Today B5 hides this. **Fixing B5 without adding the guard would open a way to create money**, so they belong in the same change.

Even a correct status check has a race: two threads may both read `PROCESSING`. A conditional update settles it, because only one can change the row:

```java
// Sketch: not in the repo
@Modifying
@Query("update Transaction t set t.status = :next where t.id = :id and t.status = :expected")
int transition(String id, TransactionStatus expected, TransactionStatus next);
// Proceed only if the result is 1.
```

**Production would add** an `Idempotency-Key` header on `/transfer`, an operation ID on debits and credits, and a table of processed event IDs in account-service.

### 3.15 Concurrent balance updates

**Problem.** `AccountService.deductBalance` reads the balance, checks it, calculates in Java and writes it back:

```java
        if(account.getBalance().compareTo(amount) <= 0){
            throw new RuntimeException("Insufficient balance for account " + accountNumber);
        }
        account.setBalance(account.getBalance().subtract(amount));
        accountRepository.save(account);
```

Suppose the balance is 1,000 and two transfers of 700 arrive together. Both read 1,000, both pass the check, and both write 300. In total 1,400 was sent, but the balance fell by only 700. This is a *lost update*.

A less obvious case: Hibernate writes all columns by default. After a wrong OTP, the block (through Kafka) and the refund (through Feign) hit the same row at nearly the same time. If both read the row before either writes, the later write restores the other's old value. Either the refund disappears or the account becomes `ACTIVE` again.

**Does `@Transactional` fix it?** Not by itself. No method here has it, so the read and the write run in separate transactions. But even inside one transaction, at MySQL's default isolation level (`REPEATABLE READ`), an ordinary `SELECT` takes no lock, so both transactions can still read 1,000.

**Solutions.**

- *Atomic update:* let the database check and change in one statement. This is the simplest option for a balance.
- *Optimistic locking:* add a `@Version` field. Each update includes `WHERE version = ?`, and the loser gets an exception and retries. It suits rare conflicts.
- *Pessimistic locking:* `SELECT ... FOR UPDATE`, through `@Lock(PESSIMISTIC_WRITE)` inside a transaction. Others wait. It suits frequent conflicts, but adds waiting and the possibility of deadlock.

```java
// Sketch: not in the repo
@Modifying
@Transactional
@Query("""
    update Account a set a.balance = a.balance - :amount
    where a.accountNumber = :number and a.status = :active and a.balance >= :amount
    """)
int debit(String number, BigDecimal amount, AccountStatus active);
// 0 rows updated means: not found, not active, or not enough money.
```

A Java `synchronized` block is not a solution, because it works in only one JVM.

**Also note** that `<= 0` refuses a transfer of the *entire* balance. `< 0` would allow it. `compareTo` is correct for `BigDecimal`; `equals` treats 10.0 and 10.00 as different.

**Production would add** a *ledger*: an append-only table of debit and credit entries from which the balance can be derived and audited. The current design stores only the latest number, so a wrong balance cannot be explained afterwards.

### 3.16 Dual writes and the transactional outbox

**Problem.** `TransactionService.completeTransaction` saves to MySQL and then sends to Kafka:

```java
        transactionRepository.save(transaction);
        // ...
        kafkaTemplate.send(TRANSACTION_COMPLETED_TOPIC, transaction.getId(), completedEvent);
```

These are two systems with no shared transaction. If the process stops between them, the transfer says `COMPLETED` and the credit event never exists. Sending first only reverses the problem: the event could describe something that was never saved.

**How the outbox works.** Write the business row and an `outbox` row in one local database transaction. A separate relay reads unsent rows, publishes them, and marks them sent. The relay may poll, or read the database's change log (change data capture, for example with Debezium). If it crashes after publishing but before marking, it publishes again, so delivery is at least once and *consumers still need to be idempotent*.

**In this project. Absent.** The same gap occurs in `transfer`, `compensateTransaction`, `consumeVerificationRequired` and the payment webhook handlers.

`@TransactionalEventListener` with the `AFTER_COMMIT` phase is a lighter option. It prevents announcing something that rolled back, but an event can still be lost in a crash after the commit.

**Trade-off.** An outbox adds a table, a relay, cleanup and some delay. For money movement that is a fair price.

### 3.17 Razorpay orders and webhook signatures

**Problem.** Card and UPI payments happen on the provider's side. The browser's claim that "payment succeeded" cannot be trusted, because the user controls the browser.

**How it works.** The backend creates an *order* with the provider. The customer pays on the provider's checkout page. The provider then calls the backend's *webhook*, a URL that receives event notifications. The webhook is signed so the backend can prove who sent it.

**In this project.** `PaymentService.createPaymentOrder` calls Razorpay, saves a `CREATED` payment, and returns the order ID and the public key ID. The key secret stays on the server. `CREATED` means an order exists; it does not mean anyone has paid.

Razorpay expects the amount in the smallest unit, so rupees become paise:

```java
        int convertedAmount = request.getAmount().multiply(BigDecimal.valueOf(100)).intValue();
        JSONObject orderRequest = new JSONObject();
        orderRequest.put("amount", convertedAmount);
        orderRequest.put("currency", "USD/INR");
```

Two problems are visible. `"USD/INR"` is not a currency code; Razorpay expects a single code such as `INR`, so it should reject the order (not confirmed with a live call). And `intValue()` silently drops extra decimals and overflows above about 21.4 million rupees. `longValueExact()` would fail loudly instead.

**The webhook is not authenticated.** `razorpay.webhook-secret` is configured, but no Java code reads it. Anyone who knows an order ID can post a `payment.captured` event and mark that payment complete. Razorpay signs the *raw* request body using HMAC-SHA256 with the webhook secret and sends the result in `X-Razorpay-Signature`:

```java
// Sketch: not in the repo
@PostMapping("/webhook")
public ResponseEntity<String> handleWebhook(@RequestBody String rawBody,
        @RequestHeader("X-Razorpay-Signature") String signature) throws RazorpayException {
    if (!Utils.verifyWebhookSignature(rawBody, signature, webhookSecret)) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
    }
    // Parse rawBody only after this check.
    return ResponseEntity.ok("ok");
}
```

The body must be the original text. Parsing it into a map and writing it out again can change spacing or key order, and the signature would no longer match.

**Other limits.** Processing errors are caught, so the provider gets `200` even when saving failed, and has no reason to retry. Repeated or out-of-order events are not guarded against, so a late `payment.failed` could overwrite `COMPLETED`. And no service credits an account after a payment, so this is not a working account top-up.

### 3.18 Error handling

**Problem.** Clients need to tell "you made a mistake" from "we have a fault", and which mistake it was.

**In this project. Mostly absent.** Services throw plain `RuntimeException`:

```java
                .orElseThrow(() -> new RuntimeException("Account not found for accountNumber: " + accountNumber));
```

There is no exception handler, so not-found, duplicate email, insufficient balance and blocked account all return `500`. This has practical effects: a client cannot show a useful message, monitoring counts customer mistakes as server faults, and transaction-service cannot tell "insufficient funds" (do not retry) from "database down" (perhaps retry). A failed debit reaches it as a `FeignException` and becomes another `500`.

**The usual design** has specific exceptions, translated in one place:

```java
// Sketch: not in the repo
@RestControllerAdvice
class ApiExceptionHandler {
    @ExceptionHandler(AccountNotFoundException.class)
    ProblemDetail notFound(AccountNotFoundException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
    }
}
```

Reasonable mappings are `404` for not found, `409` for a duplicate email, and `422` or `409` for insufficient funds. `ProblemDetail` is Spring's support for the standard problem-JSON format.

**Swallowed exceptions** are the asynchronous version of the same problem. `FraudDetectionEventConsumer` has the worst case, an empty `catch (Exception e){}`: even with the listener added, B2 would fail without a trace. In `PaymentService`, `log.error("Error handling payment success", e.getMessage())` has no `{}` placeholder, so the message is discarded. Passing the exception itself as the last argument logs the full stack trace.

### 3.19 Configuration and secrets

**Problem.** The same build should run in every environment, and credentials should never be in source control.

**How it works.** Spring Boot reads settings from several sources, and environment variables override `application.yaml`. In `${NAME:default}`, the part after the colon is used when the variable is missing.

**In this project.** Fraud limits and service URLs are kept in configuration, which is good. Secrets are not handled properly. The database password is written in three `application.yaml` files, and the Razorpay settings use environment variables but have credentials committed as defaults. Deleting them from the current files is not enough, because Git keeps history. They must be *rotated*, meaning replaced and the old ones revoked.

A safer form has no default, so a missing secret stops startup:

```yaml
# Sketch: not in the repo
spring:
  datasource:
    password: ${DB_PASSWORD}
```

**Also open:** the services log in to MySQL as `fds_app`, but `docker-compose.yml` configures only the MySQL administrator account. On a fresh setup nothing creates that user, so the three database services cannot connect until someone does it by hand.

**Production would add** a secret manager, secret scanning before commits, and separate profiles per environment.

### 3.20 Actuator and observability

**Problem.** Operators and deployment platforms need to know whether a service is healthy, and what it is doing.

**In this project. Implemented, basic.** Every service includes Spring Boot Actuator and exposes `health` and `info`. The gateway also lists its `gateway` endpoint, which can reveal routing details and should not be public. Actuator adds health checks for components it finds, such as the database and Redis. There is no built-in Kafka health check, so `UP` does not prove that events are flowing.

That is a key point for this project: **every service could report `UP` while no transfer ever completes.** Health shows that a process and its dependencies are alive, not that the business flow works.

**Production would add** metrics through Micrometer (consumer lag, transfers by status, age of the oldest `PROCESSING` transfer), structured logs carrying the transaction ID, and distributed tracing across HTTP and Kafka. Separate *liveness* (restart me) and *readiness* (send me traffic) checks matter too, since restarting a service because its database is down does not help.

### 3.21 Testing strategy

**Problem.** Most defects here are at the *joins* between components: names, types, annotations, ports. The code compiles, so only tests or a real run will expose them.

**In this project.** Each service has one generated `contextLoads` test, which checks only that the application starts. For the three database services this needs a reachable MySQL. There are no tests of behaviour.

| Test type | Tool | What it would have caught |
|---|---|---|
| Unit | JUnit, Mockito | Reversed guard (B10), missing format arguments (B6), rule thresholds |
| Web slice | `@WebMvcTest` | Path variable mismatch (B5), error codes |
| Kafka integration | Testcontainers or embedded Kafka | Missing listener (B1) |
| Contract | Shared sample events, or Pact | Field and topic mismatches (B2, B4, B7) |
| Concurrency | Testcontainers with MySQL | Lost updates (B13) |
| End to end | All services running | Wrong port (B3), stuck transfers |

*Testcontainers* starts real MySQL, Redis and Kafka in Docker for a test. Prefer it to an in-memory database when checking locking, since databases behave differently.

If you add only one test, make it end to end: create two accounts, transfer 100, wait for `COMPLETED`, and check that *the sender lost 100 and the receiver gained 100*. It would fail on B1, then B2, B3 and B4 in turn. Because the flow is asynchronous, wait by polling with a time limit (Awaitility does this) rather than a fixed sleep.

### 3.22 CORS and the dev proxy

**Problem.** Browsers apply the *same-origin policy*: a page from one origin (scheme, host and port) cannot read responses from another unless that server allows it. *CORS* is the set of response headers that gives permission. For many requests, including JSON `POST`s, the browser first sends an `OPTIONS` *preflight*.

**In this project.** Only payment-service configures CORS, in `corsConfig`. It calls `allowedHeaders` twice and never sets allowed origins, so Spring's permissive default applies, which accepts any origin. The gateway has no CORS configuration, although it is the natural place for it, because it is the address browsers should call.

A React/Vite console is being added under `frontend/`. Its development server proxies API calls: the browser talks only to the Vite origin, which forwards the request server to server, so CORS does not apply. This helps in development only. A deployed site must either serve the page and the API from one origin or configure CORS at the gateway with a specific list of origins.

**Common misunderstanding.** CORS is not authentication. It controls what browsers let scripts read. `curl`, Postman and other servers ignore it, so it does nothing to protect `/credit`.

---

## 4. Bugs found and what each teaches

All of these are **open** in the current code. File names are given once; section 3 has the detail.

### Stops the main flow

| # | Cause | Effect | Fix sketch | Lesson |
|---|---|---|---|---|
| **B1** | `FraudDetectionEventConsumer.consumeTransactionInitiated` has no `@KafkaListener` | Transfers stay `PROCESSING`; sender debited, receiver not credited | Add `@KafkaListener(topics = "transaction.initiated")` | A missing annotation is not a compile error. Test the wiring |
| **B2** | `FraudDetectionService.checkTransaction` reads `accountNumber` (sent as `senderAccountNumber`) and casts a number to `String` | `ClassCastException`, swallowed by an empty `catch` | Correct the key; convert with `toString()`; use a typed event | Event fields are an API contract |
| **B3** | Fraud `application.yaml` uses port 8001; account-service uses 8081 | Balance lookup fails | Correct the URL | Configuration needs testing too |
| **B4** | `AccountEventConsumer.consumeTransactionCompleted` reads `receiverAccount` (sent as `receiverAccountNumber`) and has the same cast | Receiver never credited, while the transfer says `COMPLETED` | As B2, plus retry and dead-letter topic | A final state should follow the final step |
| **B5** | `TransactionController.verifyOTP` maps `{transactionIdr}` but the parameter is `transactionId` | Every verification returns 500 | Correct the name **together with B9** | String-based binding fails at runtime |
| **B6** | `NotificationService.consumeOtpGenerated` calls `String.format` with placeholders but no arguments | `MissingFormatArgumentException`; the OTP is never logged | Pass `reason`, `amount`, `otp` | Unit-test even simple formatting |
| **B7** | `PaymentService` publishes `Payment.completed`; notification listens to `payment.completed` | Payment alerts never sent | Use the same lower-case names | Topic names are case-sensitive, and auto-creation hides typos |
| **B8** | `PaymentService` sends currency `USD/INR` | Razorpay is expected to reject the order | Use `INR` everywhere | Validate against the provider's sandbox early |

### Risks money or security

| # | Cause | Effect | Fix sketch | Lesson |
|---|---|---|---|---|
| **B9** | `TransactionService.verifyOTP` never checks the status | Once B5 is fixed, verifying a completed transfer refunds it | Allow only `PENDING_VERIFICATION`, using a conditional update | One bug can hide a worse one |
| **B10** | `processCleanResult` has a reversed condition and no `return` | Duplicate events complete and credit again | Use `!=` and `return` | Test the guard, not just the normal path |
| **B11** | Webhook signature is not checked | Anyone can mark a known order as paid | Verify HMAC on the raw body | A configured secret does nothing until it is used |
| **B12** | No authentication; `deduct` and `credit` accept any amount and are routed by the gateway | Anyone can change balances; a negative debit adds money | Authenticate, keep internal endpoints private, require positive amounts | "Internal" must be enforced |
| **B13** | Balance is read, changed in Java and written back without a lock | Lost updates; a block or refund can be overwritten | Atomic conditional update or `@Version` | A check followed by a write is a race |
| **B14** | Debit, database save and Kafka send are not atomic | Money debited with no record, or an event never sent | Save `PENDING` first; idempotent debit; outbox | Consider a crash between any two lines |
| **B15** | `transfer` does not check that the receiver exists or differs from the sender | With an unknown receiver, the credit fails after `COMPLETED` | Validate before the debit | Check everything you can before moving money |
| **B16** | Database password and Razorpay credentials are committed | Exposed to anyone with the repo or its history | Rotate; use environment variables with no default | Removing a secret from the latest commit does not remove it |

### Correctness and operations

| # | Cause | Effect | Fix sketch | Lesson |
|---|---|---|---|---|
| **B17** | Compose creates only the MySQL administrator account, but services use `fds_app` | A fresh setup cannot connect | Add the user through an init script | Try your setup on a clean machine |
| **B18** | Balance rule uses the balance after debit; the average learns from suspicious transfers; counter and expiry are separate commands | False alarms, weakened detection, possible permanent flag | See [3.12](#312-fraud-rules) and [3.13](#313-redis-counters-ttl-and-otp) | Correct arithmetic on the wrong input is still wrong |
| **B19** | Listeners swallow exceptions; REST errors are all 500 | Lost events; unhelpful errors | Retry and dead-letter topic; `@RestControllerAdvice` | Catching an exception is not handling it |
| **B20** | No job for stale transfers | Unverified transfers hold the sender's money indefinitely | Scheduled timeout and refund | Every waiting state needs a way out |
| **B21** | `dailyTransactionLimit` is stored but never checked | The limit has no effect | Enforce it in the debit | A stored field is not a feature |

**A sensible fix order.** First rotate the exposed secrets (B16). Then fix B1 to B4 together, since each hides the next, and prove it with an end-to-end test. Next, B5, B6 and B9 as one change. Then the money-safety group: B10, B12, B13 and B14.

**How to tell it as a story.** "The transfer returned 201, but by tracing the event I found the fraud consumer had no listener annotation. Behind that was a field-name mismatch, a bad cast and a wrong port, all hidden because exceptions were swallowed. It taught me that asynchronous systems fail silently, so I would now start with an end-to-end test and a dead-letter topic." Use the first person only for work you actually did.

---

## 5. Interview questions with model answers

Practise saying these in your own words. **Follow-up** marks questions an interviewer is likely to ask next.

### 5.1 Project-specific

**1. Tell me about this project.**
It is a banking backend built as six Spring Boot services. A transfer debits the sender synchronously, and then Kafka events drive fraud screening. Clean transfers complete, and suspicious ones wait for an OTP, with a refund if verification fails. Redis holds the rate-limit state, fraud counters and OTPs. It is a learning project, and the event flow has known defects that I can walk you through.
*Follow-up: does it work end to end?* Not as committed. The fraud consumer lacks its listener annotation, and behind that are payload mismatches. I can explain each one and the order I would fix them.

**2. Walk me through a transfer.**
`TransactionService.transfer` calls account-service through Feign to debit the sender, saves the transaction as `PROCESSING`, publishes `transaction.initiated`, and returns 201. By design, fraud detection then publishes `fraud.check.clean` or `verification.required`. Clean leads to `COMPLETED` and a `transaction.completed` event that triggers the receiver's credit. Otherwise an OTP is stored in Redis and the customer calls the verify endpoint.

**3. Why debit before the fraud check?**
It reserves the money, so the customer cannot spend it elsewhere while the check runs. The cost is that every failure afterwards needs a refund. A better model is a *hold*: reduce the available balance, then either capture or release it. Debiting first also caused a real bug here, because the balance rule reads the balance after the debit.

**4. Why is the debit synchronous but the credit asynchronous?**
The debit can be refused for business reasons, and the user needs that answer immediately. The credit should nearly always succeed and can be retried, so an event is enough. The weakness is that the transfer is marked `COMPLETED` before the credit is confirmed. I would add a state in between.

**5. Is your saga orchestrated or choreographed?**
A hybrid. transaction-service owns the state and directly commands the debit and refund, which is orchestration. The fraud check and the credit happen because services react to events, which is choreography. For a flow involving money I would move toward full orchestration, because one place would show each transfer's state and handle timeouts.
*Follow-up: when is choreography better?* When there are few steps and the reactions are independent, such as notifications.

**6. What happens when the OTP is wrong?**
By design, the OTP is deleted, `fraud.detected` is published so account-service blocks the sender, the sender is refunded through Feign, the transaction becomes `FLAGGED`, and `transaction.refunded` is published. Refunds work on a blocked account because `creditBalance` does not check status. Today the endpoint fails first because of a path-variable mismatch. I would also allow a few attempts before blocking.

**7. How do your fraud rules work, and what is wrong with them?**
There are three: more than five transfers in 60 seconds, an amount over five times a moving average, and an amount over 90% of the balance. The main problems are that the fixed window can be cheated at its edges, the average learns from suspicious transfers, and the balance is read after the debit, so the real threshold is about 47%.

**8. What would you fix first?**
I would rotate the committed credentials, because that exposure exists regardless of whether the code runs. Then I would repair the event chain and add one end-to-end test asserting both balances. After that, the money-safety issues: status guards, atomic balance updates, authentication and the outbox.

### 5.2 Spring Boot and Java

**9. Why constructor injection over field injection?**
Dependencies can be `final`, the object is always fully built, and tests can pass mocks without starting Spring. It also exposes classes with too many dependencies. Here Lombok's `@RequiredArgsConstructor` writes the constructor, and Spring uses it because it is the only one.
*Follow-up: is a `final` field with an initial value included?* No. `secureRandom` in `AccountService` is an example.

**10. What does `@SpringBootApplication` do?**
It combines `@Configuration`, `@EnableAutoConfiguration` and `@ComponentScan`. Auto-configuration creates beans based on the libraries present and the settings, and steps back if you define your own. That is why `KafkaTemplate` can be injected here without a configuration class.

**11. What is the difference between `@Component`, `@Service` and `@Repository`?**
All register beans. `@Service` mainly expresses intent. `@Repository` also translates persistence exceptions into Spring's `DataAccessException` types. The Spring Data interfaces here need no annotation, because Spring finds them by their type.

**12. How does `@Transactional` work, and what are its traps?**
Spring wraps the bean in a proxy that opens a transaction before the method and commits or rolls back after it. Calls from within the same class bypass the proxy. By default it rolls back on unchecked exceptions but not checked ones. It covers only the local database, not Feign or Kafka. No service method here uses it, so each repository call runs in its own transaction.
*Follow-up: would you put it on `transfer`?* Not around the remote call. It would hold a database transaction open during network waits, and a rollback would not undo the debit in the other service.

**13. Why `BigDecimal` for money, and what should you watch for?**
Binary floating point cannot represent many decimal fractions exactly. Build it from a `String` or with `valueOf`, not `new BigDecimal(0.1)`. Compare with `compareTo`, because `equals` also compares scale. Give a rounding mode when dividing, as the fraud average does.

**14. What is wrong with `@Data` on a JPA entity?**
Its `equals` and `hashCode` use every field, so the hash changes as the entity changes, which breaks hash-based collections. With relationships, `toString` can load lazy data or recurse. I would use `@Getter` and `@Setter` and define equality on a stable ID.

**15. How would you improve the error responses?**
I would create specific exceptions, such as `AccountNotFoundException`, and map them in a `@RestControllerAdvice` that returns `ProblemDetail`. Then not-found is 404 and a duplicate is 409, instead of everything being 500. In the Feign client, an `ErrorDecoder` would turn those responses back into meaningful exceptions.

### 5.3 Microservices

**16. Why microservices here? Would you choose them again?**
For learning: I wanted to work with messaging, sagas and independent data ownership. For a real product of this size I would start with a modular monolith, where a transfer could be one database transaction. I would split a part out when it needed separate scaling, releases or ownership.

**17. What does database-per-service cost you?**
You lose cross-service joins and transactions. Instead you need API calls, copied data, sagas and an acceptance of *eventual consistency*, where data agrees after a delay. In this project the databases are separate but share one server and user, so the isolation is logical.

**18. How do you choose between Feign and Kafka?**
I use a synchronous call when I need the answer to continue, such as the debit. I use an event when others need to know something happened and the caller need not wait. Synchronous calls couple availability; events add delay, duplicates and harder debugging.

**19. account-service becomes slow. What happens, and what would you do?**
Transfer requests wait on Feign, using up request threads, and transaction-service becomes slow too: a cascading failure. I would set short timeouts, add a circuit breaker, and limit concurrent calls. A timeout does not tell us whether the debit happened, so I would send an operation ID and query or retry with it.
*Follow-up: can you just retry?* Not with the current endpoint, because every call debits again.

**20. How would you trace one transfer across the services?**
With distributed tracing: a trace ID is created at the gateway and carried in HTTP and Kafka headers, using Micrometer Tracing and OpenTelemetry. I would also put the transaction ID in every log line. The project has neither yet, so today you would search each service's logs for the transaction ID.

### 5.4 Kafka

**21. Explain topics, partitions, offsets and consumer groups with an example from the project.**
`transaction.completed` is a topic. Its key, the transaction ID, selects a partition, and an offset is a record's position there. account-service and notification-service use different groups, so both receive each event. Two instances of account-service would share a group and divide the partitions.
*Follow-up: what if there are more consumers than partitions?* The extra ones stay idle.

**22. What ordering does Kafka guarantee?**
Only within one partition. The same key keeps records in order within a topic, but not between topics. For example, `fraud.detected` and `transaction.refunded` can be handled in either order. Consumers should check the current state instead of assuming an order.

**23. What delivery guarantee do you have?**
Offsets are committed after the listener returns, so delivery is at least once. But the listeners catch every exception, so a failed event is committed and lost. I would let exceptions reach the error handler, retry with backoff, and then send the record to a dead-letter topic.

**24. Does Kafka's exactly-once feature solve double credits?**
No. It covers reading from Kafka and writing back to Kafka in one Kafka transaction. The credit is a MySQL update, which is outside that. The solution is an idempotent consumer: store the event ID and apply the credit in one database transaction, with a unique constraint on the ID.

**25. Why ignore type headers, and what are the consequences?**
Otherwise the consumer would need the producer's Java class. Ignoring them and reading a `HashMap` keeps services independent. The cost is no type safety: a wrong key returns `null`, and a wrong cast fails at runtime. Both happened here. I would use a typed class owned by each consumer, plus contract tests.

**26. What is a poison pill?**
A record that fails every time it is processed. If it cannot be deserialized, the failure happens before the listener runs, so a `try/catch` in the listener does not help, and the partition can be stuck. `ErrorHandlingDeserializer` passes the failure to the error handler, which can send it to a dead-letter topic.

### 5.5 Redis

**27. What do you use Redis for, and why not MySQL?**
Rate-limit tokens, fraud counters and averages, and OTPs. These are short-lived or frequently updated, need atomic operations, and benefit from automatic expiry. MySQL holds the records that must last, such as accounts and transactions.

**28. Is your velocity counter safe under concurrency?**
The count is, because `INCR` is atomic. The expiry is not fully safe: it is a second command, sent only when the count is 1. A crash between them leaves a counter that never expires. A Lua script that does both solves it.
*Follow-up: how would you build a sliding window?* A sorted set scored by timestamp: remove entries older than 60 seconds, add the new one, count, and set an expiry, all in one script.

**29. How does the token bucket work with several gateway instances?**
The tokens are in Redis, not in the gateway's memory, and a Lua script checks and updates them atomically. All instances therefore share a client's limit. Here the bucket refills at 10 per second and holds 20 for account and transaction routes.

**30. What happens if Redis goes down?**
It differs by feature. The gateway's limiter is designed to let requests through. In fraud detection the check would throw, and the event would be lost because the exception is swallowed. Creating an OTP would fail, leaving the transfer in `PROCESSING`. Each feature needs a deliberate choice; for fraud I would stop and retry, not approve.

### 5.6 Database and transactions

**31. Two transfers of 700 arrive for a balance of 1,000. What happens?**
Both can read 1,000, pass the check and write 300, so 1,400 leaves while the balance drops by 700. I would use one conditional `UPDATE` that subtracts only if the balance is sufficient, and check the number of rows changed.
*Follow-up: would `@Transactional` alone fix it?* No. At `REPEATABLE READ` in MySQL, a plain `SELECT` does not lock, so both could still read 1,000.

**32. Optimistic or pessimistic locking for balances?**
Optimistic locking uses a version column and makes the loser retry; it is good when conflicts are rare. Pessimistic locking makes others wait, which is better for a heavily used account but risks deadlocks. For a simple debit, an atomic update is simpler than either.
*Follow-up: how do you avoid deadlocks when locking two accounts?* Always lock them in the same order, such as by account number.

**33. How could blocking an account fail silently?**
The block and the refund both load the whole account and save it. Hibernate updates all columns by default, so if both read before either writes, the later save restores the earlier value. The account may become `ACTIVE` again, or the refund may vanish. `@Version` detects this, and updating only the needed column avoids it.

**34. What is the transactional outbox, and where would you use it?**
It solves writing to a database and a broker without a shared transaction. I would save the transaction and an outbox row together, and let a relay publish the row. It is most needed in `completeTransaction`, where a crash after saving means the receiver is never credited. It can publish duplicates, so consumers must still be idempotent.

**35. Why not use `ddl-auto: update` in production?**
It changes the schema at startup without review, does not handle renames, and cannot be rolled back. I would use Flyway migrations and set Hibernate to `validate`.

### 5.7 Security and payments

**36. What are the biggest security problems in this project?**
There is no authentication, and the debit and credit endpoints are reachable through the gateway. Negative amounts are accepted. The webhook signature is not checked. Credentials are in Git. The OTP uses a predictable random generator and is sent in plain text on Kafka. I would start with rotating the secrets and closing the balance endpoints.

**37. How do you secure a payment webhook?**
Calculate an HMAC-SHA256 of the raw body with the shared secret, and compare it in constant time with the signature header; the Razorpay SDK has a helper for this. Then handle duplicates by event ID, allow only valid status changes, and check that the amount matches the order. Return an error if saving fails, so the provider retries.
*Follow-up: why the raw body?* Any change in formatting gives a different hash.

**38. Why not mark a payment successful when the browser says so?**
The user controls the browser and can send anything. The backend must rely on a signed webhook, a verified checkout signature, or its own query to the provider. Creating an order only means payment can begin.

**39. How would you add authentication?**
I would use an identity provider with OAuth2 and JWT access tokens. The gateway validates the token, and each service validates it again as a resource server. Authorization is separate: transaction-service must check that the sender's account belongs to the caller. Internal endpoints would need service credentials or mutual TLS, and would not be routed publicly.

### 5.8 System design follow-ups

**40. How would you scale this to much higher traffic?**
First measure to find the bottleneck. The services keep their shared state in MySQL and Redis, so instances can be added. For Kafka I would raise the partition count and run more consumers. The likely limit is contention on busy account rows, so I would keep those updates short and consider partitioning the accounts. I would also add read replicas and pagination for history. I have not load-tested it, so I would not quote numbers.

**41. How would you guarantee that money is never lost or created?**
No single feature does it. I would use a double-entry ledger, where each transfer has balanced debit and credit entries; an idempotency key for each operation; atomic balance updates; an outbox; and a timeout for stuck transfers. Then a reconciliation job would regularly check that the entries add up and alert on any difference.

**42. How would you handle transfers that get stuck?**
A scheduled job would find transfers in `PROCESSING` or `PENDING_VERIFICATION` beyond a limit. It would either repeat the fraud request or move the transfer to a refund state with a conditional update, so it cannot conflict with a late event. I would also alert on the age of the oldest pending transfer.

### 5.9 Find the bug

**43. What is wrong here?** (`TransactionService.processCleanResult`)

```java
        //idempotency guard
        if(transaction.getStatus() == TransactionStatus.PROCESSING){
            log.warn("Transaction {} not processing - skipping", transactionId);
        }
        completeTransaction(transaction);
```

The condition is reversed and there is no `return`. It logs "skipping" for the valid case and then completes the transaction in *every* case. A duplicate event publishes a second completion, which would credit the receiver twice. Use `!=` and `return`, and make the state change conditional in the database to handle concurrent duplicates.

**44. Why does this endpoint always fail?** (`TransactionController.verifyOTP`)

```java
    @PostMapping("/{transactionIdr}/verify")
    // ...
            @PathVariable String transactionId, @RequestParam String otp){
```

The template variable is `transactionIdr`, but Spring looks for `transactionId`. It throws `MissingPathVariableException`, which gives 500 because it is a server-side mistake. Correcting the name exposes another problem: `verifyOTP` has no status check, so both should be fixed together.

**45. This consumer runs, but nobody is credited. Why?** (`AccountEventConsumer.consumeTransactionCompleted`)

```java
            String receiverAccount = (String) payload.get("receiverAccount");
            BigDecimal amount = new BigDecimal((String) payload.get("amount"));
```

`TransactionCompletedEvent` names the field `receiverAccountNumber`, so the first line gives `null`. The amount arrives as a JSON number, so the cast throws `ClassCastException`. The surrounding `catch` logs it and returns normally, so the offset is committed and the event is not retried.

**46. What happens on this line?** (`NotificationService.consumeOtpGenerated`)

```java
            sendAlert( accountNumber, "TRANSACTION VERIFICATION REQUIRED", String.format(
                                                                    "Suspicious activity detected on your account" +
                                                                    "Reason: %s " +
                                                                    "A transaction of %s is pending verification" +
                                                                    "your otp is: %s. valid for 5 mins" +
                                                                    "if this wasn't you - ignore this message"));
```

There are three `%s` placeholders and no arguments, so it throws `MissingFormatArgumentException` and the customer never sees the OTP. The arguments `reason`, `amount` and `otp` are missing. There is a design problem as well: telling the customer to ignore the message leaves their money held, because nothing refunds an unverified transfer automatically.

---

## 6. Resume points

Use only what you personally did and can explain with the code open. If you worked with others or used generated code, say which parts were yours. Choose three or four bullets, not all of them.

### 6.1 Defensible today

These describe design and implementation. They do not claim that the full flow works.

- Designed a banking backend of six Spring Boot services (gateway, account, transaction, fraud detection, payment, notification) in Java 17, with separate MySQL schemas for the three services that store data.
- Implemented account and transfer REST APIs with layered architecture, DTOs, bean validation, Spring Data JPA and `BigDecimal` money handling.
- Built an API gateway with Spring Cloud Gateway, including path-based routing and Redis-backed token-bucket rate limiting per client IP.
- Designed an event-driven transfer saga over Kafka, with a synchronous debit through OpenFeign and a compensating refund for failed verification.
- Wrote configurable rule-based fraud checks (transaction velocity, moving-average amount and share of balance) using Redis counters and expiry.
- Reviewed the transfer flow and documented concurrency, idempotency and event-contract defects with proposed fixes. *(Only if you have studied section 4 and can explain it unaided.)*

If asked whether the saga runs end to end, say plainly that it does not yet, and explain why.

### 6.2 True only after specific fixes

Do not use one of these until its condition is met *and* you have seen it work.

| Bullet | Condition |
|---|---|
| Delivered an end-to-end transfer flow in which Kafka-driven fraud screening completes clean transfers and credits the receiver | B1, B2, B3 and B4 fixed, with a passing end-to-end test on both balances |
| Implemented OTP step-up verification with automatic refund and account blocking on failure | The above, plus B5, B6 and B9 fixed and all three OTP outcomes tested |
| Made event processing idempotent, preventing duplicate credits on redelivery | B10 fixed, and event or operation IDs stored with the balance change; duplicate-delivery test passing |
| Prevented lost updates on balances under concurrent transfers | B13 fixed, with a concurrency test against real MySQL |
| Ensured reliable event publishing with a transactional outbox | Outbox and relay built (B14), and tested by stopping the service between save and publish |
| Integrated Razorpay test-mode orders with signature-verified webhooks | B7, B8 and B11 fixed, and a test-mode payment completed |
| Added retries and dead-letter topics so failed events are not lost | Exceptions no longer swallowed (B19), error handler configured, and failure test passing |
| Secured the APIs with JWT authentication and account-ownership checks | B12 fixed, with tests for unauthorised access |
| Added integration tests with Testcontainers for MySQL, Redis and Kafka | The tests exist and pass |

The first four together make the strongest upgrade, because they turn the project from a design into a demonstrated system.

### 6.3 Summary, tech stack and spoken pitch

**One line, usable today:** Event-driven banking backend with six Spring Boot services, exploring saga-based transfers, rule-based fraud screening and Redis-backed rate limiting.

**Tech stack:** Java 17, Spring Boot 4.2, Spring Cloud Gateway, OpenFeign, Spring Data JPA/Hibernate, Apache Kafka, Redis, MySQL 8, Razorpay Java SDK, Lombok, Maven, Docker Compose.

List Docker Compose only as local infrastructure, since the services themselves are not containerised.

**60-second pitch:**

> "I built a banking backend to learn how money movement works when it spans several services. There are six Spring Boot services behind an API gateway. When you start a transfer, the transaction service debits the sender with a synchronous call, because the user needs to know straight away if there isn't enough money. After that it is event-driven: a Kafka event is meant to reach a fraud service, which checks how often you transfer, how unusual the amount is, and how much of your balance it uses. By design, clean transfers complete, and suspicious ones wait for an OTP and refund the sender if it fails. So it's a saga, with a refund as the compensating step. The most useful part was reviewing it critically. I found that the event chain breaks because of a missing listener and mismatched field names, and that balance updates can be lost under concurrency. I can explain how I'd fix each of those, and why I'd start with an end-to-end test."

If you fix the flow, replace the closing part about defects with what you fixed and how you proved it.

### 6.4 What not to claim

| Avoid | Why |
|---|---|
| "Production-grade", "deployed" or "used by customers" | It is a local learning project |
| "Fully working transfers" or "prevents fraud" | The flow stops after the debit |
| "Sends SMS or email" | Alerts are only written to the log |
| "Exactly-once processing" | Delivery is at least once, and failed events are dropped |
| "Processes payments" or "settles payments" | It is written to create orders, but the currency code is invalid and no payment has been confirmed |
| "Secure" or "PCI compliant" | There is no authentication, and the webhook is unverified |
| "Machine learning" or "AI fraud detection" | It uses three fixed rules |
| "Highly available" or "fault tolerant" | One broker, one database server, no circuit breakers |
| "Enforces daily limits" | The value is stored but never checked |
| "Well tested" or a coverage figure | Only startup tests exist |
| Any latency, throughput, accuracy or percentage figure | Nothing has been measured |

An interviewer can check most of these within minutes of cloning the repo. A smaller claim you can defend completely is worth more than a larger one you cannot.
