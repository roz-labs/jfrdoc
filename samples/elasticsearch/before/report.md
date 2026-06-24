# jfrdoc Analysis Report

## Executive Summary
This Elasticsearch 8.x node is under heavy write/indexing load — `es:write` consumes 75.1% of on-CPU samples and the JVM is allocating at ~745 MB/s, almost entirely transient indexing/parsing objects. GC behavior is healthy overall (0.87% pause overhead) but two young G1 pauses crossed 100 ms (max 120 ms), which translates to indexing/search tail-latency spikes. Container fit is tight (2460 MB of 4096 MB committed, 39.9% headroom) and dominated by the 2 GB heap, which is appropriate for this workload.

## Recording Context
- **File**: /Users/ridvanozcan/code/jfrdoc/samples/elasticsearch/before/elasticsearch.jfr
- **Duration**: 120.728 s
- **JVM**: OpenJDK 64-Bit Server VM 22.0.1+8-16
- **OS**: linux-aarch64
- **Framework**: elasticsearch
- **Container limits**: memory=4Gi cpu=2
- **Total events captured**: 163,848

## Memory Footprint

Container fit: **TIGHT — 2460 MB committed of 4096 MB limit (39.9% headroom)**. The dominant category is Java Heap (2048 MB, 83.3% of committed total) — the heap is fully committed because of `-XX:+AlwaysPreTouch` with `-Xms2g -Xmx2g`. NMT is enabled and reports a healthy distribution: Metaspace 124 MB, GC 80 MB, Code 71 MB, Symbol 47 MB. Thread footprint is modest (65 peak threads, ~65 MB estimated stack reservation; NMT reports only 1.1 MB actually committed).

Heap peak usage reached 1324 MB (64.6% of committed), with average post-GC occupancy at 115 MB — i.e., live set is small and most of the heap turns over rapidly, consistent with high allocation churn. Code cache is comfortable (63/240 MB), no full warnings. Note that Lucene also memory-maps segment files outside this JVM accounting (off-heap page cache) — that's expected and not visible here.

### Memory Breakdown
- **Java Heap**: 2048 MB committed (83.3%, 2048 MB reserved)
- **Metaspace**: 123.7 MB committed (5.0%, 129 MB reserved)
- **GC**: 80.3 MB committed (3.3%, 80.3 MB reserved)
- **Code**: 71 MB committed (2.9%, 248.7 MB reserved)
- **Symbol**: 46.8 MB committed (1.9%, 46.8 MB reserved)
- **Tracing**: 28 MB committed (1.1%, 28 MB reserved)
- **Class**: 25.5 MB committed (1.0%, 1028.6 MB reserved)
- **Shared class space**: 12.5 MB committed (0.5%, 16 MB reserved)

## Garbage Collection

G1 (G1New young + G1Old) with dynamic GC threads, 2 parallel / 1 concurrent. 68 GCs in 120.7 s (33.8/min), all young G1 Evacuation Pauses — no mixed/full collections. Pause overhead is 0.87% of wall time (avg 15.5 ms, p50 8.2 ms, p95 56.7 ms, p99 120.3 ms, max 120.3 ms). The shape is healthy for an indexing workload but the tail (>100 ms) is a latency concern.

### GC Anomalies
- **Long young pauses ≥100 ms**: 2 events (max 120.3 ms) — for a latency-sensitive ES node, these directly translate into indexing/search response-time spikes.

## CPU Profile
On-CPU Java time splits as framework 61.9% (Apache Lucene), JDK 21.6% (mostly `Arrays.mismatch` / vectorized comparisons used inside Lucene), and user_code 16.4% (`org.elasticsearch.*`). For an Elasticsearch node this distribution is healthy and expected — the heavy lifting (tokenization, term writing, postings encoding, LZ4 compression) lives in Lucene. The top single hotspot is `StandardTokenizerImpl.getNextToken` at 11.0%, which is exactly the work an ingest-heavy node should be doing.

