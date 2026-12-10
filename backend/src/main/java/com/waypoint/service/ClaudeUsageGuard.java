package com.waypoint.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Semaphore;

/**
 * Request-rate and concurrency limits for paid Claude requests, checked BEFORE anything is sent. This is the
 * agent's original per-user sliding window and concurrency semaphore ({@link WaviAgentLoop}), extracted so the
 * paths that had no request limit share one implementation instead of copying it:
 * <ul>
 *   <li>general Wavy answers and grounded (policy) answers: per user, per organization and concurrent requests
 *       ({@link #acquire});</li>
 *   <li>timesheet document extraction: per user and per organization ({@link #admit});</li>
 *   <li>the tool-use agent and semantic routing: per organization ({@link #admitOrganization}), in addition to
 *       their own per-user, daily and concurrency limits.</li>
 * </ul>
 * The organization window is shared by every path, so one organization cannot use up the deployment's Claude
 * capacity. The cumulative dollar cap stays with {@link ClaudeSpendLimiter}; this class only counts requests.
 *
 * <p>Per instance, in memory: the windows and the concurrent slots belong to one backend process. They start empty
 * after a restart or redeploy, and with several instances each enforces its own limits, so N instances admit up to N
 * times the configured numbers. They bound request volume; they are neither a durable quota nor an audit record.
 *
 * <p>Logs carry the limit code only, never a user, an organization or any request content.
 */
@Component
public class ClaudeUsageGuard {

    private static final Logger log = LoggerFactory.getLogger(ClaudeUsageGuard.class);
    static final String MARKER = "MYHR_AI_USAGE_LIMITED";
    static final Duration WINDOW = Duration.ofHours(1);
    /** Same bound as the agent's original per-user map: the least recently used keys are forgotten first. */
    static final int MAX_TRACKED_KEYS = 20_000;
    /** Retry-After for a request refused only because every concurrent slot was taken. */
    static final long BUSY_RETRY_AFTER_SECONDS = 5;

    /** Which limit refused a request; the code is what logs and the router's outcome show. */
    public enum Limit {
        USER("user-limit"), ORGANIZATION("organization-limit"), CONCURRENCY("busy");

        private final String code;

