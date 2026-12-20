package com.rayspay.payments.common;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class InMemoryRateLimiterTest {

    @Test
    void enforcesPerMinuteLimitResetsAfterWindowAndBoundsMemory() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-19T00:00:00Z"));
        InMemoryRateLimiter limiter = new InMemoryRateLimiter(2, 3, clock);

        assertThat(limiter.tryAcquire("ip-1").allowed()).isTrue();
        assertThat(limiter.tryAcquire("ip-1").allowed()).isTrue();
        var denied = limiter.tryAcquire("ip-1");
        assertThat(denied.allowed()).isFalse();
        assertThat(denied.retryAfterSeconds()).isBetween(1, 60);

        // Advance past 60s window
        clock.advanceSeconds(61);
        assertThat(limiter.tryAcquire("ip-1").allowed()).isTrue();

        // Bounded capacity eviction
        limiter.tryAcquire("ip-2");
        limiter.tryAcquire("ip-3");
        limiter.tryAcquire("ip-4");
        assertThat(limiter.trackedBucketCount()).isLessThanOrEqualTo(3);
    }

    @Test
    void resolvesClientIpFromSocketOrTrustedProxyHops() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("10.0.0.1");
        request.addHeader("X-Forwarded-For", "203.0.113.5, 198.51.100.7");

        assertThat(ClientIpResolver.resolve(request, 0)).isEqualTo("10.0.0.1");
        assertThat(ClientIpResolver.resolve(request, 1)).isEqualTo("198.51.100.7");
        assertThat(ClientIpResolver.resolve(request, 2)).isEqualTo("203.0.113.5");
        assertThat(ClientIpResolver.resolve(request, 3)).isEqualTo("10.0.0.1");
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advanceSeconds(long seconds) {
            current.updateAndGet(now -> now.plusSeconds(seconds));
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}