### Top Hotspots
1. `org.apache.lucene.analysis.standard.StandardTokenizerImpl.getNextToken:1122` — 1607 samples (11.0%, framework) ← called from `StandardTokenizer.incrementToken`
   - The text analyzer breaking incoming documents into tokens; dominant CPU sink consistent with heavy text indexing.
2. `jdk.internal.util.ArraysSupport.mismatch:393` — 1232 samples (8.4%, jdk) ← called from `java.util.Arrays.mismatch`
   - Vectorized byte-array compare used pervasively by Lucene (BytesRef compares, term dictionary lookups). Healthy intrinsic, not a bug.
3. `org.apache.lucene.index.FreqProxTermsWriterPerField.addTerm:156` — 407 samples (2.8%, framework) ← called from `TermsHashPerField.positionStreamSlice`
   - In-memory inverted-index construction during indexing — the core write-path work.
4. `org.apache.lucene.index.MappingMultiPostingsEnum.nextPosition:111` — 368 samples (2.5%, framework) ← `PushPostingsWriterBase.writeTerm`
5. `org.apache.lucene.util.compress.LZ4.compressWithDictionary:579` — 361 samples (2.5%, framework) ← LZ4 stored-fields compressor
6. `org.apache.lucene.analysis.CharacterUtils.toLowerCase:58` — 343 samples (2.4%, framework)
7. `org.apache.lucene.util.LongHeap.downHeap:175` — 341 samples (2.3%, framework)
8. `jdk.internal.util.ArraysSupport.mismatch:401` — 309 samples (2.1%, jdk)
9. `org.apache.lucene.index.FreqProxTermsWriterPerField.addTerm:198` — 249 samples (1.7%, framework)
10. `org.apache.lucene.util.UnicodeUtil.UTF16toUTF8:174` — 221 samples (1.5%, framework)

## Thread Pool Activity

Workload balance: **write_heavy**. `es:write` dominates at 75.1% of on-CPU samples — this node is doing indexing/ingest, not serving searches. The supporting picture is exactly what you want for that workload: `es:lucene_merge` at 12.8% (background segment merges, normal alongside heavy writes — merge_pressure_high is false), `es:refresh` at 6.1% (making new docs searchable every ~1s), `es:transport_worker` at 4.5% (Netty IO handling bulk requests), and `es:flush` at 1.5% (translog/commit upkeep). No `es:search`/`es:search_worker` samples appeared in the top list — there is essentially no read-path CPU during this recording.

### Thread Pools by CPU Share
1. `es:write` — 10950 samples (75.1%), example `elasticsearch[e65bf5b3203a][write][T#1]`
   - Indexing/bulk pool; high CPU here = write/ingest pressure.
2. `es:lucene_merge` — 1864 samples (12.8%), example `elasticsearch[e65bf5b3203a][[logs][0]: Lucene Merge Thread #0]`
   - Background segment merges; expected alongside heavy indexing.
3. `es:refresh` — 888 samples (6.1%), example `elasticsearch[e65bf5b3203a][refresh][T#1]`
   - Reopens Lucene readers so newly-indexed docs become searchable (default 1s).
4. `es:transport_worker` — 659 samples (4.5%), example `elasticsearch[e65bf5b3203a][transport_worker][T#2]`
   - Netty IO threads handling inter-node/client traffic.
5. `es:flush` — 218 samples (1.5%), example `elasticsearch[e65bf5b3203a][flush][T#1]`
   - Index-buffer + translog flush to disk.

## Native Execution

These samples represent time in JVM native execution (syscalls/JNI), which is mostly blocked-in-native wait time, not on-CPU work. Wait_frame_pct is 53.6% so it's a mixed picture. The dominant native frame `java.io.FileInputStream.readBytes` (42%) and `sun.nio.ch.EPoll.wait` (25.6%) are benign blocked-in-syscall behavior — `EPoll.wait` is the Netty/NIO event-loop idle frame, and `FileInputStream.readBytes` here comes from JDK process/file utilities, not Lucene's index reads (Lucene uses memory-mapped IO). `ProcessHandleImpl.waitForProcessExit0` (14%) and `LinuxWatchService.poll` (14%) are JVM background threads parked in OS calls — also benign. As always, the caller frame is more diagnostic than the native method itself.

