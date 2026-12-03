package com.adventuregame.config;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Sliding-window limiter kept in memory: one allowance per client plus one for everybody together.
 * It lives in one backend instance, which is also where the game sessions live.
 */
public class RateLimiter {
    private static final int PRUNE_ABOVE = 5_000;

    private final int perClient;
    private final int global;
    private final long windowMillis;
    private final LongSupplier clock;
    private final Map<String, Deque<Long>> clients = new HashMap<>();
    private final Deque<Long> everyone = new ArrayDeque<>();

    public RateLimiter(AppProperties.RateLimit config) {
        this(config.perClient(), config.global(), config.window(), System::currentTimeMillis);
    }

    RateLimiter(int perClient, int global, Duration window, LongSupplier clock) {
        this.perClient = perClient;
        this.global = global;
        this.windowMillis = window.toMillis();
        this.clock = clock;
    }

    /** Returns 0 and counts the request when it is allowed, otherwise the seconds until it would be (at least 1). */
    public synchronized long tryAcquire(String client) {
        long now = clock.getAsLong();
        trim(everyone, now);
        Deque<Long> mine = clients.computeIfAbsent(client, key -> new ArrayDeque<>());
        trim(mine, now);

        long wait = Math.max(waitFor(mine, perClient, now), waitFor(everyone, global, now));
        if (wait > 0) return Math.max(1, (wait + 999) / 1000);

        mine.addLast(now);
        everyone.addLast(now);
        if (clients.size() > PRUNE_ABOVE) {
            clients.values().removeIf(times -> { trim(times, now); return times.isEmpty(); });
        }
        return 0;
    }

    /** Milliseconds until one more call fits under the limit, 0 if it fits now. */
    private long waitFor(Deque<Long> times, int limit, long now) {
        if (limit <= 0) return windowMillis;
        return times.size() < limit ? 0 : times.peekFirst() + windowMillis - now;
    }

    private void trim(Deque<Long> times, long now) {
        while (!times.isEmpty() && times.peekFirst() <= now - windowMillis) times.removeFirst();
    }
}
