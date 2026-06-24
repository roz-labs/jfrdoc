# Case study — jfrdoc against Elasticsearch

> **The premise.** Point jfrdoc at the same Elasticsearch node under two different
> workloads — a write-heavy bulk-indexing run and a search-heavy query run — with
> everything else held constant (heap, CPU/memory limits, JFR settings). Show that
> `jfr_thread_pools` attributes on-CPU time to the *right* Elasticsearch pool in each
> case. This is the signal no generic JVM profiler surfaces.

> **Real recordings.** The numbers below are from actual JFR recordings (Elasticsearch 8.15.3,
> bundled JDK 22, `settings=profile`, 2 CPU / 4 GiB container) produced by the two `docker compose`
> harnesses in [`README.md`](README.md). Re-run them to reproduce; the raw tool JSON is committed
> alongside each `report.md`.

This page walks through:

1. **Why thread pools** — what ES thread names encode and why it matters
2. **Write-heavy** — what jfrdoc says about a bulk-indexing node
3. **Search-heavy** — the same node under query load
4. **The diff** — how the `jfr_thread_pools` distribution flips
5. **Reproduce** — the two `docker compose` commands

---

## 1. Why thread pools

Elasticsearch names every worker thread by the pool that owns it:
`elasticsearch[<node>][<pool>][T#<n>]` — `write`, `search`, `search_worker`, `refresh`, `flush`,
`management`, `transport_worker`, and the nested `… Lucene Merge Thread #N` for background segment
merges. Because every JFR `jdk.ExecutionSample` carries the executing thread, `jfr_thread_pools` can
answer a question the method-level CPU profile cannot at a glance: **which subsystem is burning
CPU — search, indexing, or merges?**

The generic "user_code 30–60%" expectation jfrdoc applies to Spring Boot / Quarkus apps is
meaningless here: `org.elasticsearch.*` *is* the application (user_code) and `org.apache.lucene.*`
is its engine (framework), so both legitimately dominate. The thread-pool view is the right lens
instead.

> **One method note.** `jfr_thread_pools` attributes only on-CPU **Java** samples
> (`jdk.ExecutionSample`). A workload has to actually keep the work pools *on CPU* for them to show
> up — which is exactly why the load generators here use persistent HTTP keep-alive connections and
> real concurrency rather than a serial `curl` loop (which leaves the node parked / in native epoll,
> attributing almost nothing). See [`loadgen.py`](loadgen.py).

---

## 2. Write-heavy — sustained bulk indexing

Full report: [`before/report.md`](before/report.md). Raw tool JSON:
[`before/summary.json`](before/summary.json), [`before/thread-pools.json`](before/thread-pools.json).

The bulk-indexing loadgen (`loadgen.py MODE=write`, 8 concurrent keep-alive streams) indexed
**11.5M analyzed documents** into a 1-shard index with a 1 s refresh interval over the recording
window. What jfrdoc's `jfr_thread_pools` reports (14,586 on-CPU samples, 0 unattributed):

| Pool | Share | Meaning |
|-|-|-|
| `es:write` | **75.1%** | Bulk/index execution — the ingest path |
| `es:lucene_merge` | **12.8%** | Background segment merges keeping up with ingest |
| `es:refresh` | 6.1% | Reopening readers (1 s refresh) so new docs are searchable |
| `es:transport_worker` | 4.5% | Netty IO for the bulk traffic |
| `es:flush` | 1.5% | Translog/buffer flush to disk |
| `es:search` / `es:search_worker` | 0% | Nothing being queried |

Signals: `search_vs_write_balance=write_heavy`, `dominant_pool=es:write` (75.1%),
`merge_pressure_high=false`.

The key interpretation, encoded in the ES guidance: **`es:lucene_merge` CPU here is normal**,
because `es:write` is itself the dominant pool. Merges consolidating segments *while* you index hard
is the system working as designed. Note `merge_pressure_high` is **false**: at 12.8% the merge pool
is substantial (the second-largest) but below the tool's 15%-of-all-samples threshold — and the
flag is only a concern when merges dominate *while the write pool is light*, which is the opposite
of what we see here.

---

## 3. Search-heavy — queries + aggregations

Full report: [`after/report.md`](after/report.md). Raw tool JSON:
[`after/summary.json`](after/summary.json), [`after/thread-pools.json`](after/thread-pools.json).

The search loadgen (`loadgen.py MODE=search`) seeds a fixed 200k-doc corpus *once* (before the JFR
window opens), then fires a heavy `bool` query with `terms`+`avg`+`percentiles`+`cardinality`
aggregations from 10 concurrent keep-alive connections — **7,001 queries** over the window. What
`jfr_thread_pools` reports (18,309 on-CPU samples, 0 unattributed):

| Pool | Share | Meaning |
|-|-|-|
| `es:search_worker` | **96.0%** | Parallel per-segment query/aggregation execution — the read path |
| `es:search` | 3.5% | Search coordination (the pool that fans work out to search_worker) |
| `es:transport_worker` | 0.5% | Netty IO carrying the query traffic |
| `es:write` / `es:lucene_merge` | 0% | Index is static — nothing indexed during the window |

Signals: `search_vs_write_balance=read_heavy`, `dominant_pool=es:search_worker` (96.0%),
`merge_pressure_high=false`.

The headline pool is `es:search_worker`, not `es:search` — and that is correct, not a quirk: in
ES 8.x a single search is fanned out **across segments** onto the `search_worker` pool, so for an
aggregation-heavy query that is where essentially all the read-path CPU lands while the `search`
pool merely coordinates. jfrdoc counts the two together as the read path, which is why
`search_vs_write_balance` reads `read_heavy` even though the coordinator pool alone is only 3.5%.

---

## 4. The diff — the distribution flips

Same node, same heap, same limits, same JFR settings — only the workload (`MODE=write` vs
`MODE=search`) changed. The headline is that `jfr_thread_pools` cleanly separates the two:

| Signal | Write-heavy (before) | Search-heavy (after) |
|-|-|-|
| `dominant_pool` | `es:write` (75.1%) | `es:search_worker` (96.0%) |
| read path (`es:search` + `es:search_worker`) | 0% | **99.5%** |
| `es:write` share | **75.1%** | 0% |
| `es:lucene_merge` share | **12.8%** | 0% |
| `es:transport_worker` share | 4.5% | 0.5% |
| `search_vs_write_balance` | `write_heavy` | `read_heavy` |
| `merge_pressure_high` | false (12.8%, benign) | false |

A method-level CPU profile would show Lucene and Elasticsearch internals dominating in *both*
runs; the thread-pool attribution is what makes the workload's character obvious and tells you
where to tune — ingest knobs (bulk size, refresh interval, shard count) for the write-heavy node,
query/aggregation shape and caching for the search-heavy one. (Note how low `es:transport_worker`
stays in both: with keep-alive connections the IO layer is a rounding error, so the work pools
show through cleanly.)

---

## 5. Reproduce

```bash
# Host prereqs (once): see README.md — vm.max_map_count (Docker Desktop already sets it) and a
# writable JFR dir.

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
