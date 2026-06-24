import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import airhacks.zsmith.tools.control.Tool;
import jdk.jfr.consumer.RecordedThread;
import jdk.jfr.consumer.RecordingFile;
import org.json.JSONArray;
import org.json.JSONObject;

public class JfrThreadPoolsTool implements Tool {

    static final int DEFAULT_TOP_N = 20;
    static final int MIN_TOP_N = 1;
    static final int MAX_TOP_N = 100;
    static final String DEFAULT_FRAMEWORK = "other";
    static final int MAX_EXAMPLE_THREAD_LEN = 160;

    @Override
    public String toolName() {
        return "jfr_thread_pools";
    }

    @Override
    public String description() {
        return "Attributes on-CPU jdk.ExecutionSample events to the thread pool that produced them, by "
                + "classifying the executing thread's name. Answers 'which subsystem is burning CPU?' at a "
                + "coarser grain than jfr_top_methods. For Elasticsearch (threads named "
                + "elasticsearch[<node>][<pool>][T#<n>]) this is the headline signal: it separates search "
                + "(read path) from write/indexing, from background Lucene merges, refresh, flush, etc., each "
                + "annotated with a meaning. For non-Elasticsearch JVMs it falls back to generic buckets "
                + "(tomcat_http, forkjoin, compiler, jvm_internal, other). "
                + "Resolves the executing thread from the sampledThread field (jdk.ExecutionSample carries no "
                + "regular thread); samples whose thread cannot be resolved are reported under sample_quality "
                + "as unattributed, not silently dropped. Returns a signals block "
                + "(dominant_pool, is_elasticsearch, merge_pressure_high, search_vs_write_balance). "
                + "Call this when execution_samples are present.";
    }

    enum Field { path, top_n, framework }

    @Override
    public String inputSchema() {
        return Tool.schema(
                Prop.string(Field.path,
                        "Absolute or relative filesystem path to the .jfr file"),
                Prop.integer(Field.top_n,
                        "Number of top thread pools to return (clamped to [1,100]; default 20)").optional(),
                Prop.stringEnum(Field.framework,
                        "Framework hint (default 'other'). 'elasticsearch' is the primary consumer of this tool.",
                        "spring", "quarkus", "elasticsearch", "other").optional()
        );
    }

    @Override
    public String execute(JSONObject input) {
        if (!input.has(Field.path.name())) {
            return "Error: Missing required parameter: path";
        }
        var path = Path.of(input.getString(Field.path.name()));
        if (!Files.exists(path)) {
            return "Error: JFR file not found: " + path;
        }
        if (!Files.isRegularFile(path)) {
            return "Error: Not a regular file: " + path;
        }

        int topN = DEFAULT_TOP_N;
        if (input.has(Field.top_n.name())) {
            topN = clamp(input.getInt(Field.top_n.name()), MIN_TOP_N, MAX_TOP_N);
        }

        String framework = DEFAULT_FRAMEWORK;
        if (input.has(Field.framework.name())) {
            String raw = input.getString(Field.framework.name());
            if (raw != null && !raw.isEmpty()) framework = raw;
        }

        try {
            return analyze(path, topN, framework).toString(2);
        } catch (IOException e) {
            return "Error: Could not read JFR file: " + e.getMessage();
        }
    }

