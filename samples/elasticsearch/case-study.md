# Case study — jfrdoc against Elasticsearch

> **The premise.** Point jfrdoc at the same Elasticsearch node under two different
> workloads — a write-heavy bulk-indexing run and a search-heavy query run — with
> everything else held constant (heap, CPU/memory limits, JFR settings). Show that
> `jfr_thread_pools` attributes on-CPU time to the *right* Elasticsearch pool in each
> case. This is the signal no generic JVM profiler surfaces.

> ⚠️ **Placeholder numbers.** The tables below use the illustrative values from the
> committed `*.json` placeholders, included so the intended story is legible before you
> record. Replace them with real numbers after running the two `docker compose` commands
> in [`README.md`](README.md).

This page walks through:

1. **Why thread pools** — what ES thread names encode and why it matters
2. **Write-heavy** — what jfrdoc says about a bulk-indexing node
3. **Search-heavy** — the same node under query load
4. **The diff** — how the `jfr_thread_pools` distribution flips
5. **Reproduce** — the two `docker compose` commands

---

## 1. Why thread pools

Elasticsearch names every worker thread by the pool that owns it:
`elasticsearch[<node>][<pool>][T#<n>]` — `search`, `write`, `get`, `refresh`, `flush`,
`management`, `transport_worker`, and the nested `… Lucene Merge Thread #N` for background
segment merges. Because every JFR `jdk.ExecutionSample` carries the executing thread,
`jfr_thread_pools` can answer a question the method-level CPU profile cannot at a glance:
**which subsystem is burning CPU — search, indexing, or merges?**

The generic "user_code 30–60%" expectation jfrdoc applies to Spring Boot / Quarkus apps is
meaningless here: `org.elasticsearch.*` *is* the application (user_code) and
`org.apache.lucene.*` is its engine (framework), so both legitimately dominate. The thread-pool
view is the right lens instead.

---

## 2. Write-heavy — sustained bulk indexing

Full report: [`before/report.md`](before/report.md). Raw tool JSON:
[`before/summary.json`](before/summary.json), [`before/thread-pools.json`](before/thread-pools.json).

The bulk-indexing loadgen ([`before/docker-compose.yml`](before/docker-compose.yml)) hammers the
`_bulk` API in 500-doc batches for ~150 s against an index with a 1 s refresh interval. What
jfrdoc's `jfr_thread_pools` reports:

| Pool | Share | Meaning |
|-|-|-|
| `es:write` | **34.0%** | Bulk/index execution — the ingest path |
| `es:lucene_merge` | **24.0%** | Background segment merges keeping up with ingest |
| `es:refresh` | 14.0% | Reopening readers (1 s refresh) so new docs are searchable |
| `es:flush` | 8.0% | Translog/buffer flush to disk |
| `es:transport_worker` | 8.0% | Netty IO for the bulk traffic |
| `es:search` | 2.0% | Negligible — almost no querying |

Signals: `search_vs_write_balance=write_heavy`, `dominant_pool=es:write`,
`merge_pressure_high=true`.

The key interpretation, encoded in the ES guidance: **heavy `es:lucene_merge` CPU here is normal**,
because `es:write` is itself the dominant pool. Merges consolidating segments *while* you index
hard is the system working as designed — `merge_pressure_high` is only a concern when merges
dominate while the write pool is light.

---

## 3. Search-heavy — queries + aggregations

Full report: [`after/report.md`](after/report.md). Raw tool JSON:
[`after/summary.json`](after/summary.json), [`after/thread-pools.json`](after/thread-pools.json).

The search loadgen ([`after/docker-compose.yml`](after/docker-compose.yml)) seeds a fixed corpus
*once* (before the JFR window opens), then fires `bool` queries with a `terms`+`avg` aggregation in
a tight loop for ~150 s. What `jfr_thread_pools` reports:

| Pool | Share | Meaning |
|-|-|-|
| `es:search` | **60.0%** | Query/fetch + aggregation execution — the read path |
| `es:transport_worker` | 12.0% | Netty IO carrying the query traffic |
| `es:management` | 5.0% | Housekeeping |
| `gc` / `compiler` | 6.0% | JVM runtime |
| `es:write` / `es:lucene_merge` | ≤1.0% | Near-idle — nothing being indexed |

Signals: `search_vs_write_balance=read_heavy`, `dominant_pool=es:search`,
`merge_pressure_high=false`.

---

## 4. The diff — the distribution flips

Same node, same heap, same limits, same JFR window — only the workload changed. The headline is
that `jfr_thread_pools` cleanly separates the two:

| Signal | Write-heavy (before) | Search-heavy (after) |
|-|-|-|
| `dominant_pool` | `es:write` (34%) | `es:search` (60%) |
| `es:search` share | 2.0% | **60.0%** |
| `es:write` share | **34.0%** | 1.0% |
| `es:lucene_merge` share | **24.0%** | 0.5% |
| `search_vs_write_balance` | `write_heavy` | `read_heavy` |
| `merge_pressure_high` | true (benign — heavy write too) | false |

A method-level CPU profile would show Lucene and Elasticsearch internals dominating in *both*
runs; the thread-pool attribution is what makes the workload's character obvious and tells you
where to tune — ingest knobs (bulk size, refresh interval, shard count) for the write-heavy node,
query/aggregation shape and caching for the search-heavy one.

---

## 5. Reproduce

```bash
# Host prereqs (once): see README.md — vm.max_map_count and a writable JFR dir.

# Write-heavy:
docker compose -f samples/elasticsearch/before/docker-compose.yml up --build \
    --abort-on-container-exit --exit-code-from loadgen
docker compose -f samples/elasticsearch/before/docker-compose.yml down
# → samples/elasticsearch/before/elasticsearch.jfr

# Search-heavy:
docker compose -f samples/elasticsearch/after/docker-compose.yml up --build \
    --abort-on-container-exit --exit-code-from loadgen
docker compose -f samples/elasticsearch/after/docker-compose.yml down
# → samples/elasticsearch/after/elasticsearch.jfr

# Analyze either recording (Java 25 + Anthropic key):
./jfrdoc analyze samples/elasticsearch/before/elasticsearch.jfr \
    --framework elasticsearch --container-cpu 2 --container-memory 4Gi \
    > samples/elasticsearch/before/report.md
```
