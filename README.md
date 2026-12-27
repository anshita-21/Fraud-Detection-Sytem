# Fraud Detection System (FDS)

A banking backend built as six Spring Boot services. It opens accounts, moves money between them, checks every transfer for fraud, asks for a one-time password (OTP) when a transfer looks suspicious, and creates Razorpay payment orders. A React console in `frontend/` lets you try every endpoint.

This is a development project, not a production banking system. It has no user login; see [Known limitations](#known-limitations).

## Architecture

```
                 +------------------+
                 | frontend console |
                 |      :5173       |
                 +--------+---------+
                          |
                 +--------v---------+
                 |   api-gateway    |  routing, rate limit (Redis)
                 |      :8080       |
                 +--+-----+------+--+
                    |     |      |
        +-----------+     |      +------------+
        |                 |                   |
+-------v-------+  +------v--------+  +-------v-------+
|    account    |  |  transaction  |  |    payment    |
|     :8081     |<-+     :8082     |  |     :8083     +--> Razorpay
|     MySQL     |  | MySQL, Redis  |  |     MySQL     |
+-------+-------+  +------+--------+  +-------+-------+
        |                 |                   |
========+=================+===================+======== Kafka
        |                                     |
+-------+-------+                     +-------+-------+
|     fraud     |                     | notification  |
|     :8084     |                     |     :8085     |
|     Redis     |                     | writes to log |
+---------------+                     +---------------+
```

The transaction service calls the account service directly to debit and refund. The fraud service also calls it, to read the balance. Fraud and notification have no REST API.

## How a transfer works

```
POST /transfer
      |
      v
 save PENDING --> debit sender --> refused? --> FAILED (no money moved)
                       |
                       v
                  PROCESSING --> fraud check
                                   |     |
                         clean     |     |   suspicious
               +-------------------+     +---------+
               v                                   v
           COMPLETED                     PENDING_VERIFICATION
               ^                                   |
               |            right OTP              |
               +-----------------------------------+
               |                                   | wrong or expired OTP
               v                                   v
       receiver credited               FLAGGED, sender refunded
                                  (wrong OTP also blocks the sender)
```

A transfer is suspicious if any of these is true:

- the account made more than 5 transfers in 60 seconds
- the amount is over 5 times the account's running average
- the amount is over 90% of the balance

If a service crashes or is down, a recovery job retries unfinished debits and refunds. It also refunds transfers whose OTP expired or whose fraud check took over 10 minutes.

## Prerequisites

- Java 17
- Node.js 20.18 or later in the 20.x line, or 22 and above
- Docker with Compose
- Razorpay **test-mode** keys, only for payment orders

Maven is not needed; each service has its own wrapper.

## Run it

> These steps come from the configuration. The complete system has not been run end to end yet.

### 1. Settings

```bash
cp .env.example .env
```

Replace every `change_me` in `.env`. Git ignores this file, so never put real values in `.env.example`.

| Variable | Needed | Purpose |
|---|---|---|
| `MYSQL_ROOT_PASSWORD` | Yes | MySQL administrator password |
| `DB_PASSWORD` | Yes | Password of the MySQL user `fds_app` |
| `RAZORPAY_KEY_ID`, `RAZORPAY_KEY_SECRET` | For payment orders | Razorpay test keys |
| `RAZORPAY_WEBHOOK_SECRET` | For real webhooks | Checks that a webhook came from Razorpay |
| `RAZORPAY_ALLOW_UNSIGNED_WEBHOOKS` | No | `true` accepts unsigned webhooks when no secret is set. Local testing only |
| `DB_USERNAME` | No | Default `fds_app` |
| `ACCOUNT_SERVICE_URL` | No | Default `http://localhost:8081` |

Spring's own variables also work, for example `SPRING_KAFKA_BOOTSTRAP_SERVERS`, `SPRING_DATA_REDIS_PORT` and `SPRING_DATASOURCE_URL`.

### 2. MySQL, Redis and Kafka

```bash
docker compose up -d
docker compose ps
```

This uses ports 3306, 6379 and 9092, which must be free. The first start creates the three databases and the `fds_app` user.

If you ran an older version of this project, its `mysql-data` volume keeps the old passwords. Create `fds_app` by hand, or run `docker compose down -v` to start again. That command **deletes all data** in the volume.

### 3. Backend services

Use one terminal per service, starting with `account-service`. From the repository root:

```bash
set -a; . ./.env; set +a
cd account-service && ./mvnw spring-boot:run
```

Repeat for `transaction-service`, `fraud-detection-service`, `notification-service`, `payment-service` and `api-gateway`. Check one with:

```bash
curl http://localhost:8081/actuator/health
```

### 4. Frontend

```bash
cd frontend
npm ci
npm run dev
```

Open <http://localhost:5173> and choose **Guided transfer** for the whole flow. If it asks for an OTP, read it from the `notification-service` log. To trigger an OTP, send more than 90% of the sender's balance.

The console also has a form for each endpoint, health checks and request history. To change its addresses or port, see [frontend/README.md](frontend/README.md).

## API

Base URL: `http://localhost:8080`, except where marked.

| Method | Path | Input | Success |
|---|---|---|---|
| POST | `/api/v1/accounts` | JSON: `accountHolderName`, `email`, `phone`, `accountType`, `initialDeposit` | 201, account |
| GET | `/api/v1/accounts/{accountNumber}` | | 200, account |
| GET | `/api/v1/accounts/{accountNumber}/balance` | | 200, a number |
| PUT | `/api/v1/accounts/{accountNumber}/block` | | 200, text |
| PUT | `/api/v1/accounts/{accountNumber}/deduct` | query: `amount`, optional `operationId` | 200, text. **Port 8081 only** |
| PUT | `/api/v1/accounts/{accountNumber}/credit` | query: `amount`, optional `operationId` | 200, text. **Port 8081 only** |
| POST | `/api/v1/transactions/transfer` | JSON: `senderAccountNumber`, `receiverAccountNumber`, `amount`, optional `description` | 201, or 202 if the debit is not confirmed yet |
| GET | `/api/v1/transactions/{transactionId}` | | 200, transaction |
| GET | `/api/v1/transactions/account/{accountNumber}` | | 200, sent transfers, newest first |
| POST | `/api/v1/transactions/{transactionId}/verify` | query: `otp` (6 digits) | 200, transaction |
| POST | `/api/v1/payments/create-order` | JSON: `accountNumber`, `amount`, optional `description` | 201, order |
| POST | `/api/v1/payments/webhook` | Razorpay event, `X-Razorpay-Signature` header | 200, text |

- `accountType` is `SAVINGS`, `CURRENT` or `FIXED`. Savings accounts can send 100,000 a day, the others 500,000.
- `deduct` and `credit` are internal steps of a transfer, so the gateway does not route them. Repeating a call with the same `operationId` does not move money twice.
- After a transfer, read its status: `201` means accepted, not completed. After `verify`, check the status too: a wrong OTP also returns `200`, with status `FLAGGED`.
- An order with status `CREATED` has not been paid.
- Too many requests return `429`. The limit is 10 a second per client for accounts and transactions, and 5 for payments, with short bursts of twice that.

Errors look like this:

```json
{
  "status": 422,
  "detail": "Insufficient balance for account 012345678901",
  "code": "INSUFFICIENT_BALANCE"
}
```

Example:

```bash
curl -X POST http://localhost:8080/api/v1/accounts \
  -H 'Content-Type: application/json' \
  -d '{"accountHolderName":"Test Sender","email":"sender@example.com","phone":"9000000001","accountType":"SAVINGS","initialDeposit":10000}'

curl -X POST http://localhost:8080/api/v1/transactions/transfer \
  -H 'Content-Type: application/json' \
  -d '{"senderAccountNumber":"<sender>","receiverAccountNumber":"<receiver>","amount":500,"description":"Demo"}'
```

## Tests

The tests need no MySQL, Kafka, Redis or Razorpay:

```bash
cd account-service && ./mvnw test      # the same in each service
cd frontend && npm ci && npm test && npm run build
```

They use an in-memory database and stand-ins for the other systems. They do not prove that the services work together against the real ones.

