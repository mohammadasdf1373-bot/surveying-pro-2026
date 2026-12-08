#!/usr/bin/env python3
"""Report DWG signature distribution for a directory, recursively."""
from collections import Counter
from pathlib import Path
import argparse

VERSIONS = {
    "AC1012": "R13", "AC1014": "R14", "AC1015": "2000",
    "AC1018": "2004", "AC1021": "2007", "AC1024": "2010",
    "AC1027": "2013", "AC1032": "2018 DWG family",
}

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    args = parser.parse_args()
    if not args.folder.is_dir():
        parser.error("folder does not exist or is not a directory")

    files = sorted(p for p in args.folder.rglob("*") if p.is_file())
    counts, unreadable = Counter(), 0
    for path in files:
        try:
            with path.open("rb") as stream:
                signature = stream.read(6).decode("ascii", errors="replace")
            if len(signature) < 6:
                label = "<truncated/empty>"
            elif signature in VERSIONS:
                label = f"{signature} ({VERSIONS[signature]})"
            else:
                label = f"<unknown: {signature}>"
            counts[label] += 1
        except OSError:
            unreadable += 1

    readable = sum(counts.values())
    print(f"Folder: {args.folder.resolve()}")
    print(f"Files scanned: {len(files)}")
    print(f"Readable files: {readable}")
    print(f"Unreadable files: {unreadable}")
    for label, count in sorted(counts.items()):
        print(f"{label:32} {count:6}  {count / readable * 100:6.2f}%" if readable else label)
    recognized = sum(n for label, n in counts.items() if not label.startswith("<"))
    if readable:
        print(f"Recognized signatures: {recognized}/{readable} ({recognized / readable * 100:.2f}%)")

if __name__ == "__main__":
    main()
