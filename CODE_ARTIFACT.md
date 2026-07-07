# RateLimiter — Code Artifact

API rate-limiting middleware proof of concept. Java 21, Spring Boot 4, no dependencies
beyond Spring Web.

- **Repository:** https://github.com/lucw1991/RateLimiter
- **Run:** `./mvnw spring-boot:run`, then `./demo.sh` exercises every limit in ~30 seconds
- **Tests:** `./mvnw test`
- **Full write-up:** see README.md (architecture & trade-offs, failure modes & scaling plan, AI usage log)

This document contains the three required pieces: the **configuration schema**, the
**middleware**, and a **minimal integration example**, plus the token-bucket core the
middleware sits on, its unit tests, and the demo script. Files are ordered the way a
request flows through them: config → middleware → bucket → routes.

---

## 1. Configuration schema

Limits are policy data, kept out of the code. Tiers define the limits; clients map an
API key to an org and a tier. Changing a limit is a config edit, not a deploy.

### `src/main/resources/rate-limits.json`

```json
{
  "defaultTier": "standard",
  "tiers": {
    "standard": {
      "requestsPerMinute": 100,
      "writeRequestsPerMinute": 20,
      "burstCapacity": 20
    },
    "premium": {
      "requestsPerMinute": 500,
      "writeRequestsPerMinute": 100,
      "burstCapacity": 100
    }
  },
  "clients": {
    "key-acme": {"org": "acme", "tier": "standard"},
    "key-globex": {"org": "globex", "tier": "premium"}
  }
}
```

### `src/main/java/com/lpw/ratelimiter/config/RateLimitConfig.java`

```java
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
```

### `src/main/java/com/lpw/ratelimiter/config/RateLimitConfigLoader.java`

```java
package com.lpw.ratelimiter.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;

@Configuration
public class RateLimitConfigLoader {

    private static final Logger log = LoggerFactory.getLogger(RateLimitConfigLoader.class);

    @Bean
    public RateLimitConfig rateLimitConfig() throws Exception {
        try (InputStream in = getClass().getResourceAsStream("/rate-limits.json")) {
            if (in == null) {
                throw new IllegalStateException("rate-limits.json not found on classpath");
            }

            RateLimitConfig config = new ObjectMapper().readValue(in, RateLimitConfig.class);

            log.info("Loaded rate limit config: tiers={}, clients={}, defaultTier='{}'",
                    config.tiers().keySet(), config.clients().size(), config.defaultTier());

            return config;
        }
    }
}
```

---

## 2. The middleware

A servlet filter registered once, running in front of every handler. Every request must
pass the org's total-rate bucket; writes (POST/PUT/DELETE/PATCH) must also pass a
stricter write bucket. Both buckets are checked before either is consumed, so a
rejected request never burns quota. Rejections are 429s that name the limit hit and
include Retry-After. Unknown API keys collapse into one shared default-tier bucket.

### `src/main/java/com/lpw/ratelimiter/middleware/RateLimitFilter.java`

```java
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
```

---

## 3. The limiter core

### `src/main/java/com/lpw/ratelimiter/limiter/TokenBucket.java`

Token bucket with lazy refill: tokens grow continuously at the configured rate,
computed on access — no background timer thread. Monotonic clock, fractional tokens
(a 20/min limit refills at 0.33 tokens/sec; integer math would stall at zero), and an
injectable clock so tests run instantly against fake time.

```java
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
```

### `src/main/java/com/lpw/ratelimiter/limiter/RateLimiterRegistry.java`

```java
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
```

---

## 4. Minimal integration example

Two sample routes. Deliberately, there is no rate-limiting code here — no filter
references, no limit checks. The middleware protects these routes without their
knowledge.

### `src/main/java/com/lpw/ratelimiter/api/SampleController.java`

```java
package com.lpw.ratelimiter.api;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
    * Minimal integration. Absent: no rate-limiting code,
    * no filter references, no limit checks. The middleware protects these
    * routes without their knowledge.
*/
@RestController
@RequestMapping("/api/widgets")
public class SampleController {

    @GetMapping
    public Map<String, Object> listWidgets() {
        return Map.of("widgets", List.of("widget-a", "widget-b", "widget-c"));
    }

    @PostMapping
    public Map<String, Object> createWidget() {
        return Map.of("created", "widget-new", "status", "ok");
    }
}
```

### `src/main/java/com/lpw/ratelimiter/RateLimiterApplication.java`

```java
package com.lpw.ratelimiter;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class RateLimiterApplication {

    public static void main(String[] args) {
        SpringApplication.run(RateLimiterApplication.class, args);
    }

}
```

---

## 5. Unit tests

Deterministic tests against a fake clock — no `Thread.sleep()`, the whole suite runs
in milliseconds.

### `src/test/java/com/lpw/ratelimiter/limiter/TokenBucketTest.java`

```java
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
```

---

## 6. Demo script

Exercises every limit against a running app: the read-burst cutoff at 20, the 429
body and Retry-After header, the stricter write limit cutting off at 4, a read
succeeding immediately after a write rejection (no cross-limit penalty), premium-tier
isolation, and the shared bucket for unknown keys.

### `demo.sh`

```bash
#!/usr/bin/env bash
  # Demo: rate limiter PoC. Run with the app started (port 8080).
  BASE="http://localhost:8080/api/widgets"
  KEY="X-API-Key: key-acme"

  echo "=== 1. Read burst: standard tier allows burst of 20, then 429 ==="
  for i in $(seq 1 22); do
    curl -s -o /dev/null -w "%{http_code} " -H "$KEY" "$BASE"
  done
  echo

  echo
  echo "=== 2. The 429 response: which limit was hit + Retry-After ==="
  curl -i -s -H "$KEY" "$BASE" | grep -E "HTTP|Retry-After|X-RateLimit|error"

  echo
  echo "=== 3. Write limit is stricter: burst of 4, then 429 (after refill pause) ==="
  sleep 12   # let org bucket refill a little so writes aren't blocked by the total limit
  for i in $(seq 1 6); do
    curl -s -o /dev/null -w "%{http_code} " -X POST -H "$KEY" "$BASE"
  done
  echo

  echo
  echo "=== 4. Writes exhausted, but READS still work (no cross-limit penalty) ==="
  curl -s -o /dev/null -w "read after write-429: %{http_code}\n" -H "$KEY" "$BASE"

  echo
  echo "=== 5. Premium tier has its own, larger budget ==="
  for i in $(seq 1 5); do
    curl -s -o /dev/null -w "%{http_code} " -H "X-API-Key: key-globex" "$BASE"
  done
  echo

  echo
  echo "=== 6. Unknown key falls back to shared default-tier bucket ==="
  curl -i -s -H "X-API-Key: key-unknown" "$BASE" | grep -E "HTTP|X-RateLimit"
```
