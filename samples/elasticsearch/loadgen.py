#!/usr/bin/env python3
"""Load generator for the jfrdoc Elasticsearch case study (stdlib only, no pip deps).

Drives a deliberately CPU-bound workload against the single-node Elasticsearch so the JFR
profile (settings=profile -> jdk.ExecutionSample) captures on-CPU *Java* time in the thread
pool that matters for the scenario:

  MODE=write   sustained, concurrent bulk indexing of analyzed documents. Keeps the es:write
               pool hot and, through segment churn (1s refresh + async translog), drives the
               es:lucene_merge / es:refresh / es:flush pools.
  MODE=search  seed a fixed corpus once, then fire heavy queries+aggregations concurrently,
               keeping the es:search (and es:search_worker) pool hot.

Why this exists instead of a curl loop: jfr_thread_pools attributes only jdk.ExecutionSample
(on-CPU Java) events. A serial curl-per-request loop opens a fresh TCP connection per request and
leaves the node mostly parked or in native epoll, so almost no Java samples land in the work
pools (the whole point of the tool). Persistent HTTP/1.1 keep-alive connections + real
concurrency + heavy per-request work are what actually put the work pools on CPU.

The bulk bodies are precomputed once and reused round-robin so the loader threads stay
I/O-bound: building JSON under the GIL would otherwise throttle the request rate to ES. Reusing
a body is harmless because every action line is {"index":{}} (auto-generated ids), so each POST
creates fresh documents and keeps segments churning.
"""
import http.client
import json
import os
import random
import threading
import time

HOST = os.environ.get("ES_HOST", "elasticsearch")
PORT = int(os.environ.get("ES_PORT", "9200"))
MODE = os.environ.get("MODE", "write")            # "write" | "search"
INDEX = os.environ.get("INDEX", "logs")
DURATION = int(os.environ.get("DURATION", "150"))     # seconds of steady-state load
CONCURRENCY = int(os.environ.get("CONCURRENCY", "8"))  # parallel keep-alive connections
BATCH = int(os.environ.get("BATCH", "1000"))           # docs per bulk request
SEED_DOCS = int(os.environ.get("SEED_DOCS", "200000"))  # corpus size for MODE=search

WORDS = ("lorem ipsum dolor sit amet consectetur adipiscing elit sed do eiusmod tempor "
         "incididunt ut labore et dolore magna aliqua enim ad minim veniam quis nostrud "
         "exercitation ullamco laboris nisi aliquip ex ea commodo consequat").split()


def _conn():
    return http.client.HTTPConnection(HOST, PORT, timeout=120)


def _req(c, method, path, body=None, ctype="application/json"):
    headers = {"Content-Type": ctype} if body is not None else {}
    c.request(method, path, body=body, headers=headers)
    r = c.getresponse()
    r.read()  # must drain the response to reuse the keep-alive connection
    return r.status


def _doc(rnd):
    msg = " ".join(rnd.choice(WORDS) for _ in range(40))  # ~40 tokens -> real analyzer work
    return {"@timestamp": "2026-01-01T00:00:00Z",
            "level": rnd.choice(("INFO", "WARN", "ERROR", "DEBUG")),
            "service": "svc-%d" % rnd.randint(0, 999),  # high-cardinality keyword -> heavier aggs
            "message": msg,
            "latency_ms": rnd.randint(0, 2000),
            "bytes": rnd.randint(0, 1 << 20)}


def _bulk_body(rnd, n):
    out = []
    for _ in range(n):
        out.append('{"index":{}}')
        out.append(json.dumps(_doc(rnd)))
    return "\n".join(out) + "\n"


def _bulk_pool(count, n):
    rnd = random.Random(12345)
    return [_bulk_body(rnd, n) for _ in range(count)]


QUERY = json.dumps({
    "size": 5,
    "query": {"bool": {"must": [
        {"match": {"message": "lorem ipsum dolor consequat aliqua veniam"}},
        {"range": {"latency_ms": {"gte": 100}}}]}},
    "aggs": {
        "by_service": {"terms": {"field": "service", "size": 50},
                       "aggs": {"avg_latency": {"avg": {"field": "latency_ms"}},
                                "bytes_pct": {"percentiles": {"field": "bytes"}}}},
        "svc_card": {"cardinality": {"field": "service"}},
        "by_level": {"terms": {"field": "level"}}}})


def _create_index():
    c = _conn()
    _req(c, "DELETE", "/%s" % INDEX)  # 404 on a fresh node is fine
    settings = {"index.number_of_shards": 1, "index.number_of_replicas": 0}
    if MODE == "write":
        settings["index.refresh_interval"] = "1s"
        settings["index.translog.durability"] = "async"  # less native fsync, more Java CPU + merges
    else:
        settings["index.refresh_interval"] = "-1"  # static corpus during the search window
    body = {"settings": settings,
            "mappings": {"properties": {
                "message": {"type": "text"},
                "service": {"type": "keyword"},
                "level": {"type": "keyword"},
                "latency_ms": {"type": "long"},
                "bytes": {"type": "long"}}}}
    print("create index %s -> %d" % (INDEX, _req(c, "PUT", "/%s" % INDEX, json.dumps(body))), flush=True)
    c.close()


def _fanout(target, n):
    threads = [threading.Thread(target=target, args=(i,)) for i in range(n)]
    for t in threads:
        t.start()
    for t in threads:
        t.join()


def _seed():
    print("seeding %d docs (concurrency=%d) ..." % (SEED_DOCS, CONCURRENCY), flush=True)
    pool = _bulk_pool(8, BATCH)
    per = max(1, SEED_DOCS // CONCURRENCY)

    def chunk(idx):
        c = _conn()
        done = 0
        i = idx
        while done < per:
            if _req(c, "POST", "/%s/_bulk" % INDEX, pool[i % len(pool)], "application/x-ndjson") != 200:
                c.close()
                c = _conn()
            done += BATCH
            i += 1
        c.close()

    _fanout(chunk, CONCURRENCY)
    c = _conn()
    _req(c, "POST", "/%s/_refresh" % INDEX)
    c.close()
    print("seeding done", flush=True)


def _load(deadline, path, body, ctype, docs_per_op):
    counts = [0] * CONCURRENCY

    def worker(idx):
        c = _conn()
        n = 0
        i = idx
        while time.time() < deadline:
            payload = body[i % len(body)] if isinstance(body, list) else body
            if _req(c, "POST", path, payload, ctype) != 200:
                c.close()
                c = _conn()
            n += docs_per_op
            i += 1
        c.close()
        counts[idx] = n

    _fanout(worker, CONCURRENCY)
    return sum(counts)


def main():
    _create_index()
    if MODE == "search":
        _seed()
    print("starting %s load: concurrency=%d duration=%ds" % (MODE, CONCURRENCY, DURATION), flush=True)
    deadline = time.time() + DURATION
    if MODE == "write":
        ops = _load(deadline, "/%s/_bulk" % INDEX, _bulk_pool(16, BATCH), "application/x-ndjson", BATCH)
        print("write-heavy loadgen complete: %d docs" % ops, flush=True)
    else:
        ops = _load(deadline, "/%s/_search" % INDEX, QUERY, "application/json", 1)
        print("search-heavy loadgen complete: %d queries" % ops, flush=True)


main()