        Limit(String code) {
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    record Settings(int perUserPerHour, int perOrganizationPerHour, int maxConcurrent) {
        Settings {
            if (perUserPerHour < 1 || perOrganizationPerHour < 1 || maxConcurrent < 1) {
                throw new IllegalArgumentException("waypoint.myhr.ai.usage limits must each be at least 1: "
                        + "per-user-per-hour, per-organization-per-hour and max-concurrent bound paid Claude requests");
            }
        }

        static Settings defaults() {
            return new Settings(60, 600, 8);
        }
    }

    /** A held concurrency slot; closing it frees the slot. */
    public interface Permit extends AutoCloseable {
        Permit NONE = () -> { };

        @Override
        void close();
    }

    private final Settings settings;
    private final Clock clock;
    private final Window perUser;
    private final Window perOrganization;
    private final Semaphore concurrency;

    @Autowired
    ClaudeUsageGuard(@Value("${waypoint.myhr.ai.usage.per-user-per-hour:60}") int perUserPerHour,
                     @Value("${waypoint.myhr.ai.usage.per-organization-per-hour:600}") int perOrganizationPerHour,
                     @Value("${waypoint.myhr.ai.usage.max-concurrent:8}") int maxConcurrent) {
        this(new Settings(perUserPerHour, perOrganizationPerHour, maxConcurrent), Clock.systemUTC());
        log.info("Claude request limits: perUserPerHour={} perOrganizationPerHour={} maxConcurrent={}",
                perUserPerHour, perOrganizationPerHour, maxConcurrent);
    }

    ClaudeUsageGuard(Settings settings, Clock clock) {
        this.settings = settings;
        this.clock = clock;
        this.perUser = new Window(WINDOW, settings.perUserPerHour(), MAX_TRACKED_KEYS, clock);
        this.perOrganization = new Window(WINDOW, settings.perOrganizationPerHour(), MAX_TRACKED_KEYS, clock);
        this.concurrency = new Semaphore(settings.maxConcurrent());
    }

    Settings settings() {
        return settings;
    }

    /**
     * Refuses now, consuming nothing, when the user or the organization has no request left in the current window:
     * a request that will be refused anyway does not first spend a paid embedding or retrieval on it.
     */
    void ensureAvailable(String userId, String organizationId) {
        if (!perUser.available(userId)) throw refused(Limit.USER, perUser.retryAfterMillis(userId));
        if (!perOrganization.available(organizationId)) {
            throw refused(Limit.ORGANIZATION, perOrganization.retryAfterMillis(organizationId));
        }
    }

    /**
     * Counts one paid request against the user's and the organization's windows, or throws without counting
     * either. No concurrency slot is held (document extraction).
     */
    void admit(String userId, String organizationId) {
        if (!perUser.tryAcquire(userId)) throw refused(Limit.USER, perUser.retryAfterMillis(userId));
        if (!perOrganization.tryAcquire(organizationId)) {
            perUser.refund(userId);
            throw refused(Limit.ORGANIZATION, perOrganization.retryAfterMillis(organizationId));
        }
    }

    /**
     * {@link #admit} plus one of the shared concurrent slots, held until the returned permit is closed. A request
     * refused for want of a slot is not counted against either window.
     */
    Permit acquire(String userId, String organizationId) {
        admit(userId, organizationId);
        if (!concurrency.tryAcquire()) {
            perUser.refund(userId);
            perOrganization.refund(organizationId);
            throw refused(Limit.CONCURRENCY, BUSY_RETRY_AFTER_SECONDS * 1000);
        }
        return new Permit() {
            private boolean closed;

            @Override
            public synchronized void close() {
                if (closed) return;
                closed = true;
                concurrency.release();
            }
        };
    }

    /** Counts one request against the organization's window only; false (and logged) when it is full. */
    boolean admitOrganization(String organizationId) {
        if (perOrganization.tryAcquire(organizationId)) return true;
        log.info("{} limit={}", MARKER, Limit.ORGANIZATION.code());
        return false;
    }

    /** Gives back an organization admission for which no provider was called. */
    void refundOrganization(String organizationId) {
        perOrganization.refund(organizationId);
    }

    int availableConcurrency() {
        return concurrency.availablePermits();
    }

    private static UsageLimitException refused(Limit limit, long retryAfterMillis) {
        log.info("{} limit={}", MARKER, limit.code());
        return new UsageLimitException(limit, Math.max(1, (retryAfterMillis + 999) / 1000));
    }

    /** A paid Claude request refused by a request limit before anything was sent. Carries no user data. */
    public static final class UsageLimitException extends RuntimeException {
        private final Limit limit;
        private final long retryAfterSeconds;

        public UsageLimitException(Limit limit, long retryAfterSeconds) {
            super("AI usage limit reached: " + limit.code(), null, false, false);
            this.limit = limit;
            this.retryAfterSeconds = retryAfterSeconds;
        }

        public Limit limit() {
            return limit;
        }

        public long retryAfterSeconds() {
            return retryAfterSeconds;
        }
    }

    /**
     * A per-key sliding window of request times (the agent's original per-user limiter): at most {@code limit}
     * requests per key in any {@code window}, with the least recently used keys forgotten beyond {@code maxKeys}.
     * A null key is counted as "unknown", never exempt.
     */
    static final class Window {
        private final long windowMillis;
        private final int limit;
        private final Clock clock;
        private final Map<String, ArrayDeque<Long>> times;

        Window(Duration window, int limit, int maxKeys, Clock clock) {
            this.windowMillis = window.toMillis();
            this.limit = limit;
            this.clock = clock;
            this.times = new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, ArrayDeque<Long>> eldest) {
                    return size() > maxKeys;
                }
            };
        }

        boolean tryAcquire(String key) {
            long now = clock.millis();
            synchronized (times) {
                ArrayDeque<Long> recent = times.computeIfAbsent(key(key), ignored -> new ArrayDeque<>());
                prune(recent, now);
                if (recent.size() >= limit) return false;
                recent.addLast(now);
                return true;
            }
        }

        boolean available(String key) {
            long now = clock.millis();
            synchronized (times) {
                ArrayDeque<Long> recent = times.get(key(key));
                if (recent == null) return true;
                prune(recent, now);
                return recent.size() < limit;
            }
        }

        /** Gives back the most recent admission of this key. */
        void refund(String key) {
            synchronized (times) {
                ArrayDeque<Long> recent = times.get(key(key));
                if (recent != null && !recent.isEmpty()) recent.removeLast();
            }
        }

        /** How long until this key may be admitted again; 0 when it may be now. */
        long retryAfterMillis(String key) {
            long now = clock.millis();
            synchronized (times) {
                ArrayDeque<Long> recent = times.get(key(key));
                if (recent == null) return 0;
                prune(recent, now);
                if (recent.size() < limit) return 0;
                return Math.max(0, recent.peekFirst() + windowMillis - now);
            }
        }

        private void prune(ArrayDeque<Long> recent, long now) {
            long windowStart = now - windowMillis;
            while (!recent.isEmpty() && recent.peekFirst() < windowStart) recent.removeFirst();
        }

        private static String key(String key) {
            return key == null || key.isBlank() ? "unknown" : key;
        }
    }
}
