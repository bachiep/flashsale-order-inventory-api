# Flash-Sale Order & Inventory Reservation API

Concurrency-safe RESTful backend API built with Java 21 (Virtual Threads) and Spring Boot 3.4, featuring atomic SQL inventory reservations, idempotent order checkout, limited-quota flash vouchers, per-actor rate limiting, Micrometer telemetry, and an interactive Ops Console (`GET /`).

[![CI](https://github.com/bachiep/flashsale-order-inventory-api/actions/workflows/ci.yml/badge.svg)](https://github.com/bachiep/flashsale-order-inventory-api/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

---

## Overview

- **Problem:** Under flash-sale traffic spikes, naive read-modify-write order handlers suffer from three classic failures:
  1. **Overselling:** Concurrent checkout requests read stale stock counts before other transactions commit, driving inventory negative.
  2. **Zombie Inventory Locks:** Unpaid checkouts indefinitely hold scarce inventory when users abandon payment.
  3. **Duplicate Orders:** Unstable client networks retry `POST /api/v1/orders`, reserving stock twice for a single purchase intent.
- **Solution:** A **Modular Monolith** backed by ACID relational invariants: conditional atomic SQL updates with consistent lock ordering prevent oversells and deadlocks, `Idempotency-Key` snapshots prevent duplicate order creation, and a race-safe `@Scheduled` expiry processor releases abandoned holds back to sellable inventory.

---

## Architecture

```mermaid
flowchart LR
    Client["Ops Console (/) / Swagger UI"] --> Filter["CorrelationIdFilter (X-Request-Id + X-Response-Time-Ms)"]
    Filter --> Security["JWT Filter & RBAC<br/>(Spring Security 6)"]
    Security --> RateLimit["FlashSaleRateLimitFilter<br/>(Per-Actor Token Bucket -> 429)"]
    RateLimit --> Controllers["REST Controllers (/api/v1)<br/>RFC 7807 ProblemDetail + requestId"]
    Controllers --> Facade["OrderPlacementFacade<br/>(Idempotency-Key + Checkout Timer)"]
    Controllers --> Services["Modular Services<br/>(auth, catalog, voucher, order)"]
    Facade --> Services
    Services --> Metrics["FlashSaleMetrics<br/>(Counters + p50/p95/p99 Timers)"]
    Services --> Cache["Cache-Aside<br/>Caffeine (dev/test) | Redis 7 (docker)"]
    Services --> DB[("H2 PostgreSQL-Mode (dev/test)<br/>PostgreSQL 16 (docker)")]
    Scheduler["OrderExpiryScheduler<br/>(@Scheduled + Clock)"] --> Services
```

### Order & Inventory Reservation Lifecycle

```mermaid
stateDiagram-v2
    [*] --> PENDING_PAYMENT : POST /api/v1/orders (Reserve stock atomically)
    PENDING_PAYMENT --> CONFIRMED : POST /confirm (Deduct available_qty & reserved_qty)
    PENDING_PAYMENT --> CANCELLED : POST /cancel (Release reserved_qty & restore voucher)
    PENDING_PAYMENT --> EXPIRED : Expiry Sweep past TTL (Release reserved_qty & restore voucher)
```

### Core Design Decisions

- **Zero-Oversell Atomic Stock Reservation (`OrderService` & `InventoryItemRepository`):** Aggregates duplicate product lines into a `TreeMap` sorted by `productId ASC` (eliminating circular lock-order deadlocks) and reserves stock with a single conditional SQL update (`WHERE (available_qty - reserved_qty) >= :qty`) rather than in-memory read-modify-write.
  - See [OrderService.java](src/main/java/com/portfolio/flashsale/order/service/OrderService.java) and [InventoryItemRepository.java](src/main/java/com/portfolio/flashsale/inventory/repository/InventoryItemRepository.java).
- **Idempotent Checkout (`OrderPlacementFacade`):** Enforces a mandatory `Idempotency-Key` header paired with `UNIQUE(user_id, idempotency_key)` and a canonical SHA-256 request payload hash. Identical retries replay the exact stored `201 Created` JSON (`X-Idempotency-Replayed: true`), while differing payloads with the same key return `409 Conflict`.
  - See [OrderPlacementFacade.java](src/main/java/com/portfolio/flashsale/order/service/OrderPlacementFacade.java).
- **Limited-Quota Flash Vouchers (`VoucherService`):** Combines an atomic conditional update (`claimed_count < max_redemptions` inside the `[startsAt, endsAt]` window) with `UNIQUE(voucher_id, user_id)` so neither quota overruns nor duplicate user claims can occur under concurrency.
  - See [VoucherService.java](src/main/java/com/portfolio/flashsale/voucher/service/VoucherService.java) and [FlashVoucherRepository.java](src/main/java/com/portfolio/flashsale/voucher/repository/FlashVoucherRepository.java).
- **Race-Safe TTL Expiry & Deterministic Time (`OrderExpiryService` & `ClockConfig`):** Injects `java.time.Clock` across JWT issuance, voucher windows, and order TTLs so expiration is tested deterministically without `Thread.sleep()`. The expiry job transitions orders via an atomic conditional update (`PENDING_PAYMENT -> EXPIRED`) before releasing `reserved_qty`, ensuring concurrent confirm/cancel calls never double-release stock.
  - See [OrderExpiryService.java](src/main/java/com/portfolio/flashsale/order/service/OrderExpiryService.java).
- **JWT Rotation with Reuse Detection & RFC 7807 Errors:** Uses `BCrypt`, `jjwt` 0.12.7 Access Tokens, SHA-256 hashed Refresh Tokens rotated on each use (revoking the entire active user token family if an already-rotated token is replayed), and uniform RFC 7807 `ProblemDetail` payloads across both MVC and Security filters.
  - See [AuthService.java](src/main/java/com/portfolio/flashsale/auth/service/AuthService.java) and [GlobalExceptionHandler.java](src/main/java/com/portfolio/flashsale/common/exception/GlobalExceptionHandler.java).
- **Per-Actor Token-Bucket Rate Limiting (`FlashSaleRateLimitFilter`) & Java 21 Virtual Threads:** Enables `spring.threads.virtual.enabled: true` and protects burst-sensitive mutation routes (`POST /api/v1/orders`, `POST /api/v1/vouchers/{code}/claim`) per authenticated `userId` (client IP fallback), emitting `X-RateLimit-Limit`, `X-RateLimit-Remaining`, `Retry-After`, RFC 7807 `429 ProblemDetail`, and incrementing `rateLimitRejected` in Micrometer.
  - See [FlashSaleRateLimitFilter.java](src/main/java/com/portfolio/flashsale/common/ratelimit/FlashSaleRateLimitFilter.java) and [RateLimitProperties.java](src/main/java/com/portfolio/flashsale/common/ratelimit/RateLimitProperties.java).
- **Observability, Tail-Latency Telemetry & Interactive Ops Console (`v2.2`):** `CorrelationIdFilter` binds `X-Request-Id` into SLF4J `MDC` + `ProblemDetail.requestId` and wraps `/api/**` responses with `ContentCachingResponseWrapper` so `X-Response-Time-Ms` is emitted reliably across `2xx`, `409`, and `429` responses; `FlashSaleMetrics` records both domain counters and Micrometer `Timer` percentile histograms (`p50`, `p95`, `p99`, `max` ms for `flashsale.orders.checkout.latency` and `flashsale.vouchers.claim.latency`) exposed via `GET /api/v1/metrics/summary`; and `GET /` serves an interactive dark-slate Ops Console (`v2.2`) to run 30-buyer stock contention bursts, idempotency probes, voucher quota/rate-limit races (`201`/`409`/`429`), and end-to-end order lifecycle transitions (`Confirm`, `Cancel`, and on-demand `POST /api/v1/admin/orders/expire-now`).
  - See [CorrelationIdFilter.java](src/main/java/com/portfolio/flashsale/common/observability/CorrelationIdFilter.java), [FlashSaleMetrics.java](src/main/java/com/portfolio/flashsale/common/observability/FlashSaleMetrics.java), [LatencySummary.java](src/main/java/com/portfolio/flashsale/common/observability/LatencySummary.java), [AdminOrderController.java](src/main/java/com/portfolio/flashsale/order/api/AdminOrderController.java), and [index.html](src/main/resources/static/index.html).

---

## Tech Stack

| Layer | Technology | Purpose |
| :--- | :--- | :--- |
| Language & Runtime | Java 21 LTS (Virtual Threads enabled) | Records, switch expressions, `java.time.Clock`, `spring.threads.virtual.enabled` |
| Framework | Spring Boot 3.4.13 (Web, Data JPA, Validation, Security, Cache, Actuator) | Modular Monolith REST API (`open-in-view: false`) |
| Auth & Security | Spring Security 6, `jjwt` 0.12.7, BCrypt | Stateless JWT Access + Refresh token rotation, RBAC (`ROLE_ADMIN`, `ROLE_CUSTOMER`) |
| Schema & Migrations | Flyway + ANSI/PostgreSQL SQL (`V1__init_schema.sql`) | Versioned DDL with `hibernate.ddl-auto: validate` |
| Persistence (Dual Profile) | H2 (`MODE=PostgreSQL`) in `dev`/`test` / PostgreSQL 16 in `docker` | Instant standalone local runs + production-parity Docker runtime |
| Caching (Dual Profile) | Caffeine (`dev`/`test`) / Redis 7 (`docker`) | Cache-Aside (`@Cacheable` / `@CacheEvict`) on catalog reads |
| API Documentation | Springdoc OpenAPI 2.8.17 | Interactive Swagger UI with Bearer JWT authorization |
| Testing & Tooling | JUnit 5, Mockito, `MockMvc`, JaCoCo `0.8.12`, Maven Wrapper | Unit, API integration, deterministic `Clock`, `CountDownLatch` concurrency tests, and `>= 75%` instruction coverage gate |

---

## Quick Start

### Option A: Standalone Run (JDK 21 Only — No Docker Required)

The default `dev` profile runs completely standalone using H2 in PostgreSQL compatibility mode, Flyway migrations, Caffeine cache, and deterministic seed data (`DevDataSeeder`).

```bash
# Windows
.\mvnw.cmd spring-boot:run

# macOS / Linux
chmod +x mvnw && ./mvnw spring-boot:run
```

### Option B: Full Stack via Docker Compose (PostgreSQL 16 + Redis 7)

```bash
cp .env.example .env
docker compose up --build
```

Assigned Docker host ports:
- **API:** `http://localhost:8101`
- **PostgreSQL 16:** `localhost:5431` -> container `5432`
- **Redis 7:** `localhost:6381` -> container `6379`

### Interactive Docs, Live Ops Console & Seeded Demo Data

- **Live Ops Console:** `http://localhost:8101/`
- **Swagger UI:** `http://localhost:8101/swagger-ui/index.html` (or `/swagger-ui.html`)
- **Live Telemetry Summary:** `http://localhost:8101/api/v1/metrics/summary`
- **Health Endpoint:** `http://localhost:8101/api/v1/health`
- **H2 Console (`dev` profile):** `http://localhost:8101/h2-console` (JDBC URL: `jdbc:h2:mem:flashsale`, User: `sa`, empty password)
- **Seeded Accounts (`dev` profile):**
  - Admin (`ROLE_ADMIN`): `admin@flashsale.local` / `Admin@1234`
  - Customer (`ROLE_CUSTOMER`): `demo@flashsale.local` / `Demo@1234`
  - Customer 2 (`ROLE_CUSTOMER`): `demo2@flashsale.local` / `Demo@1234`
- **Seeded Active Flash Vouchers:** `FLASH20` (20% off, min order `50.00`, quota `50`), `WELCOME15` (`15.00` off, min order `60.00`, quota `100`)

### API Endpoint Summary

| Module | Method & Path | Access | Description |
| :--- | :--- | :--- | :--- |
| Health | `GET /api/v1/health` | Public | Service, active profiles, and DB connectivity probe |
| Telemetry & UI | `GET /`, `GET /api/v1/metrics/summary` | Public | Interactive concurrency playground (`v2.2`) & live Micrometer counter + `p50`/`p95`/`p99` latency snapshot |
| Auth | `POST /api/v1/auth/register`, `/login`, `/refresh`, `/logout` | Public | Registration, login, refresh token rotation, revocation |
| Auth | `GET /api/v1/auth/me` | Authenticated | Current authenticated user profile |
| Catalog | `GET /api/v1/products`, `GET /api/v1/products/{id}` | Public | Paginated search/filter & cached product details |
| Admin Catalog | `POST/PUT /api/v1/admin/products`, `PATCH .../inventory` | `ROLE_ADMIN` | Manage products & adjust stock with `@Version` guard |
| Vouchers | `GET /api/v1/vouchers/active` | Public | List active campaigns in the current time window |
| Vouchers | `POST /api/v1/vouchers/{code}/claim`, `GET /my-claims` | Authenticated | Atomically claim limited voucher quota (`429` rate-limited) & list user claims |
| Admin Vouchers | `POST/GET /api/v1/admin/vouchers` | `ROLE_ADMIN` | Create & monitor flash voucher campaigns |
| Orders | `POST /api/v1/orders` | Authenticated | Idempotent checkout (`Idempotency-Key` required, `429` rate-limited) |
| Orders | `GET /api/v1/orders`, `GET /api/v1/orders/{id}` | Owner / Admin | Paginated order history & order details |
| Orders | `POST /api/v1/orders/{id}/confirm`, `POST .../cancel` | Owner / Admin | Confirm payment or cancel and release reserved stock |
| Admin Orders | `POST /api/v1/admin/orders/expire-now` | `ROLE_ADMIN` | Immediate reservation TTL expiry sweep (`includeActiveHolds`, optional `orderId`) |

---

## Sample API Workflow (`curl`)

```bash
# 1. Login as the seeded demo customer
TOKEN=$(curl -s -X POST http://localhost:8101/api/v1/auth/login \
  -H "Content-Type: application/json" \
  -d '{"email":"demo@flashsale.local","password":"Demo@1234"}' \
  | python -c "import sys,json; print(json.load(sys.stdin)['accessToken'])")

# 2. Browse active products & claim a flash voucher
curl -s http://localhost:8101/api/v1/products?size=3
curl -s -X POST http://localhost:8101/api/v1/vouchers/FLASH20/claim \
  -H "Authorization: Bearer $TOKEN"

# 3. Create an order with Idempotency-Key (retrying with the same key replays safely)
curl -i -X POST http://localhost:8101/api/v1/orders \
  -H "Authorization: Bearer $TOKEN" \
  -H "Idempotency-Key: demo-checkout-001" \
  -H "Content-Type: application/json" \
  -d '{"items":[{"productId":1,"quantity":1}],"voucherCode":"FLASH20"}'

# 4. Confirm payment on order #1
curl -s -X POST http://localhost:8101/api/v1/orders/1/confirm \
  -H "Authorization: Bearer $TOKEN"
```

### Interactive API Preview & 1-Click Collections

- **VS Code / IntelliJ HTTP Client:** [`docs/api-requests.http`](docs/api-requests.http)
- **Postman Collection v2.1:** [`docs/postman_collection.json`](docs/postman_collection.json) (auto-captures JWT tokens and replays `Idempotency-Key` requests)

| Live Ops Console (`30 Buyers -> 0 Oversells`) | OpenAPI `ProblemDetail` Schemas (`201` / `400` / `409` / `429`) |
| :---: | :---: |
| ![Ops Playground Burst](docs/screenshots/ops-playground-burst.png) | ![Swagger OpenAPI ProblemDetail](docs/screenshots/swagger-openapi-v2.png) |

---

## Testing & Benchmarks

Run the full unit, API integration, and multi-threaded concurrency test suite locally without Docker:

```bash
# Windows
.\mvnw.cmd -B verify

# macOS / Linux
./mvnw -B verify
```

### Measured Verification Summary (`58` Tests Passing, `0` Failures, `0` Skipped, JaCoCo `90.22%` Instructions)

| Test Suite | Tests | What It Verifies |
| :--- | :---: | :--- |
| `ApplicationContextIntegrationTest` | 2 | Full Spring context, Flyway `V1` schema on H2 PostgreSQL-mode, `ddl-auto: validate`, `/api/v1/health`, `/v3/api-docs` |
| `ProductionSecurityGuardTest` | 4 | Fail-fast startup guard rejecting placeholder/short `JWT_SECRET` or default `DB_PASSWORD` under `prod`/`production` profiles |
| `ObservabilityIntegrationTest`, `FlashSaleMetricsTest` | 8 | `CorrelationIdFilter` UUID generation/echo & MDC cleanup, `X-Response-Time-Ms` header across `200`/`201`/`409`/`429` responses, `ProblemDetail.requestId` on `400`/`401`/`403`/`404`, live Micrometer counters + `checkoutLatency`/`voucherClaimLatency` `Timer` percentiles at `/api/v1/metrics/summary`, `@ApiResponses` (`429` + `LatencySummary`) in `/v3/api-docs`, and `GET /` Ops Console `v2.2` HTML |
| `FlashSaleRateLimitFilterTest`, `RateLimitIntegrationTest` | 4 | Per-actor token-bucket refill via `Clock`, `X-Forwarded-For` IP fallback, `429 Too Many Requests` (`Retry-After`, `X-RateLimit-*`, `ProblemDetail.requestId`), actor isolation, and `rateLimitRejected` Micrometer delta |
| `GlobalExceptionHandlerTest` | 3 | RFC 7807 `ProblemDetail` payloads with `requestId` for domain conflicts, validation field errors, and missing headers |
| `DevDataSeederTest` | 2 | Idempotent dev seeding on empty DB and skip behavior when users already exist |
| `JwtServiceTest`, `AuthServiceTest`, `AuthIntegrationTest` | 12 | JWT generation/expiry via `Clock`, refresh rotation, token-family revocation on reuse, logout, `401`/`403` RBAC |
| `CatalogServiceTest`, `CatalogIntegrationTest` | 6 | Pagination/filtering, duplicate SKU `409`, `@Version` optimistic lock guard, Caffeine Cache-Aside population & eviction |
| `VoucherServiceTest`, `VoucherConcurrencyIntegrationTest` | 5 | Discount math, time-window guard, duplicate claim `409`, **30 concurrent threads claiming quota=5 -> 5 `201` & 25 `409`** |
| `OrderServiceTest`, `OrderConcurrencyIntegrationTest` | 6 | `Idempotency-Key` replay & payload mismatch `409`, owner isolation `403`, confirm/cancel transitions, **50 concurrent threads buying 10 items -> 10 orders, 40 `409`, 0 oversells** |
| `OrderExpiryServiceTest`, `OrderExpiryIntegrationTest` | 6 | Deterministic `Clock` TTL expiry without `Thread.sleep`, voucher restoration, concurrent confirm/expiry race safety, `POST /api/v1/admin/orders/expire-now` RBAC & immediate stock release, malformed JSON `400` |

- **JaCoCo Coverage (`.\mvnw.cmd -B verify`, 86 classes):** **90.22%** Instructions (`5,571 / 6,175`, `>= 75%` build gate), **91.12%** Lines (`1,262 / 1,385`), **73.68%** Branches (`224 / 304`).

### Client vs. Server Tail-Latency Benchmark ([`benchmarks/run_load_benchmark.py`](benchmarks/run_load_benchmark.py), [`docs/BENCHMARK.md`](docs/BENCHMARK.md) & [`docs/benchmark_results.json`](docs/benchmark_results.json))

Measured locally with Python 3 (`urllib.request` + `ThreadPoolExecutor`) against the packaged Spring Boot `3.4.13` JAR on `http://127.0.0.1:8101` (and executed live in CI `docker-smoke` against containerized PostgreSQL 16 + Redis 7 on every push and PR):

```bash
python benchmarks/run_load_benchmark.py --base-url http://127.0.0.1:8101 --requests 100 --workers 25 --stock 15 --voucher-quota 10 --json-out docs/benchmark_results.json
```

| Wave | Scenario | Status Split | Throughput | Client `p50 / p95 / p99` | Server `X-Response-Time-Ms` `p50 / p95` | Client Overhead (`p95`) | Oversells |
| :--- | :--- | :---: | :---: | :---: | :---: | :---: | :---: |
| **Wave 1** | 25 users claiming voucher (`quota=10`) | `10 x 201`, `15 x 409` | **61.82 RPS** | `378.29 / 385.67 / 386.51 ms` | `320.62 / 370.49 ms` | `15.18 ms` | **0** |
| **Wave 2** | 100 checkout requests across 25 workers (`stock=15`) | `15 x 201`, `85 x 409` | **66.65 RPS** | `191.01 / 1024.60 / 1037.98 ms` | `161.04 / 980.88 ms` | `43.72 ms` | **0** |
| **Wave 3** | 25 concurrent retries on same `Idempotency-Key` (+ mutation probe) | `25 x 201` (`1` order, `24` replays) + `409` | **36.60 RPS** | `402.82 / 590.68 / 617.23 ms` | `372.01 / 575.31 ms` | `15.37 ms` | **0** |

- **Service-Layer Micrometer `Timer` Snapshot (`/api/v1/metrics/summary`):** `checkoutLatency` (`n=126`): `p50=167.51 ms`, `p95=737.94 ms`, `p99=747.24 ms`, `max=747.24 ms` | `voucherClaimLatency` (`n=25`): `p50=45.61 ms`, `p95=267.91 ms`, `p99=270.81 ms`, `max=270.81 ms`.

---

## Project Structure

```text
src/
├── main/
│   ├── java/com/portfolio/flashsale/
│   │   ├── common/          # AppProperties, ClockConfig, CacheConfig, OpenApiConfig, SchedulerConfig, DevDataSeeder, GlobalExceptionHandler, HealthController, ratelimit (FlashSaleRateLimitFilter, RateLimitProperties), observability (CorrelationIdFilter, FlashSaleMetrics, LatencySummary, MetricsController, ConsoleViewController)
│   │   ├── auth/            # User, RefreshToken, Role, JwtService, JwtAuthenticationFilter, SecurityConfig, SecurityProblemHandler, AuthService, AuthController
│   │   ├── catalog/         # Product, ProductRepository (@EntityGraph), ProductSpecifications, CatalogService, ProductController, AdminProductController
│   │   ├── inventory/       # InventoryItem (@Version), InventoryItemRepository (atomic reserve/confirm/release queries)
│   │   ├── voucher/         # FlashVoucher, VoucherClaim, DiscountType, VoucherService, VoucherController, AdminVoucherController
│   │   └── order/           # Order, OrderItem, IdempotencyRecord, OrderPlacementFacade, OrderService, OrderExpiryService, OrderExpiryScheduler, OrderController, AdminOrderController
│   └── resources/
│       ├── application.yml, application-dev.yml, application-test.yml, application-docker.yml
│       ├── db/migration/V1__init_schema.sql
│       └── static/index.html # Dark-slate Interactive Ops Console v2.2 (GET /)
├── benchmarks/
│   └── run_load_benchmark.py # Zero-dependency Python 3 client vs server tail-latency contention benchmark
└── test/
    └── java/com/portfolio/flashsale/  # 19 unit, MockMvc integration, security-guard, rate-limit, Clock TTL, observability, and CountDownLatch concurrency test suites
```

---

## Tradeoffs & Limitations

- **Hot-SKU Contention at High Scale:** The current design relies on PostgreSQL row-level locks during the conditional `UPDATE inventory_items` statement, which is optimal for ACID correctness in a Modular Monolith. At extreme flash-sale scale (>1,000 RPS on a single SKU), a Redis Lua pre-decrement gate or partitioned queue can absorb spikes in front of the relational database.
- **Transactional Outbox for Notifications:** Order confirmation and expiration currently update state synchronously in a single ACID transaction; adding an outbox table with a background publisher would decouple email/push notifications without distributed 2-phase commits.
- **Idempotency Record Pruning:** In long-running production deployments, a periodic cleanup job should archive or purge `idempotency_records` older than 24–72 hours.
