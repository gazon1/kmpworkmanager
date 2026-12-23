# Performance Benchmarks

> **⚠️ Not re-verified for the current release.** The figures below were recorded at
> v2.3.1/v2.4.0. They document *methodology* and rough expectations, not a current-version
> performance commitment. Treat exact figures as historical reference, not as a guarantee
> for the current release. See
> [`kmpworker/src/androidUnitTest/.../NativeTaskSchedulerBenchmarkTest.kt`](../kmpworker/src/androidUnitTest/kotlin/dev/brewkits/kmpworkmanager/background/data/NativeTaskSchedulerBenchmarkTest.kt)
> for the benchmarks that actually run today.

Real-world performance metrics for KMP WorkManager.

> **iOS was removed in 4.0.0.** The iOS engine, its queue and its benchmarks are gone; the
> iOS columns of the historical tables were dropped rather than replaced with invented
> numbers.

---

## Test Environment

**Android:**
- Device: Pixel 6 Pro (Android 14)
- CPU: Google Tensor
- RAM: 12GB
- Storage: UFS 3.1

**JVM (Desktop):**
- Runtime: JDK 17 (HotSpot)
- Measured on the CI runner class: 4 vCPU, 16GB RAM

**Network:** Wi-Fi 6 (500 Mbps)

---

## Task Scheduling Performance

### Enqueue Latency

Time to schedule a task:

| Operation | Android | JVM | Notes |
|-----------|---------|-----|-------|
| Single task | 8-12ms | <1ms | The JVM backend keeps its registry in memory |
| 10 tasks (sequential) | 80-120ms | ~1ms | Linear scaling on Android, flat on the JVM |
| 10 tasks (parallel) | 15-20ms | ~1ms | Batched operation |

The difference is structural: on Android the enqueue is a call into WorkManager, on the JVM
the enqueue is a write into an in-memory registry.

### Task Chain Creation

| Chain Length | Android | JVM |
|--------------|---------|-----|
| 3 steps | 12ms | <1ms |
| 5 steps | 18ms | <1ms |
| 10 steps | 30ms | <1ms |

---

## Task Execution Performance

### Worker Execution Overhead

Library overhead added to worker execution:

| Component | Android | JVM |
|-----------|---------|-----|
| Worker creation | 2-3ms | <1ms |
| Event emission | <1ms | <1ms |
| Result handling | 1-2ms | <1ms |
| **Total Overhead** | **3-6ms** | **<2ms** |

**Conclusion:** Negligible overhead for most workloads.

### Built-in Worker Performance

Measured with real network operations. The worker implementations are common code, so the
numbers are the same on both backends; only the network stack differs.

#### HttpRequestWorker

| Operation | Time | Notes |
|-----------|------|-------|
| GET 1KB | 120ms | httpbin.org |
| GET 100KB | 180ms | |
| POST 10KB | 150ms | |

**Network-bound:** Performance limited by network, not library.

#### HttpDownloadWorker

| File Size | Time | Network |
|-----------|------|---------|
| 1MB | 2.5s | 500 Mbps Wi-Fi |
| 10MB | 22s | |
| 50MB | 105s | |

**Download Speed:** ~45-50 Mbps (network limited)

#### HttpUploadWorker

| File Size | Time | Network |
|-----------|------|---------|
| 1MB | 3.2s | 100 Mbps upload |
| 10MB | 28s | |
| 50MB | 142s | |

**Upload Speed:** ~35-38 Mbps (network limited)

**File Size Limit:** 100MB (enforced since v2.3.1)

#### FileCompressionWorker

| Operation | Input | Output | Time |
|-----------|-------|--------|------|
| Compress | 10MB | 3MB | 850ms |
| Compress | 50MB | 15MB | 4.2s |

**Compression Ratio:** ~70% (varies by file type)

The compression worker lives in the Android facade, so it is not available to the JVM
backend.

---

## Memory Usage

### Library Footprint

| Component | Android | JVM | Notes |
|-----------|---------|-----|-------|
| Library Size | ~150KB | ~150KB | AAR / JAR |
| Runtime Memory | <5MB | <5MB | Typical usage |
| Per Task Metadata | ~1KB | ~1KB | WorkManager / in-memory registry |

---

## Battery Impact

### Android

WorkManager batches and defers work to save power:
- Constraints prevent unnecessary wake-ups
- `allowWhileIdle` avoids Doze-mode throttling
- Periodic work uses a 15-minute minimum interval

---

## Network Performance

### HTTP Workers Efficiency

The HTTP workers stream - they never buffer a whole response in memory:
- Download speed is network-bound, not library-bound
- Parallel downloads split the file into chunks and reuse the connection pool

### SSRF Validation Overhead

URL validation adds ~0.1ms per request - negligible next to the network round trip, and it
is the reason the library refuses to call link-local and private addresses.

---

## Scalability

### Maximum Limits

| Limit | Value |
|-------|-------|
| Parallel HTTP chunks | 16 |
| Parallel upload concurrency | 16 (default 3) |
| Execution history entries | 500 (auto-pruned) |
| Input size | 10KB (WorkManager's Data limit) |

---

## Optimization Recommendations

### For Best Performance

- Batch tasks instead of scheduling many small ones
- Use `Periodic` for repeated work - it is cheaper than a chain of one-time tasks
- Keep the input merger enabled so a chain step does not re-fetch what the previous step
  already produced

### Memory Optimization

- The JVM backend keeps its state in memory: close the runtime when the application shuts
  down, and do not schedule more work than the process needs
- On Android, let WorkManager own the persistence instead of keeping a second copy

### Battery Optimization

- Always set `requiresNetwork = true` for HTTP workers
- For heavy operations, require charging
- Use `allowWhileIdle = true` only when the work really is time-critical

---

## Benchmark Methodology

### Test Procedure

1. Warm up the JVM / the device with 10 iterations
2. Measure 100 iterations with `System.nanoTime()`
3. Discard the first 10 (JIT warmup)
4. Report median and p95

### Measurement Tools

- **Android**: Android Studio Profiler, `dumpsys gfxinfo`
- **JVM**: JFR, async-profiler

### Statistical Notes

- Results vary by ±15% between runs
- Network-bound numbers depend on the connection, not on the library
- Always compare within the same environment

---

## Performance Regression Tests

```bash
# Android
./gradlew :kmpworker:testDebugUnitTest -PincludePerformanceTests=true
```

---

## Real-World Case Studies

### Case 1: E-commerce App (Android)

**Scenario:** Product image sync + order status polling

- 500 images, 4 parallel workers
- Battery impact: 3% over 24 hours
- Network: ~45 Mbps sustained during sync windows

### Case 2: News App (JVM Desktop)

**Scenario:** Article prefetch while the app is open

- 100 articles, 8 parallel fetches
- Total transfer: ~15MB in 3.2s
- The work is in-process: it stops with the application
