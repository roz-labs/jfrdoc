Elasticsearch under two workload profiles, recorded inside a 2 CPU / 4 GiB container.

> ⚠️ **Scaffolding, not a recorded run.** The `report.md` and `*.json` files here are
> clearly-marked **placeholders** with illustrative numbers (`_placeholder` key in JSON,
> `<!-- PLACEHOLDER -->` in markdown). They show the *intended* shape of each profile. Record
> real JFRs and regenerate them with the commands below — the Dockerfiles, compose files, and
> load generators are real and runnable.

```
samples/elasticsearch/
├── case-study.md          write-heavy vs search-heavy walkthrough
├── before/                WRITE-HEAVY: sustained bulk indexing
│   ├── Dockerfile         pins the Elasticsearch image
│   ├── docker-compose.yml recording harness + bulk-index loadgen
│   ├── elasticsearch.jfr  (gitignored, produced by docker compose up)
│   ├── report.md          placeholder jfrdoc report
│   ├── summary.json        placeholder (shows detected_application)
│   └── thread-pools.json   placeholder (the headline: es:write / es:lucene_merge dominant)
└── after/                 SEARCH-HEAVY: queries + aggregations
    ├── Dockerfile
    ├── docker-compose.yml recording harness + search loadgen
    ├── elasticsearch.jfr  (gitignored)
    ├── report.md
    ├── summary.json
    └── thread-pools.json   placeholder (es:search dominant, read_heavy)
```

The axis here is **workload, not tuning**: heap, CPU/memory limits, and JFR settings are held
constant between `before/` and `after/`; only the load generator changes. The story is how
`jfr_thread_pools` attributes CPU to different Elasticsearch pools under each profile — see
[`case-study.md`](case-study.md).

## Host prerequisites

Elasticsearch needs two host-level settings before the container will start:

```bash
# 1. mmap limit for Lucene (required; ES refuses to start below this)
sudo sysctl -w vm.max_map_count=262144

# 2. The JFR is bind-mounted to ./ inside each scenario dir, written by the
#    container's elasticsearch user (uid 1000). Make the target dir writable:
chmod 777 samples/elasticsearch/before samples/elasticsearch/after
```

`bootstrap.memory_lock=true` + `ulimits.memlock=-1` (already in the compose files) pin the heap
into RAM; Docker Desktop users may need to raise the VM's memory to fit the 4 GiB `mem_limit`.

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

The compose file opens the JFR window at `delay=20s` (past ES startup) for `duration=120s`, so the
loadgen's ~150 s loop fully overlaps the recording.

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
> `detected_application.name = "elasticsearch"` (high confidence from the bootstrap class in the
> JVM arguments, or medium from `elasticsearch[...]`-named threads), and the agent applies the
> Elasticsearch interpretation rules. Passing the flag explicitly is still recommended — it also
> selects the `{{framework_guidance}}` block injected into the prompt.
