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