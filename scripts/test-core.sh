#!/usr/bin/env bash
# Unit tests for ArtCore plus validation of generated configs by the real sing-box.
# Usage: test-core.sh <sing-box binary> <android org.json jar> <feed files...>
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SINGBOX="$1"; JSON_JAR="$2"; shift 2
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
kotlinc "$ROOT/upstream-overlay/ArtCore.kt" "$ROOT/tests/CoreTest.kt" -cp "$JSON_JAR" -include-runtime -d "$WORK/test.jar"
java -cp "$WORK/test.jar:$JSON_JAR" CoreTestKt "$WORK/out" "$@"
for config in "$WORK"/out/*.json; do
  "$SINGBOX" check -c "$config"
  echo "sing-box accepted $(basename "$config")"
done
