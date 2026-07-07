# RateLimiter

In-memory, per-client and per-endpoint rate limiting for a B2B API, implemented as
Spring middleware. Java 21, Spring Boot 4, no dependencies beyond Spring Web.

**To run it:** start the app (`./mvnw spring-boot:run`), then `./demo.sh` walks through
every limit and failure response in about 30 seconds. Limits live in
`src/main/resources/rate-limits.json`. Unit tests: `./mvnw test`.

---

## Section A: Architecture & Trade-offs

My mental model for this project was NGINX rate limiting. NGINX solved this same
problem with keyed counters, limits declared in config, and enforcement in front of
the handlers. I borrowed that architecture and implemented it in-process as a servlet
filter, since the requirement here is middleware and not a proxy.

For the algorithm I went with a token bucket. Each org gets a bucket with a burst
capacity that refills continuously at the configured rate (100 req/min standard,
500 premium). I considered a fixed window because it is simpler, but it lets a client
do double the limit when a burst straddles the window boundary. NGINX itself uses a
leaky bucket, which smooths traffic down to a steady drip, but the requirements here
are phrased as quotas and B2B sync jobs legitimately burst. A token bucket absorbs a
burst up to capacity, and the Retry-After value falls right out of the refill math.
The bucket refills lazily whenever it is touched, so there is no background timer
thread. It uses a monotonic clock (System.nanoTime) so wall-clock adjustments can't
corrupt the state, and it tracks fractional tokens. That matters more than it looks:
a 20/min write limit refills at 0.33 tokens per second, and integer math would round
that to zero forever.

For how the two limits interact: every request has to pass the org's total bucket,
and writes (POST/PUT/DELETE/PATCH) also have to pass a stricter write bucket. The
filter checks both buckets before it consumes from either, so a request rejected by
one limit does not burn quota from the other. The reason is fairness. If a client
exhausts its write budget, its failed writes should not drain the total quota and
block its unrelated reads. The 429 body names which limit was hit (org_total or
org_write), which is the same pattern production APIs use to attribute rejections.
Unknown API keys all share one default-tier bucket, so someone spraying random keys
can't create unlimited buckets.

Where it breaks down: the check-then-consume is not atomic across the two buckets.
Two concurrent requests can both pass the check before either consumes, which briefly
lets in one extra request per racing thread. Nothing corrupts (tokens floor at zero),
so I accepted this for a PoC instead of adding a coarser lock. A token bucket also
does not smooth traffic, so an admitted burst hits the backend all at once. And all
of the state is per-process, which is covered in B1.

With more time I would: move the config file path out of the jar and support hot
reload, add an atomic multi-bucket acquire, return standard X-RateLimit-* headers,
support per-route rules beyond read/write, add a separate penalty bucket for abuse
tracking, evict idle buckets with a TTL, and add health checks: an endpoint
exposing limiter state (bucket count, rejection rate) and an exemption so
infrastructure health probes never consume quota or get rate-limited.

---

## Section B: Production Readiness Plan

### B1 — Failure Modes & Scaling Plan

**Process restart.** Every bucket lives in one in-memory map, so a restart wipes them
and every client starts over with a full burst allowance. This fails open: a brief
window of over-admission, but nobody gets wrongly blocked. For a rate limiter I think
that is the right default. It protects capacity, it is not a billing ledger. The
catch is that a crash-looping deploy effectively turns rate limiting off. That is
acceptable for a PoC, but in production I would want alerting on restart frequency.

**Multiple instances.** Each instance keeps its own buckets, so N instances is
roughly N times the configured limit, and enforcement varies with how the load
balancer routes. Sticky sessions would hide the problem but break autoscaling and
failover. The real fix once infrastructure is available is centralizing the counters
in Redis (an atomic Lua token-bucket script, or INCR with TTL windows). That adds a
network hop per request and forces a decision on what happens when Redis is down:
fail open or fail closed. The migration is contained though. The filter and the
config do not change, only the storage behind the registry.

**Memory growth.** Two buckets per org at around 100 bytes each means even 100k orgs
is only about 20 MB. The real danger is not legitimate clients, it is unbounded key
cardinality. Collapsing unknown keys into one shared bucket closes the biggest hole.
It would become dangerous if the keying ever moved to per-user or per-IP. The first
monitoring that catches it is a gauge on the registry size (size() exists for exactly
this) alerting on abnormal growth, well before heap alarms fire. The code fix is TTL
eviction of idle buckets.

### B2 — Reasoning question

One specific failure mode I would watch for is an implementation that checks the 
per-client limit first, immediately consumes a token, and only afterward checks the 
per-endpoint limit. The incorrect behavior would look like this:

    A client sends POST /sync and the endpoint-specific write limit is already used up.
    The middleware correctly returns 429 Too Many Requests for the endpoint limit, but
    it has already deducted from the client's global org quota. If the client keeps 
    retrying the blocked write endpoint, those rejected requests also drain the client's 
    general quota, eventually causing unrelated requests like GET /status or GET /profile
    to fail too. 