### Top Native Methods
1. `java.io.FileInputStream.readBytes` — 2028 samples (42.0%, jdk) ← caller `java.io.FileInputStream.read` (100%)
   - Blocking file read at the syscall level — not a hotspot; correlate with the I/O Activity section if anything looks suspicious.
2. `sun.nio.ch.EPoll.wait` — 1237 samples (25.6%, jdk) ← caller `sun.nio.ch.EPollSelectorImpl.doSelect` (100%)
   - Blocked in syscall waiting — benign Netty/NIO event-loop idle behavior, not a hotspot.
3. `java.lang.ProcessHandleImpl.waitForProcessExit0` — 676 samples (14.0%, jdk) ← `ProcessHandleImpl$1.run`
4. `sun.nio.fs.LinuxWatchService.poll` — 675 samples (14.0%, jdk) ← `LinuxWatchService$Poller.run`
5. `sun.nio.ch.UnixFileDispatcherImpl.write0` — 107 samples (2.2%, jdk) ← `UnixFileDispatcherImpl.write`

## Allocation Hotspots

Estimated allocation rate is **~744.8 MB/s** (sustained over 120 s ≈ 89.8 GB total), which is high but matches the write-heavy workload — every bulk request constructs Jackson parsers, per-doc HashMaps, IndexRequest/IndexResponse, and Lucene term buffers, all short-lived. By bytes: framework 42.5% (Lucene + Jackson), user_code 34.6% (Elasticsearch), JDK 22.9%. Dominant class is `byte[]` at 25.5% — overwhelmingly from `BufferedChecksum.<init>` (10.5%) on Lucene segment writes, Jackson parsing, and `StringUTF16.compress`.

### Top Allocators
1. `org.apache.lucene.store.BufferedChecksum.<init>:38` — 9419.2 MB (10.5%, framework) allocating mostly `byte[]`
   - Per-segment checksum buffers created during the heavy write/merge activity. Lucene-internal; tracks indexing throughput.
2. `com.fasterxml.jackson.core.json.ByteSourceJsonBootstrapper.constructParser:265` — 3777.4 MB (4.2%, framework) allocating `UTF8StreamJsonParser`
   - A fresh Jackson parser per incoming JSON document — expected on the bulk-ingest path; aggregate cost is driven by document rate, not by a bug.
3. `org.elasticsearch.action.bulk.BulkPrimaryExecutionContext.markOperationAsExecuted:273` — 3515.5 MB (3.9%, user_code) allocating `IndexResponse`
4. `org.elasticsearch.index.codec.postings.PForUtil.encode:92` — 3480.9 MB (3.9%, user_code) allocating `byte[]`
5. `java.lang.StringUTF16.compress:217` — 3199.1 MB (3.6%, jdk) allocating `byte[]`

## Concurrency & Locks

Real monitor contention exists but is modest: 55 `JavaMonitorEnter` events totalling 2.4 s of wait time across the 120 s recording (~2% of wall time, spread across multiple threads). The hottest monitor is on `IndexWriter.getReader` (10 events, 1141 ms total, max 265 ms) — this is the refresh path serializing against ongoing indexing, a known Lucene synchronization point. Thread parking totals 3327 s but 92.1% is `pool_idle_wait` (idle worker threads parking on pool queues, benign) and 7.9% is `condition_wait` — only 0.1% (1.7 s) is `lock_acquire_wait`. No connection-pool pressure. `Object.wait0` accumulates 123 s across 47 events on background threads — also benign idle waits.

