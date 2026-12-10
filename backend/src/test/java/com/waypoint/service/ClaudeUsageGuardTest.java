package com.waypoint.service;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The shared per-user, per-organization and concurrency limits on paid Claude requests (synthetic ids only). */
class ClaudeUsageGuardTest {

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-01T10:00:00Z"));

    private ClaudeUsageGuard guard(int perUser, int perOrganization, int concurrent) {
        return new ClaudeUsageGuard(new ClaudeUsageGuard.Settings(perUser, perOrganization, concurrent), clock);
    }

    @Test
    void aUserIsLimitedPerHourAndAdmittedAgainWhenTheWindowSlides() {
        ClaudeUsageGuard guard = guard(2, 100, 4);
        guard.admit("user-a", "org-1");
        guard.admit("user-a", "org-1");

        assertThatThrownBy(() -> guard.admit("user-a", "org-1"))
                .isInstanceOfSatisfying(ClaudeUsageGuard.UsageLimitException.class, refused -> {
                    assertThat(refused.limit()).isEqualTo(ClaudeUsageGuard.Limit.USER);
                    assertThat(refused.retryAfterSeconds()).isEqualTo(3600);
                    assertThat(refused.getMessage()).doesNotContain("user-a", "org-1");
                });
        guard.admit("user-b", "org-1"); // another user of the same organization is unaffected

        clock.advance(Duration.ofMinutes(61));
        guard.admit("user-a", "org-1");
    }

    @Test
    void anOrganizationIsLimitedAcrossAllOfItsUsersWithoutChargingTheRefusedUser() {
        ClaudeUsageGuard guard = guard(10, 3, 4);
        guard.admit("user-a", "org-1");
        guard.admit("user-b", "org-1");
        guard.admit("user-c", "org-1");

        assertThatThrownBy(() -> guard.admit("user-d", "org-1"))
                .isInstanceOfSatisfying(ClaudeUsageGuard.UsageLimitException.class,
                        refused -> assertThat(refused.limit()).isEqualTo(ClaudeUsageGuard.Limit.ORGANIZATION));
        guard.admit("user-d", "org-2"); // other organizations are unaffected
        // The refusal did not count against user-d's own window.
        ClaudeUsageGuard userOnly = guard(1, 1, 4);
        assertThatThrownBy(() -> {
            userOnly.admit("user-x", "org-9");
            userOnly.admit("user-y", "org-9");
        }).isInstanceOf(ClaudeUsageGuard.UsageLimitException.class);
        userOnly.admit("user-y", "org-10");
    }

    @Test
    void theAgentAndRouterShareTheOrganizationWindowWithEveryOtherPath() {
        ClaudeUsageGuard guard = guard(10, 2, 4);
        assertThat(guard.admitOrganization("org-1")).isTrue();
        guard.admit("user-a", "org-1");

        assertThat(guard.admitOrganization("org-1")).isFalse();
        assertThatThrownBy(() -> guard.admit("user-b", "org-1")).isInstanceOf(ClaudeUsageGuard.UsageLimitException.class);

        guard.refundOrganization("org-1");
        assertThat(guard.admitOrganization("org-1")).isTrue();
    }

    @Test
    void ensureAvailableRefusesWhenFullButNeverCounts() {
        ClaudeUsageGuard guard = guard(1, 5, 4);
        for (int i = 0; i < 10; i++) guard.ensureAvailable("user-a", "org-1");
        guard.admit("user-a", "org-1");

        assertThatThrownBy(() -> guard.ensureAvailable("user-a", "org-1"))
                .isInstanceOfSatisfying(ClaudeUsageGuard.UsageLimitException.class,
                        refused -> assertThat(refused.limit()).isEqualTo(ClaudeUsageGuard.Limit.USER));
    }

    @Test
    void concurrentRequestsAreCappedAndASlotIsFreedWhenThePermitCloses() {
        ClaudeUsageGuard guard = guard(100, 100, 2);
        ClaudeUsageGuard.Permit first = guard.acquire("user-a", "org-1");
        ClaudeUsageGuard.Permit second = guard.acquire("user-b", "org-1");

        assertThatThrownBy(() -> guard.acquire("user-c", "org-1"))
                .isInstanceOfSatisfying(ClaudeUsageGuard.UsageLimitException.class, refused -> {
                    assertThat(refused.limit()).isEqualTo(ClaudeUsageGuard.Limit.CONCURRENCY);
                    assertThat(refused.retryAfterSeconds()).isEqualTo(ClaudeUsageGuard.BUSY_RETRY_AFTER_SECONDS);
                });

        first.close();
        first.close(); // closing twice frees one slot only
        assertThat(guard.availableConcurrency()).isEqualTo(1);
        guard.acquire("user-c", "org-1").close();
        second.close();
        assertThat(guard.availableConcurrency()).isEqualTo(2);
    }

    @Test
    void aBusyRefusalIsNotCountedAgainstTheUserOrOrganization() {
        ClaudeUsageGuard guard = guard(1, 1, 1);
        ClaudeUsageGuard.Permit held = guard.acquire("user-a", "org-1");
        assertThatThrownBy(() -> guard.acquire("user-b", "org-2"))
                .isInstanceOfSatisfying(ClaudeUsageGuard.UsageLimitException.class,
                        refused -> assertThat(refused.limit()).isEqualTo(ClaudeUsageGuard.Limit.CONCURRENCY));
        held.close();

        guard.acquire("user-b", "org-2").close(); // user-b and org-2 still have their one request
    }

    @Test
    void parallelCallersNeverExceedTheLimits() throws Exception {
        ClaudeUsageGuard guard = guard(1_000, 25, 1_000);
        int callers = 64;
        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger admitted = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < callers; i++) {
            String user = "user-" + i;
            futures.add(pool.submit(() -> {
                start.await();
                try (ClaudeUsageGuard.Permit ignored = guard.acquire(user, "org-1")) {
                    admitted.incrementAndGet();
                } catch (ClaudeUsageGuard.UsageLimitException refused) {
                    // over the organization's limit
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<?> future : futures) future.get(10, TimeUnit.SECONDS);
        pool.shutdown();

        assertThat(admitted.get()).isEqualTo(25);
        assertThat(guard.availableConcurrency()).isEqualTo(1_000);
    }

    @Test
    void missingIdsShareOneCountedBucketAndAreNeverExempt() {
        ClaudeUsageGuard guard = guard(1, 100, 4);
        guard.admit(null, "org-1");
        assertThatThrownBy(() -> guard.admit(" ", "org-1")).isInstanceOf(ClaudeUsageGuard.UsageLimitException.class);
    }

    @Test
    void limitsBelowOneAreRejectedAtStartup() {
        assertThatThrownBy(() -> new ClaudeUsageGuard.Settings(0, 600, 8)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClaudeUsageGuard.Settings(60, 0, 8)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClaudeUsageGuard.Settings(60, 600, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClaudeUsageGuard(-1, 600, 8)).isInstanceOf(IllegalArgumentException.class);
        assertThat(ClaudeUsageGuard.Settings.defaults()).isEqualTo(new ClaudeUsageGuard.Settings(60, 600, 8));
    }

    static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
