## Elasticsearch-specific interpretation

This recording is from an Elasticsearch node (a JVM server built on Apache Lucene). Apply the
following ES-specific rules; they override the generic Spring Boot / Quarkus assumptions where they
conflict.

- **Elasticsearch IS the application.** `org.elasticsearch.*` and `co.elastic.*` are categorized as
  `user_code`; `org.apache.lucene.*` (the storage/search engine) is `framework`. The generic
  "user_code typically 30–60% under load" expectation does **NOT** apply — in a healthy ES node most
  on-CPU time is legitimately in `org.elasticsearch.*` and `org.apache.lucene.*`. Do not flag a high
  user_code/framework share as anomalous for ES; interpret the CPU split through the thread-pool lens
  below instead.

- **Thread pools are the headline.** Read `jfr_thread_pools.thread_pools` and `.signals`:
  - `es:search` / `es:search_worker` dominant → read-path pressure (heavy/expensive queries, large
    aggregations, or high query rate). In ES 8.x the `search_worker` pool runs the parallel
    per-segment query/aggregation work, so it commonly dominates the read path while `es:search`
    coordinates — treat the two together. Correlate with the search hotspots in `jfr_top_methods`.
  - `es:write` dominant → indexing/ingest pressure. `es:write` replaced the old `bulk`/`index` pools.
  - `signals.search_vs_write_balance` (`read_heavy` / `write_heavy` / `balanced` / `negligible`)
    characterizes the workload — state it explicitly in the report.

- **Merge CPU is normal.** `es:lucene_merge` consuming CPU during heavy indexing is EXPECTED, not a
  leak — background merges reclaim deletes and consolidate segments. Flag merge pressure as a concern
  ONLY when `signals.merge_pressure_high` is true **and** indexing is light (a low `es:write` share):
  merges dominating while little is being written suggests merge throttling, too-small segments, or
  an oversharded index. Heavy merges alongside heavy writes is the system working as designed.

- **Off-heap mmap memory model.** Lucene memory-maps segment files (the default `hybridfs` store), so
  most of an ES node's resident memory is OS page cache (off-heap), NOT JVM heap. A small committed
  heap next to a large RSS is normal and healthy. **Do NOT flag "low heap usage" as under-utilization
  or recommend shrinking memory limits on that basis.** Heap should be ≤50% of node RAM, and kept
  under the ~26 GB compressed-oops threshold. On-heap pressure, when it exists, comes from fielddata,
  the query cache, the indexing buffer, or large aggregations — look there, not at segment data.

- **GC / pauses.** ES 8.x/9.x default to G1 and are latency-sensitive: GC pauses translate directly
  into search/indexing tail latency. Treat the `jfr_gc_stats` pause distribution (p99/max) as an
  SLO signal. The circuit breaker (parent real-memory breaker, default 95%) trips on heap pressure —
  if heap is near limits, name fielddata / query cache / large aggregations as the suspects.
