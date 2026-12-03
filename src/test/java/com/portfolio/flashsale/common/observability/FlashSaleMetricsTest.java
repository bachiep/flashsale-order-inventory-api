package com.portfolio.flashsale.common.observability;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.util.ContentCachingResponseWrapper;

class FlashSaleMetricsTest {

    @Test
    void emptyAndRecordedTimersMaintainMonotonicLatencyPercentiles() {
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-03T18:30:00Z"), ZoneOffset.UTC);
        FlashSaleMetrics metrics = new FlashSaleMetrics(new SimpleMeterRegistry(), fixedClock);

        MetricsSummaryResponse initial = metrics.snapshot();
        assertThat(initial.checkoutLatency()).isEqualTo(LatencySummary.empty());
        assertThat(initial.voucherClaimLatency()).isEqualTo(LatencySummary.empty());

        metrics.recordOrderCheckoutLatencyNanos(TimeUnit.MILLISECONDS.toNanos(5));
        metrics.recordOrderCheckoutLatencyNanos(TimeUnit.MILLISECONDS.toNanos(20));
        metrics.recordOrderCheckoutLatencyNanos(TimeUnit.MILLISECONDS.toNanos(80));
        metrics.recordVoucherClaimLatencyNanos(-50L);
        metrics.recordVoucherClaimLatencyNanos(TimeUnit.MILLISECONDS.toNanos(12));

        MetricsSummaryResponse after = metrics.snapshot();
        LatencySummary checkout = after.checkoutLatency();
        assertThat(checkout.count()).isEqualTo(3L);
        assertThat(checkout.p50Ms()).isGreaterThanOrEqualTo(0.0d);
        assertThat(checkout.p95Ms()).isGreaterThanOrEqualTo(checkout.p50Ms());
        assertThat(checkout.p99Ms()).isGreaterThanOrEqualTo(checkout.p95Ms());
        assertThat(checkout.maxMs()).isEqualTo(80.0d);
        assertThat(checkout.maxMs()).isGreaterThanOrEqualTo(checkout.p99Ms());

        LatencySummary voucher = after.voucherClaimLatency();
        assertThat(voucher.count()).isEqualTo(2L);
        assertThat(voucher.p50Ms()).isGreaterThanOrEqualTo(0.0d);
        assertThat(voucher.p95Ms()).isGreaterThanOrEqualTo(voucher.p50Ms());
        assertThat(voucher.maxMs()).isEqualTo(12.0d);
        assertThat(voucher.maxMs()).isGreaterThanOrEqualTo(voucher.p95Ms());
    }

    @Test
    void correlationIdFilterHandlesContextPathAndPreWrappedResponse() throws Exception {
        CorrelationIdFilter filter = new CorrelationIdFilter();

        MockHttpServletRequest apiReq = new MockHttpServletRequest("GET", "/shop/api/v1/products");
        apiReq.setContextPath("/shop");
        MockHttpServletResponse rawResp = new MockHttpServletResponse();
        ContentCachingResponseWrapper preWrapped = new ContentCachingResponseWrapper(rawResp);

        FilterChain chain = (req, res) -> res.getOutputStream().write("{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
        filter.doFilter(apiReq, preWrapped, chain);

        assertThat(rawResp.getHeader(CorrelationIdFilter.RESPONSE_TIME_HEADER)).matches("^\\d+\\.\\d{2}$");
        assertThat(rawResp.getContentAsString()).isEqualTo("{\"ok\":true}");

        MockHttpServletRequest h2Req = new MockHttpServletRequest("GET", "/h2-console/login.do");
        MockHttpServletResponse h2Resp = new MockHttpServletResponse();
        filter.doFilter(h2Req, h2Resp, (req, res) -> res.getWriter().write("console"));

        assertThat(h2Resp.getHeader(CorrelationIdFilter.RESPONSE_TIME_HEADER)).isNull();
        assertThat(h2Resp.getHeader(CorrelationIdFilter.REQUEST_ID_HEADER)).isNotBlank();
    }
}
