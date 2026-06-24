# jfrdoc Analysis Report

## Executive Summary
This Elasticsearch node is under heavy read-path load: 96% of on-CPU samples land in the `es:search_worker` pool, executing Lucene disjunction/scoring and Elasticsearch bucket aggregations. Behavior is healthy overall — heap and container fit are comfortable, G1 GC pause overhead is 0.29% with no anomalies — but allocation pressure is notable at ~185 MB/s, dominated by `Double.valueOf` autoboxing in aggregation paths, which is the one real efficiency lever in this recording.

## Recording Context
- **File**: /Users/ridvanozcan/code/jfrdoc/samples/elasticsearch/after/elasticsearch.jfr
- **Duration**: 109.679 s
- **JVM**: OpenJDK 64-Bit Server VM 22.0.1+8-16
- **OS**: linux-aarch64
- **Framework**: elasticsearch
- **Container limits**: memory=4Gi cpu=2
- **Total events captured**: 80,849

## Memory Footprint
Container fit: **SAFE** — 2452.3 MB committed of 4096 MB limit (40.1% headroom). The dominant category is the Java heap at 2048 MB committed (83.5% of committed total), matching the explicit `-Xms2g -Xmx2g` setting. NMT is enabled and provides full breakdown. Metaspace is at 147 MB committed (143 MB used — near committed but with 1152 MB reserved, normal growth headroom). Code cache is comfortable at 240 MB committed with only ~18.8 MB used; thread stacks contribute ~69 MB across 69 active threads (peak 70). Lucene's mmap'd segment files are off-heap and not represented in NMT — expected and healthy for the hybridfs store.

### Memory Breakdown
- **Java Heap**: 2048 MB committed (83.5%, 2048 MB reserved)
- **Metaspace**: 126.9 MB committed (5.2%, 129 MB reserved)
- **GC**: 78.2 MB committed (3.2%, 78.2 MB reserved)
- **Code**: 63.8 MB committed (2.6%, 243.8 MB reserved)
- **Symbol**: 47.4 MB committed (1.9%, 47.4 MB reserved)
- **Class**: 25.8 MB committed (1.1%, 1028.3 MB reserved)
- **Tracing**: 21.8 MB committed (0.9%, 21.8 MB reserved)
- **Shared class space**: 12.5 MB committed (0.5%, 16 MB reserved)

## Garbage Collection
G1GC ran 16 collections (8.8/min) during the 109.7 s recording, all "G1 Evacuation Pause" — 12 young (G1New) and 4 mixed/old (G1Old). Total pause overhead is 0.29% of recording time (322.6 ms across all pauses), with p50 = 8.4 ms, p99 = 82.8 ms, max = 82.8 ms. Heap usage ranged from 103 MB to 1337 MB (65.3% of committed), settling around 115 MB average after GC — healthy allocation churn pattern with no retention growth.

### GC Anomalies
No anomalies detected.

## CPU Profile
On-CPU work is dominated by Lucene query execution: 63.7% framework (`org.apache.lucene.*`), 24.5% user_code (`org.elasticsearch.*`), 11.8% JDK. This is the expected and healthy split for an Elasticsearch search node — Lucene does the heavy lifting (priority queues, disjunction scoring, postings advancement) while Elasticsearch coordinates and runs its aggregations on top. The clustering of samples around `DisiPriorityQueue` and `DisjunctionSumScorer` strongly suggests boolean queries with many SHOULD clauses fed into aggregations.

### Top Hotspots
1. `org.apache.lucene.search.DisiPriorityQueue.downHeap:221` — 2741 samples (15%, framework) ← called from `DisiPriorityQueue.updateTop`
   - Priority-queue sift-down during disjunction scoring — the central hot loop for boolean OR queries; large clause counts amplify this.
2. `org.apache.lucene.search.DisiPriorityQueue.topList:105` — 2276 samples (12.4%, framework) ← called from `DisiPriorityQueue.topList`
   - Companion to #1; building the top-matching scorer list each doc. Together #1+#2 = 27.4% of CPU in disjunction queue management.
3. `org.apache.lucene.search.DisjunctionSumScorer.score:44` — 1534 samples (8.4%, framework) ← called from `DisjunctionScorer.score`
   - Summing sub-scorer scores for OR/should clauses — confirms the workload is disjunction-heavy scoring, not a single TermQuery.
