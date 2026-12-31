#!/usr/bin/env python3
"""Print an extension-based file move plan. Never move, rename or delete files."""
import argparse
from collections import Counter
import json
from pathlib import Path
import sys


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source")
    parser.add_argument("--destination", required=True)
    parser.add_argument("--recursive", action="store_true")
    args = parser.parse_args()
    try:
        source = Path(args.source).resolve(strict=True)
        destination = Path(args.destination).resolve()
        if not source.is_dir() or source == destination:
            raise ValueError("Source must be a directory distinct from the destination")
        candidates = source.rglob("*") if args.recursive else source.iterdir()
        files = []
        for path in sorted(candidates):
            if path.is_symlink() or not path.is_file() or path.is_relative_to(destination):
                continue
            if any((source / parent).is_symlink() for parent in path.relative_to(source).parents if parent != Path(".")):
                continue
            extension = path.suffix.lstrip(".").lower() or "no-extension"
            files.append({"source": str(path), "destination": str(destination / extension / path.name)})
        counts = Counter(item["destination"] for item in files)
        for item in files:
            item["collision"] = Path(item["destination"]).exists() or counts[item["destination"]] > 1
        print(json.dumps({"files": files, "collisions": sum(item["collision"] for item in files)}, ensure_ascii=False))
        return 0
    except (OSError, ValueError) as error:
        print(json.dumps({"error": str(error)}, ensure_ascii=False), file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
