<!-- PLACEHOLDER REPORT — not from a real jfrdoc run.
     Regenerate with:
       ./jfrdoc analyze samples/elasticsearch/after/elasticsearch.jfr \
           --framework elasticsearch --container-cpu 2 --container-memory 4Gi \
           > samples/elasticsearch/after/report.md
     The prose below sketches the SEARCH-HEAVY profile this scenario is designed to
     produce. Replace it wholesale with the real report. -->

# jfrdoc Analysis Report

## Executive Summary
This Elasticsearch node is under a search-heavy (query + aggregation) workload: on-CPU time is dominated by the `es:search` pool (60%) and `search_vs_write_balance` is `read_heavy`. The write/merge pools are near-idle, confirming the read path — not ingest — is the bottleneck to tune.

## Recording Context
- **File**: samples/elasticsearch/after/elasticsearch.jfr
- **Duration**: 120 s
- **JVM**: OpenJDK 64-Bit Server VM (bundled with Elasticsearch 8.x)
- **Framework**: elasticsearch
- **Container limits**: memory=4Gi cpu=2
- **Total events captured**: ~480,000

## CPU Profile
<!-- PLACEHOLDER: fill from top-methods.json. Expect org.apache.lucene.* (framework) query
     execution and org.elasticsearch.* (user_code) search/aggregation code to dominate; this is
     normal for a search-bound node. -->

## Thread Pool Activity
On-CPU samples are dominated by the read path: `es:search` (60%) is the top pool by a wide margin, with `es:transport_worker` (12%) handling the query traffic. `signals.search_vs_write_balance` is `read_heavy`, `es:write` and `es:lucene_merge` are near-idle (≤1%), and `signals.merge_pressure_high` is false. CPU spent in `es:search` reflects query/aggregation cost — the place to look for expensive queries or fielddata pressure.

### Thread Pools by CPU Share
1. `es:search` — 23,040 samples (60.0%), example thread `elasticsearch[es-node-1][search][T#5]`
   - Query and fetch execution — the read path. Dominant share confirms a search-bound node.
2. `es:transport_worker` — 4,608 samples (12.0%), example thread `elasticsearch[transport_worker][T#2]`
   - Netty IO threads carrying the query traffic — high here often tracks query volume/serialization.
3. `es:management` — 1,920 samples (5.0%)
4. `gc` — 1,536 samples (4.0%)
5. `compiler` — 768 samples (2.0%)
6. `es:write` — 384 samples (1.0%)
7. `es:lucene_merge` — 192 samples (0.5%)

## Findings
- 🔵 **Search-heavy workload**: query/aggregation execution (`es:search` 60%) dominates on-CPU time. **Evidence**: `search_vs_write_balance=read_heavy`, `es:write`/`es:lucene_merge` ≤1%. **Why it matters**: tuning effort belongs on the read path (query shape, aggregation cost, fielddata/query-cache), not on ingest or merges.

## Recommendations
1. Profile the dominant queries (the `es:search` hotspots in `top-methods.json`); look for unbounded aggregations, high-cardinality `terms` aggs, or fielddata on text fields. Consider `doc_values`/keyword mappings and the query cache before adding CPU.

## Analysis Limitations
<!-- PLACEHOLDER: the real report's standard limitations block goes here. -->
