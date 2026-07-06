package com.lpw.ratelimiter.limiter;

import java.util.function.LongSupplier;


/**
    * Token bucket with lazy refill. Tokens grow continuously at refillPerSecond,
    * computed on access instead of a background timer.
*/
public class TokenBucket {

    private final double capacity;
    private final double refillPerSecond;
    private final LongSupplier nanoClock;

    private double tokens;
    private long lastRefillNanos;

    public TokenBucket(int capacity, double refillPerSecond) {
        this(capacity, refillPerSecond, System::nanoTime);
    }

    // Clock injectable so tests can control time without sleeping.
    TokenBucket(int capacity, double refillPerSecond, LongSupplier nanoClock) {

        /* Added validation after consulting with ClaudeCLI to compare what I
           wrote with my prompt. */
        if (capacity <= 0 || refillPerSecond <= 0) {
            throw new IllegalArgumentException("capacity and refillPerSecond must be above zero.");
        }

        this.capacity = capacity;
        this.refillPerSecond = refillPerSecond;
        this.nanoClock = nanoClock;
        this.tokens = capacity;
        this.lastRefillNanos = nanoClock.getAsLong();
    }

    /** True if a token is available right now. Does not consume. */
    public synchronized boolean hasToken() {
        refill();
        return tokens >= 1.0;
    }

    /** Takes one token (floored at zero, caller checks hasToken() first). */
    public synchronized void consume() {
        refill();
        tokens = Math.max(0.0, tokens - 1.0);
    }

    /** Whole seconds until the next token exists; 0 if one is available now. */
    public synchronized long retryAfterSeconds() {
        refill();
        if (tokens >= 1.0) {
            return 0;
        }
        return (long) Math.ceil((1.0 - tokens) / refillPerSecond);
    }

    /** Whole tokens currently available. */
    public synchronized long remainingTokens() {
        refill();
        return (long) tokens;
    }

    private void refill() {
        long now = nanoClock.getAsLong();
        long elapsedNanos = now - lastRefillNanos;
        if (elapsedNanos > 0) {
            tokens = Math.min(capacity, tokens + elapsedNanos / 1_000_000_000.0 * refillPerSecond);
            lastRefillNanos = now;
        }
    }

}
