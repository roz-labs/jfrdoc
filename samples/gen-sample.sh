#!/usr/bin/env bash
# Generates samples/sample.jfr: an ~8-second CPU/allocation workload recorded
# with the JFR "profile" settings. Requires JDK 21+ on PATH.
set -euo pipefail
cd "$(dirname "$0")"

WORKDIR=$(mktemp -d)
trap 'rm -rf "$WORKDIR"' EXIT

cat > "$WORKDIR/JfrLoad.java" <<'EOF'
import java.util.ArrayList;
import java.util.HashMap;

public class JfrLoad {
    public static void main(String[] args) throws Exception {
        System.out.println("Generating load for JFR recording...");
        long deadline = System.currentTimeMillis() + 6_000;
        var garbage = new ArrayList<byte[]>();
        var index = new HashMap<Integer, String>();
        long churn = 0;
        while (System.currentTimeMillis() < deadline) {
            garbage.add(new byte[64 * 1024]);
            index.put((int) (churn % 4096), "entry-" + churn);
            churn++;
            if (garbage.size() > 256) garbage.clear();
        }
        System.out.println("Load complete (" + churn + " allocations).");
    }
}
EOF

java -XX:NativeMemoryTracking=summary \
     -XX:StartFlightRecording=duration=8s,filename="$PWD/sample.jfr",settings=profile \
     "$WORKDIR/JfrLoad.java"

echo "Wrote $PWD/sample.jfr"