That seems plausible at first because the code is "checking both limits," but the 
accounting is wrong. A rejected request should not normally consume quota from another
independent business limit. I would catch this with a focused test, exhausting only the 
endpoint bucket, send a request to that endpoint, assert the response is 429 for the 
endpoint limit, then verify the client level bucket did not decrease. I would also 
test the reverse case, exhaust the client bucket and confirm endpoint quota is not 
consumed. 

What I did instead is make the limiter use an all or nothing decision: first calculate
whether both the client and the endpoint buckets can allow the request, then consume 
from both only if the request is accepted. If one fails, return 429 with the correct 
limit name and Retry-After, but do not mutate the other bucket. 



---

## Section C: AI Usage Log

# AI Usage Log

## Entry 1 – JSON vs YAML
- **Asked:**
    - In a spring boot application, what are the trade offs between @ConfigurationProperties with YAML vs manually loading JSON with Jackson for an application config?
- **Got:**
    - Using ChatGPT, it gave me a solid comparison. I am mainly experienced in JSON so I did not know why I should consider one over the other. The AI's recommendation was to use YAML.
- **Kept / Changed / Rejected:**
    - For this I kept JSON.
    - I did adopt an idea from the response. A hybrid where the JSON file path lives in Spring properties and the content is loaded with Jackson. I deferred it to my "with more time" list instead of building it now.
- **Why:**
    - I kept JSON because I am more familiar with it but also because Rate-limit tiers and client mappings are domain policy data with their own schema, not framework environment configs. The hybrid idea is important because my JSON sits on the classpath and gets baked into the jar. In a production environment, an external file path would be needed.


---


## Entry 2 – TokenBucket implementation comparison
- **Asked:**
    - Implement a thread-safe token bucket rate limiter with Java using no external libraries
    - I asked this after writing my own implementation so I could compare and see what I may have overlooked or just needed to learn to use.
- **Got:**
    - I got a pretty similar implementation fundamentally. Monotonic nanoTime, fractional double tokens, lazy refill, and synchronized. The algorithm was the same, but the shape was different.
- **Kept / Changed / Rejected:**
    - I rejected the AI's main API. It used a tryAcquire() method that checks and consumes a token in one step. That works fine for a single limit, but my filter checks two buckets on every request (org total and write sub-limit). With tryAcquire, a request that passes the org bucket but fails the write bucket has already burned an org token, so a rejected request would punish the client twice. I kept my split hasToken()/consume() methods so I can check both buckets first and only consume if both pass. Its version also had no way to compute Retry-After.
    - In the AI's response (switched to ClaudeCLI) I saw that it had added a validation check for the constructor arguments, so I added this into my code. A misconfigured refill rate of 0 would make a bucket that never refills.
    - I also kept my injectable clock. The AI hardcoded System.nanoTime(), which would have forced me into Thread.sleep()-based tests. Mine run instantly against a fake clock.
- **Why:**
    - The AI's response was conceptually correct but I had to keep it specific to the context of what I am building (two limits per request, Retry After header) with the full spec in mind.


---


## Entry 3 – Two limit rejection policy, consume or reject
- **Asked:**
    - When an API request is subject to two independent rate limits, per-client total and per-endpoint, should a request rejected by one limit still consume quota from the other? What do real APIs like GitHub or Stripe do?
    - I asked this after implementing check and consume in my filter so I could check my thoughts against what could be considered normal industry practice.
- **Got:**
    - From the response, I got confirmation on my thoughts for all or nothing reservation and consumption from neither on rejection.
- **Kept / Changed / Rejected:**
    - I did not change my implementation. The AI recommended a structure that was very similar to my own.
    - It suggested a penalty bucket but I felt this was out of scope for this context and added it to my list, "with more time."
- **Why:**
    - This prompt was more for me to try and validate my thought process. I wanted to confirm a policy decision against how production APIs behave while having it explained to me (whether I was right or wrong) in a clear way.


---


## demo.sh file
- I let ClaudeCLI generate this file for me to check against the written code. I wanted to verify the outcomes match my expected config before I trusted it. The read burst flipping to 429 at 20 matches burstCapacity, the write cutoff at 4 matches max(1, 20/5), and the sleep before the write test exists so the org total bucket refills enough that the writes fail on the write limit, not the total limit.


---


## README file
- I let ClaudeCLI check my work and evaluate my README. Claude better drafted sections A and B1 after its analysis of my code files. I felt that it better explained some of my reasoning, specifically about my use of NGINX as a mental model for rate limiting. NGINX uses keyed counters, limits declared in config, and enforcement in front of the handlers. I borrowed that architectural pattern and implemented it in-process as a servlet filter.
- Section B2 was done without the use of Claude or ChatGPT, or any other AI model. 