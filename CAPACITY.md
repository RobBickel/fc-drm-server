# fc-drm-server capacity

## Measured 2026-11-10: indicative only
**Setup:**
- Single instance on an Apple M1 Max laptop, JDK 17, G1 GC with default heap.
- k6 ran **on the same machine**, alongside VS Code, Chrome and other work (load average 5.6–6.3).
- One "start" = 1 license grant + 1 renewal (2 HTTP requests).

| Run | Achieved | p95 | p99 | Max | Errors |
|---|---|---|---|---|---|
| Smoke, 10 VUs closed loop, 1 min | 10,823 req/s (5,412 starts/s) | 1.69 ms | 3.38 ms | 137 ms | 0 of 649,422 |
| Fixed 1,000 starts/s, warm, 20 s | 999/s | 0.30–3.18 ms | 2–46 ms | 66–405 ms | 0 |
| Fixed 3,000 starts/s, warm, 20 s | 2,950–2,989/s | 0.61–3.86 ms | 14–59 ms | 165–306 ms | 0 |
| Fixed 6,000 starts/s, 20 s | 5,178–5,977/s | 2.6–363 ms | 16–1,045 ms | up to 1.2 s | 0 (some starts dropped) |
| Stress ramp to 8,000 starts/s | avg 2,843/s; k6 ran out of VUs at 2,000 | 91.7 ms | 138 ms | 368 ms | 0 of 683,360 |
| Spike 20 → 1,000 starts/s in 60 s | 210,100 requests | 31.4 ms | 553 ms | 2.11 s | 0 (1,449 starts dropped, 0.7%) |

**What we can say:**
- No errors at any load. Under overload the server queues; it doesn't fail.
- Warm medians stay below 1 ms up to about 3,000 starts/s.
- The tail latency isn't trustworthy. The same rate varied by 10–100× between runs.
- Garbage collection is ruled out: pauses were typically 2.8 ms and at most 11.6 ms, about twice a second.
- Two causes remain possible, and these runs can't separate them: the load generator sharing the CPU, and the single synchronized audit append.
- Keeping one writer open instead of reopening the file per record showed **no measurable difference** within this noise.

**Before any "at scale" claim:**
- Run k6 on a separate host from the server.
- Give the server pinned CPU and memory (container limits).
- Run the soak for 1 h, watching RSS and the active-account gauge.
- Set latency thresholds from those runs, with the 10% regression rule.

## Audit chain ceiling (serial step), measured 2026-11-10
`./gradlew auditBench`: appends to one chain in-process, no HTTP, best of 3 runs of 400k appends.

| Writer threads | Appends/s |
|---|---|
| 1 | 59,964 |
| 2 | 57,043 |
| 4 | 55,436 |
| 8 | 54,839 |
| 16 | 56,134 |

- **Flat.** Each record hashes the previous one, so more writers add contention, not throughput.
- One server sustains about 11,000 decisions/s over HTTP (smoke run). A fleet sharing **one** chain therefore stops scaling at **about 5 servers** (60,000 ÷ 11,000).
- Steady-state renewals alone (1 per stream every 5 min) would reach that ceiling at about 18 M concurrent streams. Live-event start spikes reach it much sooner.
- Fix when needed: one chain per partition (replica or Kafka partition), each verified on its own, latest hashes checkpointed to write-once storage. Ordering is kept per session, not globally.

## Partitioned chains, measured 2026-11-11 (`./gradlew auditBench`, distinct sessions per thread)
| Threads | 1 chain | 16 chains |
|---|---|---|
| 1 | 66,672/s | 68,095/s |
| 2 | 64,103/s | 122,593/s |
| 4 | 64,625/s | **228,243/s** |
| 8 | 63,943/s | 193,838/s |
| 16 | 63,707/s | 175,349/s |

- The single-writer ceiling is gone: 3.4× at 4 threads.
- It isn't linear past 4. The hypothesis, unconfirmed on this noisy laptop (load avg ~8), is shared-disk writes and JSON/hash work on a mixed P/E-core CPU. Re-measure on a dedicated host.
- The server defaults to 8 chains (`DRM_AUDIT_PARTITIONS`). Each session maps to one chain, so per-session order is kept.
- Chain heads are checkpointed every minute, so truncating the newest records is now detected (`verifyAll`).
- End to end on 8 chains: decrypt E2E, Newman 23/23, and a k6 run of 119,778 requests with 0 errors. `verify-audit.py`: 119,792 records in 8 chains, all intact.

## Does it scale linearly?
| Dimension | Answer |
|---|---|
| One instance, throughput | ≈ linear up to ~3,000 starts/s, falling short at 5,000–6,000 |
| One instance, latency | No. Flat (p95 < 4 ms), then a queueing knee near 6,000 starts/s |
| More instances: entitlement + policy | ≈ linear (stateless, CPU-bound) |
| More instances: leases | Not at all until moved to a shared store |
| More instances: audit chain | One chain: linear to ~5 servers, then flat. With 8–16 partitioned chains (2026-11-11) the ceiling rises 3.4× on one host. Across hosts, give each host its own chain set |

## Sizing facts
- **Audit log:** about 405 bytes per decision. One stream-hour is 1 grant + 12 renewals ≈ 5.3 KB. 1 million stream-hours ≈ 5.3 GB.
  - Load tests write fast: 251 MB/min during smoke. Point `DRM_AUDIT_FILE` at scratch space during load runs.
- **Memory:** leases are in memory. Before 2026-11-10 they leaked, because empty account entries were never removed (found under smoke load, fixed with `Leases.sweep()` every minute, covered by `LeasesTest`).

## Scale-out triggers (what changes, and when)
| Trigger | Change |
|---|---|
| More than 1 replica | Leases move to a shared store (Redis, keyed by account, with TTL = lease duration). The current `Leases` interface stays. |
| Audit append becomes the measured bottleneck on dedicated hosts | Append to a queue (Kafka) and do the hash chaining in a single consumer per partition. Checkpoint the latest hash to write-once storage, which also covers truncation, the one thing a file-only chain can't detect. |
| Durability requirement for audit records | `flush()` currently hands records to the OS without an fsync. Group-commit fsync, or the queue above. |
| Real DRM systems | Add Widevine, PlayReady and FairPlay routes behind the same entitlement, policy, lease and audit path. Hardware security levels unlock HD/UHD. |
