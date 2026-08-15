<h1 align="center">jfrdoc</h1>

<p align="center"><strong>JVM Flight Recorder analysis as a Claude Code plugin.</strong></p>

<p align="center">
Hand Claude a <code>.jfr</code> recording and get a structured performance report —
CPU hotspots, GC behavior, allocation pressure, memory footprint, lock contention,
exceptions, I/O wait, and native execution — with framework-aware attribution
and concrete, evidence-backed recommendations.
</p>

> 🚧 **Proof of concept.** This branch is a clean-slate rewrite of jfrdoc as a
> Claude Code plugin: an MCP server exposing nine JFR analysis tools, plus a
> skill that drives them into a fixed report shape. No API key, no agent
> framework, no build tool required to use it.

---

## How it's put together

| Piece | What it does |
|-|-|
| **MCP server** (`lib/jfrdoc-mcp.jar`) | Speaks stdio JSON-RPC; exposes 9 tools that parse `.jfr` files via the JDK's `jdk.jfr.consumer` — deterministic JSON out, no model involved |
| **Skill** (`skills/analyze-jfr/`) | Teaches Claude the analysis workflow (which tool to call when) and the exact report structure + interpretation rules |
| **Plugin manifest** (`.claude-plugin/`) | Bundles both so one install wires everything up |

The tools do the parsing (fast, deterministic, local); the model does the
synthesis (reading the numbers, writing the report). Your recording never
leaves the machine except as the aggregated JSON the model reads.

## Install

Prerequisite: **JDK 21+** on `PATH` (the server uses the JDK's own JFR parser —
no other dependencies).

```
/plugin marketplace add roz-labs/jfrdoc
/plugin install jfrdoc@roz-labs
```

Then just ask:

> analyze samples/sample.jfr — the app is Spring Boot, container limit 2Gi

[`samples/example-report.md`](samples/example-report.md) is a real end-to-end
run of exactly that flow against the demo recording — committed verbatim.

## Tools

| Tool | Purpose |
|-|-|
| `jfr_summary` | Recording metadata, JVM info, which event families are present |
| `jfr_top_methods` | On-CPU Java hotspots with user/framework/JDK attribution |
| `jfr_gc_stats` | Collector config, pause distribution, anomalies |
| `jfr_allocation` | Allocation rate, top classes, top sites |
| `jfr_memory` | Heap/metaspace/code-cache/threads/NMT, container-fit verdict |
| `jfr_lock_contention` | Monitor contention + thread parking, benign-park filtering |
| `jfr_exceptions` | Per-class throw rates, control-flow-smell detection |
| `jfr_io` | File/socket blocking time above the JFR ~10ms threshold |
| `jfr_native_methods` | Native execution with wait-vs-CPU disambiguation |

Every tool takes a `path` (must end in `.jfr`) and returns aggregated JSON,
typically 1–10 KB.

## Development

```bash
./build.sh                # javac --release 21 → lib/jfrdoc-mcp.jar
./samples/gen-sample.sh   # generate an 8-second demo recording
./test/smoke.sh           # protocol + all-9-tools assertions over stdio
```

To try the server against a project without installing the plugin:

```bash
claude mcp add jfrdoc -- java -jar "$PWD/lib/jfrdoc-mcp.jar"
```

Source layout: `src/jfrdoc/json` (minimal JSON reader/writer — the only
"dependency", ~400 lines, vendored), `src/jfrdoc/tools` (the nine analyzers +
framework categorizer), `src/jfrdoc/mcp` (stdio JSON-RPC server, ~200 lines).

## Honest limitations

- **Serial request handling** — a multi-GB recording blocks the server for the
  duration of the parse; each tool re-reads the file. Fine for typical
   minutes-long recordings, not yet for huge ones.
- **Report quality tracks the client's model** — the skill pins the structure
  and the interpretation rules, but a weaker model writes a weaker narrative.
- **Data egress** — tool output includes class names, file paths, socket
  endpoints, and sample exception messages from the profiled app; it flows
  into the model context like any other tool result. Don't analyze recordings
  whose metadata you can't share with your model provider.
- JFR I/O events are threshold-gated (~10ms): absence of I/O events means no
  *slow* I/O, not no I/O.

## License

MIT — see [LICENSE](LICENSE).
