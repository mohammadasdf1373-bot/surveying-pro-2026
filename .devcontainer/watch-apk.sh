#!/usr/bin/env bash
set -euo pipefail
cd /workspaces/surveying-pro-2026
mkdir -p apk-input jadx-output
export PATH="$HOME/.local/bin:$PATH"
while true; do
  for apk in apk-input/*.apk apk-input/*.APK; do
    [ -f "$apk" ] || continue
    base="$(basename "$apk")"
    marker="jadx-output/.${base}.done"
    [ -f "$marker" ] && continue
    first_size="$(stat -c %s "$apk" 2>/dev/null || echo 0)"
    sleep 8
    second_size="$(stat -c %s "$apk" 2>/dev/null || echo 0)"
    [ "$first_size" = "$second_size" ] || continue
    [ "$second_size" -gt 0 ] || continue
    out="jadx-output/${base%.*}"
    echo "Starting decompilation: $base"
    if jadx --show-bad-code -d "$out" "$apk"; then
      touch "$marker"
      echo "Finished: $base -> $out"
    else
      echo "JADX reported an error for $base"
      touch "$marker"
    fi
  done
  sleep 5
done
