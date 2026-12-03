package com.portfolio.flashsale.common.observability;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "Micrometer Timer tail-latency percentile distribution in milliseconds")
public record LatencySummary(
        long count,
        double p50Ms,
        double p95Ms,
        double p99Ms,
        double maxMs
) {
    public static LatencySummary empty() {
        return new LatencySummary(0L, 0.0d, 0.0d, 0.0d, 0.0d);
    }
}
