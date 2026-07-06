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
