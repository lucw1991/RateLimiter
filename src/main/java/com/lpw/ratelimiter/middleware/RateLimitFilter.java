package com.lpw.ratelimiter.middleware;

import com.lpw.ratelimiter.config.RateLimitConfig;
import com.lpw.ratelimiter.limiter.RateLimiterRegistry;
import com.lpw.ratelimiter.limiter.TokenBucket;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Set;

/**
    * The middleware layer: runs in front of every handler, no route is modified.
    * A request must pass the org's total-rate bucket AND (for writes) the stricter
    * write bucket. All applicable buckets are checked before any token is consumed,
    * so a rejected request never burns quota.
*/
@Component
public class RateLimitFilter extends OncePerRequestFilter {

    private static final String API_KEY_HEADER = "X-API-Key";
    private static final Set<String> WRITE_METHODS = Set.of("POST", "PUT", "DELETE", "PATCH");
    /* All unknown/missing keys share ONE bucket, so strangers can't mint
       unbounded buckets by spraying random keys. */
    private static final String ANONYMOUS_ORG = "anonymous";

    private final RateLimitConfig config;
    private final RateLimiterRegistry registry;

    public RateLimitFilter(RateLimitConfig config, RateLimiterRegistry registry) {
        this.config = config;
        this.registry = registry;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {

        RateLimitConfig.Client client = config.clients().get(request.getHeader(API_KEY_HEADER));
        String org = client != null ? client.org() : ANONYMOUS_ORG;
        String tierName = client != null ? client.tier() : config.defaultTier();
        RateLimitConfig.Tier tier = config.tiers().get(tierName);

        boolean isWrite = WRITE_METHODS.contains(request.getMethod());
        TokenBucket orgBucket = registry.orgBucket(org, tier);
        TokenBucket writeBucket = isWrite ? registry.writeBucket(org, tier) : null;

        // Phase 1: check every applicable limit before consuming from any.
        if (!orgBucket.hasToken()) {
            reject(response, "org_total", tier.requestsPerMinute(), orgBucket.retryAfterSeconds());
            return;
        }
        if (writeBucket != null && !writeBucket.hasToken()) {
            reject(response, "org_write", tier.writeRequestsPerMinute(),
                    writeBucket.retryAfterSeconds());
            return;
        }

        // Phase 2: all limits passed, consume and let the request through.
        orgBucket.consume();
        if (writeBucket != null) {
            writeBucket.consume();
        }
        response.setHeader("X-RateLimit-Remaining", String.valueOf(orgBucket.remainingTokens()));
        chain.doFilter(request, response);
    }

    private void reject(HttpServletResponse response, String limit, int limitPerMinute,
                        long retryAfterSeconds) throws IOException {
        long retryAfter = Math.max(1, retryAfterSeconds);
        response.setStatus(429);
        response.setHeader("Retry-After", String.valueOf(retryAfter));
        response.setContentType("application/json");
        response.getWriter()
                .write("{\"error\":\"rate_limit_exceeded\",\"limit\":\"%s\",\"limitPerMinute\":%d,\"retryAfterSeconds\":%d}"
                        .formatted(limit, limitPerMinute, retryAfter));
    }
}
