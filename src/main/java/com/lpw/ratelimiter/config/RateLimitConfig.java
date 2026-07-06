package com.lpw.ratelimiter.config;

import java.util.Map;

public record RateLimitConfig(String defaultTier,
                              Map<String, Tier> tiers,
                              Map<String, Clients> clients) {

    public record Tier(int requestsPerMinute,
                       int writeRequestsPerMinute,
                       int burstCapacity) {}

    public record Clients(String org, String tier) {}

}
