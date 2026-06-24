Elasticsearch under two workload profiles, recorded inside a 2 CPU / 4 GiB container.

> **Recorded run.** The `report.md`, `summary.json` and `thread-pools.json` files here were
> generated from real JFR recordings produced by the `docker compose` harness below (Elasticsearch
> 8.15.3, bundled JDK 22, `settings=profile`). The `.jfr` files themselves are gitignored; rerun
> the commands below to regenerate everything.

```
samples/elasticsearch/
├── case-study.md          write-heavy vs search-heavy walkthrough
├── loadgen.py             shared CPU-bound load generator (keep-alive + concurrency), MODE=write|search
├── before/                WRITE-HEAVY: sustained concurrent bulk indexing
│   ├── Dockerfile         pins the Elasticsearch image
│   ├── docker-compose.yml recording harness + write loadgen (MODE=write)
│   ├── elasticsearch.jfr  (gitignored, produced by docker compose up)
│   ├── report.md          jfrdoc report (search_vs_write_balance=write_heavy)
│   ├── summary.json        jfr_summary output (detected_application=elasticsearch)
│   └── thread-pools.json   jfr_thread_pools output (es:write 75% / es:lucene_merge 13% dominant)
└── after/                 SEARCH-HEAVY: queries + aggregations
    ├── Dockerfile
    ├── docker-compose.yml recording harness + search loadgen (MODE=search)
    ├── elasticsearch.jfr  (gitignored)
    ├── report.md          jfrdoc report (search_vs_write_balance=read_heavy)
    ├── summary.json
    └── thread-pools.json   jfr_thread_pools output (es:search_worker 96% dominant, read_heavy)
```

The axis here is **workload, not tuning**: heap, CPU/memory limits, and JFR settings are held
constant between `before/` and `after/`; only the load generator changes (`MODE=write` vs
`MODE=search`, same `loadgen.py`). The story is how `jfr_thread_pools` attributes CPU to different
Elasticsearch pools under each profile — see [`case-study.md`](case-study.md).

## Host prerequisites

Elasticsearch needs `vm.max_map_count >= 262144` (mmap limit for Lucene). **Docker Desktop's Linux
VM already sets this** (it ships at 1048576), so no action is usually needed; on a native Linux
Docker host, set it once with:

```bash
sudo sysctl -w vm.max_map_count=262144
```

The JFR is bind-mounted to `./` inside each scenario dir and written by the container's
`elasticsearch` user (uid 1000). On Docker Desktop the file sharing handles this transparently; on a
native Linux host make the target dir writable by uid 1000 (e.g. `chmod 777 samples/elasticsearch/before`).
`bootstrap.memory_lock=true` + `ulimits.memlock=-1` (already in the compose files) pin the heap into
RAM; Docker Desktop users may need to raise the VM's memory to fit the 4 GiB `mem_limit`.

## Refresh the snapshots

Two independent steps, shown for the `before` (write-heavy) half; swap `before` → `after` for the
search-heavy half. JFR recording needs only Docker; analysis needs Java 25 + your Anthropic key.

**Step 1 — record the JFR** (needs `docker` + `docker compose`):

```bash
docker compose -f samples/elasticsearch/before/docker-compose.yml up --build \
    --abort-on-container-exit --exit-code-from loadgen
docker compose -f samples/elasticsearch/before/docker-compose.yml down
# → samples/elasticsearch/before/elasticsearch.jfr
```

The compose file opens the JFR window after ES is healthy and the loader has ramped (`delay=30s`
for write, `delay=60s` for search so the corpus is seeded first) and records for 120s, so the
loadgen's steady-state load fully overlaps the recording. `loadgen.py` drives the work over
persistent HTTP keep-alive connections with real concurrency — that is what keeps the ES work pools
on CPU, so `jfr_thread_pools` (which attributes only on-CPU `jdk.ExecutionSample` events) actually
sees them.

**Step 2 — analyze with jfrdoc** (Java 25 + Anthropic key):

```bash
./jfrdoc analyze samples/elasticsearch/before/elasticsearch.jfr \
    --framework elasticsearch --container-cpu 2 --container-memory 4Gi \
    > samples/elasticsearch/before/report.md
```

To regenerate the raw tool fixtures (no API key needed) and confirm the thread-pool attribution:

```bash
./jfrdoc debug-tool jfr-summary       samples/elasticsearch/before/elasticsearch.jfr \
    > samples/elasticsearch/before/summary.json
./jfrdoc debug-tool jfr-thread-pools  samples/elasticsearch/before/elasticsearch.jfr \
    --framework elasticsearch --top-n 15 \
    > samples/elasticsearch/before/thread-pools.json
```

> **Auto-detection.** Even without `--framework elasticsearch`, `jfr_summary` reports
> `detected_application.name = "elasticsearch"` with `high` confidence — the
> `org.elasticsearch.bootstrap.Elasticsearch` main class appears in the launch (java) arguments
> (`thread_names` is the medium-confidence fallback when only `elasticsearch[...]`-named threads are
> seen) — and the agent applies the Elasticsearch interpretation rules. Passing the flag explicitly
> is still recommended — it also selects the `{{framework_guidance}}` block injected into the prompt.