    static JSONObject analyze(Path path, int topN, String framework) throws IOException {

        var poolAgg = new LinkedHashMap<String, PoolStats>();
        long totalSamples = 0;
        long unknownThread = 0;
        Instant earliest = null;
        Instant latest = null;

        try (var rf = new RecordingFile(path)) {
            while (rf.hasMoreEvents()) {
                var e = rf.readEvent();
                if (!"jdk.ExecutionSample".equals(e.getEventType().getName())) continue;

                totalSamples++;
                var ts = e.getStartTime();
                if (earliest == null || ts.isBefore(earliest)) earliest = ts;
                if (latest == null || ts.isAfter(latest)) latest = ts;

                // jdk.ExecutionSample is thread="false" — the executing thread is in the
                // sampledThread field, NOT getThread() (which is usually null here).
                RecordedThread t = e.hasField("sampledThread") ? e.getThread("sampledThread") : e.getThread();
                String threadName = (t == null) ? null : t.getJavaName();
                if (threadName == null) {
                    unknownThread++;
                    var stats = poolAgg.computeIfAbsent("unknown", k -> new PoolStats());
                    stats.samples++;
                    continue;
                }

                String pool = classifyPool(threadName);
                var stats = poolAgg.computeIfAbsent(pool, k -> new PoolStats());
                stats.samples++;
                if (stats.exampleThread == null) {
                    stats.exampleThread = threadName.length() > MAX_EXAMPLE_THREAD_LEN
                            ? threadName.substring(0, MAX_EXAMPLE_THREAD_LEN) + "…"
                            : threadName;
                }
            }
        }

        Map<String, String> meanings = loadPoolMeanings();

        long attributed = totalSamples - unknownThread;

        var result = new JSONObject();

        var recording = new JSONObject();
        recording.put("path", path.toAbsolutePath().toString());
        if (earliest != null && latest != null) {
            recording.put("duration_seconds",
                    round1(Duration.between(earliest, latest).toMillis() / 1000.0));
        } else {
            recording.put("duration_seconds", 0.0);
        }
        result.put("recording", recording);

        result.put("execution_samples", new JSONObject().put("total", totalSamples));

        var quality = new JSONObject();
        quality.put("attributed_samples", attributed);
        quality.put("unattributed_samples", unknownThread);
        quality.put("unattributed_pct", totalSamples == 0 ? 0.0 : round1(100.0 * unknownThread / totalSamples));
        result.put("sample_quality", quality);

        var sorted = new ArrayList<>(poolAgg.entrySet());
        sorted.sort(Comparator.<Map.Entry<String, PoolStats>>comparingLong(en -> en.getValue().samples).reversed());

        var pools = new JSONArray();
        int rank = 1;
        String dominantPool = null;
        long dominantSamples = 0;
        long esSamples = 0;
        long mergeSamples = 0;
        long searchSamples = 0;
        long writeSamples = 0;
        for (var en : sorted) {
            String pool = en.getKey();
            long samples = en.getValue().samples;

            if (pool.startsWith("es:")) esSamples += samples;
            if (pool.equals("es:lucene_merge")) mergeSamples += samples;
            // Search-side = the whole query path: search (coordinators) plus search_worker
            // (ES 8.x fans a query across segments onto this pool, where most aggregation/query
            // CPU actually lands) and search_throttled (frozen/searchable-snapshot indices).
            if (pool.equals("es:search") || pool.equals("es:search_worker")
                    || pool.equals("es:search_throttled")) searchSamples += samples;
            if (pool.equals("es:write")) writeSamples += samples;

            if (rank == 1) {
                dominantPool = pool;
                dominantSamples = samples;
            }

            if (rank <= topN) {
                var entry = new JSONObject();
                entry.put("rank", rank);
                entry.put("pool", pool);
                entry.put("samples", samples);
                entry.put("pct_of_total", totalSamples == 0 ? 0.0 : round1(100.0 * samples / totalSamples));
                if (pool.startsWith("es:")) {
                    String meaning = meanings.get(pool.substring(3));
                    if (meaning != null) entry.put("meaning", meaning);
                }
                if (en.getValue().exampleThread != null) {
                    entry.put("example_thread", en.getValue().exampleThread);
                }
                pools.put(entry);
            }
            rank++;
        }
        result.put("thread_pools", pools);

        boolean isElasticsearch = esSamples > 0 || "elasticsearch".equals(framework);
        double mergePct = totalSamples == 0 ? 0.0 : 100.0 * mergeSamples / totalSamples;

        var signals = new JSONObject();
        if (dominantPool != null) {
            signals.put("dominant_pool", dominantPool);
            signals.put("dominant_pool_pct", totalSamples == 0 ? 0.0 : round1(100.0 * dominantSamples / totalSamples));
        } else {
            signals.put("dominant_pool", JSONObject.NULL);
            signals.put("dominant_pool_pct", 0.0);
        }
        signals.put("is_elasticsearch", isElasticsearch);
        // Merge CPU is normal under heavy indexing; "high" means merges are a large share of all
        // on-CPU samples. The prompt qualifies this against the write pool (high merge + light write
        // is the suspicious shape).
        signals.put("merge_pressure_high", mergePct >= 15.0);
        signals.put("search_vs_write_balance", searchVsWriteBalance(searchSamples, writeSamples));
        result.put("signals", signals);

        result.put("framework_used", framework);
        return result;
    }

