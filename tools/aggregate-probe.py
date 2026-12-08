#!/usr/bin/env python3
import argparse,collections,json,pathlib,statistics
def main():
 ap=argparse.ArgumentParser(description="Aggregate per-file dwg-probe JSON reports")
 ap.add_argument("reports_dir");ap.add_argument("--output",default="aggregate-report.json");a=ap.parse_args()
 folder=pathlib.Path(a.reports_dir);rows=[]
 for p in sorted(folder.glob("*.json")):
  if p.name==pathlib.Path(a.output).name:continue
  try:
   d=json.loads(p.read_text(encoding="utf-8"))
   if isinstance(d,dict) and "size_bytes" in d:rows.append(d)
  except Exception as e:print(f"Skipping invalid report {p.name}: {e}")
 versions=collections.Counter(r.get("detected_version","unknown") for r in rows)
 statuses=collections.Counter(r.get("status","unknown") for r in rows);bits=collections.Counter()
 for r in rows:
  for b in r.get("error_bits_decoded",[]) or []:bits[(b.get("symbol","unknown"),b.get("bit"),b.get("meaning",""))]+=1
 bands=[("under_1mb",0,1000**2),("1_to_10mb",1000**2,10*1000**2),("10_to_50mb",10*1000**2,50*1000**2),("over_50mb",50*1000**2,None)]
 stats={}
 for name,lo,hi in bands:
  g=[r for r in rows if isinstance(r.get("size_bytes"),(int,float)) and r["size_bytes"]>=lo and (hi is None or r["size_bytes"]<hi)]
  t=[r["parse_time_ms"] for r in g if isinstance(r.get("parse_time_ms"),(int,float))]
  m=[r["peak_memory_mb"] for r in g if isinstance(r.get("peak_memory_mb"),(int,float))]
  ok=sum(r.get("status")=="ok" or r.get("parse_result")=="ok" for r in g)
  stats[name]={"files":len(g),"successes":ok,"success_percent":round(100*ok/len(g),2) if g else None,
   "average_parse_time_ms":round(statistics.mean(t),2) if t else None,
   "average_peak_memory_mb":round(statistics.mean(m),2) if m else None,"max_peak_memory_mb":round(max(m),2) if m else None,
   "timeouts":sum(r.get("status")=="timeout" for r in g),"oom_guard":sum(r.get("status")=="oom_guard" for r in g),
   "crashes":sum(r.get("status")=="crashed" for r in g)}
 successes=sum(r.get("status")=="ok" or r.get("parse_result")=="ok" for r in rows)
 out={"files_probed":len(rows),"successes":successes,"failures":len(rows)-successes,
  "success_percent":round(100*successes/len(rows),2) if rows else None,"status_distribution":dict(statuses),
  "version_distribution":dict(versions),"error_bit_distribution":[{"symbol":s,"bit":b,"meaning":m,"occurrences":n}
   for (s,b,m),n in sorted(bits.items(),key=lambda x:(-x[1],str(x[0][0])))],"size_bands":stats,"files":rows}
 dest=pathlib.Path(a.output);dest.parent.mkdir(parents=True,exist_ok=True);dest.write_text(json.dumps(out,ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
 print("DWG probe aggregate\n===================")
 print(f"Files: {len(rows)} | Success: {successes} | Success rate: {out['success_percent']}%")
 print("Status:",dict(statuses));print("Versions:",dict(versions))
 print("\nSize band             Files  Success  Avg ms  Avg peak MB  Max peak MB  Crash/OOM/Timeout")
 for k,v in stats.items():print(f"{k:20} {v['files']:5} {v['success_percent']!s:>8} {v['average_parse_time_ms']!s:>7} {v['average_peak_memory_mb']!s:>12} {v['max_peak_memory_mb']!s:>12}  {v['crashes']}/{v['oom_guard']}/{v['timeouts']}")
 print("\nError bit distribution:")
 for b in out["error_bit_distribution"]:print(f" {b['symbol']} ({b['bit']}): {b['occurrences']} — {b['meaning']}")
 print(f"\nJSON report: {dest.resolve()}")
if __name__=="__main__":main()
