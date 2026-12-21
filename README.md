# 🏦 Banking Microservices Platform

An event-driven banking backend built with **Spring Boot microservices**, **Apache Kafka**, **Redis**, **MySQL** and **Razorpay**. It supports account management, saga-based money transfers, real-time fraud detection with OTP verification, online payments, and event-driven customer notifications.

---

## 📑 Table of Contents

- [Overview](#-overview)
- [Architecture](#-architecture)
- [Services](#-services)
- [Tech Stack](#-tech-stack)
- [Transfer Flow (Saga)](#-transfer-flow-saga)
- [Payment Flow (Razorpay)](#-payment-flow-razorpay)
- [Fraud Detection Rules](#-fraud-detection-rules)
- [Kafka Topics](#-kafka-topics)
- [Notifications](#-notifications)
- [API Reference](#-api-reference)
- [Configuration](#-configuration)
- [Getting Started](#-getting-started)
- [Project Structure](#-project-structure)
- [Roadmap](#-roadmap)
- [Contributing](#-contributing)

---

## 📖 Overview

This project models a simplified core-banking system split into independent services that communicate over **REST (OpenFeign)** and **Kafka events**:

| Service | Responsibility |
|---------|---------------|
| **API Gateway** | Single entry point with IP-based rate limiting |
| **Account Service** | Accounts, balances, account status |
| **Transaction Service** | Orchestrates the money-transfer saga |
| **Fraud Detection Service** | Screens every initiated transaction; requests OTP verification when suspicious |
| **Payment Service** | Razorpay order creation and webhook handling |
| **Notification Service** | Sends debit/credit, OTP, fraud, refund and payment alerts |

---

## 🏗 Architecture

```
                          ┌──────────────────┐
          Client ───────► │   API Gateway    │  (rate limiting per client IP)
                          └────────┬─────────┘
                                   │
     ┌───────────────┬─────────────┼───────────────┬────────────────┐
     ▼               ▼             ▼               ▼                ▼
┌──────────┐  ┌─────────────┐ ┌──────────────┐ ┌───────────┐ ┌───────────────┐
│ Account  │  │ Transaction │ │    Fraud     │ │  Payment  │ │ Notification  │
│ Service  │  │   Service   │ │  Detection   │ │  Service  │ │   Service     │
└────▲─────┘  └──────┬──────┘ └──────┬───────┘ └─────┬─────┘ └───────▲───────┘
     │  REST         │               │ REST (Feign)  │ Razorpay      │
     ◄───────────────┘               │ get balance   │ webhooks      │
     ◄───────────────────────────────┘               │               │
     │                                               │               │
     └───────────────────── Apache Kafka ────────────┴───────────────┘
        transaction.* · fraud.* · Verification.Required · payment.*

   Redis  ◄── Fraud Detection (velocity counters + running averages)
   MySQL  ◄── Account / Payment persistence
```

---

## 🧩 Services

### 1. Account Service (`com.banking.accountservice`)
- Create accounts with validation (name, email, phone, account type, initial deposit)
- Auto-generates a unique **12-digit account number** (via `SecureRandom`)
- Fetch account details and balance, block accounts
- Deduct / credit balance (used by the transfer saga)
- Kafka consumers:
  - `transaction.completed` → credits the receiver
  - `fraud.detected` → blocks the flagged account
- Daily transaction limit by account type: **SAVINGS = 100,000**, others = **500,000**

### 2. Transaction Service (`com.banking.transactionservice`)
- Saga orchestrator for transfers: debits the sender through Account Service, publishes `transaction.initiated`, reacts to fraud-check results and completes or refunds the transfer.
- Publishes `transaction.completed`, `transaction.refunded` and `transaction.otp.generated`.

### 3. Fraud Detection Service (`com.banking.frauddetectionservice`)
- Consumes `transaction.initiated` events
- Fetches the sender's live balance from Account Service via **OpenFeign**
- Runs three fraud checks (see [below](#-fraud-detection-rules))
- Publishes either a *clean* result or a *verification required* event

### 4. Payment Service (`com.banking.paymentservice`) — port `8083`
- Creates **Razorpay orders** and stores a `Payment` record (`CREATED → COMPLETED / FAILED`)
- Handles **Razorpay webhooks** (`payment.captured`, `payment.failed`)
- Publishes `payment.completed` and `payment.failed` events
- CORS enabled for `/api/**`
- Actuator `health` and `info` endpoints exposed
- Persistence: **MySQL** (`payment_db`, created automatically)

### 5. Notification Service (`com.banking.notificationservice`)
- Pure Kafka consumer that turns events into customer alerts (see [Notifications](#-notifications))
- Currently logs alerts through a `sendAlert(...)` method — a single place to plug in email (`spring-boot-starter-mail`), SMS or push providers.

### 6. API Gateway (`com.banking.apigateway`)
- Built on **Spring Cloud Gateway**
- `KeyResolver` rate-limits requests per **client IP address**

---

## 🛠 Tech Stack

| Area | Technology |
|------|-----------|
| Language | Java 17+ |
| Framework | Spring Boot 4.x |
| Messaging | Apache Kafka (Spring Kafka) |
| Cache / counters | Redis (Spring Data Redis) |
| Service-to-service calls | Spring Cloud OpenFeign |
| API Gateway | Spring Cloud Gateway (reactive) |
| Persistence | Spring Data JPA / Hibernate, MySQL |
| Payments | Razorpay Java SDK (`razorpay-java` 1.4.10) |
| Email (planned channel) | Spring Boot Mail |
| Validation | Jakarta Bean Validation |
| Monitoring | Spring Boot Actuator |
| Boilerplate reduction | Lombok |
| Build tool | Maven (with Maven Wrapper) |

---

## 🔄 Transfer Flow (Saga)

```
1. Transaction Service  ──PUT /deduct──►  Account Service        (SAGA STEP 1: debit sender)
2. Transaction Service  ──event──────►  transaction.initiated
3. Fraud Detection      consumes event, checks rules
      ├─ Clean      ──►  fraud.check.topic        (isFraud = false)
      └─ Suspicious ──►  Verification.Required
                           └─► Transaction Service generates an OTP
                                └─► transaction.otp.generated ──► Notification Service sends OTP
4a. Transfer approved   ──►  transaction.completed ──► Account Service credits the receiver
                                                   └─► Notification Service sends debit & credit alerts
4b. Fraud confirmed     ──►  fraud.detected        ──► Account Service blocks the account
                                                   └─► Notification Service alerts the customer
                        ──►  PUT /credit            (SAGA STEP 4: compensation / refund to sender)
                        ──►  transaction.refunded  ──► Notification Service sends refund alert
```

The `/deduct` and `/credit` endpoints are the saga's **action** and **compensation** steps respectively.

---

## 💳 Payment Flow (Razorpay)

```
1. Client            ──POST /api/v1/payments/create-order──►  Payment Service
2. Payment Service   creates an order in Razorpay, saves Payment (status CREATED)
3. Client            receives { razorpayOrderId, razorpayKeyId, ... } and opens Razorpay Checkout
4. User pays         Razorpay processes the payment
5. Razorpay          ──POST /api/v1/payments/webhook──►  Payment Service
      ├─ payment.captured ─► Payment = COMPLETED ─► Kafka: payment.completed
      └─ payment.failed   ─► Payment = FAILED    ─► Kafka: payment.failed
6. Notification Service consumes the events and alerts the customer
```

**Payment statuses:** `CREATED`, `PENDING`, `COMPLETED`, `FAILED`, `REJECTED`

---

## 🛡 Fraud Detection Rules

Every transaction is checked in order; the first rule that trips flags it.

| # | Rule | Logic | Backing store |
|---|------|-------|---------------|
| 1 | **Velocity check** | More than `fraud.max-transactions-per-minute` transactions in a 60-second window | Redis counter with 60s TTL |
| 2 | **Unusual amount** | Amount exceeds `average × fraud.suspicious-amount-multiplier` (default intent: 3×). A running average is maintained per account. | Redis |
| 3 | **Balance percentage** | Amount exceeds `balance × fraud.max-balance-percentage` (default intent: 90%) | Live balance from Account Service |

When a transaction is flagged, a `Verification.Required` event is published so an OTP can be requested. Otherwise a clean result is published to `fraud.check.topic`.

---

## 📨 Kafka Topics

| Topic | Producer | Consumer(s) | Purpose |
|-------|----------|-------------|---------|
| `transaction.initiated` | Transaction Service | Fraud Detection (`fraud-detection-group`) | Start fraud check |
| `fraud.check.topic` | Fraud Detection | Transaction Service | Clean-result notification |
| `Verification.Required` | Fraud Detection | Transaction Service | Suspicious transfer needs OTP |
| `transaction.otp.generated` | Transaction Service | Notification Service | Deliver OTP to the customer |
| `transaction.completed` | Transaction Service | Account Service, Notification Service | Credit receiver; debit/credit alerts |
| `transaction.refunded` | Transaction Service | Notification Service | Refund alert |
| `fraud.detected` | Fraud / Transaction flow | Account Service, Notification Service | Block account; alert customer |
| `payment.completed` | Payment Service | Notification Service | Payment success alert |
| `payment.failed` | Payment Service | Notification Service | Payment failure alert |

**Example payloads**

`transaction.initiated`
```json
{
  "transactionId": "txn-123",
  "senderAccountNumber": "123456789012",
  "receiverAccountNumber": "210987654321",
  "amount": 2500.00
}
```

`transaction.otp.generated`
```json
{
  "transactionId": "txn-123",
  "accountNumber": "123456789012",
  "otp": "482910",
  "amount": 2500.00,
  "reason": "Transaction exceeds 90% of account balance"
}
```

`transaction.completed`
```json
{
  "senderAccountNumber": "123456789012",
  "receiverAccountNumber": "210987654321",
  "amount": 2500.00
}
```

`fraud.detected`
```json
{ "accountNumber": "123456789012", "reason": "Velocity limit exceeded" }
```

`payment.completed`
```json
{
  "paymentId": "b7f1c2e4-....",
  "accountNumber": "123456789012",
  "amount": 1500.00,
  "razorpayPaymentId": "pay_XXXXXXXX"
}
```

---

## 🔔 Notifications

| Event (topic) | Alert subject |
|---------------|---------------|
| `transaction.otp.generated` | TRANSACTION VERIFICATION REQUIRED (includes OTP) |
| `transaction.completed` | DEBIT ALERT (sender) + CREDIT ALERT (receiver) |
| `fraud.detected` | SUSPICIOUS ACTIVITY DETECTED (account blocked) |
| `transaction.refunded` | REFUND PROCESSED |
| `payment.completed` | PAYMENT SUCCESSFUL |
| `payment.failed` | PAYMENT FAILED |

---

## 🌐 API Reference

### Account Service — `/api/v1/accounts`

| Method | Endpoint | Description |
|--------|----------|-------------|
| `POST` | `/` | Create a new account |
| `GET` | `/{accountNumber}` | Get account details |
| `GET` | `/{accountNumber}/balance` | Get current balance |
| `PUT` | `/{accountNumber}/block` | Block an account |
| `PUT` | `/{accountNumber}/deduct?amount=` | Deduct balance (saga step 1) |
| `PUT` | `/{accountNumber}/credit?amount=` | Credit balance (compensation / receiver credit) |

#### Create account

```http
POST /api/v1/accounts
Content-Type: application/json

{
  "accountHolderName": "Jane Doe",
  "email": "jane@example.com",
  "phone": "+911234567890",
  "accountType": "SAVINGS",
  "initialDeposit": 5000.00
}
```

**Response – `201 Created`**
```json
{
  "id": "b7f1c2e4-....",
  "accountNumber": "483920174652",
  "accountHolderName": "Jane Doe",
  "email": "jane@example.com",
  "phone": "+911234567890",
  "accountType": "SAVINGS",
  "status": "ACTIVE",
  "balance": 5000.00,
  "dailyTransactionLimit": 100000,
  "createdAt": "2026-12-21T10:15:30"
}
```

| Field | Rule |
|-------|------|
| `accountHolderName` | required |
| `email` | required, valid format, unique |
| `phone` | required |
| `accountType` | required – `SAVINGS`, `CURRENT`, `FIXED_DEPOSIT` |
| `initialDeposit` | required, positive |

`AccountStatus`: `ACTIVE`, `BLOCKED`, `CLOSED`

### Payment Service — `/api/v1/payments`

| Method | Endpoint | Description |
|--------|----------|-------------|
| `POST` | `/create-order` | Create a Razorpay order and payment record |
| `POST` | `/webhook` | Razorpay webhook receiver |

#### Create payment order

```http
POST /api/v1/payments/create-order
Content-Type: application/json

{
  "accountNumber": "483920174652",
  "amount": 1500.00,
  "description": "Wallet top-up"
}
```

**Response – `201 Created`**
```json
{
  "paymentId": "b7f1c2e4-....",
  "razorpayOrderId": "order_XXXXXXXX",
  "amount": 1500.00,
  "currency": "INR",
  "status": "CREATED",
  "razorpayKeyId": "rzp_xxxxxx"
}
```

| Field | Rule |
|-------|------|
| `accountNumber` | required |
| `amount` | required, positive |
| `description` | optional |

---

## ⚙ Configuration

### Payment Service (`application.yaml`)

```yaml
spring:
  application:
    name: payment-service
  datasource:
    url: jdbc:mysql://localhost:3306/payment_db?createDatabaseIfNotExist=true
    username: ${DB_USERNAME}
    password: ${DB_PASSWORD}
    driver-class-name: com.mysql.cj.jdbc.Driver
  jpa:
    hibernate:
      ddl-auto: update
  kafka:
    bootstrap-servers: localhost:9092
    producer:
      key-serializer: org.apache.kafka.common.serialization.StringSerializer
      value-serializer: org.springframework.kafka.support.serializer.JsonSerializer

server:
  port: 8083

razorpay:
  key-id: ${RAZORPAY_KEY_ID}
  key-secret: ${RAZORPAY_KEY_SECRET}
  webhook-secret: ${RAZORPAY_WEBHOOK_SECRET}

management:
  endpoints:
    web:
      exposure:
        include: health,info
```

> 🔐 **Never commit real credentials.** Use environment variables or a secrets manager for database passwords and Razorpay keys.

### Fraud Detection Service (`application.yml`)

```yaml
account:
  service:
    url: http://localhost:8081        # Account Service base URL

fraud:
  max-transactions-per-minute: 5
  suspicious-amount-multiplier: 3.0
  max-balance-percentage: 0.9

spring:
  kafka:
    bootstrap-servers: localhost:9092
  data:
    redis:
      host: localhost
      port: 6379
```

### Account Service (`application.yml`)

```yaml
server:
  port: 8081

spring:
  datasource:
    url: jdbc:mysql://localhost:3306/account_db?createDatabaseIfNotExist=true
    username: ${DB_USERNAME}
    password: ${DB_PASSWORD}
  jpa:
    hibernate:
      ddl-auto: update
  kafka:
    bootstrap-servers: localhost:9092
    consumer:
      group-id: account-service-group
```

### Notification Service

Each Kafka listener needs a consumer group. Set one so the service receives its own copy of shared topics such as `transaction.completed` and `fraud.detected`:

```yaml
spring:
  kafka:
    bootstrap-servers: localhost:9092
    consumer:
      group-id: notification-group
```

---

## 🚀 Getting Started

### Prerequisites
- Java 17+
- Maven 3.8+ (each service ships with the Maven Wrapper `mvnw`)
- Apache Kafka
- Redis
- MySQL 8+
- A [Razorpay](https://razorpay.com/) account (test mode keys are fine)

### 1. Clone the repository
```bash
git clone https://github.com/<your-username>/<your-repo>.git
cd <your-repo>
```

### 2. Start infrastructure (example with Docker)
```bash
docker run -d --name redis -p 6379:6379 redis:7
docker run -d --name mysql -p 3306:3306 -e MYSQL_ROOT_PASSWORD=<password> mysql:8
# Start Kafka using your preferred setup (e.g. docker-compose with Kafka)
```

### 3. Create Kafka topics (if auto-creation is off)
```bash
for t in transaction.initiated transaction.completed transaction.refunded \
         transaction.otp.generated fraud.detected fraud.check.topic \
         Verification.Required payment.completed payment.failed; do
  kafka-topics.sh --create --topic "$t" --bootstrap-server localhost:9092
done
```

### 4. Set environment variables
```bash
export DB_USERNAME=<db-user>
export DB_PASSWORD=<db-password>
export RAZORPAY_KEY_ID=<your-key-id>
export RAZORPAY_KEY_SECRET=<your-key-secret>
export RAZORPAY_WEBHOOK_SECRET=<your-webhook-secret>
```

### 5. Run the services
```bash
cd account-service            && ./mvnw spring-boot:run
cd fraud-detection-service    && ./mvnw spring-boot:run
cd transaction-service        && ./mvnw spring-boot:run
cd payment-service            && ./mvnw spring-boot:run
cd notification-service       && ./mvnw spring-boot:run
cd api-gateway                && ./mvnw spring-boot:run
```
(Use separate terminals, or run them from your IDE.)

### 6. Try it out
```bash
# Create an account
curl -X POST http://localhost:8081/api/v1/accounts \
  -H "Content-Type: application/json" \
  -d '{"accountHolderName":"Jane Doe","email":"jane@example.com","phone":"+911234567890","accountType":"SAVINGS","initialDeposit":5000}'

# Create a Razorpay payment order
curl -X POST http://localhost:8083/api/v1/payments/create-order \
  -H "Content-Type: application/json" \
  -d '{"accountNumber":"<account-number>","amount":1500,"description":"Wallet top-up"}'
```

To receive Razorpay webhooks locally, expose port `8083` with a tunnel (e.g. ngrok) and register `https://<tunnel>/api/v1/payments/webhook` in the Razorpay dashboard.

### 7. Run tests
```bash
./mvnw test
```

---

## 📂 Project Structure

```
.
├── account-service
│   └── src/main/java/com/banking/accountservice
│       ├── controller/   AccountController
│       ├── service/      AccountService, AccountEventConsumer
│       ├── repository/   AccountRepository
│       ├── entity/       Account, AccountStatus, AccountType
│       └── dto/          CreateAccountRequest, AccountResponse
│
├── transaction-service
│   └── src/main/java/com/banking/transactionservice
│       └── TransactionServiceApplication
│
├── fraud-detection-service
│   └── src/main/java/com/banking/frauddetectionservice
│       ├── client/       AccountServiceClient (OpenFeign)
│       ├── service/      FraudDetectionService, FraudDetectionEventConsumer
│       └── model/        FraudCheckresult
│
├── payment-service
│   └── src/main/java/com/banking/paymentservice
│       ├── config/       corsConfig
│       ├── controller/   PaymentController
│       ├── service/      PaymentService
│       ├── repository/   PaymentRepository
│       ├── entity/       Payment, PaymentStatus
│       └── dto/          CreatePaymentRequest, PaymentOrderResponse
│
├── notification-service
│   └── src/main/java/com/banking/notificationservice
│       └── service/      NotificationService (Kafka listeners)
│
└── api-gateway
    └── src/main/java/com/banking/apigateway
        └── config/       RateLimiterConfig
```

---

## 🗺 Roadmap

- [ ] Verify Razorpay webhook signatures using the webhook secret
- [ ] Real notification channels (email via Spring Mail, SMS, push)
- [ ] Global exception handling with proper HTTP status codes (404, 409, 422)
- [ ] Idempotency keys for credit/deduct and webhook processing
- [ ] Optimistic/pessimistic locking on balance updates
- [ ] Dead-letter topics and retries for Kafka consumers
- [ ] Complete OTP verification flow in Transaction Service
- [ ] Enforce daily transaction limits
- [ ] Authentication & authorization (JWT / OAuth2) at the gateway
- [ ] Service discovery and centralized configuration
- [ ] Docker Compose for one-command local setup
- [ ] Unit and integration tests (Testcontainers for Kafka/Redis/MySQL)
- [ ] OpenAPI / Swagger documentation

---

## 🤝 Contributing

1. Fork the repository
2. Create a feature branch: `git checkout -b feature/my-feature`
3. Commit your changes: `git commit -m "Add my feature"`
4. Push the branch: `git push origin feature/my-feature`
5. Open a Pull Request

---

## 📄 License

This project is licensed under the [MIT License](LICENSE).

---

⭐ If you found this project useful, consider giving it a star!
