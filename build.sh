#!/usr/bin/env bash
# Builds lib/jfrdoc-mcp.jar from src/. Requires JDK 21+ (javac + jar on PATH).
set -euo pipefail
cd "$(dirname "$0")"

rm -rf build/classes
javac --release 21 -d build/classes $(find src/jfrdoc -name '*.java')
cp -r src/resources/frameworks build/classes/

mkdir -p lib
jar --create --file lib/jfrdoc-mcp.jar \
    --main-class jfrdoc.mcp.McpServer \
    -C build/classes .

echo "Built lib/jfrdoc-mcp.jar"
