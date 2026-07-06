package com.lpw.ratelimiter.limiter;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TokenBucketTest {

    private static class FakeClock {
        long nanos = 0;

        void advanceSeconds(double seconds) {
            nanos += (long) (seconds * 1_000_000_000L);
        }
    }

    @Test
    void allowsBurstUpToCapacityThenDenies() {
        FakeClock clock = new FakeClock();
        TokenBucket bucket = new TokenBucket(5, 1.0, () -> clock.nanos);

        for (int i = 0; i < 5; i++) {
            assertTrue(bucket.hasToken(), "burst request " + i + " should pass");
            bucket.consume();
        }
        assertFalse(bucket.hasToken(), "request beyond capacity should be denied");
        assertEquals(1, bucket.retryAfterSeconds());
    }

    @Test
    void refillsOneTokenAfterOneSecond() {
        FakeClock clock = new FakeClock();
        TokenBucket bucket = new TokenBucket(5, 1.0, () -> clock.nanos);
        for (int i = 0; i < 5; i++) {
            bucket.consume();
        }
        assertFalse(bucket.hasToken());

        clock.advanceSeconds(1.0);
        assertTrue(bucket.hasToken(), "one token should have refilled");
        bucket.consume();
        assertFalse(bucket.hasToken(), "only one token should have refilled");
    }

    @Test
    void refillNeverExceedsCapacity() {
        FakeClock clock = new FakeClock();
        TokenBucket bucket = new TokenBucket(5, 1.0, () -> clock.nanos);

        clock.advanceSeconds(600);
        for (int i = 0; i < 5; i++) {
            assertTrue(bucket.hasToken(), "capacity token " + i);
            bucket.consume();
        }
        assertFalse(bucket.hasToken(), "idle time must not accumulate beyond capacity");
    }

    @Test
    void slowRatesAccumulateFractionally() {
        FakeClock clock = new FakeClock();
        // 20 req/min = 1/3 token per second, integer token math would stall at zero forever
        TokenBucket bucket = new TokenBucket(5, 20 / 60.0, () -> clock.nanos);
        for (int i = 0; i < 5; i++) {
            bucket.consume();
        }
        assertFalse(bucket.hasToken());

        clock.advanceSeconds(3.0);
        assertTrue(bucket.hasToken(), "1/3 tok/s for 3s = exactly one token");
    }

}
