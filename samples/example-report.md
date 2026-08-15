<!-- Generated end-to-end by the jfrdoc plugin (PoC run, 2026-08-15):
     claude -p "analyze myapp-recording.jfr — it's from a plain Java batch app, no container limits"
     against samples/gen-sample.sh output. Committed verbatim as UX evidence. -->
# jfrdoc Analysis Report

## Executive Summary
This is a very short recording (6.6 s) with only 4 execution samples (0.6/s) — CPU Profile conclusions below carry low statistical confidence. The dominant signal is an extremely high, single-site-concentrated allocation rate: 581 MB/s, with 98.9% of allocated bytes (3.75 of 3.79 GB) coming from one method, `JfrLoad.main:12`, allocating `byte[]`. G1 is currently absorbing this without issue (14 GCs, 1.32% pause overhead, no full GCs or anomalies), but the allocation concentration is worth understanding before scaling data volume or run duration.

## Recording Context
- **File**: myapp-recording.jfr
- **Duration**: 6.6 s
- **JVM**: OpenJDK 64-Bit Server VM 21.0.10+7-Ubuntu-124.04 (linux-amd64)
- **OS**: Linux, amd64
- **Framework**: other (a `javac`-launched single-source-file program, `JfrLoad.java` — not Spring or Quarkus)
- **Container limits**: memory=not provided cpu=not provided
- **Total events captured**: 9,612

## Memory Footprint

Container-fit analysis was not possible — no memory limit was provided (this being a plain, non-containerized batch app, as noted). NMT was enabled and reports 981.3 MB total committed against 4.9 GB reserved, dominated by Java Heap (88% of committed). Heap is committed at 864 MB with a peak used of 524 MB (61.7% of committed). Metaspace and code cache are both small and well within their reservations; thread count (9 active, 8 daemon) is unremarkable.

### Memory Breakdown
- **Java Heap**: 864 MB committed (88%, 3416 MB reserved)
- **GC**: 58.8 MB committed (6%, 108.7 MB reserved)
- **Tracing**: 15.7 MB committed (1.6%, 15.7 MB reserved)
- **Shared class space**: 12.6 MB committed (1.3%, 16 MB reserved)
- **Metaspace**: 11.5 MB committed (1.2%, 64.1 MB reserved)
- **Code**: 10.4 MB committed (1.1%, 242.5 MB reserved)
- **Symbol**: 4.1 MB committed (0.4%, 4.1 MB reserved)
- **Class**: 1.8 MB committed (0.2%, 1024.3 MB reserved)

## Garbage Collection

The recording uses G1 (G1New/G1Old) with 4 parallel GC threads. 14 young collections occurred (all G1 Evacuation Pauses) at a rate of 126.9/min, driven by the short recording window and high allocation rate rather than heap pressure. Pause overhead was 1.32% of wall-clock time, with pauses averaging 6.22 ms and a p99/max of 19.38 ms.

No anomalies detected.

## CPU Profile

Only 4 execution samples were captured over the 6.6 s recording (0.6 samples/sec) — far too sparse to draw reliable conclusions about hot Java code paths. All 4 samples landed in JDK-internal code (100% `jdk` category, 0% user_code, 0% framework); no unattributed-sample data-quality issue was present (0%).

### Top Hotspots
1. `jdk.internal.jimage.ImageStringsReader.charsFromByteBufferLength:213` — 1 sample (25%, jdk) ← called from `jdk.internal.jimage.ImageStringsReader.stringFromByteBuffer`
   - Reading strings out of the JDK's runtime module image (jimage) — consistent with class/module lookup during `javac` launch.
2. `java.lang.invoke.DirectMethodHandle.allocateInstance:501` — 1 sample (25%, jdk) ← called from `java.lang.invoke.DirectMethodHandle$Holder.newInvokeSpecial`
   - Object construction via `invokedynamic`/MethodHandle linkage, typical of lambdas, records, or indified string concatenation.
3. `java.util.HashMap.removeNode:822` — 1 sample (25%, jdk) ← called from `java.util.HashMap.remove`

## Native Execution

No native-method samples captured in this recording.

## Allocation Hotspots

Allocation is running at an estimated 581.1 MB/s (3.79 GB total over 6.5 s). `byte[]` dominates by a wide margin at 99.1% of allocated bytes. Nearly all of it (98.9% of bytes) traces to a single site, `JfrLoad.main:12` (user_code), which alone accounts for 3749 of 3792 MB attributed. Data quality is clean — only 0.1% of samples (0% of bytes) were unattributed.

### Top Allocators
1. `JfrLoad.main:12` — 3749 MB (98.9%, user_code) allocating mostly `byte[]`
   - A single call site accounts for essentially all allocation in the recording — check whether these buffers are reused/pooled or freshly allocated per iteration of the batch workload.
2. `java.util.concurrent.ConcurrentHashMap.initTable:2301` — 20.8 MB (0.5%, jdk) allocating mostly `ConcurrentHashMap$Node[]`
   - One-time table initialization, not a recurring allocation pattern.