4. `org.apache.lucene.util.packed.PackedLongValues$Builder.add:243` — 1199 samples (6.5%, framework) ← called from `BestBucketsDeferringCollector$1.collect`
5. `org.elasticsearch.common.util.LongHash.find:55` — 1088 samples (5.9%, user_code) ← called from `BestBucketsDeferringCollector.prepareSelectedBuckets`
6. `org.elasticsearch.index.codec.postings.ES812PostingsReader$BlockDocsEnum.advance:511` — 916 samples (5%, user_code) ← called from `DisjunctionDISIApproximation.advance`
7. `org.apache.lucene.search.DisjunctionDISIApproximation.advance:67` — 713 samples (3.9%, framework) ← called from `ConjunctionBulkScorer.score`
8. `org.apache.lucene.search.DisjunctionDISIApproximation.advance:69` — 640 samples (3.5%, framework) ← called from `ConjunctionBulkScorer.score`
9. `org.elasticsearch.search.aggregations.bucket.BestBucketsDeferringCollector.prepareSelectedBuckets:186` — 555 samples (3%, user_code) ← called from `DeferableBucketAggregator.prepareSubAggs`
10. `org.apache.lucene.search.DisiPriorityQueue.updateTop:177` — 539 samples (2.9%, framework) ← called from `DisjunctionDISIApproximation.advance`

## Thread Pool Activity
Workload is clearly **read_heavy**: `es:search_worker` accounts for 96% of on-CPU samples with `es:search` (the coordinating pool) adding another 3.5% — together 99.5% of CPU is on the search read path. ES 8.x fans aggregation/query work across segments onto `search_worker`, so this concentration is expected for an aggregation-heavy workload (consistent with the `BestBucketsDeferringCollector` hotspots above). Indexing (`es:write`) is absent from the top pools, and `es:lucene_merge` is also absent — merge pressure is not a concern here because there is essentially no concurrent indexing. The remaining `es:transport_worker` at 0.5% is normal client/node traffic.

### Thread Pools by CPU Share
1. `es:search_worker` — 17569 samples (96%), example thread `elasticsearch[f0bb51a9471c][search_worker][T#1]`
   - Parallel per-segment execution of search queries and aggregations; this is where the bulk of search CPU lands in ES 8.x.
2. `es:search` — 645 samples (3.5%), example thread `elasticsearch[f0bb51a9471c][search][T#2]`
   - Query/fetch coordination for search requests — read-path entry point.
3. `es:transport_worker` — 89 samples (0.5%), example thread `elasticsearch[f0bb51a9471c][transport_worker][T#2]`
   - Netty transport IO threads handling inter-node and client traffic.
4. `es:generic` — 3 samples (0%), example thread `elasticsearch[f0bb51a9471c][generic][T#4]`
5. `other` — 2 samples (0%), example thread `JFR Recording Scheduler`
6. `es:scheduler` — 1 sample (0%), example thread `elasticsearch[f0bb51a9471c][scheduler][T#1]`

