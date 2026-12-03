package com.adventuregame.config;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimiterTest {
    private final AtomicLong now = new AtomicLong(1_000_000);

    private RateLimiter limiter(int perClient, int global) {
        return new RateLimiter(perClient, global, Duration.ofMinutes(10), now::get);
    }

    @Test
    void aClientGetsItsAllowanceAndThenWaits() {
        RateLimiter limiter = limiter(2, 100);

        assertThat(limiter.tryAcquire("a")).isZero();
        assertThat(limiter.tryAcquire("a")).isZero();
        assertThat(limiter.tryAcquire("a")).isEqualTo(600);   // the whole window, since both calls happened now
    }

    @Test
    void theWaitShrinksAsTimePassesAndEndsWhenTheOldestCallLeavesTheWindow() {
        RateLimiter limiter = limiter(1, 100);
        limiter.tryAcquire("a");

        now.addAndGet(Duration.ofMinutes(4).toMillis());
        assertThat(limiter.tryAcquire("a")).isEqualTo(360);

        now.addAndGet(Duration.ofMinutes(6).toMillis());
        assertThat(limiter.tryAcquire("a")).isZero();
    }

    @Test
    void theGlobalCeilingStopsEveryoneAndTheRefusedCallIsNotCounted() {
        RateLimiter limiter = limiter(5, 2);
        limiter.tryAcquire("a");
        limiter.tryAcquire("b");

        assertThat(limiter.tryAcquire("c")).isPositive();
        now.addAndGet(Duration.ofMinutes(10).toMillis());
        assertThat(limiter.tryAcquire("c")).isZero();         // nothing was held against c meanwhile
    }

}
