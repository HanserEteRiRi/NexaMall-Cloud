package com.nexamall.gateway;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class BucketsTest {
    @Test
    void fractionalRefillSurvivesDenialsAndClockWrap() {
        var now = new AtomicLong(Long.MAX_VALUE - 10);
        var buckets = new Buckets(2, 1, 2, now::get);
        assertTrue(buckets.take("a"));
        assertFalse(buckets.take("a"));
        assertTrue(buckets.take("b"));
        now.addAndGet(499_999_999L);
        assertFalse(buckets.take("a"));
        now.incrementAndGet();
        assertTrue(buckets.take("a"));
        assertFalse(buckets.take("a"));
        now.addAndGet(10_000_000_000L);
        assertTrue(buckets.take("b"));
        assertFalse(buckets.take("b"));
    }

    @Test
    void fullMapProtectsActiveKeysUntilIdleBoundary() {
        var now = new AtomicLong();
        var buckets = new Buckets(2, 1, 1, now::get);
        assertTrue(buckets.take("a"));
        assertTrue(buckets.take("b"));
        assertFalse(buckets.take("c"));
        assertFalse(buckets.take("a"));
        now.set(59_999_999_999L);
        assertFalse(buckets.take("c"));
        assertTrue(buckets.take("a"));
        now.incrementAndGet();
        assertTrue(buckets.take("c"));
        assertFalse(buckets.take("a"));
        assertFalse(buckets.take("b"));
    }

    @Test
    void idleKeysRegainFullCapacityEvenWhenSeveralExpireTogether() {
        var now = new AtomicLong();
        var buckets = new Buckets(2, 100, 1, now::get);
        assertTrue(buckets.take("a"));
        for (int i = 0; i < 100; i++) {
            assertTrue(buckets.take("b"));
        }
        now.set(60_000_000_000L);
        for (int i = 0; i < 100; i++) {
            assertTrue(buckets.take("b"));
        }
        assertFalse(buckets.take("b"));
        assertTrue(buckets.take("c"));
    }

    @Test
    void simultaneousRequestsShareOneBurst() throws Exception {
        var buckets = new Buckets(1, 7, 1, () -> 0L);
        var start = new CountDownLatch(1);
        var results = new ArrayList<Future<Boolean>>();
        try (var pool = Executors.newFixedThreadPool(8)) {
            for (int i = 0; i < 64; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return buckets.take("a");
                }));
            }
            start.countDown();
            int accepted = 0;
            for (var result : results) {
                if (result.get()) {
                    accepted++;
                }
            }
            assertEquals(7, accepted);
        }
    }

    @Test
    void compareTwoRequestsPerSecondWithOneSecondSlidingWindow() {
        var now = new AtomicLong();
        var buckets = new Buckets(1, 2, 2, now::get);
        var window = new ArrayDeque<Integer>();
        int[] millis = {0, 0, 0, 499, 500, 999, 1000, 1000, 1500};
        int tokens = 0;
        int sliding = 0;
        for (int time : millis) {
            now.set(time * 1_000_000L);
            if (buckets.take("a")) {
                tokens++;
            }
            while (!window.isEmpty() && time - window.getFirst() >= 1000) {
                window.removeFirst();
            }
            if (window.size() < 2) {
                window.addLast(time);
                sliding++;
            }
        }
        assertEquals(5, tokens);
        assertEquals(4, sliding);
        System.out.printf("requests=%d tokenAccepted=%d slidingAccepted=%d%n", millis.length, tokens, sliding);
    }
}
