package com.finledger.security;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

/**
 * Basic sliding-window brute-force protection for login attempts, scoped per normalized email and client IP.
 */
@Component
public class LoginRateLimiter {
    static final int MAX_FAILURES = 5;
    static final Duration WINDOW = Duration.ofSeconds(60);

    private final ConcurrentHashMap<String, Deque<Instant>> failures = new ConcurrentHashMap<>();
    private final Clock clock;

    public LoginRateLimiter() {
        this(Clock.systemUTC());
    }

    LoginRateLimiter(Clock clock) {
        this.clock = clock;
    }

    public boolean isBlocked(String emailKey, String ipKey) {
        Instant cutoff = clock.instant().minus(WINDOW);
        return countRecent("email:" + emailKey, cutoff) >= MAX_FAILURES
                || countRecent("ip:" + ipKey, cutoff) >= MAX_FAILURES * 2;
    }

    public void recordFailure(String emailKey, String ipKey) {
        Instant now = clock.instant();
        Instant cutoff = now.minus(WINDOW);
        record("email:" + emailKey, now, cutoff);
        record("ip:" + ipKey, now, cutoff);
    }

    public void recordSuccess(String emailKey) {
        failures.remove("email:" + emailKey);
    }

    public long retryAfterSeconds() {
        return WINDOW.toSeconds();
    }

    private int countRecent(String key, Instant cutoff) {
        Deque<Instant> bucket = failures.get(key);
        if (bucket == null) {
            return 0;
        }
        synchronized (bucket) {
            evictExpired(bucket, cutoff);
            return bucket.size();
        }
    }

    private void record(String key, Instant now, Instant cutoff) {
        Deque<Instant> bucket = failures.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (bucket) {
            evictExpired(bucket, cutoff);
            bucket.addLast(now);
        }
    }

    private static void evictExpired(Deque<Instant> bucket, Instant cutoff) {
        while (!bucket.isEmpty() && bucket.peekFirst().isBefore(cutoff)) {
            bucket.pollFirst();
        }
    }
}