    // Classifies a runtime thread name into a pool label. Elasticsearch pools are emitted as
    // "es:<pool>"; unrecognized ES tokens are preserved (not dropped) so version drift never
    // loses data. Non-ES threads fall into coarse generic buckets.
    static String classifyPool(String threadName) {
        if (threadName == null) return "unknown";
        // Merge threads nest the Lucene name inside the ES brackets
        // (elasticsearch[<node>][[<index>][<shard>]: Lucene Merge Thread #<N>]),
        // which breaks positional bracket parsing — detect the substring FIRST.
        if (threadName.contains("Lucene Merge Thread")) return "es:lucene_merge";
        if (threadName.startsWith("elasticsearch[")) {
            String token = extractEsPoolToken(threadName);
            return token == null || token.isEmpty() ? "es:unknown" : "es:" + token;
        }
        // Generic fallback for non-Elasticsearch JVMs.
        if (threadName.contains("http-nio") || threadName.contains("exec-")) return "tomcat_http";
        if (threadName.contains("ForkJoinPool")) return "forkjoin";
        if (threadName.contains("CompilerThread") || threadName.startsWith("C1 ") || threadName.startsWith("C2 ")) return "compiler";
        if (threadName.contains("GC Thread") || threadName.contains("G1 ")) return "gc";
        if (threadName.contains("Reference Handler") || threadName.contains("Finalizer")
                || threadName.contains("Signal Dispatcher") || threadName.contains("VM ")) return "jvm_internal";
        return "other";
    }

    // Extracts the pool token from an Elasticsearch thread name. Strips a trailing [T#<n>]
    // worker-index segment, then takes the LAST remaining bracketed segment — which works whether
    // or not a node name is present (elasticsearch[<node>][<pool>][T#n] and elasticsearch[<pool>][T#n]).
    static String extractEsPoolToken(String name) {
        String s = name;
        if (s.endsWith("]")) {
            int open = s.lastIndexOf('[');
            if (open >= 0) {
                String last = s.substring(open + 1, s.length() - 1);
                if (last.startsWith("T#")) {
                    s = s.substring(0, open);
                }
            }
        }
        if (s.endsWith("]")) {
            int open = s.lastIndexOf('[');
            if (open >= 0) {
                return s.substring(open + 1, s.length() - 1).trim();
            }
        }
        return null;
    }

    static String searchVsWriteBalance(long searchSamples, long writeSamples) {
        long both = searchSamples + writeSamples;
        if (both == 0) return "negligible";
        double searchShare = (double) searchSamples / both;
        if (searchShare >= 0.66) return "read_heavy";
        if (searchShare <= 0.34) return "write_heavy";
        return "balanced";
    }

    // Always loads the Elasticsearch pool->meaning map. Attached only to es:* pools, regardless of
    // the --framework value, since ES threads can appear even when the hint was omitted. Degrades
    // to an empty map (no meanings) if the file is missing or unreadable — never drops pool data.
    static Map<String, String> loadPoolMeanings() {
        var map = new HashMap<String, String>();
        Path path = threadpoolsDir().resolve("elasticsearch.txt");
        if (!Files.exists(path)) return map;
        try {
            for (String line : Files.readAllLines(path)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
                int eq = trimmed.indexOf('=');
                if (eq <= 0) continue;
                map.put(trimmed.substring(0, eq).trim(), trimmed.substring(eq + 1).trim());
            }
        } catch (IOException e) {
            return map;
        }
        return map;
    }

    static Path threadpoolsDir() {
        String home = System.getProperty("jfrdoc.home");
        Path base = home != null ? Path.of(home) : Path.of("");
        return base.resolve("resources").resolve("threadpools");
    }

    static int clamp(int v, int min, int max) {
        if (v < min) return min;
        if (v > max) return max;
        return v;
    }

    static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    static final class PoolStats {
        long samples;
        String exampleThread;
    }
}