### Contended Monitors
1. `java.lang.Object` — 10 events, 1141 ms total (114.1 ms avg, max 265.3 ms) at `org.apache.lucene.index.IndexWriter.getReader:578`
2. `org.elasticsearch.index.seqno.LocalCheckpointTracker` — 29 events, 787.6 ms total (27.2 ms avg, max 52 ms) at `LocalCheckpointTracker.markSeqNoAsProcessed:100`
3. `org.apache.lucene.index.IndexWriter` — 7 events, 309.1 ms total (44.2 ms avg, max 74.8 ms) at `IndexWriter.deleteNewFiles:5912`
4. `org.apache.lucene.index.DocumentsWriterFlushControl` — 3 events, 60.2 ms total (20.1 ms avg, max 34 ms) at `DocumentsWriterFlushControl.numQueuedFlushes:721`
5. `org.elasticsearch.index.translog.TranslogWriter` — 3 events, 49.8 ms total (16.6 ms avg, max 24.7 ms) at `TranslogWriter.add:238`

### Notable Park Sites
1. `java.util.concurrent.locks.LockSupport.park:221` — 58 events, 1710 ms parked (lock_acquire_wait)
   Caller: `java.util.concurrent.locks.AbstractQueuedSynchronizer.acquire:754`
   - Small absolute amount of real lock-acquire wait — consistent with the IndexWriter/LocalCheckpointTracker contention above, not a separate problem.

## Exception Activity

No exception events captured in this recording (0 throws over 120.7 s).

## I/O Activity

Total slow-I/O blocking time is 10510 ms (8.8% of recording), dominated by file I/O (9507 ms across 267 events) over socket I/O (1003 ms across 30 events). The slow file writes are spread across many Lucene segment files under `/usr/share/elasticsearch/data/indices/ZzCYFZPGTAeLkhfZI-67lA/0/index/` (e.g. `.fdt` stored-fields, `.cfs` compound segments, translog `.tlog`) — no single file dominates, and individual operations are 25–84 ms. Socket writes spread across many client connections at `172.18.0.3:*` ports — that's the bulk-ingest client returning responses. Caveat: JFR only records I/O exceeding ~10 ms, so this is the slow-tail picture, not total I/O volume; given the write-heavy CPU profile, real throughput is much higher (via mmap and fast writes that didn't cross the threshold).

### Top I/O Targets
1. `/usr/share/elasticsearch/data/.../index/_4z.fdt` — 222.9 ms across 9 ops (0.1 MB, max 41.8 ms) [file]
   - Lucene stored-fields file write during indexing/merge — expected I/O pattern for the write-heavy workload.
2. `172.18.0.3:35284` — 298.1 ms across 9 ops (1.5 MB, max 41.8 ms) [socket]
   - Bulk-client connection; spread across many client ports (no single endpoint dominant), so this is normal client traffic, not a single bottleneck.
3. `/usr/share/elasticsearch/data/.../index/_25.cfs` — 197 ms across 5 ops (max 48.8 ms) [file]
4. `172.18.0.3:35314` — 202.9 ms across 5 ops (0.8 MB, max 47.9 ms) [socket]
5. `/usr/share/elasticsearch/data/.../index/_25.fdt` — 191.4 ms across 6 ops (max 52.1 ms) [file]

