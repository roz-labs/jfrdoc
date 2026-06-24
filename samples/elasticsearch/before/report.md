<!-- PLACEHOLDER REPORT — not from a real jfrdoc run.
     Regenerate with:
       ./jfrdoc analyze samples/elasticsearch/before/elasticsearch.jfr \
           --framework elasticsearch --container-cpu 2 --container-memory 4Gi \
           > samples/elasticsearch/before/report.md
     The prose below sketches the WRITE-HEAVY profile this scenario is designed to
     produce, so a reader can see the intended shape before recording. Replace it
     wholesale with the real report. -->

# jfrdoc Analysis Report

## Executive Summary
This Elasticsearch node is under a write-heavy (bulk indexing) workload: on-CPU time is dominated by the `es:write` indexing pool with substantial `es:lucene_merge` activity, and `search_vs_write_balance` is `write_heavy`. The merge CPU is expected given the indexing rate — it is the system working as designed, not a leak.

## Recording Context
- **File**: samples/elasticsearch/before/elasticsearch.jfr
- **Duration**: 120 s
- **JVM**: OpenJDK 64-Bit Server VM (bundled with Elasticsearch 8.x)
- **Framework**: elasticsearch
- **Container limits**: memory=4Gi cpu=2
- **Total events captured**: ~520,000

## CPU Profile
<!-- PLACEHOLDER: fill from top-methods.json. For Elasticsearch, do NOT apply the generic
     30–60% user_code expectation — org.elasticsearch.* is user_code and org.apache.lucene.* is
     framework, and both legitimately dominate. Read the thread-pool view below instead. -->

## Thread Pool Activity
On-CPU samples are dominated by indexing: `es:write` (34%) is the top pool, with `es:lucene_merge` (24%), `es:refresh` (14%) and `es:flush` (8%) close behind — the classic write-path signature. `signals.search_vs_write_balance` is `write_heavy` and `es:search` is negligible (2%). `signals.merge_pressure_high` is true, but because `es:write` is itself the dominant pool (heavy merges *alongside* heavy writes), this is normal segment consolidation under ingest load — NOT a finding.

### Thread Pools by CPU Share
1. `es:write` — 14,025 samples (34.0%), example thread `elasticsearch[es-node-1][write][T#3]`
   - Bulk/index/delete/update execution — the ingest path. This is where a write-heavy node should spend its CPU.
2. `es:lucene_merge` — 9,900 samples (24.0%), example thread `elasticsearch[es-node-1][[logs][0]: Lucene Merge Thread #8]`
   - Background segment merges keeping up with the indexing rate — expected, not a leak.
3. `es:refresh` — 5,775 samples (14.0%)
4. `es:flush` — 3,300 samples (8.0%)
5. `es:transport_worker` — 3,300 samples (8.0%)
6. `es:management` — 1,650 samples (4.0%)
7. `es:search` — 825 samples (2.0%)

## Findings
- 🔵 **Write-heavy workload, healthy merge behavior**: indexing (`es:write` 34%) and background merges (`es:lucene_merge` 24%) dominate on-CPU time. **Evidence**: `search_vs_write_balance=write_heavy`, `merge_pressure_high=true` with `es:write` as the dominant pool. **Why it matters**: confirms the node is ingest-bound; merge CPU is expected here and should not be mistaken for a regression.

## Recommendations
1. No code or configuration changes recommended for the merge CPU itself — it is normal under this ingest rate. If indexing throughput is the goal, consider larger bulk batches, a longer `refresh_interval`, or more shards before treating merges as a problem.

## Analysis Limitations
<!-- PLACEHOLDER: the real report's standard limitations block goes here. -->
