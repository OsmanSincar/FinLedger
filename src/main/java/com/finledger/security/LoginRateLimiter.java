package com.finledger.security;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Atomically reserves email and IP capacity before credential verification. */
@Component
public class LoginRateLimiter {
    static final int MAX_FAILURES = 5;
    static final Duration WINDOW = Duration.ofSeconds(60);
    static final int MAX_KEYS = 10_000;

    private final Map<String, List<Reservation>> attempts = new HashMap<>();
    private final Clock clock;
    private final int maxKeys;
    private Instant nextCleanup = Instant.MIN;

    private static final class Reservation {
        Instant expiresAt;
    }

    static final class Permit {
        private final List<Reservation> email;
        private final List<Reservation> ip;
        private final Reservation reservation;

        private Permit(List<Reservation> email, List<Reservation> ip, Reservation reservation) {
            this.email = email;
            this.ip = ip;
            this.reservation = reservation;
        }
    }

    public LoginRateLimiter() {
        this(Clock.systemUTC(), MAX_KEYS);
    }

    LoginRateLimiter(Clock clock, int maxKeys) {
        this.clock = clock;
        this.maxKeys = maxKeys;
    }

    synchronized Permit reserve(String email, String ip) {
        Instant now = clock.instant();
        if (!now.isBefore(nextCleanup)) removeExpired(now);
        String emailKey = "email:" + email;
        String ipKey = "ip:" + ip;
        List<Reservation> emailAttempts = attempts.get(emailKey);
        List<Reservation> ipAttempts = attempts.get(ipKey);
        if (prune(emailAttempts, now) >= MAX_FAILURES || prune(ipAttempts, now) >= MAX_FAILURES * 2) return null;
        int extraKeys = (emailAttempts == null ? 1 : 0) + (ipAttempts == null ? 1 : 0);
        if (attempts.size() + extraKeys > maxKeys) return null;

        emailAttempts = attempts.computeIfAbsent(emailKey, key -> new ArrayList<>());
        ipAttempts = attempts.computeIfAbsent(ipKey, key -> new ArrayList<>());
        Reservation reservation = new Reservation();
        emailAttempts.add(reservation);
        ipAttempts.add(reservation);
        return new Permit(emailAttempts, ipAttempts, reservation);
    }

    synchronized void complete(Permit permit, boolean succeeded) {
        if (succeeded) {
            permit.email.remove(permit.reservation);
            permit.ip.remove(permit.reservation);
        } else {
            permit.reservation.expiresAt = clock.instant().plus(WINDOW);
        }
    }

    @Scheduled(fixedDelay = 60_000)
    synchronized void expireInactiveKeys() {
        removeExpired(clock.instant());
    }

    private void removeExpired(Instant now) {
        attempts.values().removeIf(bucket -> prune(bucket, now) == 0);
        nextCleanup = now.plusSeconds(1);
    }

    private static int prune(List<Reservation> bucket, Instant now) {
        if (bucket == null) return 0;
        bucket.removeIf(reservation -> reservation.expiresAt != null && !reservation.expiresAt.isAfter(now));
        return bucket.size();
    }

    synchronized int retainedKeys() {
        return attempts.size();
    }

    public long retryAfterSeconds() {
        return WINDOW.toSeconds();
    }
}