## Findings
- **🟡 G1 young-GC tail pauses exceed 100 ms**: Two G1 young Evacuation Pauses crossed 100 ms within 120 s, with p99 = 120.25 ms and max = 120.25 ms. **Evidence**: `jfr_gc_stats.anomalies.long_pauses_over_100ms = 2`, `p99_pause_ms = 120.25`, `max_pause_ms = 120.25`, 68 GCs/120 s (33.8/min). **Why it matters**: Elasticsearch is latency-sensitive — a 120 ms STW pause directly becomes an indexing/search tail-latency spike for any in-flight request landing on this node.
- **🟡 Very high allocation churn on the write path**: ~744.8 MB/s sustained allocation rate, dominated by transient `byte[]` and Jackson parser objects per bulk document. **Evidence**: `jfr_allocation.estimated_allocation_rate.mb_per_second = 744.8`, top sites `BufferedChecksum.<init>` (9.4 GB), Jackson `ByteSourceJsonBootstrapper.constructParser` (3.8 GB), `IndexResponse` (3.5 GB), `BulkRequestParser.parse → IndexRequest` (1.2 GB). **Why it matters**: This is the direct driver of GC pressure and the tail pauses above; per-document object construction is the largest lever to reduce GC overhead and tighten p99 latency.
- **🟢 Mild IndexWriter / refresh-path contention**: Real monitor contention exists at `IndexWriter.getReader` (1141 ms across 10 events, max 265 ms). **Evidence**: `jfr_lock_contention.monitor_contention.total_events = 55`, top monitor `java.lang.Object` at `IndexWriter.getReader:578`. **Why it matters**: Refresh contending with ongoing indexing can add tens-to-hundreds of ms to individual operations; a known Lucene serialization point, worth being aware of if the 1 s refresh interval is producing visible jitter.
- **🔵 Workload characterization — write_heavy, no read traffic**: `es:write` is 75.1% of CPU, `es:lucene_merge` 12.8%, `es:refresh` 6.1%; `es:search`/`es:search_worker` do not appear. **Evidence**: `jfr_thread_pools.signals.search_vs_write_balance = write_heavy`, `dominant_pool_pct = 75.1`. **Why it matters**: All tuning advice below should be evaluated against an indexing workload; this profile is not representative of search/read latency on the same node.
- **🔵 Container fit tight but safe**: 2460 MB committed of 4096 MB limit (39.9% headroom), heap is 83.3% of committed. **Evidence**: `jfr_memory.container_fit.verdict = tight`, dominant category Java Heap. **Why it matters**: Headroom is adequate today; remember Lucene mmap (off-heap page cache) consumes additional RSS not captured here, so cgroup RSS will track higher than 2460 MB — keep the 2 GB heap (≤50% of 4 GB limit).

## Recommendations
1. **Address GC tail pauses (G1 young-GC tail pauses exceed 100 ms)**: Set an explicit pause target — add `-XX:MaxGCPauseMillis=75` (current target is unset). Given the dynamic GC threads (`parallel_gc_threads=2` from a 2-CPU container) and the 745 MB/s allocation rate, eviction work per pause is high. If raising the CPU limit is an option, doing so will give G1 more parallel GC threads and shrink pauses; alternatively, evaluate ZGC (`-XX:+UseZGC`) for sub-10 ms pauses on this JDK 22 build if p99 latency is a priority.
2. **Reduce allocation churn on the bulk path (very high allocation churn)**: Review the Jackson parser construction at `BulkRequestParser.parse` — a parser per document/request is normal but pooling `ObjectMapper`/checking for already-pooled buffers can help. The `BufferedChecksum.<init>` byte[] allocation is Lucene-internal and not directly tunable, but reducing the indexing refresh frequency (`index.refresh_interval`) or batching larger bulks reduces the per-segment overhead amortized over more documents. Tracking the allocation rate after such changes is the right validation signal.
3. **Monitor IndexWriter contention (mild IndexWriter / refresh-path contention)**: If 1 s refresh is not a requirement, increase `index.refresh_interval` (e.g. to `5s` or `30s` for log-style ingest indices) — this directly reduces the `IndexWriter.getReader` contention and improves indexing throughput. No code change required.

## Analysis Limitations
This build analyzes CPU samples, GC behavior, object allocation, total memory footprint (with NMT for per-category native breakdown), lock contention / thread parking, exception throws (per-class breakdown), file/socket I/O wait, JVM native-method execution (blocked-in-syscall / JNI), and per-thread-pool CPU attribution (which subsystem / Elasticsearch pool is on-CPU). The following are NOT yet covered and would change the picture if data is available:
- Class loading and JIT compilation overhead
- Note: I/O analysis covers only operations exceeding ~10ms; high-frequency fast I/O is aggregated in CPU/allocation profiles instead
