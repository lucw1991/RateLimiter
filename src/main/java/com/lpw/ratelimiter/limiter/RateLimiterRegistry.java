package com.lpw.ratelimiter.limiter;

import com.lpw.ratelimiter.config.RateLimitConfig;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
    * Holds one TokenBucket per limit key, created lazily on first use.
    * This map is the in-memory state: lost on restart, per-instance, grows with client count.
*/
@Component
public class RateLimiterRegistry {

    private final Map<String, TokenBucket> buckets = new ConcurrentHashMap<>();

    /** Bucket counting ALL of an org's requests against its tier total. */
    public TokenBucket orgBucket(String org, RateLimitConfig.Tier tier) {
        return buckets.computeIfAbsent(org,
                key -> new TokenBucket(tier.burstCapacity(), tier.requestsPerMinute() / 60.0));
    }

    /** Stricter bucket that only write requests (POST/PUT/DELETE/PATCH) consume from. */
    public TokenBucket writeBucket(String org, RateLimitConfig.Tier tier) {
        return buckets.computeIfAbsent(org + ":write",
                key -> new TokenBucket(writeBurst(tier), tier.writeRequestsPerMinute() / 60.0));
    }

    /** How many buckets exist right now, the number to watch for memory growth. */
    public int size() {
        return buckets.size();
    }

    private static int writeBurst(RateLimitConfig.Tier tier) {
        return Math.max(1, tier.writeRequestsPerMinute() / 5);
    }
}
