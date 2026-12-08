#!/usr/bin/env python3
import argparse,json,os,pathlib,re,signal,subprocess,sys,time
try: import resource
except ImportError: resource=None
def tail_line(data):
 if not data:return None
 lines=data.decode("utf-8","replace").splitlines()
 return lines[-1][-2000:] if lines else None
def preexec(memory_mb):
 if not memory_mb or not resource:return None
 def apply():
  limit=int(memory_mb*1024*1024);resource.setrlimit(resource.RLIMIT_AS,(limit,limit))
 return apply
def main():
 ap=argparse.ArgumentParser(description="Run dwg-probe in isolated subprocesses")
 ap.add_argument("folder");ap.add_argument("--probe",required=True);ap.add_argument("--reports",default="reports")
 ap.add_argument("--timeout",type=int,default=300);ap.add_argument("--max-memory-mb",type=float,default=0)
 ap.add_argument("--address-space-limit-mb",type=float,default=0);args=ap.parse_args()
 root=pathlib.Path(args.folder).resolve();probe=pathlib.Path(args.probe).resolve();reports=pathlib.Path(args.reports).resolve()
 if not root.is_dir():ap.error(f"not a directory: {root}")
 if not probe.is_file() or not os.access(probe,os.X_OK):ap.error(f"probe is not executable: {probe}")
 reports.mkdir(parents=True,exist_ok=True)
 for stale in reports.glob("*.json"):
  try: stale.unlink()
  except OSError: pass
 files=sorted(p for p in root.rglob("*") if p.is_file() and p.suffix.lower()==".dwg")
 if not files:print("No DWG files found.",file=sys.stderr)
 for idx,path in enumerate(files,1):
  rel=path.relative_to(root).as_posix();safe=re.sub(r"[^A-Za-z0-9._-]+","_",rel).strip("._") or "dwg"
  out=reports/f"{idx:03d}_{safe}.json";tmp=out.with_suffix(out.suffix+".tmp")
  cmd=[str(probe)]
  if args.max_memory_mb>0:cmd += ["--max-memory-mb",str(args.max_memory_mb)]
  cmd += ["--json-out",str(tmp),str(path)]
  print(f"[{idx}/{len(files)}] {rel}",file=sys.stderr,flush=True)
  started=time.monotonic();stderr=b"";rc=None;timed_out=False
  try:
   proc=subprocess.Popen(cmd,stdout=subprocess.PIPE,stderr=subprocess.PIPE,start_new_session=(os.name=="posix"),
    preexec_fn=preexec(args.address_space_limit_mb) if args.address_space_limit_mb>0 else None)
   try:stdout,stderr=proc.communicate(timeout=args.timeout);rc=proc.returncode
   except subprocess.TimeoutExpired:
    timed_out=True
    if os.name=="posix":
     try:os.killpg(proc.pid,signal.SIGKILL)
     except ProcessLookupError:pass
    else:proc.kill()
    stdout,stderr=proc.communicate();rc=proc.returncode
  except OSError as e:stderr=str(e).encode("utf-8","replace");rc=127
  elapsed=round((time.monotonic()-started)*1000,2);record={}
  if tmp.exists():
   try:record=json.loads(tmp.read_text(encoding="utf-8"))
   except Exception:record={}
   try:tmp.unlink()
   except OSError:pass
  if timed_out:status="timeout"
  elif rc is not None and rc<0:status="crashed"
  elif rc==75 and record.get("status")=="oom_guard":status="oom_guard"
  elif rc in (0,2) and record:status=record.get("status","ok" if rc==0 else "fail")
  else:status="crashed" if isinstance(rc,int) and rc<0 else "fail"
  try:size=path.stat().st_size
  except OSError:size=None
  record.update({"path":str(path),"relative_path":rel,"size_bytes":record.get("size_bytes",size),"status":status,
   "subprocess_exit_code":rc,"subprocess_exit_status":(128+(-rc) if isinstance(rc,int) and rc<0 else rc),
   "termination_signal":(signal.Signals(-rc).name if isinstance(rc,int) and rc<0 and -rc in signal.Signals._value2member_map_ else None),
   "timed_out":timed_out,"timeout_seconds":args.timeout,"wall_time_ms":elapsed,
   "last_stderr_line":tail_line(stderr),"address_space_limit_mb":args.address_space_limit_mb or None})
  if status=="crashed" and rc is not None and rc<0 and -rc==signal.SIGKILL:record["possible_oom_kill"]=True
  elif status=="crashed":record["possible_oom_kill"]=False
  out.write_text(json.dumps(record,ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
 print(f"Wrote {len(files)} per-file JSON records to {reports}")
if __name__=="__main__":raise SystemExit(main())
