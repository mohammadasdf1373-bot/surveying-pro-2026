# dwg-probe — native LibreDWG diagnostic

The harness runs entirely on your machine. DWG content is not uploaded.

## 1. Desktop build (Linux x86_64 / macOS arm64)

Requirements: CMake 3.21+, a C/C++ compiler, Git, Python 3, make, autoconf, automake, libtool and pkg-config. On macOS, install missing build tools with Homebrew.

From the repository root:

```bash
cmake -S tools/dwg-probe -B build/dwg-probe -DCMAKE_BUILD_TYPE=Release
cmake --build build/dwg-probe --target dwg-probe --parallel 2
./build/dwg-probe/dwg-probe --help
```

CMake fetches LibreDWG at the immutable commit `97c7225596c17430b82fd0161e7eff6beb5b1034` (verified release 0.13.3 commit), builds and installs it under the build directory, then builds the separate `dwg-probe` executable. No floating tag or branch is used.

Test the JSON path using a deliberately invalid tiny input:

```bash
printf 'AC1015' > /tmp/invalid.dwg
./build/dwg-probe/dwg-probe /tmp/invalid.dwg
```

Expected: one JSON object and exit code 2 (parse failure). This validates executable startup and JSON output only; it does not demonstrate compatibility with real DWG files.

## 2. Run private sample folder

```bash
bash tools/run-probe.sh /path/to/dwg-folder ./build/dwg-probe/dwg-probe
```

Defaults: a separate subprocess for each file, 300-second timeout, reports in `<folder>/reports/`, and aggregate report in `<folder>/aggregate-report.json`. Every input produces its own JSON, including timeout, crash and OOM outcomes. Each record includes process exit code/status, terminating signal (for example SIGKILL or SIGSEGV), last stderr line, elapsed wall time and file size.

Optional arguments, in order:

```bash
bash tools/run-probe.sh FOLDER PROBE REPORTS_DIR AGGREGATE_JSON TIMEOUT_SECONDS MAX_MEMORY_MB ADDRESS_SPACE_LIMIT_MB
```

- `MAX_MEMORY_MB`: internal one-second RSS watchdog in dwg-probe. If exceeded, the probe writes `status: "oom_guard"` JSON and exits 75.
- `ADDRESS_SPACE_LIMIT_MB`: optional POSIX RLIMIT_AS cap applied to each subprocess before exec. Leave 0 to disable; this is virtual address space, not a precise physical-RAM cgroup limit.
- A kernel OOM kill cannot reliably be distinguished from an external SIGKILL using only the child exit status. Such a process is recorded as `crashed`, signal `SIGKILL`, and `possible_oom_kill: true`, not falsely asserted as confirmed OOM.
- A timeout is recorded as `timeout` and the process group is killed.

The aggregate reports version distribution, success rate, active error-bit frequency, average parse time, average and maximum peak RSS by file-size bands (<1 MB, 1–10 MB, 10–50 MB, >=50 MB), and counts of crashes, OOM-guard exits and timeouts.

Review and redact local file paths before sharing reports.

## 3. Android arm64

The independent desktop build is the first acceptance gate. Android cross-compilation is a separate later step; it is not required to validate phase 1.
