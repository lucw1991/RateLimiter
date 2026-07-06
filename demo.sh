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
