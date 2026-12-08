#!/usr/bin/env bash
set -Eeuo pipefail
if [[ $# -lt 1 || $# -gt 3 ]]; then echo "Usage: $0 <folder> [dwg-probe] [report.json]" >&2; exit 64; fi
ROOT="$(cd "$1" && pwd)"
HERE="$(cd "$(dirname "\${BASH_SOURCE[0]}")" && pwd)"
PROBE="\${2:-\${DWG_PROBE:-$HERE/../build/dwg-probe/dwg-probe}}"
REPORT="\${3:-$ROOT/dwg-probe-aggregate.json}"
[[ -x "$PROBE" ]] || { echo "Not executable: $PROBE" >&2; exit 69; }
command -v python3 >/dev/null
TMP="$(mktemp)"; trap 'rm -f "$TMP"' EXIT
n=0
while IFS= read -r -d '' f; do
 n=$((n+1)); echo "[$n] $f" >&2
 OUT="$(mktemp)"
 set +e; "$PROBE" "$f" >"$OUT"; rc=$?; set -e
 if [[ ( "$rc" -eq 0 || "$rc" -eq 2 ) ]] && python3 -c 'import json,sys;json.load(open(sys.argv[1]))' "$OUT" 2>/dev/null; then
  cat "$OUT" >>"$TMP"
 else
  echo "Probe process did not return valid JSON (exit $rc): $f" >&2
  python3 - "$f" "$rc" >>"$TMP" <<'PY'
import json,os,sys
p,rc=sys.argv[1],int(sys.argv[2])
try:
 size=os.path.getsize(p)
 with open(p,"rb") as f: sig=f.read(6).decode("ascii","replace")
except OSError:
 size=None;sig="unreadable"
known={"AC1012":"R13","AC1014":"R14","AC1015":"R2000","AC1018":"R2004","AC1021":"R2007","AC1024":"R2010","AC1027":"R2013","AC1032":"R2018 family"}
version=f"{sig} ({known[sig]})" if sig in known else (f"{sig} (unknown AC10xx)" if sig.startswith("AC10") else sig)
print(json.dumps({"path":p,"size_bytes":size,"detected_version":version,"parse_result":"fail",
 "error_code":None,"error_bits_decoded":[],"entity_count":None,"layer_count":None,
 "parse_time_ms":None,"peak_memory_mb":None,"probe_process_exit_code":rc}))
PY
 fi
 rm -f "$OUT"
done < <(find "$ROOT" -type f -iname '*.dwg' -print0)
python3 - "$TMP" "$REPORT" "$ROOT" <<'PY'
import collections,json,pathlib,statistics,sys
src,dst,root=sys.argv[1:]; rows=[]
for n,line in enumerate(pathlib.Path(src).read_text().splitlines(),1):
 try: rows.append(json.loads(line))
 except json.JSONDecodeError as e: raise SystemExit(f"bad JSON line {n}: {e}")
bands=[("under_1mb",0,1000**2),("1_to_10mb",1000**2,10*1000**2),("10_to_50mb",10*1000**2,50*1000**2),("over_50mb",50*1000**2,None)]
stats={}
for name,lo,hi in bands:
 a=[r for r in rows if isinstance(r.get("size_bytes"),(int,float)) and r["size_bytes"]>=lo and (hi is None or r["size_bytes"]<hi)]
 t=[r["parse_time_ms"] for r in a if isinstance(r.get("parse_time_ms"),(int,float))]
 m=[r["peak_memory_mb"] for r in a if isinstance(r.get("peak_memory_mb"),(int,float))]
 good=sum(r["parse_result"]=="ok" for r in a)
 stats[name]={"files":len(a),"successes":good,"success_percent":round(100*good/len(a),2) if a else None,
 "average_parse_time_ms":round(statistics.mean(t),2) if t else None,
 "average_peak_memory_mb":round(statistics.mean(m),2) if m else None,
 "max_peak_memory_mb":round(max(m),2) if m else None,
 "process_crashes_or_oom":sum("probe_process_exit_code" in r for r in a)}
bits=collections.Counter()
for r in rows:
 for b in r.get("error_bits_decoded",[]): bits[(b["symbol"],b["bit"],b["meaning"])]+=1
ok=sum(r["parse_result"]=="ok" for r in rows)
out={"folder":str(pathlib.Path(root).resolve()),"files_probed":len(rows),"successes":ok,"failures":len(rows)-ok,
 "success_percent":round(100*ok/len(rows),2) if rows else None,
 "error_bit_distribution":[{"symbol":s,"bit":b,"meaning":m,"occurrences":c} for (s,b,m),c in sorted(bits.items(),key=lambda x:(-x[1],x[0][1]))],
 "size_bands":stats,"files":rows}
pathlib.Path(dst).write_text(json.dumps(out,ensure_ascii=False,indent=2)+"\n")
print(json.dumps({k:v for k,v in out.items() if k!="files"},ensure_ascii=False,indent=2));print("Full report:",dst)
PY
