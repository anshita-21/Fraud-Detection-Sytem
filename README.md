# Fraud Detection System (FDS)

A development prototype of a banking backend: six Spring Boot services that create accounts, move money between them, check each transfer for fraud, and create Razorpay payment orders. A React console in `frontend/` lets you call every implemented endpoint and walk through a transfer.

It is not production-ready. There is no authentication, and several bugs stop the main workflow from finishing. Read [Known issues](#known-issues) before you demo it.

- [CONCEPTS.md](CONCEPTS.md): the concepts behind the project, interview questions and resume points
- [frontend/README.md](frontend/README.md): console details

## Services

| Service | Port | Responsibility | Needs |
|---|---|---|---|
| `api-gateway` | 8080 | Routes account, transaction and payment calls; rate limits by client IP | Redis |
| `account-service` | 8081 | Accounts, balances, block, deduct, credit | MySQL, Kafka |
| `transaction-service` | 8082 | Transfers, sent history, OTP verification | MySQL, Kafka, Redis, account-service |
| `payment-service` | 8083 | Razorpay orders and webhook | MySQL, Kafka, Razorpay |
| `fraud-detection-service` | 8084 | Fraud rules on transfers; no REST API | Kafka, Redis, account-service |
| `notification-service` | 8085 | Writes alerts to its log; sends no email or SMS; no REST API | Kafka |
| `frontend` | 5173 | Testing and demo console | Node.js |

## Prerequisites

- Java 17
- Node.js 20.18 or later in the 20.x line, or 22 and above
- Docker with Compose, for MySQL, Redis, Zookeeper and Kafka
- Razorpay **test-mode** keys, only if you want to create payment orders

Each service has its own Maven wrapper, so Maven itself is not required.

## Start everything

> The backend steps below come from reading the configuration. They have not been run end to end.

### 1. Infrastructure

From the repository root:

```bash
docker compose up -d
docker compose ps
```

This uses ports 3306, 6379 and 9092. Check that they are free first.

### 2. Environment variables

The services log in to MySQL as `fds_app`, but Compose creates only the `root` user. Environment variables override the YAML files, so you can fix this without editing them:

```bash
export SPRING_DATASOURCE_USERNAME=root
export SPRING_DATASOURCE_PASSWORD=root          # local Compose value only
export ACCOUNT_SERVICE_URL=http://localhost:8081
export RAZORPAY_KEY_ID=rzp_test_your_key_id
export RAZORPAY_KEY_SECRET=your_test_key_secret
```

| Variable | Used by | Purpose |
|---|---|---|
| `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD` | account, transaction, payment | MySQL login |
| `SPRING_DATASOURCE_URL` | account, transaction, payment | Only if MySQL is elsewhere. Each service has its own database, so set it per terminal |
| `SPRING_KAFKA_BOOTSTRAP_SERVERS` | all except the gateway | Kafka address; default `localhost:9092` |
| `SPRING_DATA_REDIS_HOST`, `SPRING_DATA_REDIS_PORT` | gateway, transaction, fraud | Redis address; default `localhost:6379` |
| `ACCOUNT_SERVICE_URL` | transaction, fraud | Account service address. Set it for fraud, whose YAML default has the wrong port |
| `RAZORPAY_KEY_ID`, `RAZORPAY_KEY_SECRET` | payment | Razorpay test keys |
| `RAZORPAY_WEBHOOK_SECRET` | payment | Declared in the YAML, but no code uses it yet |
| `SERVER_PORT` | any | Change a service's port. The gateway's route targets are fixed in its YAML |

Always set your own Razorpay keys: without them the service falls back to the ones committed in its YAML. Never put a Razorpay secret in `frontend/`.

### 3. Backend services

Use one terminal per service, with the variables above set in each. Start `account-service` first:

```bash
cd account-service && ./mvnw spring-boot:run
```

Repeat for `transaction-service`, `fraud-detection-service`, `notification-service`, `payment-service` and `api-gateway`. On Windows use `mvnw.cmd`. The databases and their tables are created on first start.

Check a service:

```bash
curl http://localhost:8081/actuator/health
```

### 4. Frontend

```bash
cd frontend
npm ci
npm run dev
```

Open <http://localhost:5173>. The console opens even with no backend running, and then reports each service as unreachable.

The console has:

- **Overview:** all six services, their addresses, and a health check for each
- **A form for each of the 12 endpoints**, showing the full request and response, including headers and elapsed time
- **Guided transfer:** creates two accounts, sends money, follows the status, asks for an OTP if one is needed, then compares balances
- **History** of this session's requests, and the **known issues**

Account, transaction and payment calls go through the gateway by default. You can switch to calling the services directly, and every request is labelled with the route it used.

The webhook form is for testing only: it changes a payment's stored status although no money moves. An order with status `CREATED` has not been paid.

To use other addresses or ports, copy `frontend/.env.example` to `frontend/.env`. Calls pass through Vite's proxy, so use `npm run dev`, or `npm run build` followed by `npm run preview`. Hosting the built files elsewhere will not work without a proxy.

## API

Use `http://localhost:8080` (gateway) or the service's own port. The gateway allows about 10 requests a second for accounts and transactions and 5 for payments; above that it returns `429`.

| Method | Path | Input | Success |
|---|---|---|---|
| POST | `/api/v1/accounts` | JSON: `accountHolderName`, `email`, `phone`, `accountType`, `initialDeposit` | 201, account |
| GET | `/api/v1/accounts/{accountNumber}` | | 200, account |
| GET | `/api/v1/accounts/{accountNumber}/balance` | | 200, a bare number |
| PUT | `/api/v1/accounts/{accountNumber}/block` | | 200, text |
| PUT | `/api/v1/accounts/{accountNumber}/deduct` | query: `amount` | 200, text |
| PUT | `/api/v1/accounts/{accountNumber}/credit` | query: `amount` | 200, text |
| POST | `/api/v1/transactions/transfer` | JSON: `senderAccountNumber`, `receiverAccountNumber`, `amount`, optional `description` | 201, transaction |
| GET | `/api/v1/transactions/{transactionId}` | | 200, transaction |
| GET | `/api/v1/transactions/account/{accountNumber}` | | 200, sent transfers, newest first |
| POST | `/api/v1/transactions/{transactionId}/verify` | query: `otp` | Currently always fails |
| POST | `/api/v1/payments/create-order` | JSON: `accountNumber`, `amount`, optional `description` | 201, order |
| POST | `/api/v1/payments/webhook` | Razorpay event JSON | 200, text, even if nothing was updated |

`accountType` is `SAVINGS`, `CURRENT` or `FIXED`. There is no unblock, no payment lookup, and no fraud or notification endpoint. Invalid bodies return `400`; other failures, including "account not found", return a generic `500`.

```bash
curl -X POST http://localhost:8080/api/v1/accounts \
  -H 'Content-Type: application/json' \
  -d '{"accountHolderName":"Test Sender","email":"sender@example.com","phone":"9000000001","accountType":"SAVINGS","initialDeposit":10000}'

curl -X POST http://localhost:8080/api/v1/transactions/transfer \
  -H 'Content-Type: application/json' \
  -d '{"senderAccountNumber":"<sender>","receiverAccountNumber":"<receiver>","amount":500,"description":"Demo"}'
```

## How a transfer is meant to work

1. `transaction-service` deducts the amount from the sender, saves the transfer as `PROCESSING` and publishes `transaction.initiated`.
2. `fraud-detection-service` checks for more than 5 transfers in 60 seconds, an amount over 5 times the running average, or an amount over 90% of the balance.
3. A clean transfer becomes `COMPLETED`, and `account-service` credits the receiver shortly after.
4. A suspicious transfer becomes `PENDING_VERIFICATION` and gets an OTP that is valid for 5 minutes. The right OTP completes it. A wrong one refunds the sender, marks the transfer `FLAGGED` and blocks the sender's account. An expired one refunds the sender when it is submitted.

**Today it stops after step 1:** the sender is debited, the transfer stays `PROCESSING`, and the receiver is never credited.

## Known issues

These were found by reading the code, and none are fixed yet.

**Blocking the workflow**

- **Fraud check never runs.** `FraudDetectionEventConsumer` has no `@KafkaListener`.
- **Fraud check would fail if it ran.** `FraudDetectionService` reads `accountNumber` but the event sends `senderAccountNumber`, and it casts a numeric amount to a string. Its account-service URL also defaults to port 8001 instead of 8081.
- **Receiver is never credited.** `AccountEventConsumer` reads `receiverAccount` but the event sends `receiverAccountNumber`. It has the same amount cast problem.
- **OTP verification always fails.** `TransactionController` maps `{transactionIdr}` but expects `transactionId`.
- **OTP is never shown.** `NotificationService.consumeOtpGenerated` formats its message without arguments, which throws.
- **Payment alerts are never received.** `payment-service` publishes `Payment.completed` and `Payment.failed`; `notification-service` listens for `payment.completed` and `payment.failed`.
- **Payment orders will probably be rejected.** The currency is sent as `USD/INR`, which is not a valid code. This has not been tried against Razorpay.
- **MySQL login fails with the default configuration.** Compose does not create `fds_app`; see [Environment variables](#2-environment-variables).

**Security**

- **Credentials are committed.** The MySQL password and a Razorpay key and secret are in the `application.yaml` files and in Git history. Rotate them: deleting the lines is not enough.
- **Webhook signatures are not checked.** Anyone who can reach the webhook can mark an order as paid.
- **No endpoint requires a login**, and `deduct` and `credit` accept negative amounts.

**Money safety**

- `verifyOTP` does not check the transfer's status. Once the route is fixed, verifying a completed transfer would refund the sender as well. Fix both together.
- `processCleanResult` has its duplicate check inverted, so a repeated event would complete a transfer twice.
- Balance updates have no locking, so concurrent requests can overwrite each other.
- A transfer does not check that the receiver exists or differs from the sender.

## Tests

```bash
cd frontend && npm ci && npm test && npm run build   # needs no backend
cd account-service && ./mvnw test            # likewise for each service
```

Each backend service has only a context-load test, which checks that the application starts. For the account, transaction and payment services it needs a reachable MySQL. All six services compile with `./mvnw -DskipTests package`; the backend tests have not been run.
