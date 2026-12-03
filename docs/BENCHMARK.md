# Concurrency & Tail-Latency Benchmark Report (`v2.2.0`)

Reproducible multi-threaded HTTP load and contention benchmark executed against a live `Spring Boot 3.4.13` instance using [`benchmarks/run_load_benchmark.py`](../benchmarks/run_load_benchmark.py) (Python 3 standard library only: `urllib.request` + `concurrent.futures.ThreadPoolExecutor`) with machine-readable output archived at [`docs/benchmark_results.json`](benchmark_results.json).

## Test Environment

| Component | Configuration |
| :--- | :--- |
| **Runtime** | OpenJDK Temurin `21.0.8` LTS (`spring.threads.virtual.enabled=true`) |
| **Framework & Profile** | Spring Boot `3.4.13` (`dev` profile: H2 PostgreSQL compatibility mode, Caffeine Cache, HikariCP) |
| **Telemetry Layers** | Client wall-clock (`perf_counter`), Servlet filter `X-Response-Time-Ms` (`CorrelationIdFilter`), and Micrometer `Timer` histograms (`/api/v1/metrics/summary`) |
| **Host CPU** | 12th Gen Intel Core i5-12500H (16 logical cores, Windows) |

## How to Reproduce

```bash
# 1. Start the API locally with elevated rate-limit buckets so Wave 2 isolates DB row-lock contention from 429 throttling
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.arguments=--app.rate-limit.order-checkout.capacity=10000 --app.rate-limit.order-checkout.refill-tokens=10000 --app.rate-limit.voucher-claim.capacity=10000 --app.rate-limit.voucher-claim.refill-tokens=10000"

# 2. Run the 3-wave concurrent load, timing header & invariant benchmark
python benchmarks/run_load_benchmark.py --base-url http://127.0.0.1:8101 --requests 100 --workers 25 --stock 15 --voucher-quota 10 --json-out docs/benchmark_results.json
```

## Measured Client vs. Server Tail-Latency Results (`2026-12-03`, `v2.2.0`)

| Benchmark Wave | Workload | Status Split | Throughput | Client `p50 / p95 / p99` (ms) | Server `X-Response-Time-Ms` `p50 / p95` (ms) | Client Overhead (`client_p95 - server_p95`) | Invariant Check |
| :--- | :--- | :---: | :---: | :---: | :---: | :---: | :--- |
| **Wave 1: Voucher Contention** | 25 concurrent users claiming `quota=10` | `201`: **10**, `409`: **15** | **61.82 RPS** | `378.29 / 385.67 / 386.51` | `320.62 / 370.49` (`p99=374.47`) | **15.18 ms** | `0` quota overruns; `ProblemDetail.requestId == X-Request-Id` |
| **Wave 2: Order Checkout Contention** | 100 requests across 25 workers on `stock=15` | `201`: **15**, `409`: **85** | **66.65 RPS** | `191.01 / 1024.60 / 1037.98` | `161.04 / 980.88` (`p99=1020.36`) | **43.72 ms** | **0 oversells** (`sellableQty=0`, `reservedQty=15`) |
| **Wave 3: Idempotent Replay Race** | 25 concurrent retries with identical `Idempotency-Key` (+ 1 altered payload) | `201`: **25** (+ `409`: **1** on payload mutation) | **36.60 RPS** | `402.82 / 590.68 / 617.23` | `372.01 / 575.31` (`p99=580.78`) | **15.37 ms** | **1** order created (`reservedQty=1`); `24` safe replays; `409 IDEMPOTENCY_KEY_CONFLICT` |

### Live Micrometer Counter Deltas & Service-Layer `Timer` Percentiles (`/api/v1/metrics/summary`)

During the benchmark run above, `/api/v1/metrics/summary` recorded exact domain counter deltas alongside `Timer` percentile histograms (`publishPercentiles(0.5, 0.95, 0.99)`):

```json
{
  "metricsDeltas": {
    "ordersReserved": 16,
    "oversellConflicts": 85,
    "idempotentReplays": 24,
    "vouchersClaimed": 10,
    "voucherQuotaConflicts": 15
  },
  "micrometerTimers": {
    "checkoutLatency": {
      "count": 126,
      "p50Ms": 167.51,
      "p95Ms": 737.94,
      "p99Ms": 747.24,
      "maxMs": 747.24
    },
    "voucherClaimLatency": {
      "count": 25,
      "p50Ms": 45.61,
      "p95Ms": 267.91,
      "p99Ms": 270.81,
      "maxMs": 270.81
    }
  }
}
```

### Engineering Observations (3-Layer Latency Attribution)

1. **Separating Client Transport Queueing from Server Lock Contention:** Comparing client `urllib.request` wall-clock `p95` against `X-Response-Time-Ms` (`CorrelationIdFilter` wrapping the Servlet chain with `ContentCachingResponseWrapper`) isolates client socket/HTTP framing overhead to **15.18 ms** (Wave 1), **43.72 ms** (Wave 2), and **15.37 ms** (Wave 3) — confirming that >95% of tail latency under 25-way burst contention occurs inside the server rather than TCP loopback stalls.
2. **Servlet Security/Serialization vs. Database Row-Lock Contention:** Comparing Wave 2's Servlet `X-Response-Time-Ms` (`p95 = 980.88 ms`) against the Micrometer `flashsale.orders.checkout.latency` `Timer` around `OrderPlacementFacade.placeOrder(...)` (`p95 = 737.94 ms`, `p50 = 167.51 ms` across `n = 126` calls) attributes **737.94 ms** directly to HikariCP connection acquisition and serialized row-level lock contention (`UPDATE inventory_items ... WHERE (available_qty - reserved_qty) >= :qty`) on a single hot SKU, while the remaining ~**243 ms** at `p95` reflects JWT filter verification and JSON serialization under burst load.
3. **Zero Oversells & Idempotent Race Recovery:** All `85` losing requests in Wave 2 exited cleanly with `409 INSUFFICIENT_STOCK` (`0` oversells), and Wave 3's `25` simultaneous same-key requests converged on exactly `1` persisted order + `24` snapshot replays via `UNIQUE(user_id, idempotency_key)` conflict recovery, with every `2xx` and `4xx` response carrying both `X-Request-Id` and `X-Response-Time-Ms`.
