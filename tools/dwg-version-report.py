#!/usr/bin/env python3
"""Report DWG signature distribution for .dwg files in a folder (recursive)."""
from collections import Counter
from pathlib import Path
import argparse

VERSIONS = {
    "AC1012": "R13", "AC1014": "R14", "AC1015": "2000",
    "AC1018": "2004", "AC1021": "2007", "AC1024": "2010",
    "AC1027": "2013", "AC1032": "2018 DWG family",
}

def classify(header: bytes) -> str:
    if len(header) == 0:
        return "<empty>"
    if len(header) < 6:
        return "<truncated header>"
    try:
        signature = header.decode("ascii")
    except UnicodeDecodeError:
        return "<not DWG: non-ASCII signature>"
    if signature in VERSIONS:
        return f"{signature} ({VERSIONS[signature]})"
    if (signature.startswith("AC10") and
            all(ch in "0123456789ABCDEFabcdef" for ch in signature[4:6])):
        return f"<unknown DWG version: {signature}>"
    return f"<not DWG: {signature}>"

def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path, help="Folder containing DWG samples")
    args = parser.parse_args()
    if not args.folder.is_dir():
        parser.error(f"not a directory: {args.folder}")

    files = sorted(p for p in args.folder.rglob("*")
                   if p.is_file() and p.suffix.lower() == ".dwg")
    counts = Counter()
    unreadable = 0

    for path in files:
        try:
            with path.open("rb") as stream:
                header = stream.read(6)
            counts[classify(header)] += 1
        except OSError:
            unreadable += 1

    readable = sum(counts.values())
    print(f"Folder: {args.folder.resolve()}")
    print(f"DWG files found: {len(files)}")
    print(f"Readable files: {readable}")
    print(f"Unreadable files: {unreadable}")
    if not readable:
        print("No readable DWG files found.")
        return 0

    print("\nResults (highest count first):")
    for label, count in sorted(counts.items(), key=lambda item: (-item[1], item[0])):
        print(f"{label:38} {count:6}  {count / readable * 100:6.2f}%")

    recognized = sum(n for label, n in counts.items()
                     if not label.startswith("<"))
    unknown = sum(n for label, n in counts.items()
                  if label.startswith("<unknown DWG version:"))
    not_dwg = sum(n for label, n in counts.items()
                  if label.startswith("<not DWG:"))
    empty_or_short = counts["<empty>"] + counts["<truncated header>"]
    print("\nSummary:")
    print(f"Known DWG signatures: {recognized}")
    print(f"Unknown DWG versions: {unknown}")
    print(f"Not DWG signatures: {not_dwg}")
    print(f"Empty/truncated headers: {empty_or_short}")
    print(f"Unreadable files: {unreadable}")
    return 0

if __name__ == "__main__":
    raise SystemExit(main())
