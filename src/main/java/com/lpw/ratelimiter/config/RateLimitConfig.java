package com.lpw.ratelimiter.config;

import java.util.Map;

public record RateLimitConfig(String defaultTier,
                              Map<String, Tier> tiers,
                              Map<String, Client> clients) {

    public record Tier(int requestsPerMinute,
                       int writeRequestsPerMinute,
                       int burstCapacity) {}

    public record Client(String org, String tier) {}

}