## Native Execution
These samples represent time in JVM native execution (syscalls / JNI) — mostly blocked-in-syscall/wait time, not on-CPU work. The mix here is mixed: `wait_frame_pct` = 56.6%, and `likely_on_cpu_native_present` is true. The top frame is `FileInputStream.readBytes` at 43.1% (called from `FileInputStream.read`) — this is *not* Lucene segment reads (those use mmap'd `MemorySegmentIndexInput`); it's most likely the OS metrics / cgroup probe path reading `/proc` and `/sys` periodically. The other large frames are unambiguously benign wait/poll: `EPoll.wait` (27.9%, NIO event loop), `ProcessHandleImpl.waitForProcessExit0` (14.4%), and `LinuxWatchService.poll` (14.3%) — all idle-waiting infrastructure threads. The caller frame is more informative than the native method itself.

### Top Native Methods
1. `java.io.FileInputStream.readBytes` — 1434 samples (43.1%, jdk) ← caller `java.io.FileInputStream.read` (100%)
   - Likely periodic `/proc` or `/sys` reads from ES OS-probe/cgroup monitoring; small per-read but frequent. Not on the search hot path.
2. `sun.nio.ch.EPoll.wait` — 928 samples (27.9%, jdk) ← caller `sun.nio.ch.EPollSelectorImpl.doSelect` (100%)
   - Blocked in syscall waiting — benign Netty/NIO event-loop behavior, not a hotspot.
3. `java.lang.ProcessHandleImpl.waitForProcessExit0` — 478 samples (14.4%, jdk) ← caller `java.lang.ProcessHandleImpl$1.run` (100%)
4. `sun.nio.fs.LinuxWatchService.poll` — 477 samples (14.3%, jdk) ← caller `sun.nio.fs.LinuxWatchService$Poller.run` (100%)
5. `sun.nio.ch.SocketDispatcher.write0` — 6 samples (0.2%, jdk) ← caller `sun.nio.ch.SocketDispatcher.write` (100%)

## Allocation Hotspots
Estimated allocation rate is **185.6 MB/s** (~20.3 GB over the 109.7 s recording), which is high for a 2 GB heap but supported well by G1 (only 0.29% pause overhead, no full GCs). The top allocated class is `java.lang.Double` at 5284 MB / 26% — all from `Double.valueOf:918` autoboxing, the single largest allocation site by a wide margin. `long[]` (20.4%) and `Object[]` (17.5%) follow, driven by Lucene postings/packed-int structures (`ES812PostingsReader$BlockDocsEnum.<init>` and `Packed64.<init>`). Category split by bytes is jdk 58.5% / framework 22.3% / user_code 19.2% — the jdk skew is almost entirely the `Double.valueOf` boxing path, not generic JDK overhead.

### Top Allocators
1. `java.lang.Double.valueOf:918` — 5284.1 MB (26%, jdk) allocating mostly `java.lang.Double`
   - Autoboxing of primitive doubles into `Double` objects — almost certainly happens when numeric aggregation results flow through generic `Object`/Collection-typed code paths. This is the highest-leverage allocation optimization target in the recording.
2. `java.util.Arrays.copyOf:3481` — 2201 MB (10.8%, jdk) allocating mostly `java.lang.Object[]`
   - Array growth — typical of ArrayList/StringBuilder/Lucene buffer expansion during result assembly; pre-sizing collections where size is known would reduce this.
3. `org.elasticsearch.index.codec.postings.ES812PostingsReader$BlockDocsEnum.<init>:282` — 1682.9 MB (8.3%, user_code) allocating mostly `long[]`
4. `org.apache.lucene.util.packed.Packed64.<init>:61` — 1608.4 MB (7.9%, framework) allocating mostly `long[]`
5. `java.util.ComparableTimSort.<init>:128` — 1182.8 MB (5.8%, jdk) allocating mostly `java.lang.Object[]`

## Concurrency & Locks
Real monitor contention is essentially absent: 2 `JavaMonitorEnter` events totaling 61 ms — one on an `EPollSelectorImpl` interrupt-clear and one on the JFR `PlatformRecorder`, both negligible. Thread parking totals 3,110 s across 6,620 events, but 82.2% of that park time is `pool_idle_wait` (search/transport worker threads parked on `LinkedTransferQueue` waiting for work) and 13% is `future_wait` (caller threads blocked on `FutureTask.awaitDone` for fan-out search results) — both are normal coordination patterns, NOT contention. `signals.has_real_contention` is true only because of those 2 trivial monitor events; `connection_pool_under_pressure` is false and `lock_acquire_dominant` is false.

### Contended Monitors
1. `java.lang.Object` — 1 event, 50.9 ms total (50.9 ms avg, max 50.9 ms) at `sun.nio.ch.EPollSelectorImpl.clearInterrupt:268`
2. `jdk.jfr.internal.PlatformRecorder` — 1 event, 10.2 ms total (10.2 ms avg, max 10.2 ms) at `jdk.jfr.internal.PlatformRecorder.periodicTask:513`

### Notable Park Sites
1. `java.util.concurrent.locks.LockSupport.park:221` — 5312 events, 404012 ms parked (future_wait)
   Caller: `java.util.concurrent.FutureTask.awaitDone:500`
   - Waiting on async result — search coordinator threads waiting on per-segment search_worker tasks to complete; normal fan-out/fan-in pattern for ES 8.x search.

(Other top park sites are `pool_idle_wait` — filtered as noise.)

## Exception Activity
No exception events captured in this recording.

## I/O Activity
Minimal slow-I/O activity captured (~10 events). Total socket I/O blocking time is 453 ms (0.5% of recording), dominated by writes to many distinct ephemeral client ports on `172.18.0.3` (47–56 ms each) — these are individual search-response writes to the load generator / test client and are *not* concentrated on any single endpoint (`single_endpoint_dominant` = false). No file I/O events fired, which is expected: Lucene segments are mmap'd, so segment reads do not generate `FileRead` events. Reminder: JFR only records I/O exceeding ~10ms; this view shows bottlenecks, not total I/O volume — no I/O bottleneck detected.

### Top I/O Targets
1. 172.18.0.3:37316 — 101.8 ms across 2 ops (0 MB, max 52.4 ms) [socket]
   - Single client port; a 50 ms socket write/read is plausibly just client backpressure or TCP send-buffer drain, not server-side cost.
2. 172.18.0.3:37326 — 56.4 ms across 1 op (0 MB, max 56.4 ms) [socket]
   - Same pattern — one slow write to one client port; nothing structural.
3. 172.18.0.3:37272 — 54.1 ms across 1 op
4. 172.18.0.3:37308 — 51.1 ms across 1 op
5. 172.18.0.3:37336 — 49.1 ms across 1 op

## Findings
- **🟡 High allocation rate dominated by Double autoboxing**: `java.lang.Double.valueOf` is the single largest allocation source at 26% of all bytes (~5.3 GB over 109.7 s, contributing meaningfully to the 185.6 MB/s total rate). **Evidence**: `top_allocation_sites[0]` = `Double.valueOf:918`, 5284 MB / 1873 sample events; jdk category = 58.5% of bytes; total allocation rate 185.6 MB/s on a 2 GB heap. **Why it matters**: Sustained boxing churn forces frequent young-gen collections (12 G1New pauses in 110 s) and inflates GC tail latency (p99 = 82.8 ms here); reducing boxing in aggregation result paths would directly lower pause frequency and improve search tail latency.
- **🔵 Read-heavy aggregation workload concentrated on search_worker**: 96% of on-CPU samples are on `es:search_worker`, with hotspots in `DisiPriorityQueue` and `BestBucketsDeferringCollector`. **Evidence**: `thread_pools[0]` = `es:search_worker` 96%, `search_vs_write_balance` = `read_heavy`; top 3 methods (15%, 12.4%, 8.4%) all in Lucene disjunction scoring. **Why it matters**: Informational — characterizes the workload as aggregation-heavy boolean queries; scaling decisions (shard count, replica count, CPU sizing) should target search throughput, not indexing.
- **🔵 Heap and container fit are healthy**: 2048 MB heap committed within a 4096 MB container limit (40.1% headroom); G1 pause overhead 0.29% with no full GCs, evacuation failures, or humongous allocations. **Evidence**: `container_fit.verdict` = `safe`; `gc_stats.summary.pause_overhead_pct` = 0.29; `anomalies.full_gcs` = 0. **Why it matters**: Confirms the heap is appropriately sized for the workload and the JVM is not under memory or GC stress.

## Recommendations
1. **Reduce `Double` autoboxing in aggregation result paths** (addresses "High allocation rate dominated by Double autoboxing"): Trace the `Double.valueOf` call sites by enabling allocation-stack-trace sampling at a lower threshold (e.g., `-XX:StartFlightRecording=settings=profile,jdk.ObjectAllocationSample#throttle=300/s`) to identify the calling aggregation. The most common culprit in ES is metric aggregations returning `Double`-typed results that flow through generic `Object`-typed collectors; if this is an internal Lucene/ES code path, file an upstream issue. If it is from a custom plugin or script, switch to primitive `double` arrays or `DoubleStream`. Even a 50% reduction here would cut total allocation rate by ~13% and reduce young-GC frequency proportionally.

## Analysis Limitations
This build analyzes CPU samples, GC behavior, object allocation, total memory footprint (with NMT for per-category native breakdown), lock contention / thread parking, exception throws (per-class breakdown), file/socket I/O wait, JVM native-method execution (blocked-in-syscall / JNI), and per-thread-pool CPU attribution (which subsystem / Elasticsearch pool is on-CPU). The following are NOT yet covered and would change the picture if data is available:
- Class loading and JIT compilation overhead
- Note: I/O analysis covers only operations exceeding ~10ms; high-frequency fast I/O is aggregated in CPU/allocation profiles instead