3. `java.util.Arrays.copyOfRangeByte:3863` — 3.3 MB (0.1%, jdk) allocating mostly `byte[]`
4. `java.util.Arrays.copyOf:3541` — 1.5 MB (0%, jdk) allocating mostly `byte[]`
5. `jdk.internal.jimage.ImageStringsReader.stringFromByteBuffer:266` — 1.1 MB (0%, jdk) allocating mostly `byte[]`

## Concurrency & Locks

One `JavaMonitorEnter` event was recorded, 14.6 ms of wait time, on `jdk.jfr.internal.PlatformRecorder.periodicTask:514` — this is the JFR recorder's own internal periodic task, not application-level contention, and negligible at this magnitude. No thread-parking (`ThreadPark`) events were captured at all in this recording, so there is no park-time data to evaluate for pool pressure or lock-acquire waits.

### Contended Monitors
1. `jdk.jfr.internal.PlatformRecorder` — 1 events, 14.6 ms total (14.6 ms avg, max 14.6 ms) at `jdk.jfr.internal.PlatformRecorder.periodicTask:514`

### Notable Park Sites
No thread-parking events were captured in this recording.

## Exception Activity

23 `NoSuchMethodError` events were thrown during the recording (48.5/s within the window they occurred in), all from a single class (100% dominant) at a single site: `java.lang.invoke.MethodHandleNatives.resolve`, called from `java.lang.invoke.MemberName$Factory.resolve:962`. This is JDK-internal method-handle/`invokedynamic` linkage machinery (category `jdk`), not application code, and no control-flow-smell pattern was detected.

### Top Exception Classes
1. `java.lang.NoSuchMethodError` — 23 events (100%, 48.5/s), thrown mostly from `java.lang.invoke.MethodHandleNatives.resolve` (jdk)
   Sample: "'int java.lang.invoke.DirectMethodHandle$Holder.invokeVirtual(java.lang.Object, java.lang.Object, java.lang.Object)'"
   - `NoSuchMethodError` is an `Error` subclass thrown repeatedly from JVM method-handle resolution internals — while it looks like internal bootstrap/linkage activity rather than an application bug, `Error`-class throws warrant confirmation that no functional linkage failure is occurring.

### Top Throwing Sites
Throwing sites correlate 1:1 with the top classes above.

## I/O Activity

No I/O events captured in this recording.

## Findings
- **🟡 Allocation concentrated in one hot path**: 98.9% of allocated bytes (3749 of 3792 MB, 581.1 MB/s aggregate rate) come from a single call site, `JfrLoad.main:12`, allocating `byte[]`. **Evidence**: `jfr_allocation` top_allocation_sites rank 1 — 1236 samples, 3749 MB, 98.9% of bytes. **Why it matters**: GC is currently absorbing this cheaply (1.32% pause overhead) only because the recording window is short; sustained at this rate over a longer or larger batch run, allocation pressure and GC frequency will scale directly with it.
- **🟡 Repeated `NoSuchMethodError` from JVM method-handle resolution**: 23 `Error`-class throws, 100% concentrated in `java.lang.invoke.MethodHandleNatives.resolve`. **Evidence**: `jfr_exceptions` — total_errors_thrown=23, dominant_class_pct=100, sample_message references `DirectMethodHandle$Holder.invokeVirtual`. **Why it matters**: `NoSuchMethodError` is an `Error` subclass; while it appears to be internal `invokedynamic`/method-handle bootstrap activity rather than an application-level failure, repeated occurrences are worth confirming don't correlate with a classpath or bytecode-version mismatch.
- **🔵 Low execution-sample density**: only 4 execution samples (0.6/s) were captured over the 6.6 s recording. **Evidence**: `jfr_summary.derived.executionSamplesPerSecond` = 0.6; `jfr_top_methods.execution_samples.total` = 4. **Why it matters**: CPU Profile conclusions in this report have low statistical confidence and should not be treated as representative of steady-state on-CPU behavior.

## Recommendations
1. For **Allocation concentrated in one hot path**: review `JfrLoad.main:12` for buffer reuse/pooling opportunities (e.g., a reusable `byte[]`/`ByteBuffer` instead of fresh allocation per iteration), and confirm the 581 MB/s rate matches the expected data volume for this batch job.
2. For **Repeated `NoSuchMethodError` from JVM method-handle resolution**: capture a fuller recording (this one is only 6.6 s) or reproduce with `-verbose:class` to confirm this is expected JDK-internal bootstrap behavior rather than a symptom of a classpath/library version mismatch at the linkage site.
3. For **Low execution-sample density**: if CPU hotspot analysis is a goal, re-record with a longer duration or a shorter sampling interval to get a statistically meaningful sample count.

## Analysis Limitations
This build analyzes CPU samples, GC behavior, object allocation, total memory footprint (with NMT for per-category native breakdown), lock contention / thread parking, exception throws (per-class breakdown), file/socket I/O wait, and JVM native-method execution (blocked-in-syscall / JNI). The following are NOT yet covered and would change the picture if data is available:
- Class loading and JIT compilation overhead
- Note: I/O analysis covers only operations exceeding ~10ms; high-frequency fast I/O is aggregated in CPU/allocation profiles instead

Container limits were not provided; container-fit analysis is not possible. Share the container's memory and CPU limits for a fuller assessment (though as noted, this app is stated to run without container limits).