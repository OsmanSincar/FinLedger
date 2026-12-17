package com.finledger.security;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LoginRateLimiterTests {
    @Test
    void simultaneousAttemptsReserveBothLimitsBeforeCredentialVerification() throws Exception {
        var limiter = new LoginRateLimiter(new TestClock(), 150);
        assertThat(admitted(limiter, false)).isEqualTo(5);
        assertThat(admitted(new LoginRateLimiter(new TestClock(), 150), true)).isEqualTo(10);
    }

    @Test
    void boundsStateReclaimsExpiredKeysAndDoesNotExpireInFlightWork() {
        var clock = new TestClock();
        var limiter = new LoginRateLimiter(clock, 4);
        var pending = limiter.reserve("pending", "ip1");
        var failed = limiter.reserve("failed", "ip2");
        assertThat(pending).isNotNull();
        assertThat(failed).isNotNull();
        limiter.complete(failed, false);
        assertThat(limiter.reserve("other", "ip3")).isNull();
        assertThat(limiter.retainedKeys()).isEqualTo(4);
        assertThat(limiter.retryAfterSeconds()).isEqualTo(60);
        clock.now = clock.now.plusSeconds(60);
        limiter.expireInactiveKeys();
        assertThat(limiter.retainedKeys()).isEqualTo(2);
        var released = limiter.reserve("other", "ip3");
        assertThat(released).isNotNull();
        limiter.complete(released, true);
        limiter.complete(pending, true);
        limiter.expireInactiveKeys();
        assertThat(limiter.retainedKeys()).isZero();
    }

    private long admitted(LoginRateLimiter limiter, boolean sharedIp) throws Exception {
        var gate = new CyclicBarrier(20);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var work = IntStream.range(0, 20).mapToObj(i -> executor.submit(() -> {
                gate.await(5, TimeUnit.SECONDS);
                return limiter.reserve(sharedIp ? "email" + i : "same", sharedIp ? "same" : "ip" + i);
            })).toList();
            var permits = new ArrayList<LoginRateLimiter.Permit>();
            for (var result : work) permits.add(result.get(5, TimeUnit.SECONDS));
            return permits.stream().filter(java.util.Objects::nonNull).count();
        }
    }

    private static final class TestClock extends Clock {
        private Instant now = Instant.parse("2026-01-01T00:00:00Z");
        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { throw new UnsupportedOperationException(); }
    }
}
