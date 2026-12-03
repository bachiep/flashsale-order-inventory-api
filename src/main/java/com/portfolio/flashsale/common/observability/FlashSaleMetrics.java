package com.portfolio.flashsale.common.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.HistogramSnapshot;
import io.micrometer.core.instrument.distribution.ValueAtPercentile;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

@Component
public class FlashSaleMetrics {

    private final Counter ordersReservedCounter;
    private final Counter ordersConfirmedCounter;
    private final Counter ordersCancelledCounter;
    private final Counter ordersExpiredCounter;
    private final Counter oversellConflictsCounter;
    private final Counter idempotentReplaysCounter;
    private final Counter vouchersClaimedCounter;
    private final Counter voucherQuotaConflictsCounter;
    private final Counter rateLimitRejectedCounter;
    private final Timer orderCheckoutLatencyTimer;
    private final Timer voucherClaimLatencyTimer;
    private final Clock clock;

    public FlashSaleMetrics(MeterRegistry meterRegistry, Clock clock) {
        this.clock = clock;
        this.ordersReservedCounter = Counter.builder("flashsale.orders.reserved")
                .description("Total flash-sale orders created and inventory reserved")
                .register(meterRegistry);
        this.ordersConfirmedCounter = Counter.builder("flashsale.orders.confirmed")
                .description("Total flash-sale orders confirmed and stock permanently deducted")
                .register(meterRegistry);
        this.ordersCancelledCounter = Counter.builder("flashsale.orders.cancelled")
                .description("Total flash-sale orders cancelled with reserved stock released")
                .register(meterRegistry);
        this.ordersExpiredCounter = Counter.builder("flashsale.orders.expired")
                .description("Total pending orders expired past reservation TTL")
                .register(meterRegistry);
        this.oversellConflictsCounter = Counter.builder("flashsale.inventory.oversell.conflicts")
                .description("Total checkout attempts rejected due to insufficient sellable stock")
                .register(meterRegistry);
        this.idempotentReplaysCounter = Counter.builder("flashsale.orders.idempotent.replays")
                .description("Total order checkout requests safely replayed from idempotency snapshots")
                .register(meterRegistry);
        this.vouchersClaimedCounter = Counter.builder("flashsale.vouchers.claimed")
                .description("Total limited-quota flash voucher claims succeeded")
                .register(meterRegistry);
        this.voucherQuotaConflictsCounter = Counter.builder("flashsale.vouchers.quota.conflicts")
                .description("Total voucher claim attempts rejected due to exhausted quota")
                .register(meterRegistry);
        this.rateLimitRejectedCounter = Counter.builder("flashsale.ratelimit.rejected")
                .description("Total burst mutation requests rejected with HTTP 429 Too Many Requests")
                .register(meterRegistry);
        this.orderCheckoutLatencyTimer = Timer.builder("flashsale.orders.checkout.latency")
                .description("End-to-end service latency for order checkout reservations, replays, and conflicts")
                .publishPercentiles(0.5, 0.95, 0.99)
                .register(meterRegistry);
        this.voucherClaimLatencyTimer = Timer.builder("flashsale.vouchers.claim.latency")
                .description("End-to-end service latency for limited-quota flash voucher claim attempts")
                .publishPercentiles(0.5, 0.95, 0.99)
                .register(meterRegistry);
    }

    public void recordOrderReserved() {
        ordersReservedCounter.increment();
    }

    public void recordOrderConfirmed() {
        ordersConfirmedCounter.increment();
    }

    public void recordOrderCancelled() {
        ordersCancelledCounter.increment();
    }

    public void recordOrderExpired() {
        ordersExpiredCounter.increment();
    }

    public void recordOversellConflict() {
        oversellConflictsCounter.increment();
    }

    public void recordIdempotentReplay() {
        idempotentReplaysCounter.increment();
    }

    public void recordVoucherClaimed() {
        vouchersClaimedCounter.increment();
    }

    public void recordVoucherQuotaConflict() {
        voucherQuotaConflictsCounter.increment();
    }

    public void recordRateLimitRejected() {
        rateLimitRejectedCounter.increment();
    }

    public void recordOrderCheckoutLatencyNanos(long durationNanos) {
        orderCheckoutLatencyTimer.record(Math.max(0L, durationNanos), TimeUnit.NANOSECONDS);
    }

    public void recordVoucherClaimLatencyNanos(long durationNanos) {
        voucherClaimLatencyTimer.record(Math.max(0L, durationNanos), TimeUnit.NANOSECONDS);
    }

    public MetricsSummaryResponse snapshot() {
        return new MetricsSummaryResponse(
                Math.round(ordersReservedCounter.count()),
                Math.round(ordersConfirmedCounter.count()),
                Math.round(ordersCancelledCounter.count()),
                Math.round(ordersExpiredCounter.count()),
                Math.round(oversellConflictsCounter.count()),
                Math.round(idempotentReplaysCounter.count()),
                Math.round(vouchersClaimedCounter.count()),
                Math.round(voucherQuotaConflictsCounter.count()),
                Math.round(rateLimitRejectedCounter.count()),
                clock.instant(),
                toLatencySummary(orderCheckoutLatencyTimer),
                toLatencySummary(voucherClaimLatencyTimer)
        );
    }

    private static LatencySummary toLatencySummary(Timer timer) {
        HistogramSnapshot snapshot = timer.takeSnapshot();
        long count = snapshot.count();
        if (count == 0L) {
            return LatencySummary.empty();
        }

        double p50 = 0.0d;
        double p95 = 0.0d;
        double p99 = 0.0d;
        for (ValueAtPercentile vp : snapshot.percentileValues()) {
            double p = vp.percentile();
            if (Math.abs(p - 0.5d) < 1e-6d) {
                p50 = vp.value(TimeUnit.MILLISECONDS);
            } else if (Math.abs(p - 0.95d) < 1e-6d) {
                p95 = vp.value(TimeUnit.MILLISECONDS);
            } else if (Math.abs(p - 0.99d) < 1e-6d) {
                p99 = vp.value(TimeUnit.MILLISECONDS);
            }
        }

        double max = Math.max(0.0d, snapshot.max(TimeUnit.MILLISECONDS));
        double boundedP50 = Math.max(0.0d, p50);
        double boundedP95 = Math.max(boundedP50, p95);
        double boundedP99 = Math.max(boundedP95, p99);
        double boundedMax = max > 0.0d ? max : boundedP99;
        boundedP99 = Math.min(boundedP99, boundedMax);
        boundedP95 = Math.min(boundedP95, boundedP99);
        boundedP50 = Math.min(boundedP50, boundedP95);

        return new LatencySummary(
                count,
                roundTwoDecimals(boundedP50),
                roundTwoDecimals(boundedP95),
                roundTwoDecimals(boundedP99),
                roundTwoDecimals(boundedMax)
        );
    }

    private static double roundTwoDecimals(double value) {
        return BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }
}
