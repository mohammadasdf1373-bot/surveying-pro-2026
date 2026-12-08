#!/usr/bin/env bash
set -Eeuo pipefail
if [[ $# -lt 2 ]]; then
 echo "Usage: $0 <folder> <dwg-probe-executable> [reports-dir] [aggregate.json] [timeout-seconds] [max-memory-mb] [address-space-limit-mb]" >&2
 exit 64
fi
ROOT="$1"; PROBE="$2"
HERE="$(cd "$(dirname "$0")" && pwd)"
REPORTS="$ROOT/reports"; AGGREGATE="$ROOT/aggregate-report.json"
TIMEOUT=300; MAX_MEMORY=0; ADDRESS_LIMIT=0
[[ $# -ge 3 ]] && REPORTS="$3"
[[ $# -ge 4 ]] && AGGREGATE="$4"
[[ $# -ge 5 ]] && TIMEOUT="$5"
[[ $# -ge 6 ]] && MAX_MEMORY="$6"
[[ $# -ge 7 ]] && ADDRESS_LIMIT="$7"
python3 "$HERE/probe_batch.py" "$ROOT" --probe "$PROBE" --reports "$REPORTS" --timeout "$TIMEOUT" --max-memory-mb "$MAX_MEMORY" --address-space-limit-mb "$ADDRESS_LIMIT"
python3 "$HERE/aggregate-probe.py" "$REPORTS" --output "$AGGREGATE"
